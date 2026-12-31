//! Rewrite legacy pack GLSL to the Vulkan dialect. Resource declarations are replaced by
//! generated ones, so a pack can only name resources this module chose to expose.
mod link;
mod parse;
mod snippets;
#[cfg(test)]
mod tests;

use crate::preprocess::tokenize;
pub use link::link;
pub use snippets::{DEFAULT_VERTEX, FOG, LIBRARY};

type Result<T> = std::result::Result<T, String>;

const MAX_TOKENS: usize = 1 << 20;

pub const UNIFORM_BINDING: u32 = 0;

/// First binding for pack samplers. Bindings 1 and 2 hold terrain data, see terrain.glsl.
const SAMPLER_BINDING: u32 = 3;

/// Across both stages of one program.
const MAX_SAMPLERS: usize = 32;

/// Slots every Vulkan device can pass between the two stages.
const MAX_VARYINGS: usize = 16;

#[derive(Clone, Copy, PartialEq)]
pub enum Kind {
    Fullscreen,
    Shadow,
    /// Opaque or translucent terrain drawn from the camera.
    Terrain,
    Water,
    /// Sky shapes, sun, moon and stars drawn behind everything else.
    Sky,
    /// Entities, block entities, items, particles and weather drawn from the camera.
    Feature,
    /// Clouds the game packs into cells.
    Clouds,
    /// The same geometry held in front of the camera, with the hand's own projection.
    Hand,
    /// The same geometry drawn into the shadow map.
    Caster,
}

impl Kind {
    /// Drawn from the camera into the world, with the game's reversed depth.
    pub fn camera(self) -> bool {
        matches!(
            self,
            Kind::Terrain | Kind::Water | Kind::Feature | Kind::Clouds | Kind::Hand
        )
    }

    /// Drawn from batches the client records.
    pub fn feature(self) -> bool {
        matches!(
            self,
            Kind::Feature | Kind::Clouds | Kind::Hand | Kind::Caster
        )
    }

    pub fn shadow(self) -> bool {
        matches!(self, Kind::Shadow | Kind::Caster)
    }
}

/// How terrain vertices and the fixed-function alpha test behave.
#[derive(Clone, Copy)]
pub struct Geometry<'a> {
    pub shader: Option<&'a str>,
    /// Keep the game's fixed brightness per face direction.
    pub keep_shade: bool,
    /// Pass ambient occlusion in the vertex color's alpha.
    pub separate_ao: bool,
    /// Discard fragments whose first output has at most this alpha. Negative disables the test.
    /// Without a value the client sets the limit for each layer, because one program draws both
    /// solid and cut-out blocks.
    pub alpha_test: Option<f32>,
}

impl Default for Geometry<'_> {
    fn default() -> Self {
        Self {
            shader: None,
            keep_shade: false,
            separate_ao: false,
            alpha_test: Some(0.1),
        }
    }
}

#[derive(Debug)]
pub struct Linked {
    pub geometry: String,
    pub storage: Vec<(u32, u32)>,
    pub vertex: String,
    pub fragment: String,
    /// Sampler resource names in binding order, starting at SAMPLER_BINDING.
    pub samplers: Vec<(String, u32)>,
    /// Storage image resources and their bindings.
    pub images: Vec<(String, u32)>,
    pub outputs: usize,
}

/// True when the program starts by discarding, which is how packs hide what the game draws.
pub fn discards(source: &str) -> bool {
    let tokens: Vec<String> = tokenize(source).into_iter().filter(|t| t != " ").collect();
    tokens
        .windows(7)
        .any(|w| w == ["void", "main", "(", ")", "{", "discard", ";"])
}

/// Map a sampler uniform to the resource bound by the client.
pub(crate) fn resource(name: &str) -> String {
    let alias = match name {
        "gcolor" => "colortex0",
        "gdepth" => "colortex1",
        "gnormal" => "colortex2",
        "composite" => "colortex3",
        "gaux1" => "colortex4",
        "gaux2" => "colortex5",
        "gaux3" => "colortex6",
        "gaux4" => "colortex7",
        "gdepthtex" => "depthtex0",
        "shadow" | "watershadow" => "shadowtex0",
        "shadowcolor" => "shadowcolor0",
        "tex" | "texture" | "gtexture" => "atlas",
        _ => name,
    };
    let known = matches!(
        alias,
        "depthtex0"
            | "depthtex1"
            | "depthtex2"
            | "shadowtex0"
            | "shadowtex1"
            | "shadowcolor0"
            | "shadowcolor1"
            | "noisetex"
            | "atlas"
            | "lightmap"
            | "normals"
            | "specular"
    ) || color_index(alias).is_some();
    if known { alias } else { "missing" }.into()
}

pub fn color_index(name: &str) -> Option<u8> {
    name.strip_prefix("colortex")?
        .parse()
        .ok()
        .filter(|n| *n < 32)
}
