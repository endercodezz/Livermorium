//! Uniform schema, std140 packing and the custom uniform expressions packs declare.
mod expression;
#[cfg(test)]
mod tests;

use crate::preprocess::identifier;
use expression::{Context, Node};
use std::collections::BTreeMap;

type Result<T> = std::result::Result<T, String>;

/// Values the client supplies each frame, in this order, as consecutive floats.
/// Integers are passed as floats because every one of them fits in 24 bits.
pub const SCHEMA: &[(&str, &str)] = &[
    ("viewWidth", "float"),
    ("viewHeight", "float"),
    ("aspectRatio", "float"),
    ("near", "float"),
    ("far", "float"),
    ("frameTime", "float"),
    ("frameTimeCounter", "float"),
    ("frameCounter", "int"),
    ("worldTime", "int"),
    ("worldDay", "int"),
    ("moonPhase", "int"),
    ("sunAngle", "float"),
    ("shadowAngle", "float"),
    ("rainStrength", "float"),
    ("wetness", "float"),
    ("isEyeInWater", "int"),
    ("nightVision", "float"),
    ("blindness", "float"),
    ("darknessFactor", "float"),
    ("darknessLightFactor", "float"),
    ("screenBrightness", "float"),
    ("eyeAltitude", "float"),
    ("hideGUI", "bool"),
    ("eyeBrightness", "ivec2"),
    ("eyeBrightnessSmooth", "ivec2"),
    ("cloudHeight", "float"),
    ("bedrockLevel", "int"),
    ("biome", "int"),
    ("biome_precipitation", "int"),
    ("fogColor", "vec3"),
    ("fogStart", "float"),
    ("fogEnd", "float"),
    ("skyColor", "vec3"),
    ("cameraPosition", "vec3"),
    ("previousCameraPosition", "vec3"),
    ("relativeEyePosition", "vec3"),
    ("eyePosition", "vec3"),
    ("isRightHanded", "bool"),
    // Relative to the camera. The last value is one while a bolt exists.
    ("lightningBoltPosition", "vec4"),
    ("velocity", "float"),
    ("sunPosition", "vec3"),
    ("moonPosition", "vec3"),
    ("endFlashPosition", "vec3"),
    ("endFlashIntensity", "float"),
    ("shadowLightPosition", "vec3"),
    ("upPosition", "vec3"),
    ("gbufferModelView", "mat4"),
    ("gbufferModelViewInverse", "mat4"),
    ("gbufferPreviousModelView", "mat4"),
    ("gbufferProjection", "mat4"),
    ("gbufferProjectionInverse", "mat4"),
    ("gbufferPreviousProjection", "mat4"),
    ("shadowModelView", "mat4"),
    ("shadowModelViewInverse", "mat4"),
    ("shadowProjection", "mat4"),
    ("shadowProjectionInverse", "mat4"),
    ("strength", "float"),
    ("atlasSize", "ivec2"),
    ("alphaTestRef", "float"),
    ("heldBlockLightValue", "int"),
    ("heldBlockLightValue2", "int"),
    ("heldItemId", "int"),
    ("heldItemId2", "int"),
    // Reversed depth terms, then the near and far planes. Packs cannot name it.
    ("lvDepthTerms", "vec4"),
    // View bobbing, which the game keeps in its projection and packs expect in the view.
    ("lvBobbing", "mat4"),
    // The hand's projection with the depth range of MC_HAND_DEPTH.
    ("lvHandProjection", "mat4"),
];

/// Float count, std140 size and std140 alignment.
fn shape(kind: &str) -> Option<(usize, usize, usize)> {
    Some(match kind {
        "float" | "int" | "uint" | "bool" => (1, 4, 4),
        "vec2" | "ivec2" | "uvec2" => (2, 8, 8),
        "vec3" | "ivec3" | "uvec3" => (3, 12, 16),
        "vec4" | "ivec4" | "uvec4" => (4, 16, 16),
        "mat4" => (16, 64, 16),
        _ => return None,
    })
}

pub fn schema() -> String {
    SCHEMA
        .iter()
        .map(|(name, kind)| format!("{name} {}", shape(kind).unwrap().0))
        .collect::<Vec<_>>()
        .join("\n")
}

enum Source {
    /// Index into the client's float array.
    Client(usize),
    Custom(usize),
    /// Declared by the pack, not supplied by this version. Always zero.
    Missing,
}

struct Slot {
    kind: String,
    offset: usize,
    source: Source,
}

#[derive(Default)]
pub struct Layout {
    slots: BTreeMap<String, Slot>,
    size: usize,
    custom: Vec<Custom>,
    state: Vec<Option<f32>>,
}

struct Custom {
    name: String,
    public: bool,
    /// One expression per component.
    lanes: Vec<Node>,
}

impl Layout {
    /// Parse "uniform.<type>.<name>" and "variable.<type>.<name>" properties in order.
    pub fn with_custom<'a>(
        properties: impl Iterator<Item = (&'a str, &'a str)>,
        notes: &mut Vec<String>,
    ) -> Self {
        let mut layout = Self::default();
        for (key, value) in properties {
            let mut parts = key.splitn(3, '.');
            let (Some(scope @ ("uniform" | "variable")), Some(kind), Some(name)) =
                (parts.next(), parts.next(), parts.next())
            else {
                continue;
            };
            let vector = ["vec2", "vec3", "vec4"].contains(&kind);
            if !vector && !matches!(kind, "float" | "int" | "bool") || !identifier(name) {
                notes.push(format!("custom uniform {}", crate::shaderpack::clip(name)));
                continue;
            }
            if layout.custom.len() == 256 {
                notes.push("custom uniforms after the first 256".into());
                break;
            }
            match expression::lanes(value, vector.then_some(kind), &mut layout.state) {
                Some(lanes) => {
                    // The last active definition wins.
                    layout.custom.retain(|c| c.name != name);
                    layout.custom.push(Custom {
                        name: name.into(),
                        public: scope == "uniform",
                        lanes,
                    });
                }
                None => notes.push(format!("custom uniform {name}")),
            }
        }
        layout
    }

    /// Reserve a std140 offset. Returns None for types that cannot be supplied.
    pub fn declare(&mut self, name: &str, kind: &str) -> Result<usize> {
        if let Some(slot) = self.slots.get(name) {
            if slot.kind != kind {
                return Err(format!("Conflicting types for uniform {name}"));
            }
            return Ok(slot.offset);
        }
        let (_, size, align) =
            shape(kind).ok_or_else(|| format!("Unsupported uniform type {kind}"))?;
        let offset = self.size.next_multiple_of(align);
        if offset + size > 16384 {
            return Err("Uniform block exceeds 16 KiB".into());
        }
        let mut position = 0;
        let mut source = Source::Missing;
        for (known, known_kind) in SCHEMA {
            if *known == name {
                // Bliss declares this HUD flag as an integer. Both forms use a 32-bit 0 or 1.
                if *known_kind != kind && !(name == "hideGUI" && kind == "int") {
                    return Err(format!("Uniform {name} must be {known_kind}"));
                }
                source = Source::Client(position);
            }
            position += shape(known_kind).unwrap().0;
        }
        let lanes = shape(kind).map_or(0, |s| s.0);
        let custom = |c: &Custom| c.public && c.name == name && c.lanes.len() == lanes;
        if let Some(index) = self.custom.iter().position(custom) {
            source = Source::Custom(index);
        }
        self.size = offset + size;
        self.slots.insert(
            name.into(),
            Slot {
                kind: kind.into(),
                offset,
                source,
            },
        );
        Ok(offset)
    }

    pub fn contains(&self, name: &str) -> bool {
        self.slots.contains_key(name)
    }

    pub fn missing(&self) -> impl Iterator<Item = &str> {
        self.slots
            .iter()
            .filter(|(_, slot)| matches!(slot.source, Source::Missing))
            .map(|(name, _)| name.as_str())
    }

    pub fn size(&self) -> usize {
        self.size.next_multiple_of(16).max(16)
    }

    /// Evaluate custom uniforms and pack one frame.
    pub fn write(&mut self, client: &[f32]) -> Result<Vec<u8>> {
        let expected: usize = SCHEMA.iter().map(|(_, k)| shape(k).unwrap().0).sum();
        if client.len() != expected {
            return Err("Uniform schema mismatch".into());
        }
        let mut names = BTreeMap::new();
        let mut position = 0;
        for (name, kind) in SCHEMA {
            let count = shape(kind).unwrap().0;
            names.insert(*name, &client[position..position + count]);
            position += count;
        }
        let frame_time = names["frameTime"][0];
        let mut results: Vec<(&str, [f32; 4])> = Vec::with_capacity(self.custom.len());
        for custom in &self.custom {
            let mut value = [0.0; 4];
            for (slot, lane) in value.iter_mut().zip(&custom.lanes) {
                let result = lane.evaluate(&mut Context {
                    client: &names,
                    custom: &results,
                    states: &mut self.state,
                    frame_time,
                });
                if result.is_finite() {
                    *slot = result;
                }
            }
            results.push((&custom.name, value));
        }
        let mut block = vec![0; self.size()];
        for slot in self.slots.values() {
            let values = match slot.source {
                Source::Client(index) => &client[index..index + shape(&slot.kind).unwrap().0],
                Source::Custom(index) => &results[index].1[..self.custom[index].lanes.len()],
                Source::Missing => continue,
            };
            let integer = matches!(slot.kind.as_bytes()[0], b'i' | b'u' | b'b');
            for (index, value) in values.iter().enumerate() {
                let bytes = if integer {
                    (*value as i32).to_le_bytes()
                } else {
                    value.to_le_bytes()
                };
                let start = slot.offset + index * 4;
                block[start..start + 4].copy_from_slice(&bytes);
            }
        }
        Ok(block)
    }
}

/// Biomes are compared by name, so both sides use the same 24-bit FNV-1a hash.
pub fn biome(name: &str) -> f32 {
    let hash = name.bytes().fold(0x811c_9dc5u32, |h, b| {
        (h ^ u32::from(b)).wrapping_mul(0x0100_0193)
    });
    (hash & 0xff_ffff) as f32
}
