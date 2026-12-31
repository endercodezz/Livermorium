//! Color buffers, textures and images the chosen programs need.
use super::names::{SCREEN, buffer_constant, buffer_size, color_store, format};
use super::{Buffer, MAX_TEXTURES, Pass, Programs, Result, Texture};
use crate::glsl;
use crate::images::Volume;
use crate::shaderpack::clip;
use std::collections::{BTreeMap, BTreeSet};

/// Color buffers a program samples.
pub(super) fn sampled(pass: &Pass) -> impl Iterator<Item = u8> {
    pass.samplers
        .iter()
        .filter_map(|(name, _)| glsl::color_index(name))
}

/// Color buffers a program loads from or stores to, with their formats.
pub(super) fn stored(pass: &Pass) -> impl Iterator<Item = (u8, &str)> {
    pass.images.iter().filter_map(|(name, _)| color_store(name))
}

pub(super) fn buffers(
    programs: &Programs,
    props: &[(String, String)],
    constants: &BTreeMap<String, String>,
) -> Result<BTreeMap<u8, Buffer>> {
    let mut used: BTreeSet<u8> = BTreeSet::from([0]);
    for pass in programs.all() {
        used.extend(stored(pass).map(|(index, _)| index));
        used.extend(&pass.targets);
        used.extend(&pass.flips);
        used.extend(sampled(pass));
    }
    let plain = Buffer {
        extent: SCREEN.0,
        scale: SCREEN.1,
        format: "RGBA8_UNORM".into(),
        clear: true,
    };
    let mut buffers: BTreeMap<u8, Buffer> = used.into_iter().map(|i| (i, plain.clone())).collect();
    for (name, value) in constants {
        if let Some(buffer) =
            buffer_constant(name, "Format").and_then(|index| buffers.get_mut(&index))
        {
            buffer.format = format(value)
                .ok_or_else(|| format!("Unsupported buffer format {}", clip(value)))?
                .into();
        } else if let Some(buffer) =
            buffer_constant(name, "Clear").and_then(|index| buffers.get_mut(&index))
        {
            buffer.clear = value != "false";
        }
    }
    for (key, value) in props {
        let Some(index) = key
            .strip_prefix("size.buffer.")
            .and_then(|name| buffer_constant(name, ""))
        else {
            continue;
        };
        let size = buffer_size(value).ok_or_else(|| format!("Invalid {key} {}", clip(value)))?;
        if index == 0 && size != SCREEN {
            return Err("colortex0 must match the screen".into());
        }
        if let Some(buffer) = buffers.get_mut(&index) {
            (buffer.extent, buffer.scale) = size;
        }
    }
    storage(programs, &mut buffers)?;
    sizes(programs, &buffers)?;
    Ok(buffers)
}

/// Give buffers used as storage images the format their programs declare.
fn storage(programs: &Programs, buffers: &mut BTreeMap<u8, Buffer>) -> Result<()> {
    let mut formats: BTreeMap<u8, &str> = BTreeMap::new();
    for pass in &programs.passes {
        let kernels = pass.dispatch.iter().flat_map(|d| &d.images);
        for (index, fmt) in kernels
            .map(|(index, fmt)| (*index, fmt.as_str()))
            .chain(stored(pass))
        {
            if formats.insert(index, fmt).is_some_and(|old| old != fmt) {
                return Err("Inconsistent storage image formats".into());
            }
            let buffer = buffers.get_mut(&index).ok_or("Missing storage image")?;
            if buffer.format != "RGBA8_UNORM" && buffer.format != fmt {
                return Err("Storage image format mismatch".into());
            }
            buffer.format = fmt.to_owned();
        }
    }
    for (index, buffer) in buffers {
        if buffer.format.ends_with("INT") && !formats.contains_key(index) {
            return Err("Integer targets require a storage image".into());
        }
    }
    // Every other use of a color buffer reads or writes floating-point values.
    for (index, _) in formats.iter().filter(|(_, f)| f.ends_with("INT")) {
        if *index == 0
            || programs.all().any(|p| {
                p.flips.contains(index)
                    || p.dispatch.is_none() && p.targets.contains(index)
                    || sampled(p).any(|s| s == *index)
            })
        {
            return Err(format!(
                "Integer image colorimg{index} is only available through storage bindings"
            ));
        }
    }
    Ok(())
}

/// Check that all targets of a program have one size. The world is always drawn at screen size.
fn sizes(programs: &Programs, buffers: &BTreeMap<u8, Buffer>) -> Result<()> {
    let fullscreen = programs.passes.iter().map(|p| (p, false));
    for (pass, world) in fullscreen.chain(programs.world().map(|p| (p, true))) {
        let mut sizes = pass.targets.iter().map(|t| {
            let b = &buffers[t];
            (b.extent, b.scale)
        });
        let Some(first) = sizes.next() else {
            continue;
        };
        // Compute programs choose their own area. Other programs draw into all targets at once.
        if pass.dispatch.is_none() && (sizes.any(|s| s != first) || world && first != SCREEN) {
            return Err(format!("{}: targets differ in size", pass.name));
        }
    }
    Ok(())
}

/// Images and volumes the pack brings along for samplers its programs have.
/// "volumes" are the used ones with their resource names.
pub(super) fn textures(
    programs: &Programs,
    props: &[(String, String)],
    volumes: impl Iterator<Item = (String, Volume)>,
    notes: &mut Vec<String>,
) -> Result<Vec<Texture>> {
    let mut textures: Vec<_> = volumes
        .map(|(resource, volume)| Texture {
            resource,
            prefix: String::new(),
            path: volume.path.clone(),
            volume: Some(volume),
        })
        .collect();
    for (key, value) in props {
        let Some(name) = key.strip_prefix("texture.") else {
            continue;
        };
        let (prefix, sampler) = match name.split_once('.') {
            Some((stage, sampler)) => (stage, sampler),
            None if name == "noise" => ("", "noisetex"),
            None => continue,
        };
        if !matches!(
            prefix,
            "" | "gbuffers" | "prepare" | "deferred" | "composite"
        ) {
            continue;
        }
        let resource = match buffer_constant(sampler, "") {
            Some(index) => format!("colortex{index}"),
            None if sampler == "noisetex" => "noisetex".into(),
            None => continue,
        };
        if !programs
            .all()
            .any(|p| p.name.starts_with(prefix) && p.samplers.iter().any(|(s, _)| *s == resource))
        {
            continue;
        }
        if value.ends_with(".png") && !value.contains(':') {
            // Later definitions replace earlier ones, also under another name of the same buffer.
            textures.retain(|t| t.prefix != prefix || t.resource != resource);
            if textures.len() == MAX_TEXTURES {
                return Err("Too many textures".into());
            }
            textures.push(Texture {
                resource,
                prefix: prefix.to_owned(),
                path: value.clone(),
                volume: None,
            });
        } else if !matches!(
            value.split_whitespace().nth(1),
            Some("TEXTURE_2D" | "TEXTURE_3D")
        ) {
            notes.push(format!("texture {}", clip(value)));
        }
    }
    Ok(textures)
}

/// Drop fullscreen draws nobody reads. They have no side effects outside their attachments.
/// Keeps history, explicit flips and colortex0 (the game can read it at either world boundary).
pub(super) fn retain_visible(
    programs: &mut Programs,
    shadows: &[&Pass],
    buffers: &BTreeMap<u8, Buffer>,
) {
    let mut read: BTreeSet<u8> = programs
        .all()
        .chain(shadows.iter().copied())
        .flat_map(sampled)
        .collect();
    for pass in &programs.passes {
        read.extend(stored(pass).map(|(index, _)| index));
        // Compute programs can also load from the images they declare.
        if pass.dispatch.is_some() {
            read.extend(&pass.targets);
        }
    }
    programs.passes.retain(|p| {
        p.dispatch.is_some()
            || !p.storage.is_empty()
            || !p.images.is_empty()
            || p.targets.is_empty()
            || p.flips != p.targets
            || p.targets
                .iter()
                .any(|i| *i == 0 || read.contains(i) || !buffers[i].clear)
    });
}
