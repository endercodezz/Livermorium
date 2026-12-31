//! Translate pack compute entry points to Vulkan GLSL. Resource slots are assigned here,
//! never taken from a pack's descriptor set or binding decorations.
use crate::{
    glsl,
    images::{self, Scope},
    pipeline::Pass,
    preprocess::{check_depth, identifier, tokenize},
    uniforms::Layout,
};
use std::collections::BTreeMap;

type Result<T> = std::result::Result<T, String>;

/// Matches the limit for screen-sized dispatches in Compute.kt.
const MAX_INVOCATIONS: u64 = 64 << 20;

#[derive(Default)]
pub struct Dispatch {
    /// Disabled profiles may leave an empty compute entry point.
    pub empty: bool,
    pub local: [u32; 3],
    pub groups: [u32; 3],
    pub scale: [f32; 2],
    pub images: Vec<(u8, String)>,
    pub buffers: Vec<(u32, u32)>,
}

/// Position of a compute program in the frame and its slot before the fragment program with the same number.
pub fn order(stem: &str) -> Option<(u32, u8)> {
    let (base, slot) = match stem.rsplit_once('_') {
        Some((base, s)) if s.len() == 1 && s.as_bytes()[0].is_ascii_lowercase() => {
            (base, s.as_bytes()[0] - b'a' + 1)
        }
        _ => (stem, 0),
    };
    for (start, prefix) in [
        (0, "setup"),
        (100, "shadowcomp"),
        (200, "prepare"),
        (300, "deferred"),
        (400, "composite"),
    ] {
        if let Some(s) = base.strip_prefix(prefix) {
            let n = if s.is_empty() {
                0
            } else {
                s.parse::<u32>().ok()?
            };
            return (n < 100).then_some((start + n, slot));
        }
    }
    None
}

fn vector<T: std::str::FromStr + Copy, const N: usize>(text: &str, kind: &str) -> Result<[T; N]> {
    let vals = text
        .strip_prefix(kind)
        .and_then(|s| s.strip_prefix('('))
        .and_then(|s| s.strip_suffix(')'))
        .ok_or("Expected a constant dispatch vector")?
        .split(',')
        .map(|s| {
            s.trim_end_matches('f')
                .parse::<T>()
                .map_err(|_| "Invalid dispatch size")
        })
        .collect::<std::result::Result<Vec<_>, _>>()?;
    if vals.len() == 1 {
        return Ok([vals[0]; N]);
    }
    vals.try_into()
        .map_err(|_| "Wrong dispatch dimension".into())
}

struct Declared<'a> {
    name: &'a str,
    kind: &'a str,
    memory: Vec<&'a str>,
    format: Option<&'a str>,
}

/// A storage image at the start of these tokens and how many tokens declare it.
fn image(tokens: &[String]) -> Option<(Declared<'_>, usize)> {
    let mut at = 0;
    let mut format = None;
    if tokens[0] == "layout" {
        let [_, open, word, close, ..] = tokens else {
            return None;
        };
        if open != "(" || close != ")" || !images::is_format(word) {
            return None;
        }
        format = Some(word.as_str());
        at = 4;
    }
    let mut memory = Vec::new();
    let mut uniform = false;
    loop {
        match tokens.get(at)?.as_str() {
            "uniform" => uniform = true,
            word @ ("readonly" | "writeonly" | "coherent" | "restrict" | "volatile") => {
                memory.push(word);
            }
            _ => break,
        }
        at += 1;
    }
    let [kind, name, end, ..] = &tokens[at..] else {
        return None;
    };
    let known = images::image_type(kind).is_some() && identifier(name) && end == ";";
    (uniform && known).then_some((
        Declared {
            name,
            kind,
            memory,
            format,
        },
        at + 3,
    ))
}

pub fn storage(args: &str, props: &[(String, String)]) -> Result<(u32, u32)> {
    let parts: Vec<_> = args.split(',').collect();
    if parts.len() != 2 || !parts.contains(&"std430") {
        return Err("Invalid storage block".into());
    }
    let slot = parts
        .iter()
        .find_map(|s| s.strip_prefix("binding=")?.parse::<u32>().ok())
        .filter(|n| *n < 8)
        .ok_or("Invalid storage slot")?;
    let bytes = props
        .iter()
        .rev()
        .find(|(k, _)| k == &format!("bufferObject.{slot}"))
        .and_then(|(_, v)| v.parse::<u32>().ok())
        .filter(|n| *n > 0 && *n <= 16 << 20 && n % 4 == 0)
        .ok_or("Storage buffer needs a bounded byte size")?;
    Ok((slot, bytes))
}

pub fn compile(
    name: &str,
    code: &str,
    layout: &mut Layout,
    props: &[(String, String)],
    scope: &Scope,
) -> Result<Pass> {
    if code.len() > 2 << 20 {
        return Err("Compute source too large".into());
    }

    let tokens: Vec<_> = tokenize(code).into_iter().filter(|x| x != " ").collect();
    check_depth(&tokens)?;
    if tokens.iter().any(|t| {
        !t.is_ascii()
            || t.starts_with("lv_")
            || matches!(
                t.as_str(),
                "#" | "push_constant"
                    | "subroutine"
                    | "asm"
                    | "atomic_uint"
                    | "buffer_reference"
                    | "uniformConstant"
            )
    }) {
        return Err("Invalid compute token".into());
    }
    let mut mentions = BTreeMap::new();
    for token in &tokens {
        *mentions.entry(token.as_str()).or_insert(0usize) += 1;
    }
    let mut body = String::new();
    let mut uniforms = BTreeMap::new();
    if mentions.contains_key("gl_Fog") {
        for (name, ty) in [
            ("fogColor", "vec3"),
            ("fogStart", "float"),
            ("fogEnd", "float"),
        ] {
            let offset = layout.declare(name, ty)?;
            uniforms.insert(offset, format!("layout(offset={offset}) {ty} {name};"));
        }
        body.push_str(glsl::FOG);
    }
    let mut samplers: Vec<(String, u32)> = Vec::new();
    let mut images: Vec<(String, u32)> = Vec::new();
    let mut dispatch = Dispatch {
        empty: tokens.ends_with(&["void", "main", "(", ")", "{", "}"].map(String::from)),
        ..Dispatch::default()
    };
    let mut i = 0;
    let mut depth = 0usize;
    let mut domain = false;
    let mut fixed = false;
    while i < tokens.len() {
        let t = &tokens[i..];
        let word = t[0].as_str();
        if depth == 0
            && let Some((declared, used)) = image(t)
            && declared.name.strip_prefix("colorimg").is_none()
        {
            if mentions.get(declared.name) == Some(&1) {
                i += used;
                continue;
            }
            let binding = images::BINDING + images.len() as u32;
            if images.len() == images::MAX_BOUND {
                return Err("Too many storage images".into());
            }
            let (resource, code) = scope.image(
                declared.name,
                declared.kind,
                &declared.memory,
                declared.format,
                binding,
            )?;
            if images.iter().any(|(name, _)| *name == resource) {
                return Err(format!("Duplicate image {}", declared.name));
            }
            images.push((resource, binding));
            body.push_str(&code);
            i += used;
            continue;
        }
        if depth == 0 && word == "layout" {
            let end = t
                .iter()
                .take(40)
                .position(|s| s == ")")
                .filter(|&p| p >= 3 && t[1] == "(")
                .ok_or("Invalid compute layout")?;
            let args = t[2..end].join("");
            let tail = &t[end + 1..];
            if args.starts_with("local_size_") {
                if dispatch.local[0] != 0 || !tail.starts_with(&["in".into(), ";".into()]) {
                    return Err("Invalid workgroup declaration".into());
                }
                let mut dims = [1u32; 3];
                let mut seen = [false; 3];
                for item in args.split(',') {
                    let (axis, value) =
                        item.split_once('=').ok_or("Expected literal local size")?;
                    let axis = match axis {
                        "local_size_x" => 0,
                        "local_size_y" => 1,
                        "local_size_z" => 2,
                        _ => return Err("Unknown compute qualifier".into()),
                    };
                    if std::mem::replace(&mut seen[axis], true) {
                        return Err("Duplicate local size".into());
                    }
                    dims[axis] = value
                        .parse()
                        .ok()
                        .filter(|n| (1..=1024).contains(n))
                        .ok_or("Local size out of range")?;
                }
                if dims[2] > 64 || dims.iter().product::<u32>() > 1024 {
                    return Err("Workgroup too large".into());
                }
                dispatch.local = dims;
                body.push_str(&format!("layout({args}) in;\n"));
                i += end + 3;
                continue;
            }
            if args.contains("std430") {
                let (slot, bytes) = storage(&args, props)?;
                if dispatch.buffers.iter().any(|(id, _)| *id == slot) || dispatch.buffers.len() >= 4
                {
                    return Err("Duplicate or excessive SSBO".into());
                }
                let pos = tail
                    .iter()
                    .take(5)
                    .position(|v| v == "buffer")
                    .ok_or("Missing storage block")?;
                if !tail[..pos].iter().all(|v| {
                    matches!(
                        v.as_str(),
                        "restrict" | "coherent" | "readonly" | "writeonly" | "volatile"
                    )
                }) {
                    return Err("Invalid storage qualifier".into());
                }
                dispatch.buffers.push((slot, bytes));
                body.push_str(&format!(
                    "layout(std430,set=0,binding={}) {} buffer ",
                    48 + slot,
                    tail[..pos].join(" ")
                ));
                i += end + pos + 2;
                continue;
            }
            let format = match args.as_str() {
                "rgba8" => "RGBA8_UNORM",
                "rgba16f" => "RGBA16_FLOAT",
                "rgba16i" => "RGBA16_SINT",
                "rgba32f" => "RGBA32_FLOAT",
                "r32f" => "R32_FLOAT",
                "r32ui" => "R32_UINT",
                "r32i" => "R32_SINT",
                _ => return Err(format!("Unsupported compute layout {args}")),
            };
            let stop = tail
                .iter()
                .take(10)
                .position(|s| s == ";")
                .filter(|p| *p >= 3)
                .ok_or("Malformed storage image")?;
            let (ty, id) = (&tail[stop - 2], &tail[stop - 1]);
            let index = id
                .strip_prefix("colorimg")
                .and_then(|s| s.parse::<u8>().ok())
                .filter(|i| *i < 32)
                .ok_or_else(|| format!("Unbound compute image {id}"))?;
            let expected = match args.as_str() {
                "r32ui" => "uimage2D",
                "r32i" | "rgba16i" => "iimage2D",
                _ => "image2D",
            };
            if ty != expected
                || !tail[..stop - 2].iter().any(|s| s == "uniform")
                || !tail[..stop - 2].iter().all(|s| {
                    matches!(
                        s.as_str(),
                        "uniform" | "coherent" | "readonly" | "writeonly" | "restrict" | "volatile"
                    )
                })
                || dispatch.images.len() >= 8
                || dispatch.images.iter().any(|(n, _)| *n == index)
            {
                return Err("Invalid compute image binding".into());
            }
            let binding = 32 + dispatch.images.len();
            dispatch.images.push((index, format.into()));
            body.push_str(&format!(
                "layout({args},set=0,binding={binding}) {};\n",
                tail[..stop].join(" ")
            ));
            i += end + stop + 2;
            continue;
        }
        if depth == 0
            && word == "const"
            && t.len() > 4
            && matches!(t[2].as_str(), "workGroups" | "workGroupsRender")
        {
            if domain || t[3] != "=" {
                return Err("Invalid dispatch domain".into());
            }
            domain = true;
            let end = t
                .iter()
                .take(24)
                .position(|s| s == ";")
                .ok_or("Invalid workgroup count")?;
            let val = t[4..end].join("");
            if t[2] == "workGroups" {
                dispatch.groups = vector(&val, "ivec3")?;
                if dispatch.groups.iter().any(|n| !(1..=65535).contains(n)) {
                    return Err("Dispatch exceeds limits".into());
                }
                fixed = true;
            } else {
                dispatch.scale = vector(&val, "vec2")?;
                if dispatch
                    .scale
                    .iter()
                    .any(|n| !n.is_finite() || *n <= 0.0 || *n > 1.0)
                {
                    return Err("Invalid dispatch scale".into());
                }
            }
        }
        if depth == 0 && word == "uniform" {
            let end = t
                .iter()
                .take(80)
                .position(|s| s == ";")
                .filter(|p| *p >= 3)
                .ok_or("Invalid uniform")?;
            let ty = if t[1] == "sampler2DShadow" {
                "sampler2D"
            } else {
                &t[1]
            };
            for field in t[2..end].split(|s| s == ",") {
                if let Some(id) = field.first()
                    && mentions.get(id.as_str()) == Some(&1)
                {
                    continue;
                }
                if let [id, eq, values @ ..] = field
                    && identifier(id)
                    && eq == "="
                    && matches!(ty, "int" | "float" | "ivec3" | "vec3" | "bool")
                    && values.iter().all(|v| {
                        v == ty
                            || matches!(v.as_str(), "(" | ")" | "+" | "-" | "true" | "false")
                            || v.parse::<f32>().is_ok_and(f32::is_finite)
                    })
                {
                    body.push_str(&format!("{ty} {id} = {};\n", values.join(" ")));
                    continue;
                }
                let [id] = field else {
                    return Err("Complex compute uniform".into());
                };
                if !identifier(id) {
                    return Err("Invalid uniform name".into());
                }
                if images::sampler_type(ty).is_some() {
                    let resource = match scope.sampler(id, ty)? {
                        Some(resource) => resource,
                        None if ty == "sampler2D" => glsl::resource(id),
                        None => return Err(format!("Unsupported compute sampler {ty} {id}")),
                    };
                    if resource == "missing" || samplers.len() >= 16 {
                        return Err(format!("Unsupported compute sampler {id}"));
                    }
                    let binding = 1 + samplers.len() as u32;
                    samplers.push((resource, binding));
                    body.push_str(&format!(
                        "layout(set=0,binding={binding}) uniform {ty} {id};\n"
                    ));
                } else {
                    let offset = layout.declare(id, ty)?;
                    uniforms.insert(offset, format!("layout(offset={offset}) {ty} {id};"));
                }
            }
            i += end + 1;
            continue;
        }
        if matches!(word, "layout" | "uniform" | "buffer") {
            return Err("Unexpected compute resource".into());
        }
        if word == "{" {
            depth += 1
        }
        if word == "}" {
            depth = depth.checked_sub(1).ok_or("Unbalanced compute braces")?
        }
        body.push_str(match word {
            "texture2DLod" | "texture3DLod" => "textureLod",
            "gl_Fog" => "lvFog",
            "shadow2D" => "lvShadow2D",
            "texture2D" | "texture3D" => "texture",
            "texelFetch2D" | "texelFetch3D" => "texelFetch",
            _ => word,
        });
        body.push(' ');
        i += 1;
    }
    if !domain
        || dispatch.local[0] == 0
        || depth != 0
        || dispatch.images.is_empty()
            && images.is_empty()
            && dispatch.buffers.is_empty()
            && !dispatch.empty
    {
        return Err("Incomplete compute program".into());
    }
    let sizes = dispatch.local.iter().chain(&dispatch.groups);
    let invocations = sizes.fold(1u64, |n, v| n.saturating_mul((*v).into()));
    if fixed && invocations > MAX_INVOCATIONS {
        return Err("Compute dispatch too large".into());
    }
    let mut source = String::from("#version 450\n");
    if !uniforms.is_empty() {
        source.push_str("layout(std140,set=0,binding=0) uniform LvUniforms {\n");
        for member in uniforms.values() {
            source.push_str(member)
        }
        source.push_str("};\n");
    }
    if body.contains("lvShadow2D") {
        source.push_str(glsl::LIBRARY);
    }
    source.push_str(&body);
    let targets = dispatch.images.iter().map(|(i, _)| *i).collect();
    Ok(Pass {
        name: name.into(),
        geometry: String::new(),
        storage: vec![],
        vertex: String::new(),
        fragment: source,
        samplers,
        images,
        targets,
        mipmaps: vec![],
        flips: vec![],
        blend: vec![],
        dispatch: Some(dispatch),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    const CODE: &str = "layout(local_size_x=8, local_size_y=4) in;
        const ivec3 workGroups = ivec3(2, 3, 1);
        layout(std430, binding=2) coherent buffer Data { uint value[]; };
        layout(rgba16f) uniform image2D colorimg4;
        uniform sampler2D colortex1, depthtex0;
        uniform float viewWidth;
        shared uint total;
        void main() { barrier(); value[0] = uint(viewWidth); imageStore(colorimg4,ivec2(0),texture(colortex1,vec2(0))+texture(depthtex0,vec2(0))); }";

    fn run(code: &str) -> Result<Pass> {
        let mut layout = Layout::with_custom(std::iter::empty(), &mut Vec::new());
        let props = [("bufferObject.2".to_owned(), "64".to_owned())];
        compile(
            "composite.csh",
            code,
            &mut layout,
            &props,
            &Scope::default(),
        )
    }

    #[test]
    fn orders_stages_and_suffixes() {
        assert_eq!(order("setup"), Some((0, 0)));
        assert_eq!(order("composite12_c"), Some((412, 3)));
        assert!(order("deferred_z") < order("deferred1"));
        for bad in [
            "final",
            "composite_A",
            "composite100",
            "composite_ab",
            "shadow",
            "é_a",
        ] {
            assert_eq!(order(bad), None, "{bad}");
        }
    }

    #[test]
    fn assigns_every_binding_itself() {
        let pass = run(CODE).unwrap();
        let d = pass.dispatch.unwrap();
        assert_eq!((d.local, d.groups), ([8, 4, 1], [2, 3, 1]));
        assert_eq!(d.buffers, [(2, 64)]);
        assert_eq!(d.images, [(4, "RGBA16_FLOAT".to_owned())]);
        assert_eq!(
            pass.samplers,
            [("colortex1".to_owned(), 1), ("depthtex0".to_owned(), 2)]
        );
        for text in [
            "binding=50) coherent buffer Data",
            "binding=32) uniform image2D colorimg4",
            "uniform LvUniforms",
        ] {
            assert!(pass.fragment.contains(text), "{}", pass.fragment);
        }
    }

    #[test]
    fn skips_disabled_kernels_and_unused_pack_resources() {
        let empty = "layout(local_size_x=1) in; const ivec3 workGroups=ivec3(1,1,1); void main(){}";
        assert!(run(empty).unwrap().dispatch.unwrap().empty);
        let source = format!("uniform sampler2D unused; uniform float radius=1.5; {CODE}")
            .replace("uint(viewWidth)", "uint(viewWidth * radius)");
        let pass = run(&source).unwrap();
        assert_eq!(pass.samplers.len(), 2);
        assert!(pass.fragment.contains("float radius = 1.5;"));
    }

    #[test]
    fn refuses_unbounded_or_foreign_resources() {
        for (from, to) in [
            ("binding=2", "binding=3"),
            ("binding=2", "binding=9"),
            ("std430, binding=2", "std430, binding=2, set=1"),
            ("local_size_x=8", "local_size_x=2048"),
            ("local_size_x=8", "local_size_x=N"),
            ("local_size_y=4", "local_size_x=4"),
            ("ivec3(2, 3, 1)", "ivec3(0, 3, 1)"),
            ("ivec3(2, 3, 1)", "ivec3(65535, 65535, 1)"),
            ("ivec3(2, 3, 1)", "size"),
            ("workGroups", "groups"),
            ("colorimg4", "colorimg32"),
            ("rgba16f", "rg8"),
            ("uniform image2D", "uniform uimage2D"),
            ("depthtex0", "mystery"),
            (
                "uniform float viewWidth;",
                "layout(push_constant) uniform P { float viewWidth; };",
            ),
            (
                "uniform float viewWidth;",
                "buffer Other { float viewWidth; };",
            ),
            ("value[0]", "lv_value[0]"),
            ("void main() {", "void main() {{"),
        ] {
            assert!(CODE.contains(from));
            assert!(run(&CODE.replace(from, to)).is_err(), "{from} -> {to}");
        }
    }
}
