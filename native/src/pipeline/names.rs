//! What the names and values in a pack's properties and constants mean.
use crate::glsl;
use crate::shaderpack::Sources;

/// Parse "key = value" lines. Later active definitions replace earlier ones.
pub(super) fn properties(text: &str) -> Vec<(String, String)> {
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

/// The last definition of a property.
pub(super) fn property<'a>(props: &'a [(String, String)], key: &str) -> Option<&'a str> {
    props
        .iter()
        .rev()
        .find(|(k, _)| k == key)
        .map(|(_, v)| v.as_str())
}

/// Directory for a dimension, with the conventional fallback to the pack root.
pub(super) fn directory(files: &Sources, dimension: &str) -> String {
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

pub(super) fn format(name: &str) -> Option<&'static str> {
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
pub(super) fn buffer_constant(name: &str, suffix: &str) -> Option<u8> {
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
pub(super) const SCREEN: ([u32; 2], [f32; 2]) = ([0, 0], [1.0, 1.0]);

/// Whole numbers are texels. Numbers with a decimal point are parts of the screen.
pub(super) fn buffer_size(value: &str) -> Option<([u32; 2], [f32; 2])> {
    let (x, y) = value.split_once(' ')?;
    if value.contains('.') {
        let part = |s: &str| s.parse::<f32>().ok().filter(|v| *v > 0.0 && *v <= 2.0);
        return Some(([0, 0], [part(x)?, part(y)?]));
    }
    let texels = |s: &str| s.parse::<u32>().ok().filter(|v| (1..=8192).contains(v));
    Some(([texels(x)?, texels(y)?], [1.0, 1.0]))
}

/// Order of a fullscreen program: prepare, deferred, composite, final.
pub(super) fn rank(stem: &str) -> Option<u32> {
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
pub(super) fn blending(value: &str) -> Option<String> {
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

pub(super) fn color_store(name: &str) -> Option<(u8, &str)> {
    let (slot, format) = name.strip_prefix("colorimg")?.split_once('.')?;
    Some((slot.parse().ok()?, format))
}
