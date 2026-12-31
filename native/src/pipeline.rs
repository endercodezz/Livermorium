//! Turn an untrusted pack into a validated plan of shadow and fullscreen passes.
//! Terrain, water, the sky, entities, particles, weather and the hand run pack programs.
//! Other geometry stays with the game and is reported.
use crate::glsl::{self, Geometry, Kind};
use crate::ids::{self, Block};
use crate::images::{Image, Images, Volume};
use crate::preprocess::{self, Mode};
use crate::shaderpack::{Sources, clip};
use crate::uniforms::Layout;
use std::collections::{BTreeMap, BTreeSet};

type Result<T> = std::result::Result<T, String>;

const MAX_PASSES: usize = 64;
/// Images and volumes a pack brings along.
const MAX_TEXTURES: usize = 32;
/// Runs after the compute programs with the same number, whose slots end at 26 for "_z".
const FRAGMENT: u8 = 27;
/// Color buffers one program can write.
const MAX_ATTACHMENTS: usize = 5;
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

/// What the game draws from its own vertex batches, and the programs that can draw it.
/// Later programs are used when earlier ones are missing.
const FEATURES: [(&str, Kind, &[&str]); 17] = [
    ("entity", Kind::Feature, &["gbuffers_entities"]),
    (
        "entity_blended",
        Kind::Feature,
        &["gbuffers_entities_translucent", "gbuffers_entities"],
    ),
    (
        "block",
        Kind::Feature,
        &["gbuffers_block", "gbuffers_terrain"],
    ),
    (
        "block_blended",
        Kind::Feature,
        &[
            "gbuffers_block_translucent",
            "gbuffers_block",
            "gbuffers_terrain",
        ],
    ),
    ("particle", Kind::Feature, &["gbuffers_particles"]),
    (
        "particle_blended",
        Kind::Feature,
        &["gbuffers_particles_translucent", "gbuffers_particles"],
    ),
    (
        "destroy",
        Kind::Feature,
        &["gbuffers_damagedblock", "gbuffers_terrain"],
    ),
    ("beacon", Kind::Feature, &["gbuffers_beaconbeam"]),
    (
        "lightning",
        Kind::Feature,
        &["gbuffers_lightning", "gbuffers_basic"],
    ),
    ("weather", Kind::Feature, &["gbuffers_weather"]),
    ("clouds", Kind::Clouds, &["gbuffers_clouds"]),
    ("eyes", Kind::Feature, &["gbuffers_spidereyes"]),
    ("glint", Kind::Feature, &["gbuffers_armor_glint"]),
    ("hand", Kind::Hand, &["gbuffers_hand"]),
    (
        "hand_blended",
        Kind::Hand,
        &["gbuffers_hand_water", "gbuffers_hand"],
    ),
    ("hand_eyes", Kind::Hand, &["gbuffers_spidereyes"]),
    ("hand_glint", Kind::Hand, &["gbuffers_armor_glint"]),
];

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

/// Conventional options found in GLSL sources: name to (default, choices).
pub fn options(files: &Sources) -> BTreeMap<String, (String, Vec<String>)> {
    let mut found = BTreeMap::new();
    let mut toggles = BTreeMap::new();
    let mut tested = BTreeSet::new();
    for (path, text) in files {
        if path.ends_with(".properties") {
            continue;
        }
        for line in text.lines().filter(|l| l.len() < 1024) {
            let line = line.trim();
            let (disabled, body) = match line.strip_prefix("//") {
                Some(rest) => (true, rest.trim_start()),
                None => (false, line),
            };
            if let Some(name) = line
                .strip_prefix("#ifdef")
                .or_else(|| line.strip_prefix("#ifndef"))
            {
                tested.insert(name.split_whitespace().next().unwrap_or_default());
            } else if line.starts_with("#if") || line.starts_with("#elif") {
                tested.extend(
                    line.split(|c: char| !(c.is_ascii_alphanumeric() || c == '_'))
                        .filter(|w| preprocess::identifier(w)),
                );
            }
            let Some(define) = body.strip_prefix("#define ") else {
                continue;
            };
            let (code, comment) = define.split_once("//").unwrap_or((define, ""));
            let words = code.split_whitespace().collect::<Vec<_>>();
            match words.as_slice() {
                [name] if preprocess::identifier(name) => {
                    toggles.entry(*name).or_insert(!disabled);
                }
                [name, default] if !disabled && preprocess::identifier(name) => {
                    let values = comment
                        .split_once('[')
                        .and_then(|(_, s)| s.split_once(']'))
                        .map(|(s, _)| s.split_whitespace().collect::<Vec<_>>())
                        .unwrap_or_default();
                    if (2..=256).contains(&values.len())
                        && values.contains(default)
                        && values.iter().all(|v| {
                            v.len() <= 32
                                && v.bytes()
                                    .all(|c| c.is_ascii_alphanumeric() || b"+-._".contains(&c))
                        })
                    {
                        found.entry((*name).to_owned()).or_insert_with(|| {
                            (
                                (*default).to_owned(),
                                values.into_iter().map(str::to_owned).collect(),
                            )
                        });
                    }
                }
                _ => (),
            }
        }
    }
    // A bare define is an option only when some source tests it. Others are include guards.
    for (name, on) in toggles {
        if tested.contains(name) && !name.ends_with("_GLSL") {
            found
                .entry(name.to_owned())
                .or_insert_with(|| (on.to_string(), vec!["true".to_owned(), "false".to_owned()]));
        }
    }
    found
}

/// Parse "key = value" lines. Later active definitions replace earlier ones.
fn properties(text: &str) -> Vec<(String, String)> {
    text.lines()
        .filter(|l| !l.trim_start().starts_with(['#', '!']))
        .filter_map(|l| l.split_once('='))
        .map(|(k, v)| {
            (
                k.trim().to_owned(),
                v.split_whitespace().collect::<Vec<_>>().join(" "),
            )
        })
        .collect()
}

/// Extra rows in the option response start with @. Links only target screens with reachable options.
pub fn screens(files: &Sources, options: &[String]) -> Vec<String> {
    let Some(text) = files.get("shaders.properties") else {
        return vec![];
    };
    let available: BTreeSet<_> = options
        .iter()
        .filter_map(|s| s.split_whitespace().next())
        .collect();
    let mut pages = BTreeMap::new();
    let joined = text.replace("\\\r\n", " ").replace("\\\n", " ");
    for (key, value) in properties(&joined) {
        let name = if key == "screen" {
            ""
        } else if let Some(n) = key
            .strip_prefix("screen.")
            .filter(|n| preprocess::identifier(n) && n.len() <= 96)
        {
            n
        } else {
            continue;
        };
        if pages.len() >= 128 {
            return vec![];
        }
        let words: Vec<String> = value
            .split_whitespace()
            .take(256)
            .filter(|s| s.len() <= 128)
            .map(|s| if s == "<profile>" { "PROFILE" } else { s })
            .map(str::to_owned)
            .collect();
        pages.insert(name.to_owned(), words);
    }
    if !pages.contains_key("") {
        return vec![];
    }
    let link = |s: &str| s.strip_prefix('[')?.strip_suffix(']').map(str::to_owned);
    let mut live = BTreeSet::new();
    for _ in 0..16 {
        let before = live.len();
        for (name, words) in &pages {
            if words.iter().any(|s| {
                available.contains(s.as_str())
                    || s == "*"
                    || link(s).is_some_and(|n| live.contains(&n))
            }) {
                live.insert(name.clone());
            }
        }
        if before == live.len() {
            break;
        }
    }
    if !live.contains("") {
        return vec![];
    }
    let mut rows = Vec::new();
    for (name, words) in pages {
        if !live.contains(&name) {
            continue;
        }
        let mut row = format!("@{name}");
        for word in words {
            if available.contains(word.as_str())
                || matches!(word.as_str(), "*" | "<empty>")
                || link(&word).is_some_and(|n| live.contains(&n))
            {
                row.push(' ');
                row += &word;
            }
        }
        rows.push(row);
    }
    rows
}

/// Names of the "profile.<name>" presets a pack declares.
pub fn profiles(files: &Sources) -> Vec<String> {
    let text = files.get("shaders.properties").map_or("", String::as_str);
    let mut names: Vec<String> = Vec::new();
    for (key, _) in properties(text) {
        if let Some(name) = key.strip_prefix("profile.")
            && preprocess::identifier(name)
            && !names.iter().any(|n| n == name)
            && names.len() < 32
        {
            names.push(name.to_owned());
        }
    }
    names
}

/// Option values a preset selects. Presets can include others, later entries win.
/// "budget" bounds the words of all included presets together.
fn profile(
    files: &Sources,
    name: &str,
    depth: usize,
    budget: &mut usize,
    chosen: &mut BTreeMap<String, String>,
) {
    let text = files.get("shaders.properties").map_or("", String::as_str);
    let key = format!("profile.{name}");
    let Some((_, value)) = properties(text).into_iter().rev().find(|(k, _)| *k == key) else {
        return;
    };
    for word in value.split_whitespace() {
        let Some(rest) = budget.checked_sub(1) else {
            return;
        };
        *budget = rest;
        if let Some(parent) = word.strip_prefix("profile.") {
            if depth < 8 {
                profile(files, parent, depth + 1, budget, chosen);
            }
        } else if let Some((option, value)) = word.split_once(['=', ':']) {
            chosen.insert(option.into(), value.into());
        } else if let Some(option) = word.strip_prefix('!') {
            chosen.insert(option.into(), "false".into());
        } else {
            chosen.insert(word.into(), "true".into());
        }
    }
}

/// Directory for a dimension, with the conventional fallback to the pack root.
fn directory(files: &Sources, dimension: &str) -> String {
    let mut folder = match dimension {
        "minecraft:the_nether" => "world-1",
        "minecraft:the_end" => "world1",
        _ => "world0",
    }
    .to_owned();
    if let Some(text) = files.get("dimension.properties") {
        let entries = properties(text);
        let named = |wanted: &str| {
            entries.iter().find_map(|(key, value)| {
                let name = key.strip_prefix("dimension.")?;
                value
                    .split_whitespace()
                    .any(|v| v == wanted)
                    .then(|| name.to_owned())
            })
        };
        if let Some(name) = named(dimension).or_else(|| named("*")) {
            folder = name;
        }
    }
    let prefix = format!("{folder}/");
    if files
        .keys()
        .any(|k| k.starts_with(&prefix) && k.ends_with(".fsh"))
    {
        prefix
    } else {
        String::new()
    }
}

fn format(name: &str) -> Option<&'static str> {
    Some(match name {
        "R8" => "R8_UNORM",
        "RG8" => "RG8_UNORM",
        "RGB8" | "RGBA8" | "RGBA" | "RGB" | "RGBA4" | "RGB5_A1" | "RGB565" | "R3_G3_B2" => {
            "RGBA8_UNORM"
        }
        "R16" => "R16_UNORM",
        "RG16" => "RG16_UNORM",
        "RGB16" | "RGBA16" => "RGBA16_UNORM",
        "R16F" => "R16_FLOAT",
        "RG16F" => "RG16_FLOAT",
        "RGBA16I" => "RGBA16_SINT",
        "R32UI" => "R32_UINT",
        "RGB16F" | "RGBA16F" | "RGB9_E5" => "RGBA16_FLOAT",
        "R32F" => "R32_FLOAT",
        "RG32F" => "RG32_FLOAT",
        "RGB32F" | "RGBA32F" => "RGBA32_FLOAT",
        "R8_SNORM" => "R8_SNORM",
        "RG8_SNORM" => "RG8_SNORM",
        "RGB8_SNORM" | "RGBA8_SNORM" => "RGBA8_SNORM",
        "RGB10_A2" => "RGB10A2_UNORM",
        "R11F_G11F_B10F" => "RG11B10_FLOAT",
        _ => return None,
    })
}

/// Buffer index for "colortex3Suffix" or a legacy alias such as "gaux1Suffix".
fn buffer_constant(name: &str, suffix: &str) -> Option<u8> {
    let base = name.strip_suffix(suffix)?;
    match base {
        "gcolor" => Some(0),
        "gdepth" => Some(1),
        "gnormal" => Some(2),
        "composite" => Some(3),
        "gaux1" => Some(4),
        "gaux2" => Some(5),
        "gaux3" => Some(6),
        "gaux4" => Some(7),
        _ => glsl::color_index(base),
    }
}

/// Size of buffers without a "size.buffer" property.
const SCREEN: ([u32; 2], [f32; 2]) = ([0, 0], [1.0, 1.0]);

/// Whole numbers are texels. Numbers with a decimal point are parts of the screen.
fn buffer_size(value: &str) -> Option<([u32; 2], [f32; 2])> {
    let (x, y) = value.split_once(' ')?;
    if value.contains('.') {
        let part = |s: &str| s.parse::<f32>().ok().filter(|v| *v > 0.0 && *v <= 2.0);
        return Some(([0, 0], [part(x)?, part(y)?]));
    }
    let texels = |s: &str| s.parse::<u32>().ok().filter(|v| (1..=8192).contains(v));
    Some(([texels(x)?, texels(y)?], [1.0, 1.0]))
}

/// Order of a fullscreen program: prepare, deferred, composite, final.
fn rank(stem: &str) -> Option<u32> {
    if stem == "final" {
        return Some(400);
    }
    for (base, prefix) in [(100, "prepare"), (200, "deferred"), (300, "composite")] {
        if let Some(suffix) = stem.strip_prefix(prefix) {
            if suffix.is_empty() {
                return Some(base);
            }
            let number = suffix.parse::<u32>().ok()?;
            return (1..=99).contains(&number).then_some(base + number);
        }
    }
    None
}

const FACTORS: [&str; 11] = [
    "ZERO",
    "ONE",
    "SRC_COLOR",
    "ONE_MINUS_SRC_COLOR",
    "DST_COLOR",
    "ONE_MINUS_DST_COLOR",
    "SRC_ALPHA",
    "ONE_MINUS_SRC_ALPHA",
    "DST_ALPHA",
    "ONE_MINUS_DST_ALPHA",
    "SRC_ALPHA_SATURATE",
];

/// Parse a "blend.<program>" value. None means the value is not usable.
fn blending(value: &str) -> Option<String> {
    if value == "off" {
        return Some(String::new());
    }
    let words: Vec<_> = value.split_whitespace().collect();
    let words = match words.len() {
        2 => [&words[..], &words[..]].concat(),
        _ => words,
    };
    (words.len() == 4 && words.iter().all(|w| FACTORS.contains(w))).then(|| words.join(" "))
}

fn color_store(name: &str) -> Option<(u8, &str)> {
    let (slot, format) = name.strip_prefix("colorimg")?.split_once('.')?;
    Some((slot.parse().ok()?, format))
}

pub fn plan(files: &Sources, dimension: &str, settings: &BTreeMap<&str, &str>) -> Result<Plan> {
    let dir = directory(files, dimension);
    // Explicit settings take precedence over the selected preset.
    let mut preset = BTreeMap::new();
    let quality = match settings.get("@quality").copied() {
        Some("performance") => Some((1024, 80.0, ["LOW", "PERFORMANCE", "FAST"])),
        Some("balanced") => Some((2048, 128.0, ["MEDIUM", "BALANCED", "NORMAL"])),
        Some("ultra") => Some((4096, 192.0, ["ULTRA", "VERY_HIGH", "HIGH"])),
        _ => None,
    };
    let profiles = profiles(files);
    let selected = quality.and_then(|(_, _, names)| {
        names
            .iter()
            .find_map(|name| profiles.iter().find(|p| p.eq_ignore_ascii_case(name)))
    });
    if let Some(name) = selected
        .map(String::as_str)
        .or_else(|| settings.get("PROFILE").copied())
    {
        profile(files, name, 0, &mut 1024, &mut preset);
    }
    let mut merged: BTreeMap<&str, &str> = preset
        .iter()
        .map(|(k, v)| (k.as_str(), v.as_str()))
        .collect();
    merged.extend(settings);
    let settings = &merged;
    let mut notes = Vec::new();
    let mut options: BTreeMap<String, String> = options(files)
        .into_iter()
        .map(|(name, (default, values))| {
            let value = settings
                .get(name.as_str())
                .filter(|v| values.iter().any(|known| known == *v))
                .map_or(default, |v| (*v).to_owned());
            (name, value)
        })
        .collect();
    let base = [
        ("MC_VERSION", "260400"),
        ("MC_GL_VERSION", "460"),
        ("MC_GLSL_VERSION", "460"),
        ("MC_RENDER_QUALITY", "1.0"),
        ("MC_SHADOW_QUALITY", "1.0"),
        ("MC_HAND_DEPTH", "0.125"),
        // Packs ask for custom images and other extensions of the format by this name.
        ("IS_IRIS", ""),
    ];
    let mut macros: Vec<(&str, &str)> = base.to_vec();
    macros.extend(
        options
            .iter()
            .filter(|(_, v)| *v != "false")
            .map(|(k, v)| (k.as_str(), if v == "true" { "" } else { v.as_str() })),
    );
    let read = |path: &str| -> Result<_> {
        if !files.contains_key(path) {
            return Ok(None);
        }
        let output = preprocess::run(files, path, &macros, &BTreeMap::new(), Mode::Properties)?;
        Ok(Some(properties(&output.code)))
    };
    let props = read("shaders.properties")?.unwrap_or_default();
    let mut blocks = ids::blocks(&read("block.properties")?.unwrap_or_default());
    let items = read("item.properties")?.map(|entries| ids::names("item.", &entries));
    let entities = read("entity.properties")?
        .map(|entries| ids::names("entity.", &entries))
        .unwrap_or_default();
    options.extend(base.map(|(k, v)| (k.to_owned(), v.to_owned())));
    let property = |key: &str| {
        props
            .iter()
            .rev()
            .find(|(k, _)| k == key)
            .map(|(_, v)| v.as_str())
    };
    let enabled = |stem: &str| -> Result<bool> {
        for key in [
            format!("program.{dir}{stem}.enabled"),
            format!("program.{stem}.enabled"),
        ] {
            if let Some(value) = property(&key) {
                return preprocess::enabled(value, &options).map_err(|e| format!("{key}: {e}"));
            }
        }
        Ok(true)
    };

    let declared = Images::parse(&props, files)?;
    let mut ranked = BTreeMap::new();
    let mut geometry = BTreeSet::new();
    let mut shadow_program = false;
    for key in files.keys() {
        let Some(name) = key.strip_prefix(dir.as_str()).filter(|n| !n.contains('/')) else {
            continue;
        };
        let Some((stem, extension)) = name.rsplit_once('.') else {
            continue;
        };
        match extension {
            "csh" if enabled(stem)? => {
                let order = crate::dispatch::order(stem)
                    .ok_or_else(|| format!("Unsupported compute stage {}", clip(stem)))?;
                if ranked.insert(order, stem).is_some() {
                    return Err("Duplicate compute stage".into());
                }
            }
            "gsh" if rank(stem).is_some() => {
                return Err(format!("Geometry stage {} is unsupported", clip(stem)));
            }
            "fsh" if stem == "shadow" => shadow_program = enabled(stem)?,
            "fsh" => match rank(stem) {
                Some(order) if enabled(stem)? => {
                    if ranked.insert((order + 100, FRAGMENT), stem).is_some() {
                        return Err("Duplicate program number".into());
                    }
                }
                Some(_) => (),
                None if enabled(stem)? => {
                    geometry.insert(stem);
                }
                None => (),
            },
            _ => (),
        }
    }
    if ranked.is_empty() || ranked.len() > MAX_PASSES {
        return Err(format!("Expected 1-{MAX_PASSES} fullscreen passes"));
    }
    let mut layout = Layout::with_custom(
        props.iter().map(|(k, v)| (k.as_str(), v.as_str())),
        &mut notes,
    );
    let mut constants: BTreeMap<String, String> = BTreeMap::new();
    let mut total = 0;
    let defines = [&base[..], &STAGES].concat();
    let mut stage = |path: &str| -> Result<Option<preprocess::Output>> {
        if !files.contains_key(path) {
            return Ok(None);
        }
        // MC_HAND_DEPTH describes how the hand's depth was stored until 1.21.10. Packs that test the
        // version expect another scheme later, which the shared depth buffer cannot hold as well.
        let mut defines = defines.clone();
        if path.contains("gbuffers_hand") {
            defines[0].1 = "12110";
        }
        let output = preprocess::run(files, path, &defines, settings, Mode::Glsl)?;
        total += output.code.len();
        if total > 64 << 20 {
            return Err("Pack exceeds the expansion budget".into());
        }
        Ok(Some(output))
    };
    let mut build = |stem: &str, kind: Kind, layout: &mut Layout| -> Result<Pass> {
        let kernel = stem.strip_suffix(".csh");
        let mut scope = declared.scope(stem);
        scope.props = &props;
        let fragment = if let Some(base) = kernel {
            let mut output =
                stage(&format!("{dir}{base}.csh"))?.ok_or("Missing compute program")?;
            let mut pass = crate::dispatch::compile(stem, &output.code, layout, &props, &scope)?;
            for (name, value) in std::mem::take(&mut output.constants) {
                let Some(index) = buffer_constant(&name, "MipmapEnabled") else {
                    constants.insert(name, value);
                    continue;
                };
                let sampled = |(s, _): &(String, u32)| glsl::color_index(s) == Some(index);
                if value == "true"
                    && pass.samplers.iter().any(sampled)
                    && !pass.mipmaps.contains(&index)
                {
                    pass.mipmaps.push(index);
                }
            }
            return Ok(pass);
        } else {
            stage(&format!("{dir}{stem}.fsh"))?.ok_or("Missing fragment stage")?
        };
        let vertex = stage(&format!("{dir}{stem}.vsh"))?;
        let mut mipmaps = Vec::new();
        for (name, value) in vertex
            .iter()
            .flat_map(|v| &v.constants)
            .chain(&fragment.constants)
        {
            if let Some(index) = buffer_constant(name, "MipmapEnabled") {
                if value == "true" {
                    mipmaps.push(index);
                }
            } else {
                constants.insert(name.clone(), value.clone());
            }
        }
        let code = vertex.map_or(glsl::DEFAULT_VERTEX.to_owned(), |v| v.code);
        let alpha_test = match property(&format!("alphaTest.{stem}")) {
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
        };
        let geometry_stage = if kind.shadow() {
            stage(&format!("{dir}{stem}.gsh"))?
        } else {
            None
        };
        let shape = Geometry {
            shader: geometry_stage.as_ref().map(|g| g.code.as_str()),
            keep_shade: property("oldLighting") == Some("true"),
            separate_ao: property("separateAo") == Some("true"),
            alpha_test,
        };

        let linked = glsl::link(&code, &fragment.code, kind, shape, layout, &scope)?;
        let mut targets = Vec::new();
        if kind != Kind::Fullscreen
            && linked
                .images
                .iter()
                .any(|(name, _)| color_store(name).is_some())
        {
            return Err("Color image loads and stores require a fullscreen program".into());
        }
        if kind.shadow() {
            // Shadow maps have two color images. Outputs meant for others are dropped.
            targets = fragment.targets.unwrap_or_else(|| vec![0, 1]);
            targets.truncate(linked.outputs);
            let known = (0..targets.len())
                .take_while(|&i| targets[i] < 2 && !targets[..i].contains(&targets[i]))
                .count();
            targets.truncate(known);
            if targets.is_empty() {
                targets.push(0);
            }
        } else if stem != "final" {
            targets = fragment.targets.unwrap_or_else(|| (0..8).collect());
            targets.truncate(linked.outputs);
            let unique: BTreeSet<_> = targets.iter().collect();
            if unique.len() != targets.len() || targets.iter().any(|t| *t >= 32) {
                return Err("Invalid color attachments".into());
            }
            if targets.len() > MAX_ATTACHMENTS {
                return Err(format!("More than {MAX_ATTACHMENTS} color attachments"));
            }
        }
        mipmaps.sort_unstable();
        mipmaps.dedup();
        mipmaps.retain(|m| {
            linked
                .samplers
                .iter()
                .any(|(name, _)| glsl::color_index(name) == Some(*m))
        });
        let mut blend = vec![String::new(); targets.len()];
        if matches!(
            kind,
            Kind::Water | Kind::Sky | Kind::Feature | Kind::Clouds | Kind::Hand
        ) {
            let common = property(&format!("blend.{stem}")).and_then(blending);
            let common = common.unwrap_or_else(|| {
                if kind == Kind::Water {
                    "SRC_ALPHA ONE_MINUS_SRC_ALPHA ONE ONE_MINUS_SRC_ALPHA".into()
                } else {
                    "GAME".into()
                }
            });
            for (target, slot) in targets.iter().zip(&mut blend) {
                *slot = property(&format!("blend.{stem}.colortex{target}"))
                    .and_then(blending)
                    .unwrap_or_else(|| common.clone());
            }
        }
        // Geometry writes the current image. Only fullscreen passes swap.
        let mut flips = if kind == Kind::Fullscreen {
            targets.clone()
        } else {
            Vec::new()
        };
        for index in (0..32u8).filter(|_| kind == Kind::Fullscreen) {
            match property(&format!("flip.{stem}.colortex{index}")) {
                Some("true") if !flips.contains(&index) => flips.push(index),
                Some("false") => flips.retain(|f| *f != index),
                _ => (),
            }
        }
        Ok(Pass {
            dispatch: None,
            name: stem.to_owned(),
            geometry: linked.geometry,
            storage: linked.storage,
            vertex: linked.vertex,
            fragment: linked.fragment,
            samplers: linked.samplers,
            images: linked.images,
            targets,
            mipmaps,
            flips,
            blend,
        })
    };
    let mut passes = Vec::new();
    for ((_, slot), name) in &ranked {
        let kernel = format!("{name}.csh");
        let stem = if *slot == FRAGMENT { *name } else { &kernel };
        passes
            .push(build(stem, Kind::Fullscreen, &mut layout).map_err(|e| format!("{stem}: {e}"))?);
    }
    passes.retain(|p| !p.dispatch.as_ref().is_some_and(|d| d.empty));
    if passes.is_empty() {
        return Err("No active passes".into());
    }
    let chain = |stems: &[&'static str]| stems.iter().copied().find(|s| geometry.contains(s));
    let solid = [
        "gbuffers_terrain",
        "gbuffers_textured_lit",
        "gbuffers_textured",
        "gbuffers_basic",
    ];
    let mut terrain = None;
    let mut water = None;
    if let Some(stem) = chain(&solid) {
        match build(stem, Kind::Terrain, &mut layout) {
            Ok(pass) => terrain = Some(pass),
            Err(e) => notes.push(format!("{stem}: {e}")),
        }
    }
    if terrain.is_some()
        && let Some(stem) = chain(&["gbuffers_water"]).or_else(|| chain(&solid))
    {
        match build(stem, Kind::Water, &mut layout) {
            Ok(pass) => water = Some(pass),
            Err(e) => notes.push(format!("{stem}: {e}")),
        }
    }
    let mut sky = |stems: &[&'static str]| {
        let stem = chain(stems)?;
        build(stem, Kind::Sky, &mut layout)
            .map_err(|e| notes.push(format!("{stem}: {e}")))
            .ok()
    };
    let mut sky_basic = sky(&["gbuffers_skybasic", "gbuffers_basic"]);
    let mut sky_textured = sky(&[
        "gbuffers_skytextured",
        "gbuffers_textured",
        "gbuffers_basic",
    ]);
    // A pack draws all of a sky or none of it. The End has no untextured part.
    if sky_basic.is_none() && dimension != "minecraft:the_end" {
        sky_textured = None;
    }
    if sky_textured.is_none() {
        sky_basic = None;
    }
    // Packs with their own clouds turn the game's off with a property or an empty program.
    let clouds = format!("{dir}gbuffers_clouds.fsh");
    let own_clouds = geometry.contains("gbuffers_clouds")
        && preprocess::run(files, &clouds, &defines, settings, Mode::Glsl)
            .is_ok_and(|output| glsl::discards(&output.code));
    // Vertex batches fall back through the general programs, like the other geometry.
    let mut features: Vec<Feature> = Vec::new();
    let mut failed: Vec<(&str, Kind)> = Vec::new();
    for (name, kind, stems) in FEATURES {
        if kind == Kind::Clouds && own_clouds {
            continue;
        }
        let general = if name == "eyes" || name == "glint" || kind == Kind::Hand && name != "hand" {
            &solid[2..]
        } else {
            &solid[1..]
        };
        // The game adds a glint inside its own programs. Without one from the pack it is left out.
        let general = if name.ends_with("glint") {
            &[]
        } else {
            general
        };
        // A translucent variant that does not work falls back to the plain program of the same pack.
        let mut candidates: Vec<_> = stems.iter().filter_map(|s| chain(&[*s])).collect();
        if candidates.is_empty() {
            candidates.extend(chain(general));
        }
        for stem in candidates {
            if let Some(known) = features
                .iter_mut()
                .find(|f| f.pass.name == stem && f.kind == kind)
            {
                known.uses.push(name);
                break;
            }
            if failed.contains(&(stem, kind)) {
                continue;
            }
            match build(stem, kind, &mut layout) {
                Ok(pass) => {
                    features.push(Feature {
                        uses: vec![name],
                        kind,
                        pass,
                    });
                    break;
                }
                Err(e) => {
                    failed.push((stem, kind));
                    let note = format!("{stem}: {e}");
                    if !notes.contains(&note) {
                        notes.push(note);
                    }
                }
            }
        }
    }
    for pass in terrain
        .iter()
        .chain(&water)
        .chain(&sky_basic)
        .chain(&sky_textured)
        .chain(features.iter().map(|f| &f.pass))
    {
        geometry.remove(pass.name.as_str());
    }
    if own_clouds {
        geometry.remove("gbuffers_clouds");
    }
    for (stem, _) in &failed {
        geometry.remove(stem);
    }
    if !geometry.is_empty() {
        let names: Vec<_> = geometry.into_iter().collect();
        notes.push(format!("programs without geometry: {}", names.join(", ")));
    }
    let samples = |name: &str| {
        passes
            .iter()
            .chain(&terrain)
            .chain(&water)
            .chain(&sky_basic)
            .chain(&sky_textured)
            .chain(features.iter().map(|f| &f.pass))
            .any(|p| p.samplers.iter().any(|(s, _)| s.starts_with(name)))
    };
    let mut shadow_pass = None;
    let mut caster = None;
    let on = |key: &str, default: bool| match property(key) {
        Some("false" | "off") => false,
        Some("true" | "on") => true,
        _ => default,
    };
    let mut casts = Vec::new();
    // Without a shadow program the map stays empty, which reads as fully lit.
    // Packs also use it to record blocks in their own images.
    if (samples("shadow") || samples("image.")) && shadow_program {
        shadow_pass =
            Some(build("shadow", Kind::Shadow, &mut layout).map_err(|e| format!("shadow: {e}"))?);
        let everyone = on("shadowEntities", true);
        for (name, wanted) in [
            ("entity", everyone),
            ("player", on("shadowPlayer", everyone)),
            ("block", on("shadowBlockEntities", everyone)),
            ("translucent", on("shadowTranslucent", true)),
        ] {
            if wanted {
                casts.push(name);
            }
        }
        if casts.iter().any(|c| *c != "translucent") {
            caster = build("shadow", Kind::Caster, &mut layout)
                .map_err(|e| notes.push(format!("shadows of entities: {e}")))
                .ok();
        }
    }

    let number = |name: &str, default: f32, low: f32, high: f32| {
        constants
            .get(name)
            .and_then(|v| v.trim_end_matches(['f', 'F']).parse::<f32>().ok())
            .filter(|v| v.is_finite())
            .unwrap_or(default)
            .clamp(low, high)
    };
    // Sections may write fewer colors than features. One map needs one layout.
    if let (Some(first), Some(second)) = (&shadow_pass, &caster)
        && first.targets != second.targets
    {
        notes.push("shadows of entities".into());
        caster = None;
    }
    let shadow = shadow_pass.map(|pass| Shadow {
        pass,
        size: quality.map_or_else(
            || number("shadowMapResolution", 1024.0, 256.0, 8192.0) as u32,
            |q| q.0,
        ),
        distance: quality.map_or_else(|| number("shadowDistance", 160.0, 16.0, 512.0), |q| q.1),
    });
    let mut used: BTreeSet<u8> = BTreeSet::from([0]);
    for pass in passes
        .iter()
        .chain(&terrain)
        .chain(&water)
        .chain(&sky_basic)
        .chain(&sky_textured)
        .chain(features.iter().map(|f| &f.pass))
    {
        used.extend(
            pass.images
                .iter()
                .filter_map(|(s, _)| color_store(s).map(|(i, _)| i)),
        );
        used.extend(&pass.targets);
        used.extend(&pass.flips);
        used.extend(
            pass.samplers
                .iter()
                .filter_map(|(s, _)| glsl::color_index(s)),
        );
    }
    let mut buffers: BTreeMap<u8, Buffer> = used
        .into_iter()
        .map(|index| {
            (
                index,
                Buffer {
                    extent: SCREEN.0,
                    scale: SCREEN.1,
                    format: "RGBA8_UNORM".into(),
                    clear: true,
                },
            )
        })
        .collect();
    for (name, value) in &constants {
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
    for (key, value) in &props {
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
    let mut storage_formats = BTreeMap::new();
    for pass in &passes {
        let stores = pass
            .images
            .iter()
            .filter_map(|(name, _)| color_store(name))
            .map(|(slot, fmt)| (slot, fmt.to_string()))
            .collect::<Vec<_>>();
        for (index, fmt) in pass.dispatch.iter().flat_map(|d| &d.images).chain(&stores) {
            if storage_formats
                .insert(*index, fmt.clone())
                .is_some_and(|old| old != *fmt)
            {
                return Err("Inconsistent storage image formats".into());
            }
            let b = buffers.get_mut(index).ok_or("Missing storage image")?;
            if b.format != "RGBA8_UNORM" && b.format != *fmt {
                return Err("Storage image format mismatch".into());
            }
            b.format = fmt.clone();
        }
    }
    for (index, buffer) in &buffers {
        if buffer.format.ends_with("INT") && !storage_formats.contains_key(index) {
            return Err("Integer targets require a storage image".into());
        }
    }
    // Every other use of a color buffer reads or writes floating-point values.
    for (index, _) in storage_formats.iter().filter(|(_, f)| f.ends_with("INT")) {
        let everything = passes
            .iter()
            .chain(&terrain)
            .chain(&water)
            .chain(&sky_basic)
            .chain(&sky_textured)
            .chain(features.iter().map(|f| &f.pass));
        for p in everything {
            if *index == 0
                || p.flips.contains(index)
                || p.dispatch.is_none() && p.targets.contains(index)
                || p.samplers
                    .iter()
                    .any(|(s, _)| glsl::color_index(s) == Some(*index))
            {
                return Err(format!(
                    "Integer image colorimg{index} is only available through storage bindings"
                ));
            }
        }
    }
    let mut everything: Vec<&Pass> = passes
        .iter()
        .chain(&terrain)
        .chain(&water)
        .chain(&sky_basic)
        .chain(&sky_textured)
        .chain(features.iter().map(|f| &f.pass))
        .collect();
    for pass in &everything {
        let mut sizes = pass.targets.iter().map(|t| {
            let b = &buffers[t];
            (b.extent, b.scale)
        });
        let Some(first) = sizes.next() else {
            continue;
        };
        // Compute programs choose their own area. Other programs draw into all targets at once.
        if pass.dispatch.is_none()
            && (sizes.any(|s| s != first)
                || !passes.iter().any(|p| std::ptr::eq(p, *pass)) && first != SCREEN)
        {
            return Err(format!("{}: targets differ in size", pass.name));
        }
    }
    everything.extend(shadow.iter().map(|s| &s.pass).chain(&caster));
    let named = |resource: &str| {
        everything.iter().any(|p| {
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
    let mut textures: Vec<_> = volumes
        .into_iter()
        .enumerate()
        .map(|(index, volume)| Texture {
            resource: format!("volume{index}"),
            prefix: String::new(),
            path: volume.path.clone(),
            volume: Some(volume),
        })
        .filter(|texture| named(&texture.resource))
        .collect();
    for (key, value) in &props {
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
        let index = buffer_constant(sampler, "");
        let resource = match index {
            Some(index) => format!("colortex{index}"),
            None if sampler == "noisetex" => "noisetex".into(),
            None => continue,
        };
        if !passes
            .iter()
            .chain(&terrain)
            .chain(&water)
            .chain(&sky_basic)
            .chain(&sky_textured)
            .chain(features.iter().map(|f| &f.pass))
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
        } else if matches!(
            value.split_whitespace().nth(1),
            Some("TEXTURE_2D" | "TEXTURE_3D")
        ) {
            continue;
        } else {
            notes.push(format!("texture {}", clip(value)));
        }
    }
    if passes
        .iter()
        .chain(&terrain)
        .chain(&water)
        .chain(&sky_basic)
        .chain(&sky_textured)
        .chain(features.iter().map(|f| &f.pass))
        .any(|p| p.samplers.iter().any(|(s, _)| s == "missing"))
    {
        notes.push("unknown samplers read black".into());
    }
    let mut hidden: Vec<_> = ["sky", "sun", "moon", "stars"]
        .into_iter()
        .filter(|name| matches!(property(name), Some("false" | "off")))
        .collect();
    if own_clouds || matches!(property("clouds"), Some("false" | "off")) {
        hidden.push("clouds");
    }
    // A pack that asks where the flash is shows it in its own way.
    if layout.contains("endFlashPosition") {
        hidden.push("flash");
    }
    let missing: Vec<_> = layout.missing().map(str::to_owned).collect();
    if !missing.is_empty() {
        notes.push(format!("uniforms read zero: {}", missing.join(", ")));
    }
    // Block ids matter only to programs that see blocks.
    if shadow.is_none() && terrain.is_none() && features.is_empty() {
        blocks.clear();
    }
    // Fullscreen draws have no side effects outside their attachments. Keep history, explicit
    // flips and colortex0 (the game can read it at either world boundary).
    let read: BTreeSet<u8> = passes
        .iter()
        .chain(&terrain)
        .chain(&water)
        .chain(&sky_basic)
        .chain(&sky_textured)
        .chain(shadow.iter().map(|s| &s.pass))
        .chain(&caster)
        .chain(features.iter().map(|f| &f.pass))
        .flat_map(|pass| {
            pass.samplers
                .iter()
                .filter_map(|(s, _)| glsl::color_index(s))
        })
        .chain(passes.iter().flat_map(|p| {
            p.images
                .iter()
                .filter_map(|(s, _)| color_store(s).map(|(i, _)| i))
        }))
        // Compute programs can also load from the images they declare.
        .chain(
            passes
                .iter()
                .filter(|p| p.dispatch.is_some())
                .flat_map(|p| p.targets.iter().copied()),
        )
        .collect();
    passes.retain(|p| {
        p.dispatch.is_some()
            || !p.storage.is_empty()
            || !p.images.is_empty()
            || p.targets.is_empty()
            || p.flips != p.targets
            || p.targets
                .iter()
                .any(|i| *i == 0 || read.contains(i) || !buffers[i].clear)
    });
    if passes.is_empty() {
        return Err("No visible fullscreen output".into());
    }
    Ok(Plan {
        shadow,
        features,
        caster,
        casts,
        entities,
        terrain,
        water,
        sky_basic,
        sky_textured,
        hidden,
        blocks,
        items,
        passes,
        buffers,
        textures,
        images,
        noise: number("noiseTextureResolution", 256.0, 16.0, 1024.0) as u32,
        sun_rotation: number("sunPathRotation", 0.0, -90.0, 90.0),
        layout,
        notes,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    const COLOR: &str = "varying vec2 texcoord; uniform sampler2D colortex0; void main(){ gl_FragColor = texture2D(colortex0, texcoord); }";

    fn sources(files: &[(&str, &str)]) -> Sources {
        files
            .iter()
            .map(|(k, v)| ((*k).to_owned(), (*v).to_owned()))
            .collect()
    }

    fn names(files: &Sources, dimension: &str, settings: &[(&str, &str)]) -> Vec<String> {
        plan(files, dimension, &settings.iter().copied().collect())
            .unwrap()
            .passes
            .into_iter()
            .map(|p| p.name)
            .collect()
    }

    #[test]
    fn orders_and_selects_programs() {
        let files = sources(&[
            ("final.fsh", COLOR),
            ("composite10.fsh", COLOR),
            ("composite2.fsh", COLOR),
            ("deferred1.fsh", COLOR),
            ("gbuffers_water.fsh", "not compiled"),
            ("world-1/final.fsh", COLOR),
            ("lib/s.glsl", "#define BLOOM\n#ifdef BLOOM\n#endif"),
            (
                "shaders.properties",
                "program.composite2.enabled = BLOOM\nprofile.LOW = profile.BASE\nprofile.BASE = !BLOOM",
            ),
        ]);
        let world = "minecraft:overworld";
        assert_eq!(
            names(&files, world, &[]),
            ["deferred1", "composite2", "composite10", "final"]
        );
        assert_eq!(
            names(&files, world, &[("BLOOM", "false")]),
            ["deferred1", "composite10", "final"]
        );
        assert_eq!(names(&files, "minecraft:the_nether", &[]), ["final"]);
        assert_eq!(profiles(&files), ["LOW", "BASE"]);
        assert_eq!(
            names(
                &files,
                "minecraft:overworld",
                &[("@quality", "performance")]
            ),
            names(&files, "minecraft:overworld", &[("PROFILE", "LOW")])
        );
        let low = [("PROFILE", "LOW")];
        assert_eq!(
            names(&files, world, &low),
            ["deferred1", "composite10", "final"]
        );
        let both = [("PROFILE", "LOW"), ("BLOOM", "true")];
        assert_eq!(names(&files, world, &both).len(), 4);
    }

    #[test]
    fn reads_buffers_flips_and_shadow_settings() {
        let shadowed = "varying vec2 texcoord; uniform sampler2DShadow shadowtex0; uniform sampler2D gaux1;
            const bool gaux1MipmapEnabled = true;
            /* const int colortex4Format = R11F_G11F_B10F; */ const bool colortex4Clear = false;
            const int shadowMapResolution = 2048; //[1024 2048]
            void main(){ /* RENDERTARGETS: 0,4 */ gl_FragData[0] = shadow2D(shadowtex0, vec3(texcoord, 0.5)); gl_FragData[1] = texture2D(gaux1, texcoord); }";
        let caster = "varying vec2 uv; uniform sampler2D tex; void main(){ gl_FragData[0] = texture2D(tex, uv); }";
        let files = sources(&[
            ("composite.fsh", shadowed),
            ("shadow.fsh", caster),
            (
                "shadow.vsh",
                "varying vec2 uv; void main(){ gl_Position = ftransform(); uv = gl_MultiTexCoord0.st; }",
            ),
            ("shaders.properties", "flip.composite.colortex0=false"),
        ]);
        let plan = plan(&files, "minecraft:overworld", &BTreeMap::new()).unwrap();
        assert_eq!(plan.passes[0].targets, [0, 4]);
        assert_eq!(plan.passes[0].flips, [4]);
        assert_eq!(plan.passes[0].mipmaps, [4]);
        assert_eq!(plan.buffers[&4].format, "RG11B10_FLOAT");
        assert!(!plan.buffers[&4].clear);
        let shadow = plan.shadow.unwrap();
        assert_eq!((shadow.size, shadow.distance), (2048, 160.0));
        assert_eq!(shadow.pass.targets, [0]);
        for (quality, expected) in [
            ("performance", (1024, 80.0)),
            ("balanced", (2048, 128.0)),
            ("ultra", (4096, 192.0)),
        ] {
            let settings = BTreeMap::from([("@quality", quality)]);
            let map = super::plan(&files, "minecraft:overworld", &settings)
                .unwrap()
                .shadow
                .unwrap();
            assert_eq!((map.size, map.distance), expected);
        }
    }

    #[test]
    fn plans_terrain_and_water() {
        let vertex = "varying vec2 uv; void main(){ gl_Position = ftransform(); uv = gl_MultiTexCoord0.st; }";
        let solid = "varying vec2 uv; uniform sampler2D texture; void main(){ /* DRAWBUFFERS:03 */ gl_FragData[0] = texture2D(texture, uv); gl_FragData[1] = vec4(1.0); }";
        let mut files = sources(&[
            ("final.fsh", COLOR),
            ("gbuffers_terrain.vsh", vertex),
            ("gbuffers_terrain.fsh", solid),
            ("gbuffers_entities.fsh", "not compiled"),
            (
                "shaders.properties",
                "separateAo=true\nblend.gbuffers_water.colortex3=off",
            ),
            (
                "block.properties",
                "block.7=water oak_leaves:persistent=true",
            ),
        ]);
        let world = "minecraft:overworld";
        let run = |files: &Sources| plan(files, world, &BTreeMap::new()).unwrap();
        // Water falls back to the terrain program.
        let first = run(&files);
        assert_eq!(first.terrain.unwrap().targets, [0, 3]);
        assert_eq!(first.water.unwrap().name, "gbuffers_terrain");
        assert_eq!(first.blocks.len(), 2);
        assert_eq!(
            first.notes,
            ["gbuffers_entities: fragment: Incomplete shader source"]
        );

        files.insert("gbuffers_water.vsh".into(), vertex.into());
        files.insert("gbuffers_water.fsh".into(), solid.into());
        let water = run(&files).water.unwrap();
        assert!(water.blend[0].starts_with("SRC_ALPHA"));
        assert_eq!(water.blend[1], "");
        assert!(water.flips.is_empty());

        // Without a rule each layer has its own alpha limit. A pack's rule covers all of them.
        let layered = |files: &Sources| run(files).terrain.unwrap().fragment.contains("LvDraw");
        assert!(layered(&files));
        files.insert(
            "shaders.properties".into(),
            "alphaTest.gbuffers_terrain=GREATER 0.3".into(),
        );
        assert!(!layered(&files));

        // A broken terrain program leaves the whole world to the game.
        files.insert("gbuffers_terrain.fsh".into(), "not a shader".into());
        let broken = run(&files);
        assert!(broken.terrain.is_none() && broken.water.is_none());
        assert!(broken.notes[0].starts_with("gbuffers_terrain:"));
    }

    #[test]
    fn shares_programs_between_features() {
        let vertex = "varying vec2 uv; void main(){ gl_Position = ftransform(); uv = gl_MultiTexCoord0.st; }";
        let color = "varying vec2 uv; uniform sampler2D texture; void main(){ gl_FragData[0] = texture2D(texture, uv); }";
        let lit = "varying vec2 uv; uniform sampler2D shadowtex0; void main(){ gl_FragData[0] = texture2D(shadowtex0, uv); }";
        let mut files = sources(&[
            ("final.fsh", COLOR),
            ("gbuffers_textured.vsh", vertex),
            ("gbuffers_textured.fsh", color),
            ("gbuffers_entities.vsh", vertex),
            ("gbuffers_entities.fsh", lit),
            ("shadow.vsh", vertex),
            ("shadow.fsh", color),
            ("entity.properties", "entity.12=creeper minecraft:pig"),
            (
                "shaders.properties",
                "shadowEntities=false\nshadowPlayer=true",
            ),
        ]);
        let run = |files: &Sources| plan(files, "minecraft:overworld", &BTreeMap::new()).unwrap();
        let first = run(&files);
        let uses = |plan: &Plan, name: &str| {
            let found = plan.features.iter().find(|f| f.uses.contains(&name));
            found.map(|f| f.pass.name.clone())
        };
        assert_eq!(uses(&first, "entity").unwrap(), "gbuffers_entities");
        assert_eq!(uses(&first, "entity_blended").unwrap(), "gbuffers_entities");
        assert_eq!(uses(&first, "weather").unwrap(), "gbuffers_textured");
        assert_eq!(uses(&first, "hand").unwrap(), "gbuffers_textured");
        assert_eq!(uses(&first, "glint"), None);
        // Entities, everything else, clouds and the hand.
        assert_eq!(first.features.len(), 4);
        assert_eq!(first.features[0].pass.blend, ["GAME"]);
        assert_eq!(first.casts, ["player", "translucent"]);
        assert!(first.caster.is_some());
        assert_eq!(first.entities.len(), 2);
        assert!(first.notes.is_empty(), "{:?}", first.notes);

        // A broken program leaves its features to the game.
        files.insert("gbuffers_entities.fsh".into(), "not a shader".into());
        let broken = run(&files);
        assert_eq!(uses(&broken, "entity"), None);
        assert!(uses(&broken, "particle").is_some());
        assert_eq!(broken.notes.len(), 1, "{:?}", broken.notes);
    }

    #[test]
    fn drops_only_unread_transient_outputs() {
        let mut files = sources(&[
            (
                "composite.fsh",
                "/* RENDERTARGETS: 6 */ void main(){gl_FragColor=vec4(1.0);}",
            ),
            ("final.fsh", COLOR),
        ]);
        let world = "minecraft:overworld";
        assert_eq!(names(&files, world, &[]), ["final"]);
        files.insert("final.fsh".into(), COLOR.replace("colortex0", "colortex6"));
        assert_eq!(names(&files, world, &[]), ["composite", "final"]);
    }

    #[test]
    fn selects_special_programs_before_geometry_fallbacks() {
        let vertex = "void main(){ gl_Position = ftransform(); }";
        let mut files = sources(&[("final.fsh", COLOR)]);
        let programs = [
            ("destroy", "gbuffers_damagedblock", "gbuffers_terrain"),
            ("beacon", "gbuffers_beaconbeam", "gbuffers_textured"),
            ("lightning", "gbuffers_lightning", "gbuffers_basic"),
        ];
        for dedicated in [false, true] {
            for (_, stem, fallback) in programs {
                let program = if dedicated { stem } else { fallback };
                files.insert(format!("{program}.vsh"), vertex.into());
                let fragment = "void main(){ gl_FragColor = vec4(1.0); }";
                files.insert(format!("{program}.fsh"), fragment.into());
            }
            let plan = plan(&files, "minecraft:overworld", &BTreeMap::new()).unwrap();
            for (name, stem, fallback) in programs {
                let feature = plan
                    .features
                    .iter()
                    .find(|f| f.uses.contains(&name))
                    .unwrap_or_else(|| panic!("Missing {name}: {:?}", plan.notes));
                assert_eq!(feature.pass.name, if dedicated { stem } else { fallback });
            }
        }
    }

    #[test]
    fn plans_the_sky_as_a_whole() {
        let vertex = "varying vec4 c; void main(){ gl_Position = ftransform(); c = gl_Color; }";
        let code = "varying vec4 c; uniform int renderStage; void main(){ if (renderStage == MC_RENDER_STAGE_STARS) discard; gl_FragData[0] = c; }";
        let mut files = sources(&[
            ("final.fsh", COLOR),
            ("gbuffers_skybasic.vsh", vertex),
            ("gbuffers_skybasic.fsh", code),
            ("gbuffers_skytextured.vsh", vertex),
            ("gbuffers_skytextured.fsh", code),
            (
                "shaders.properties",
                "sun=false\nblend.gbuffers_skytextured=off",
            ),
        ]);
        let run =
            |files: &Sources, dimension: &str| plan(files, dimension, &BTreeMap::new()).unwrap();
        let world = "minecraft:overworld";
        let first = run(&files, world);
        assert_eq!(first.sky_basic.unwrap().blend, ["GAME"]);
        assert_eq!(first.sky_textured.unwrap().blend, [""]);
        assert_eq!(first.hidden, ["sun"]);
        assert!(first.notes.is_empty(), "{:?}", first.notes);

        // Half a sky stays with the game, except in the End.
        files.remove("gbuffers_skybasic.fsh");
        let half = run(&files, world);
        assert!(half.sky_basic.is_none() && half.sky_textured.is_none());
        assert_eq!(
            half.notes,
            ["programs without geometry: gbuffers_skytextured"]
        );
        assert!(run(&files, "minecraft:the_end").sky_textured.is_some());

        files.insert("gbuffers_basic.vsh".into(), vertex.into());
        files.insert("gbuffers_basic.fsh".into(), code.into());
        assert_eq!(run(&files, world).sky_basic.unwrap().name, "gbuffers_basic");
    }

    #[test]
    fn hides_clouds_only_when_the_pack_does() {
        let program = "#define CLOUDS 2 //[2 3]\nvoid main(){\n#if CLOUDS != 3\ndiscard;\n#endif\ngl_FragColor = vec4(1.0); }";
        let files = sources(&[("final.fsh", COLOR), ("gbuffers_clouds.fsh", program)]);
        let run = |files: &Sources, settings: &[(&str, &str)]| {
            let world = "minecraft:overworld";
            plan(files, world, &settings.iter().copied().collect()).unwrap()
        };
        let own = run(&files, &[]);
        assert_eq!(own.hidden, ["clouds"]);
        assert!(own.notes.is_empty());
        let game = run(&files, &[("CLOUDS", "3")]);
        assert!(game.hidden.is_empty() && game.notes.is_empty());
        assert_eq!(game.features[0].pass.name, "gbuffers_clouds");
        let off = sources(&[("final.fsh", COLOR), ("shaders.properties", "clouds=off")]);
        assert_eq!(run(&off, &[]).hidden, ["clouds"]);
    }

    #[test]
    fn image_kernels_are_bounded_and_ordered() {
        let kernel = "layout(local_size_x=8,local_size_y=8) in;
        const vec2 workGroupsRender = vec2(1.0);
        layout(rgba8) uniform writeonly image2D colorimg0;
        void main(){imageStore(colorimg0,ivec2(gl_GlobalInvocationID.xy),vec4(1.0));}";
        let mut files = sources(&[
            ("composite.csh", kernel),
            ("composite.fsh", COLOR),
            ("final.fsh", COLOR),
        ]);
        let world = "minecraft:overworld";
        assert_eq!(
            names(&files, world, &[]),
            ["composite.csh", "composite", "final"]
        );
        for bad in [
            kernel.replace("colorimg0", "colorimg40"),
            kernel.replace("=8", "=9999"),
            kernel.replace("1.0", "999.0"),
        ] {
            files.insert("composite.csh".into(), bad);
            assert!(plan(&files, world, &BTreeMap::new()).is_err());
        }
    }

    #[test]
    fn compute_programs_keep_their_order_settings_and_raw_volumes() {
        let kernel = |body: &str| {
            format!(
                "const int colortex1Format = RGBA16F;
                const bool colortex1Clear = false;
                const bool colortex0MipmapEnabled = true;
                layout(local_size_x=8,local_size_y=8) in;
                const vec2 workGroupsRender = vec2(0.5);
                layout(rgba16f) uniform image2D colorimg1;
                uniform sampler2D colortex0;
                {body}"
            )
        };
        let store = kernel(
            "uniform sampler3D colortex5; void main(){
            imageStore(colorimg1,ivec2(gl_GlobalInvocationID.yx),
                texture(colortex5,vec3(0.5))+texture2D(colortex0,vec2(0.5))); }",
        );
        let mut files = sources(&[
            ("composite_b.csh", &store),
            ("composite.csh", &store),
            ("composite_a.csh", &store),
            ("setup.csh", &store),
            ("shadowcomp.csh", &store),
            ("prepare.csh", &store),
            ("deferred1.csh", &store),
            ("composite.fsh", COLOR),
            ("final.fsh", COLOR),
            (
                "shaders.properties",
                "texture.composite.colortex5 = ramp.dat TEXTURE_3D R8 2 2 2 RED UNSIGNED_BYTE",
            ),
        ]);
        let world = "minecraft:overworld";
        // Only composite programs have the volume.
        assert!(plan(&files, world, &BTreeMap::new()).is_err());
        for name in ["setup", "shadowcomp", "prepare", "deferred1"] {
            files.insert(
                format!("{name}.csh"),
                kernel("void main(){ imageStore(colorimg1,ivec2(0),vec4(1.0)); }"),
            );
        }
        let made = plan(&files, world, &BTreeMap::new()).unwrap();
        let order: Vec<_> = made.passes.iter().map(|p| p.name.as_str()).collect();
        assert_eq!(
            order,
            [
                "setup.csh",
                "shadowcomp.csh",
                "prepare.csh",
                "deferred1.csh",
                "composite.csh",
                "composite_a.csh",
                "composite_b.csh",
                "composite",
                "final"
            ]
        );
        assert_eq!(made.passes[4].mipmaps, [0]);
        assert!(made.passes[4].flips.is_empty());
        assert!(
            made.passes[4]
                .fragment
                .contains("uniform sampler3D colortex5")
        );
        assert_eq!(made.buffers[&1].format, "RGBA16_FLOAT");
        assert!(!made.buffers[&1].clear);
    }

    #[test]
    fn keeps_passes_that_only_compute_programs_read() {
        let mut files = sources(&[
            (
                "composite.fsh",
                "/* DRAWBUFFERS:4 */ void main(){ gl_FragData[0] = vec4(1.0); }",
            ),
            ("final.fsh", COLOR),
        ]);
        let world = "minecraft:overworld";
        assert_eq!(names(&files, world, &[]), ["final"]);
        let load = "layout(local_size_x=1) in;
            const ivec3 workGroups = ivec3(1);
            layout(rgba8) uniform image2D colorimg0;
            layout(rgba8) uniform readonly image2D colorimg4;
            void main(){ imageStore(colorimg0,ivec2(0),imageLoad(colorimg4,ivec2(0))); }";
        files.insert("composite1.csh".into(), load.into());
        assert_eq!(
            names(&files, world, &[]),
            ["composite", "composite1.csh", "final"]
        );
    }

    #[test]
    fn follows_pack_menu_links_without_empty_cycles() {
        let files = sources(&[(
            "shaders.properties",
            "screen=<profile> [A] [LOOP] [MISSING] *\nscreen.A=FOG <empty> \\\n SKY\nscreen.LOOP=[LOOP]\nscreen.A.columns=2",
        )]);
        let rows = screens(
            &files,
            &[
                "PROFILE none none".into(),
                "FOG true true false".into(),
                "SKY 1 0 1".into(),
            ],
        );
        assert_eq!(rows, ["@ PROFILE [A] *", "@A FOG <empty> SKY"]);
    }

    #[test]
    fn reads_buffer_sizes() {
        assert_eq!(buffer_size("0.5 1.0"), Some(([0, 0], [0.5, 1.0])));
        assert_eq!(buffer_size("192 108"), Some(([192, 108], [1.0, 1.0])));
        for bad in [
            "", "192", "0 8", "9000 8", "0.0 1.0", "3.0 1.0", "NaN. 1.0", "-1 5",
        ] {
            assert_eq!(buffer_size(bad), None, "{bad}");
        }
    }

    #[test]
    fn preserves_fragment_storage_passes_without_color_outputs() {
        let mut files = sources(&[
            (
                "prepare.fsh",
                "layout(r32ui) uniform uimage2D colorimg9; void main(){imageAtomicMin(colorimg9,ivec2(0),1u);}",
            ),
            ("final.fsh", "void main(){gl_FragColor=vec4(1.0);}"),
        ]);
        let planned = plan(&files, "minecraft:overworld", &BTreeMap::new()).unwrap();
        assert_eq!(planned.buffers[&9].format, "R32_UINT");
        assert_eq!(planned.passes[0].name, "prepare");
        assert!(planned.passes[0].targets.is_empty() && planned.passes[0].flips.is_empty());
        files.insert("prepare1.fsh".into(),"layout(rgba8) uniform image2D colorimg9; void main(){imageStore(colorimg9,ivec2(0),vec4(0));}".into());
        assert!(plan(&files, "minecraft:overworld", &BTreeMap::new()).is_err());
    }

    #[test]
    fn links_triangle_shadows_and_shares_storage() {
        let shader="layout(triangles) in; layout(triangle_strip,max_vertices=6) out;
            in vec2 uv[3]; out vec2 coord; layout(std430,binding=0) buffer Data { uint count; };
            void main(){atomicAdd(count,1u);for(int i=0;i<3;i++){coord=uv[i]; gl_Position=gl_in[i].gl_Position;EmitVertex();}EndPrimitive();}";
        let mut files = sources(&[
            ("shaders.properties", "bufferObject.0=64"),
            (
                "shadow.vsh",
                "out vec2 uv; void main(){uv=gl_MultiTexCoord0.xy;gl_Position=ftransform();}",
            ),
            ("shadow.gsh", shader),
            (
                "shadow.fsh",
                "in vec2 coord; void main(){gl_FragColor=vec4(coord,0,1);}",
            ),
            (
                "final.fsh",
                "uniform sampler2D shadowtex0; void main(){gl_FragColor=texture2D(shadowtex0,vec2(0));}",
            ),
        ]);
        let build = |files: &Sources| plan(files, "minecraft:overworld", &BTreeMap::new());
        let pass = build(&files).unwrap().shadow.unwrap().pass;
        assert_eq!(pass.storage, [(0, 64)]);
        assert!(pass.geometry.contains("in vec2 uv[3]"));
        assert!(pass.geometry.contains("binding=48"));
        assert!(pass.geometry.contains("gl_Position.z + gl_Position.w"));
        assert!(!pass.vertex.contains("gl_Position.z + gl_Position.w"));
        for (from, to) in [
            ("triangles", "points"),
            ("=6", "=99"),
            ("vec2 uv", "vec3 uv"),
            ("binding=0", "binding=1"),
        ] {
            files.insert("shadow.gsh".into(), shader.replace(from, to));
            assert!(build(&files).is_err(), "{to}");
        }
    }

    #[test]
    fn plans_shadows_that_only_fill_an_image() {
        let read = "uniform sampler3D light; void main(){ gl_FragColor = texelFetch(light, ivec3(0), 0); }";
        let mut files = sources(&[
            (
                "shaders.properties",
                "image.voxels = light rgba rgba8 unsigned_byte true false 8 8 8",
            ),
            (
                "shadow.vsh",
                "writeonly uniform image3D voxels; void main(){ gl_Position = ftransform(); imageStore(voxels, ivec3(0), gl_Color); }",
            ),
            ("shadow.fsh", "void main(){ gl_FragData[0] = vec4(1.0); }"),
            ("final.fsh", read),
        ]);
        let planned = plan(&files, "minecraft:overworld", &BTreeMap::new()).unwrap();
        assert_eq!(planned.images.len(), 1);
        assert_eq!(
            planned.shadow.unwrap().pass.images,
            [("image.voxels".into(), 40)]
        );
        files.insert(
            "final.fsh".into(),
            "void main(){ gl_FragColor = vec4(1.0); }".into(),
        );
        let unread = plan(&files, "minecraft:overworld", &BTreeMap::new()).unwrap();
        assert!(unread.shadow.is_none() && unread.images.is_empty());
    }

    #[test]
    fn integer_images_stay_inside_compute_programs() {
        let kernel = "layout(local_size_x=1) in;
            const ivec3 workGroups = ivec3(1);
            layout(r32ui) uniform uimage2D colorimg3;
            void main(){ imageAtomicAdd(colorimg3,ivec2(0),1u); }";
        let mut files = sources(&[("composite.csh", kernel), ("final.fsh", COLOR)]);
        let world = "minecraft:overworld";
        let made = plan(&files, world, &BTreeMap::new()).unwrap();
        assert_eq!(made.buffers[&3].format, "R32_UINT");
        files.insert("final.fsh".into(), COLOR.replace("colortex0", "colortex3"));
        assert!(plan(&files, world, &BTreeMap::new()).is_err());
        files.insert("final.fsh".into(), COLOR.into());
        files.insert(
            "composite.csh".into(),
            kernel.replace("colorimg3", "colorimg0"),
        );
        assert!(plan(&files, world, &BTreeMap::new()).is_err());
    }

    #[test]
    fn refuses_what_it_cannot_run() {
        for files in [
            sources(&[("final.fsh", COLOR), ("composite.csh", "")]),
            sources(&[("readme.glsl", "")]),
            sources(&[("gbuffers_water.fsh", COLOR)]),
            sources(&[(
                "final.fsh",
                "uniform sampler3D lut; void main(){ gl_FragColor = texture3D(lut, vec3(0.0)); }",
            )]),
        ] {
            assert!(plan(&files, "minecraft:overworld", &BTreeMap::new()).is_err());
        }
    }

    #[test]
    fn a_profile_that_includes_itself_many_times_stays_cheap() {
        let own = format!("profile.A = {}!BLOOM", "profile.A ".repeat(200));
        let files = sources(&[
            ("final.fsh", COLOR),
            ("composite.fsh", COLOR),
            ("lib/s.glsl", "#define BLOOM\n#ifdef BLOOM\n#endif"),
            (
                "shaders.properties",
                &format!("program.composite.enabled = BLOOM\n{own}"),
            ),
        ]);
        let start = std::time::Instant::now();
        names(&files, "minecraft:overworld", &[("PROFILE", "A")]);
        assert!(start.elapsed().as_secs() < 5);
    }

    #[test]
    fn a_repeated_texture_property_replaces_the_earlier_one() {
        let texture =
            "texture.composite.colortex5 = first.png\ntexture.composite.gaux2 = second.png";
        let files = sources(&[
            ("composite.fsh", &COLOR.replace("colortex0", "colortex5")),
            ("shaders.properties", texture),
        ]);
        let plan = plan(&files, "minecraft:overworld", &BTreeMap::new()).unwrap();
        let paths: Vec<_> = plan.textures.iter().map(|t| t.path.as_str()).collect();
        assert_eq!(paths, ["second.png"]);
    }

    #[test]
    fn a_shadow_map_keeps_outputs_up_to_the_first_repeated_image() {
        let files = sources(&[
            (
                "final.fsh",
                "varying vec2 texcoord; uniform sampler2D shadowcolor0; void main(){ gl_FragColor = texture2D(shadowcolor0, texcoord); }",
            ),
            ("shadow.vsh", "void main(){ gl_Position = ftransform(); }"),
            (
                "shadow.fsh",
                "/* DRAWBUFFERS:010 */ void main(){ gl_FragData[0] = vec4(1); gl_FragData[1] = vec4(1); gl_FragData[2] = vec4(1); }",
            ),
        ]);
        let plan = plan(&files, "minecraft:overworld", &BTreeMap::new()).unwrap();
        assert_eq!(plan.shadow.unwrap().pass.targets, [0, 1]);
    }
}
