//! Uniform schema, std140 packing and the custom uniform expressions packs declare.
use crate::preprocess::{identifier, tokenize};
use std::collections::BTreeMap;

type Result<T> = std::result::Result<T, String>;

/// Per custom uniform. A chain of operators nests one level per operator, and every level needs stack.
const MAX_TOKENS: usize = 2048;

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
            let tokens: Vec<_> = tokenize(value).into_iter().filter(|t| t != " ").collect();
            if tokens.len() > MAX_TOKENS {
                notes.push(format!("custom uniform {name}"));
                continue;
            }
            let mut parser = Parser {
                tokens,
                at: 0,
                states: &mut layout.state,
            };
            let lanes = if vector {
                parser.vector(kind)
            } else {
                parser.expression(0, 0).map(|e| vec![e])
            };
            match lanes {
                Ok(lanes) if parser.at == parser.tokens.len() => {
                    // The last active definition wins.
                    layout.custom.retain(|c| c.name != name);
                    layout.custom.push(Custom {
                        name: name.into(),
                        public: scope == "uniform",
                        lanes,
                    });
                }
                _ => notes.push(format!("custom uniform {name}")),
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

enum Node {
    Number(f32),
    Name(String, usize),
    Unary(char, Box<Node>),
    Binary(String, Box<Node>, Box<Node>),
    Call(String, Vec<Node>),
    Smooth(usize, Vec<Node>),
}

struct Parser<'a> {
    tokens: Vec<String>,
    at: usize,
    states: &'a mut Vec<Option<f32>>,
}

impl Parser<'_> {
    fn take(&mut self) -> Result<String> {
        self.at += 1;
        self.tokens
            .get(self.at - 1)
            .cloned()
            .ok_or("Incomplete expression".into())
    }

    fn accept(&mut self, token: &str) -> bool {
        let found = self.tokens.get(self.at).is_some_and(|t| t == token);
        self.at += usize::from(found);
        found
    }

    fn expression(&mut self, floor: u8, depth: usize) -> Result<Node> {
        if depth > 64 {
            return Err("Expression too deep".into());
        }
        let token = self.take()?;
        let mut left = match token.as_str() {
            "-" | "!" => Node::Unary(
                token.chars().next().unwrap(),
                Box::new(self.expression(7, depth + 1)?),
            ),
            "(" => {
                let inner = self.expression(0, depth + 1)?;
                if !self.accept(")") {
                    return Err("Unbalanced expression".into());
                }
                inner
            }
            "true" => Node::Number(1.0),
            "false" => Node::Number(0.0),
            _ if identifier(&token) => self.named(token, depth)?,
            _ => Node::Number(token.parse().map_err(|_| "Invalid number")?),
        };
        while let Some(op) = self.tokens.get(self.at).cloned() {
            let level = match op.as_str() {
                "||" => 1,
                "&&" => 2,
                "==" | "!=" => 3,
                "<" | ">" | "<=" | ">=" => 4,
                "+" | "-" => 5,
                "*" | "/" | "%" => 6,
                _ => break,
            };
            if level <= floor {
                break;
            }
            self.at += 1;
            let right = self.expression(level, depth + 1)?;
            left = Node::Binary(op, Box::new(left), Box::new(right));
        }
        Ok(left)
    }

    /// A constructor with one scalar per component.
    fn vector(&mut self, kind: &str) -> Result<Vec<Node>> {
        let count = shape(kind).map_or(0, |s| s.0);
        if self.take()? != kind || !self.accept("(") {
            return Err("Expected a vector constructor".into());
        }
        let mut lanes = Vec::new();
        for index in 0..count {
            lanes.push(self.expression(0, 1)?);
            if !self.accept(if index + 1 == count { ")" } else { "," }) {
                return Err("Expected one scalar per component".into());
            }
        }
        Ok(lanes)
    }

    fn named(&mut self, name: String, depth: usize) -> Result<Node> {
        if self.accept("(") {
            let mut args = Vec::new();
            while !self.accept(")") {
                args.push(self.expression(0, depth + 1)?);
                if !self.accept(",") && self.tokens.get(self.at).is_none_or(|t| t != ")") {
                    return Err("Invalid arguments".into());
                }
                if args.len() > 64 {
                    return Err("Too many arguments".into());
                }
            }
            if name == "smooth" {
                // smooth([id], target, [fade in, [fade out]])
                if args.len() == 4 || args.len() == 2 {
                    args.remove(0);
                }
                if args.is_empty() || args.len() > 3 || self.states.len() >= 256 {
                    return Err("Invalid smooth".into());
                }
                self.states.push(None);
                return Ok(Node::Smooth(self.states.len() - 1, args));
            }
            let valid = match name.as_str() {
                "sin" | "cos" | "tan" | "asin" | "acos" | "abs" | "floor" | "ceil" | "frac"
                | "sqrt" | "exp" | "exp2" | "log" | "log2" | "round" | "signum" | "torad"
                | "todeg" => args.len() == 1,
                "atan" => matches!(args.len(), 1 | 2),
                "pow" | "fmod" | "atan2" => args.len() == 2,
                "min" | "max" => args.len() >= 2,
                "clamp" | "between" | "equals" => args.len() == 3,
                "if" => args.len() >= 3 && args.len() % 2 == 1,
                "in" => args.len() >= 2,
                _ => false,
            };
            return if valid {
                Ok(Node::Call(name, args))
            } else {
                Err(format!("Unsupported function {name}"))
            };
        }
        if let Some(biome_name) = name.strip_prefix("BIOME_") {
            return Ok(Node::Number(biome(&biome_name.to_ascii_lowercase())));
        }
        if name == "pi" {
            return Ok(Node::Number(std::f32::consts::PI));
        }
        let mut component = 0;
        // "matrix.column.row". The tokenizer reads the indices as one number.
        if SCHEMA.contains(&(name.as_str(), "mat4"))
            && let Some(token) = self.tokens.get(self.at)
            && let [b'.', column @ b'0'..=b'3', b'.', row @ b'0'..=b'3'] = token.as_bytes()
        {
            component = usize::from(column - b'0') * 4 + usize::from(row - b'0');
            self.at += 1;
        }
        if self.accept(".") {
            component = match self.take()?.as_str() {
                "x" | "r" => 0,
                "y" | "g" => 1,
                "z" | "b" => 2,
                "w" | "a" => 3,
                _ => return Err("Unsupported component".into()),
            };
        }
        Ok(Node::Name(name, component))
    }
}

struct Context<'a> {
    client: &'a BTreeMap<&'a str, &'a [f32]>,
    custom: &'a [(&'a str, [f32; 4])],
    states: &'a mut [Option<f32>],
    frame_time: f32,
}

impl Node {
    fn evaluate(&self, context: &mut Context) -> f32 {
        let truth = |v: bool| f32::from(u8::from(v));
        match self {
            Self::Number(value) => *value,
            Self::Name(name, component) => context
                .custom
                .iter()
                .find(|(n, _)| n == name)
                .and_then(|(_, v)| v.get(*component).copied())
                .or_else(|| context.client.get(name.as_str())?.get(*component).copied())
                .unwrap_or(0.0),
            Self::Unary('!', value) => truth(value.evaluate(context) == 0.0),
            Self::Unary(_, value) => -value.evaluate(context),
            Self::Binary(op, a, b) => {
                let (a, b) = (a.evaluate(context), b.evaluate(context));
                match op.as_str() {
                    "||" => truth(a != 0.0 || b != 0.0),
                    "&&" => truth(a != 0.0 && b != 0.0),
                    "==" => truth(a == b),
                    "!=" => truth(a != b),
                    "<" => truth(a < b),
                    ">" => truth(a > b),
                    "<=" => truth(a <= b),
                    ">=" => truth(a >= b),
                    "+" => a + b,
                    "-" => a - b,
                    "*" => a * b,
                    "/" => a / b,
                    _ => a % b,
                }
            }
            Self::Smooth(state, args) => {
                let target = args[0].evaluate(context);
                let up = args.get(1).map_or(1.0, |n| n.evaluate(context));
                let down = args.get(2).map_or(up, |n| n.evaluate(context));
                let current = context.states[*state].unwrap_or(target);
                // Packs give the half-life in tenths of a second.
                let half_life = if target > current { up } else { down };
                let next = if half_life <= 0.0 {
                    target
                } else {
                    target + (current - target) * (-context.frame_time / (half_life * 0.1)).exp2()
                };
                context.states[*state] = Some(next);
                next
            }
            Self::Call(name, args) => {
                if name == "if" {
                    for pair in args[..args.len() - 1].chunks(2) {
                        if pair[0].evaluate(context) != 0.0 {
                            return pair[1].evaluate(context);
                        }
                    }
                    return args[args.len() - 1].evaluate(context);
                }
                let v: Vec<f32> = args.iter().map(|n| n.evaluate(context)).collect();
                match name.as_str() {
                    "sin" => v[0].sin(),
                    "cos" => v[0].cos(),
                    "tan" => v[0].tan(),
                    "asin" => v[0].asin(),
                    "acos" => v[0].acos(),
                    "atan" if v.len() == 1 => v[0].atan(),
                    "atan" | "atan2" => v[0].atan2(v[1]),
                    "abs" => v[0].abs(),
                    "floor" => v[0].floor(),
                    "ceil" => v[0].ceil(),
                    "round" => v[0].round(),
                    "frac" => v[0] - v[0].floor(),
                    "sqrt" => v[0].sqrt(),
                    "exp" => v[0].exp(),
                    "exp2" => v[0].exp2(),
                    "log" => v[0].ln(),
                    "log2" => v[0].log2(),
                    "signum" => v[0].signum(),
                    "torad" => v[0].to_radians(),
                    "todeg" => v[0].to_degrees(),
                    "pow" => v[0].powf(v[1]),
                    "fmod" => v[0].rem_euclid(v[1]),
                    "min" => v.iter().copied().fold(f32::INFINITY, f32::min),
                    "max" => v.iter().copied().fold(f32::NEG_INFINITY, f32::max),
                    "clamp" => v[0].max(v[1]).min(v[2]),
                    "equals" => truth((v[0] - v[1]).abs() <= v[2]),
                    "between" => truth(v[0] >= v[1] && v[0] <= v[2]),
                    _ => truth(v[1..].contains(&v[0])),
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn client(values: &[(&str, f32)]) -> Vec<f32> {
        SCHEMA
            .iter()
            .flat_map(|(name, kind)| {
                let value = values.iter().find(|(n, _)| n == name).map_or(0.0, |v| v.1);
                vec![value; shape(kind).unwrap().0]
            })
            .collect()
    }

    #[test]
    fn packs_hud_flag_as_bool_or_int() {
        for kind in ["bool", "int"] {
            let mut layout = Layout::default();
            layout.declare("hideGUI", kind).unwrap();
            for hidden in [0_i32, 1] {
                let block = layout
                    .write(&client(&[("hideGUI", hidden as f32)]))
                    .unwrap();
                assert_eq!(&block[..4], &hidden.to_le_bytes());
            }
        }
        assert!(Layout::default().declare("hideGUI", "float").is_err());
    }

    #[test]
    fn custom_vectors_read_matrix_elements_and_other_vectors() {
        let mut notes = Vec::new();
        let mut layout = Layout::with_custom(
            [
                (
                    "uniform.vec3.dir",
                    "vec3(gbufferModelViewInverse.2.1, -viewWidth, equals(viewWidth, 2.05, 0.1))",
                ),
                ("uniform.vec2.pair", "vec2(dir.y, dir.z + 1)"),
                ("uniform.vec2.short", "vec2(1.0)"),
                ("uniform.vec3.copy", "dir"),
                ("uniform.float.bad", "gbufferModelViewInverse.4.0"),
            ]
            .into_iter(),
            &mut notes,
        );
        let refused = ["short", "copy", "bad"].map(|n| format!("custom uniform {n}"));
        assert_eq!(notes, refused);
        let at = [
            layout.declare("dir", "vec3").unwrap(),
            layout.declare("pair", "vec2").unwrap(),
        ];
        let mut values = client(&[("viewWidth", 2.0)]);
        let inverse = SCHEMA
            .iter()
            .take_while(|(name, _)| *name != "gbufferModelViewInverse")
            .map(|(_, kind)| shape(kind).unwrap().0)
            .sum::<usize>();
        // Column two, row one.
        values[inverse + 9] = 7.0;
        let block = layout.write(&values).unwrap();
        let read = |at: usize| f32::from_le_bytes(block[at..at + 4].try_into().unwrap());
        assert_eq!([0, 4, 8].map(|i| read(at[0] + i)), [7.0, -2.0, 1.0]);
        assert_eq!([0, 4].map(|i| read(at[1] + i)), [-2.0, 2.0]);
        let mut other = Layout::with_custom(
            [("uniform.vec2.pair", "vec2(1, 2)")].into_iter(),
            &mut notes,
        );
        other.declare("pair", "vec3").unwrap();
        assert_eq!(other.missing().collect::<Vec<_>>(), ["pair"]);
    }

    #[test]
    fn packs_both_held_item_ids_as_signed_integers() {
        let mut layout = Layout::default();
        layout.declare("heldItemId", "int").unwrap();
        layout.declare("heldItemId2", "int").unwrap();
        let block = layout
            .write(&client(&[("heldItemId", 65535.0), ("heldItemId2", -1.0)]))
            .unwrap();
        assert_eq!(&block[..4], &65535_i32.to_le_bytes());
        assert_eq!(&block[4..8], &(-1_i32).to_le_bytes());
    }

    #[test]
    fn packs_std140_and_custom_values() {
        let mut notes = Vec::new();
        let mut layout = Layout::with_custom(
            [
                ("variable.float.half", "sunAngle * 2.0"),
                (
                    "uniform.float.fade",
                    "clamp(1.0 - half, 0.0, if(half > 5, 0, 1))",
                ),
                (
                    "uniform.bool.cold",
                    "in(biome, BIOME_GROVE, BIOME_ICE_SPIKES)",
                ),
                ("uniform.vec3.bad", "1"),
            ]
            .into_iter(),
            &mut notes,
        );
        assert_eq!(notes, ["custom uniform bad"]);
        assert_eq!(layout.declare("frameCounter", "int").unwrap(), 0);
        assert_eq!(layout.declare("cameraPosition", "vec3").unwrap(), 16);
        assert_eq!(layout.declare("fade", "float").unwrap(), 28);
        assert_eq!(layout.declare("cold", "bool").unwrap(), 32);
        assert_eq!(layout.declare("unknown", "float").unwrap(), 36);
        assert_eq!(layout.missing().collect::<Vec<_>>(), ["unknown"]);
        assert!(layout.declare("cameraPosition", "vec2").is_err());
        let block = layout
            .write(&client(&[
                ("frameCounter", 7.0),
                ("sunAngle", 0.25),
                ("cameraPosition", 3.0),
                ("biome", biome("grove")),
            ]))
            .unwrap();
        let float = |at: usize| f32::from_le_bytes(block[at..at + 4].try_into().unwrap());
        assert_eq!(block[0], 7);
        assert_eq!(float(16), 3.0);
        assert_eq!(float(28), 0.5);
        assert_eq!(block[32], 1);
        assert!(layout.write(&[0.0]).is_err());
    }

    #[test]
    fn camera_motion_is_available_to_shaders_and_expressions() {
        let mut layout = Layout::with_custom(
            [("uniform.float.motion", "relativeEyePosition.z + velocity")].into_iter(),
            &mut Vec::new(),
        );
        assert_eq!(layout.declare("relativeEyePosition", "vec3").unwrap(), 0);
        assert_eq!(layout.declare("velocity", "float").unwrap(), 12);
        assert_eq!(layout.declare("motion", "float").unwrap(), 16);
        assert!(layout.missing().next().is_none());
        let block = layout
            .write(&client(&[
                ("relativeEyePosition", -4.0),
                ("velocity", 0.25),
            ]))
            .unwrap();
        assert_eq!(&block[8..12], &(-4.0_f32).to_le_bytes());
        assert_eq!(&block[12..16], &0.25_f32.to_le_bytes());
        assert_eq!(&block[16..20], &(-3.75_f32).to_le_bytes());
    }

    #[test]
    fn end_flash_packs_position_and_intensity_and_clears_on_exit() {
        let mut layout = Layout::default();
        assert_eq!(layout.declare("endFlashPosition", "vec3").unwrap(), 0);
        assert_eq!(layout.declare("endFlashIntensity", "float").unwrap(), 12);
        assert!(layout.missing().next().is_none());
        let block = layout
            .write(&client(&[
                ("endFlashPosition", 50.0),
                ("endFlashIntensity", 0.75),
            ]))
            .unwrap();
        assert_eq!(&block[8..12], &50.0_f32.to_le_bytes());
        assert_eq!(&block[12..16], &0.75_f32.to_le_bytes());
        assert_eq!(layout.write(&client(&[])).unwrap(), [0; 16]);
    }

    #[test]
    fn smooth_uses_half_life() {
        let mut layout = Layout::with_custom(
            [("uniform.float.s", "smooth(1, rainStrength, 10, 10)")].into_iter(),
            &mut Vec::new(),
        );
        layout.declare("s", "float").unwrap();
        let mut sample = |rain: f32| {
            let block = layout
                .write(&client(&[("rainStrength", rain), ("frameTime", 1.0)]))
                .unwrap();
            f32::from_le_bytes(block[..4].try_into().unwrap())
        };
        assert_eq!(sample(0.0), 0.0);
        assert_eq!(sample(1.0), 0.5);
        assert_eq!(sample(1.0), 0.75);
    }

    #[test]
    fn a_long_expression_is_refused_instead_of_overflowing_the_stack() {
        for link in ["+1", "*frameTime"] {
            let mut notes = Vec::new();
            let long = format!("1{}", link.repeat(200_000));
            let short = format!("1{}", link.repeat(500));
            let mut layout = Layout::with_custom(
                [
                    ("uniform.float.long", long.as_str()),
                    ("uniform.float.short", short.as_str()),
                ]
                .into_iter(),
                &mut notes,
            );
            assert_eq!(notes, ["custom uniform long"]);
            layout.declare("short", "float").unwrap();
            layout.write(&client(&[("frameTime", 1.0)])).unwrap();
        }
    }
}
