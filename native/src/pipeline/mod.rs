//! Turn an untrusted pack into a validated plan of shadow and fullscreen passes.
//! Terrain, water, the sky, entities, particles, weather and the hand run pack programs.
//! Other geometry stays with the game and is reported.
mod names;
mod options;
mod pack;
mod program;
mod resources;
#[cfg(test)]
mod tests;
mod world;

use crate::glsl::Kind;
use crate::ids::Block;
use crate::images::{Image, Images, Volume};
use crate::shaderpack::Sources;
use crate::uniforms::Layout;
pub use options::{options, profiles, screens};
use pack::Pack;
use program::Builder;
use std::collections::BTreeMap;

type Result<T> = std::result::Result<T, String>;

const MAX_PASSES: usize = 64;

/// Images and volumes a pack brings along.
const MAX_TEXTURES: usize = 32;

/// Runs after the compute programs with the same number, whose slots end at 26 for "_z".
const FRAGMENT: u8 = 27;

/// Color buffers one program can write.
const MAX_ATTACHMENTS: usize = 5;

pub struct Pass {
    pub geometry: String,
    pub storage: Vec<(u32, u32)>,
    pub dispatch: Option<crate::dispatch::Dispatch>,
    pub name: String,
    pub vertex: String,
    pub fragment: String,
    pub samplers: Vec<(String, u32)>,
    /// The pack's own storage images this program writes or loads.
    pub images: Vec<(String, u32)>,
    /// Color buffers written, in attachment order. Empty means the game's color target.
    pub targets: Vec<u8>,
    /// Color buffers that need a mip chain before this pass.
    pub mipmaps: Vec<u8>,
    /// Buffers whose front and back images are exchanged after this pass.
    pub flips: Vec<u8>,
    /// Blend factors per target: source and destination color, then alpha. Empty means opaque.
    /// "GAME" keeps what the game uses for each part of the sky.
    pub blend: Vec<String>,
}

#[derive(Clone)]
pub struct Buffer {
    /// Fixed size, or zeros and a scale of the screen.
    pub extent: [u32; 2],
    pub scale: [f32; 2],
    pub format: String,
    pub clear: bool,
}

pub struct Texture {
    pub resource: String,
    pub prefix: String,
    pub path: String,
    pub volume: Option<Volume>,
}

pub struct Shadow {
    pub pass: Pass,
    pub size: u32,
    pub distance: f32,
}

/// One program for one or more kinds of features.
pub struct Feature {
    pub uses: Vec<&'static str>,
    kind: Kind,
    pub pass: Pass,
}

pub struct Plan {
    pub shadow: Option<Shadow>,
    pub features: Vec<Feature>,
    /// The shadow program for features. Missing when they should not cast shadows.
    pub caster: Option<Pass>,
    /// Which features and translucent blocks the pack wants in its shadow map.
    pub casts: Vec<&'static str>,
    /// Entity names and their pack ids. No file means no ids.
    pub entities: Vec<(String, u16)>,
    pub terrain: Option<Pass>,
    /// Translucent terrain. Only present together with "terrain".
    pub water: Option<Pass>,
    /// Sky shapes and stars. Missing in the End, which only has a textured sky.
    pub sky_basic: Option<Pass>,
    /// Sun, moon and the End sky. Without it the game draws the whole sky.
    pub sky_textured: Option<Pass>,
    /// Parts of the sky the pack turns off or draws by itself, clouds included.
    pub hidden: Vec<&'static str>,
    pub blocks: Vec<Block>,
    /// No file means zero for both hands. An empty file maps every item to -1.
    pub items: Option<Vec<(String, u16)>>,
    pub passes: Vec<Pass>,
    pub buffers: BTreeMap<u8, Buffer>,
    /// Sampler resource, optional pass-name prefix and image path inside the shaders folder.
    pub textures: Vec<Texture>,
    pub images: Vec<Image>,
    pub noise: u32,
    pub sun_rotation: f32,
    pub layout: Layout,
    pub notes: Vec<String>,
}

/// Everything that draws into the frame.
struct Programs {
    /// Fullscreen and compute programs in order.
    passes: Vec<Pass>,
    terrain: Option<Pass>,
    water: Option<Pass>,
    sky_basic: Option<Pass>,
    sky_textured: Option<Pass>,
    features: Vec<Feature>,
    /// The pack draws clouds in another program.
    own_clouds: bool,
}

impl Programs {
    /// Programs that draw geometry.
    fn world(&self) -> impl Iterator<Item = &Pass> {
        self.terrain
            .iter()
            .chain(&self.water)
            .chain(&self.sky_basic)
            .chain(&self.sky_textured)
            .chain(self.features.iter().map(|f| &f.pass))
    }

    fn all(&self) -> impl Iterator<Item = &Pass> {
        self.passes.iter().chain(self.world())
    }
}

/// Parts of the sky the pack turns off or draws by itself.
fn hidden(pack: &Pack, own_clouds: bool, layout: &Layout) -> Vec<&'static str> {
    let off = |name: &str| !pack.switch(name, true);
    let mut hidden: Vec<_> = ["sky", "sun", "moon", "stars"]
        .into_iter()
        .filter(|name| off(name))
        .collect();
    if own_clouds || off("clouds") {
        hidden.push("clouds");
    }
    // A pack that asks where the flash is shows it in its own way.
    if layout.contains("endFlashPosition") {
        hidden.push("flash");
    }
    hidden
}

pub fn plan(files: &Sources, dimension: &str, settings: &BTreeMap<&str, &str>) -> Result<Plan> {
    let quality = options::quality(settings);
    let preset = options::preset(files, settings, quality.as_ref());
    // Explicit settings take precedence over the selected preset.
    let mut merged: BTreeMap<&str, &str> = preset
        .iter()
        .map(|(k, v)| (k.as_str(), v.as_str()))
        .collect();
    merged.extend(settings);
    let mut notes = Vec::new();
    let pack = Pack::open(files, dimension, &mut merged)?;
    let declared = Images::parse(&pack.props, files)?;
    let stages = pack.stages()?;
    let has_shadow = stages.shadow;

    let mut builder = Builder::new(&pack, &declared, &mut notes);
    let mut programs = builder.programs(stages, dimension, &mut notes)?;
    let shadows = if has_shadow {
        builder.shadows(&programs, &mut notes)?
    } else {
        world::Shadows::default()
    };
    let Builder {
        layout, constants, ..
    } = builder;

    let number = |name: &str, default: f32, low: f32, high: f32| {
        constants
            .get(name)
            .and_then(|v| v.trim_end_matches(['f', 'F']).parse::<f32>().ok())
            .filter(|v| v.is_finite())
            .unwrap_or(default)
            .clamp(low, high)
    };
    let buffers = resources::buffers(&programs, &pack.props, &constants)?;
    let shadow_programs: Vec<&Pass> = shadows.pass.iter().chain(&shadows.caster).collect();
    let named = |resource: &str| {
        programs
            .all()
            .chain(shadow_programs.iter().copied())
            .any(|p| {
                let mut all = p.samplers.iter().chain(&p.images);
                all.any(|(name, _)| name == resource)
            })
    };
    let Images {
        mut images,
        volumes,
        ..
    } = declared;
    images.retain(|image| named(&image.resource()));
    Images::check_budget(images.iter())?;
    let volumes = volumes
        .into_iter()
        .enumerate()
        .map(|(index, volume)| (format!("volume{index}"), volume))
        .filter(|(resource, _)| named(resource));
    let textures = resources::textures(&programs, &pack.props, volumes, &mut notes)?;
    if programs
        .all()
        .any(|p| p.samplers.iter().any(|(s, _)| s == "missing"))
    {
        notes.push("unknown samplers read black".into());
    }
    let missing: Vec<_> = layout.missing().map(str::to_owned).collect();
    if !missing.is_empty() {
        notes.push(format!("uniforms read zero: {}", missing.join(", ")));
    }
    resources::retain_visible(&mut programs, &shadow_programs, &buffers);
    if programs.passes.is_empty() {
        return Err("No visible fullscreen output".into());
    }
    let hidden = hidden(&pack, programs.own_clouds, &layout);
    let shadow = shadows.pass.map(|pass| Shadow {
        pass,
        size: quality.as_ref().map_or_else(
            || number("shadowMapResolution", 1024.0, 256.0, 8192.0) as u32,
            |q| q.shadow_size,
        ),
        distance: quality.as_ref().map_or_else(
            || number("shadowDistance", 160.0, 16.0, 512.0),
            |q| q.shadow_distance,
        ),
    });
    // Block ids matter only to programs that see blocks.
    let sees_blocks =
        shadow.is_some() || programs.terrain.is_some() || !programs.features.is_empty();
    Ok(Plan {
        shadow,
        features: programs.features,
        caster: shadows.caster,
        casts: shadows.casts,
        entities: pack.entities,
        terrain: programs.terrain,
        water: programs.water,
        sky_basic: programs.sky_basic,
        sky_textured: programs.sky_textured,
        hidden,
        blocks: if sees_blocks { pack.blocks } else { Vec::new() },
        items: pack.items,
        passes: programs.passes,
        buffers,
        textures,
        images,
        noise: number("noiseTextureResolution", 256.0, 16.0, 1024.0) as u32,
        sun_rotation: number("sunPathRotation", 0.0, -90.0, 90.0),
        layout,
        notes,
    })
}
