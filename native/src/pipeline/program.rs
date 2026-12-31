//! Builds one program of a pack: its stages, targets, blending and buffer exchanges.
use super::names::{blending, buffer_constant, color_store};
use super::pack::{BASE, Pack};
use super::{MAX_ATTACHMENTS, Pass, Result};
use crate::glsl::{self, Geometry, Kind};
use crate::images::Images;
use crate::preprocess::{self, Mode};
use crate::uniforms::Layout;
use std::collections::{BTreeMap, BTreeSet};

/// Values of "renderStage". Only sky programs receive it, but packs name the others too.
const STAGES: [(&str, &str); 24] = [
    ("MC_RENDER_STAGE_NONE", "0"),
    ("MC_RENDER_STAGE_SKY", "1"),
    ("MC_RENDER_STAGE_SUNSET", "2"),
    ("MC_RENDER_STAGE_CUSTOM_SKY", "3"),
    ("MC_RENDER_STAGE_SUN", "4"),
    ("MC_RENDER_STAGE_MOON", "5"),
    ("MC_RENDER_STAGE_STARS", "6"),
    ("MC_RENDER_STAGE_VOID", "7"),
    ("MC_RENDER_STAGE_TERRAIN_SOLID", "8"),
    ("MC_RENDER_STAGE_TERRAIN_CUTOUT_MIPPED", "9"),
    ("MC_RENDER_STAGE_TERRAIN_CUTOUT", "10"),
    ("MC_RENDER_STAGE_ENTITIES", "11"),
    ("MC_RENDER_STAGE_BLOCK_ENTITIES", "12"),
    ("MC_RENDER_STAGE_DESTROY", "13"),
    ("MC_RENDER_STAGE_OUTLINE", "14"),
    ("MC_RENDER_STAGE_DEBUG", "15"),
    ("MC_RENDER_STAGE_HAND_SOLID", "16"),
    ("MC_RENDER_STAGE_TERRAIN_TRANSLUCENT", "17"),
    ("MC_RENDER_STAGE_TRIPWIRE", "18"),
    ("MC_RENDER_STAGE_PARTICLES", "19"),
    ("MC_RENDER_STAGE_CLOUDS", "20"),
    ("MC_RENDER_STAGE_RAIN_SNOW", "21"),
    ("MC_RENDER_STAGE_WORLD_BORDER", "22"),
    ("MC_RENDER_STAGE_HAND_TRANSLUCENT", "23"),
];

pub(super) struct Builder<'a> {
    pub(super) pack: &'a Pack<'a>,
    declared: &'a Images,
    defines: Vec<(&'static str, &'static str)>,
    /// Uniforms of all programs built so far.
    pub(super) layout: Layout,
    /// Constants of all programs built so far. Later programs win.
    pub(super) constants: BTreeMap<String, String>,
    /// Bytes of preprocessed code.
    total: usize,
}

impl<'a> Builder<'a> {
    pub(super) fn new(pack: &'a Pack<'a>, declared: &'a Images, notes: &mut Vec<String>) -> Self {
        Self {
            pack,
            declared,
            defines: [&BASE[..], &STAGES].concat(),
            layout: Layout::with_custom(
                pack.props.iter().map(|(k, v)| (k.as_str(), v.as_str())),
                notes,
            ),
            constants: BTreeMap::new(),
            total: 0,
        }
    }

    /// Whether a fragment stage draws nothing.
    pub(super) fn discards(&self, stem: &str) -> bool {
        let path = format!("{}{stem}.fsh", self.pack.dir);
        preprocess::run(
            self.pack.files,
            &path,
            &self.defines,
            self.pack.settings,
            Mode::Glsl,
        )
        .is_ok_and(|output| glsl::discards(&output.code))
    }

    fn stage(&mut self, name: &str) -> Result<Option<preprocess::Output>> {
        let path = format!("{}{name}", self.pack.dir);
        if !self.pack.files.contains_key(&path) {
            return Ok(None);
        }
        // MC_HAND_DEPTH describes how the hand's depth was stored until 1.21.10. Packs that test the
        // version expect another scheme later, which the shared depth buffer cannot hold as well.
        let mut defines = self.defines.clone();
        if name.starts_with("gbuffers_hand") {
            defines[0].1 = "12110";
        }
        let output = preprocess::run(
            self.pack.files,
            &path,
            &defines,
            self.pack.settings,
            Mode::Glsl,
        )?;
        self.total += output.code.len();
        if self.total > 64 << 20 {
            return Err("Pack exceeds the expansion budget".into());
        }
        Ok(Some(output))
    }

    /// Build a program from its file name without an extension, or with ".csh" for compute.
    pub(super) fn build(&mut self, stem: &str, kind: Kind) -> Result<Pass> {
        match stem.strip_suffix(".csh") {
            Some(_) => self.compute(stem),
            None => self.draw(stem, kind),
        }
    }

    fn compute(&mut self, stem: &str) -> Result<Pass> {
        let props = &self.pack.props;
        let mut scope = self.declared.scope(stem);
        scope.props = props;
        let output = self.stage(stem)?.ok_or("Missing compute program")?;
        let mut pass =
            crate::dispatch::compile(stem, &output.code, &mut self.layout, props, &scope)?;
        for (name, value) in output.constants {
            let Some(index) = buffer_constant(&name, "MipmapEnabled") else {
                self.constants.insert(name, value);
                continue;
            };
            if value == "true" && samples(&pass.samplers, index) && !pass.mipmaps.contains(&index) {
                pass.mipmaps.push(index);
            }
        }
        Ok(pass)
    }

    fn draw(&mut self, stem: &str, kind: Kind) -> Result<Pass> {
        let pack = self.pack;
        let mut scope = self.declared.scope(stem);
        scope.props = &pack.props;
        let fragment = self
            .stage(&format!("{stem}.fsh"))?
            .ok_or("Missing fragment stage")?;
        let vertex = self.stage(&format!("{stem}.vsh"))?;
        let mut mipmaps = BTreeSet::new();
        for (name, value) in vertex
            .iter()
            .flat_map(|v| &v.constants)
            .chain(&fragment.constants)
        {
            if let Some(index) = buffer_constant(name, "MipmapEnabled") {
                if value == "true" {
                    mipmaps.insert(index);
                }
            } else {
                self.constants.insert(name.clone(), value.clone());
            }
        }
        let code = vertex.map_or(glsl::DEFAULT_VERTEX.to_owned(), |v| v.code);
        let geometry_stage = if kind.shadow() {
            self.stage(&format!("{stem}.gsh"))?
        } else {
            None
        };
        let shape = Geometry {
            shader: geometry_stage.as_ref().map(|g| g.code.as_str()),
            keep_shade: pack.property("oldLighting") == Some("true"),
            separate_ao: pack.property("separateAo") == Some("true"),
            alpha_test: alpha_test(pack, stem, kind),
        };
        let linked = glsl::link(&code, &fragment.code, kind, shape, &mut self.layout, &scope)?;
        if kind != Kind::Fullscreen
            && linked
                .images
                .iter()
                .any(|(name, _)| color_store(name).is_some())
        {
            return Err("Color image loads and stores require a fullscreen program".into());
        }
        let targets = targets(fragment.targets, linked.outputs, stem, kind)?;
        Ok(Pass {
            dispatch: None,
            name: stem.to_owned(),
            geometry: linked.geometry,
            storage: linked.storage,
            vertex: linked.vertex,
            fragment: linked.fragment,
            mipmaps: mipmaps
                .into_iter()
                .filter(|m| samples(&linked.samplers, *m))
                .collect(),
            samplers: linked.samplers,
            images: linked.images,
            flips: flips(pack, stem, kind, &targets),
            blend: blend(pack, stem, kind, &targets),
            targets,
        })
    }
}

fn samples(samplers: &[(String, u32)], index: u8) -> bool {
    samplers
        .iter()
        .any(|(name, _)| glsl::color_index(name) == Some(index))
}

/// Alpha below this value is discarded. None keeps the rule of the game.
fn alpha_test(pack: &Pack, stem: &str, kind: Kind) -> Option<f32> {
    match pack.property(&format!("alphaTest.{stem}")) {
        Some("off" | "false") => Some(-1.0),
        Some(rule) => rule
            .strip_prefix("GREATER ")
            .and_then(|v| v.trim().parse::<f32>().ok())
            .filter(|v| (0.0..=1.0).contains(v))
            .or(Some(0.1)),
        None if matches!(kind, Kind::Water | Kind::Sky) => Some(-1.0),
        // Glints are dark where they should not show, not transparent.
        None if stem == "gbuffers_armor_glint" => Some(-1.0),
        None if kind == Kind::Terrain => None,
        None => Some(0.1),
    }
}

/// Color buffers a program writes with this many outputs.
fn targets(listed: Option<Vec<u8>>, outputs: usize, stem: &str, kind: Kind) -> Result<Vec<u8>> {
    if kind.shadow() {
        // Shadow maps have two color images. Outputs meant for others are dropped.
        let mut targets = listed.unwrap_or_else(|| vec![0, 1]);
        targets.truncate(outputs);
        let known = (0..targets.len())
            .take_while(|&i| targets[i] < 2 && !targets[..i].contains(&targets[i]))
            .count();
        targets.truncate(known);
        if targets.is_empty() {
            targets.push(0);
        }
        return Ok(targets);
    }
    if stem == "final" {
        return Ok(Vec::new());
    }
    let mut targets = listed.unwrap_or_else(|| (0..8).collect());
    targets.truncate(outputs);
    let unique: BTreeSet<_> = targets.iter().collect();
    if unique.len() != targets.len() || targets.iter().any(|t| *t >= 32) {
        return Err("Invalid color attachments".into());
    }
    if targets.len() > MAX_ATTACHMENTS {
        return Err(format!("More than {MAX_ATTACHMENTS} color attachments"));
    }
    Ok(targets)
}

fn blend(pack: &Pack, stem: &str, kind: Kind, targets: &[u8]) -> Vec<String> {
    let common = match kind {
        Kind::Water => "SRC_ALPHA ONE_MINUS_SRC_ALPHA ONE ONE_MINUS_SRC_ALPHA",
        Kind::Sky | Kind::Feature | Kind::Clouds | Kind::Hand => "GAME",
        _ => return vec![String::new(); targets.len()],
    };
    let common = pack
        .property(&format!("blend.{stem}"))
        .and_then(blending)
        .unwrap_or_else(|| common.into());
    targets
        .iter()
        .map(|target| {
            pack.property(&format!("blend.{stem}.colortex{target}"))
                .and_then(blending)
                .unwrap_or_else(|| common.clone())
        })
        .collect()
}

/// Geometry writes the current image. Only fullscreen passes swap.
fn flips(pack: &Pack, stem: &str, kind: Kind, targets: &[u8]) -> Vec<u8> {
    if kind != Kind::Fullscreen {
        return Vec::new();
    }
    let mut flips = targets.to_vec();
    for index in 0..32u8 {
        match pack.property(&format!("flip.{stem}.colortex{index}")) {
            Some("true") if !flips.contains(&index) => flips.push(index),
            Some("false") => flips.retain(|f| *f != index),
            _ => (),
        }
    }
    flips
}
