//! Rewrite legacy pack GLSL to the Vulkan dialect. Resource declarations are replaced by
//! generated ones, so a pack can only name resources this module chose to expose.
use crate::images::{self, Scope};
use crate::preprocess::{check_depth, identifier, tokenize};
use crate::uniforms::Layout;
use std::collections::{BTreeMap, HashMap};

type Result<T> = std::result::Result<T, String>;

const MAX_TOKENS: usize = 1 << 20;

pub const UNIFORM_BINDING: u32 = 0;
/// First binding for pack samplers. Bindings 1 and 2 hold terrain data, see terrain.glsl.
const SAMPLER_BINDING: u32 = 3;
/// Across both stages of one program.
const MAX_SAMPLERS: usize = 32;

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

const FULLSCREEN: &str = "
vec4 lvVertex; vec4 lvTexCoord;
const mat4 lvModelView = mat4(1.0);
const mat4 lvProjection = mat4(2,0,0,0, 0,2,0,0, 0,0,1,0, -1,-1,0,1);
const vec3 lvNormal = vec3(0.0, 0.0, 1.0);
const vec4 lvColor = vec4(1.0);
const vec4 lv_mc_Entity = vec4(-1.0);
const vec4 lv_mc_midTexCoord = vec4(0.5, 0.5, 0.0, 1.0);
const vec4 lv_at_midBlock = vec4(0.0);
const vec4 lv_at_tangent = vec4(1.0, 0.0, 0.0, 1.0);
void lvLoad() {
    vec2 p = vec2((gl_VertexIndex << 1) & 2, gl_VertexIndex & 2);
    lvVertex = vec4(p, 0.0, 1.0);
    lvTexCoord = vec4(p, 0.0, 1.0);
}
";

const TERRAIN: &str = concat!(
    include_str!("../glsl/terrain.glsl"),
    "
vec4 lvVertex; vec4 lvTexCoord; vec4 lvLightCoord; vec3 lvNormal; vec4 lvColor;
vec4 lv_mc_midTexCoord; vec4 lv_mc_Entity; vec4 lv_at_midBlock; vec4 lv_at_tangent;
void lvLoad() {
    LvTerrain t = lvTerrain();
    lvVertex = vec4(t.position, 1.0);
    lvTexCoord = vec4(t.uv, 0.0, 1.0);
    lvNormal = t.normal;
    lvColor = t.color;
    lvLightCoord = vec4(t.light, 0.0, 1.0);
    lv_mc_midTexCoord = vec4(t.center, 0.0, 1.0);
    lv_mc_Entity = vec4(t.block, 0.0, 0.0, 1.0);
    lv_at_midBlock = vec4(t.middle * 64.0, t.glow);
    lv_at_tangent = t.tangent;
}
"
);

/// The block of terrain.glsl for the fragment stage. The last component of the offset is the alpha limit.
/// The last component of the block is the render stage.
const TERRAIN_DRAW: &str =
    "layout(push_constant) uniform LvDraw { ivec4 block; vec4 offset; } lvDraw;\n";

/// Values that change between feature draws, visible to both stages.
const FEATURE_DRAW: &str =
    "layout(push_constant) uniform LvFeature { int lvParts; int lvStage; float lvShine; };
#define renderStage lvStage
";

/// Values that change between the draws of one sky program, visible to both stages.
const SKY_DRAW: &str = "layout(push_constant) uniform LvSky { mat4 lvModelView; vec4 lvTint; int lvParts; int lvStage; };
#define renderStage lvStage
";

/// The client binds the position again for parts a shape lacks, and lvParts leaves them out.
const SKY: &str = "
layout(location=0) in vec3 lvPosition;
layout(location=1) in vec2 lvUv;
layout(location=2) in vec4 lvPaint;
#define lvProjection gbufferProjection
vec4 lvVertex; vec4 lvTexCoord; vec4 lvColor;
const vec3 lvNormal = vec3(0.0, 1.0, 0.0);
const vec4 lvLightCoord = vec4(240.0, 240.0, 0.0, 1.0);
const vec4 lv_mc_Entity = vec4(-1.0);
const vec4 lv_mc_midTexCoord = vec4(0.5, 0.5, 0.0, 1.0);
const vec4 lv_at_midBlock = vec4(0.0);
const vec4 lv_at_tangent = vec4(1.0, 0.0, 0.0, 1.0);
void lvLoad() {
    lvVertex = vec4(lvPosition, 1.0);
    lvTexCoord = vec4((lvParts & 1) != 0 ? lvUv : vec2(0.0), 0.0, 1.0);
    lvColor = (lvParts & 2) != 0 ? lvTint * lvPaint : lvTint;
}
";

/// Packs expect window depth from near 0 to far 1. The game's target holds reversed depth.
const DEPTH: &str = "
float lvFragDepth() {
    float near = lvDepthTerms.z, far = lvDepthTerms.w;
    return clamp(far * (1.0 - near * gl_FragCoord.w) / (far - near), 0.0, 1.0);
}
#define lvFragCoord vec4(gl_FragCoord.xy, lvFragDepth(), gl_FragCoord.w)
";

/// The hand's depth does not follow its distance, so undo the conversion of the vertex stage.
const HAND_DEPTH: &str = "
float lvFragDepth() {
    float near = lvDepthTerms.z, far = lvDepthTerms.w;
    return clamp(far * (1.0 - near * (gl_FragCoord.z + lvDepthTerms.x) / lvDepthTerms.y) / (far - near), 0.0, 1.0);
}
#define lvFragCoord vec4(gl_FragCoord.xy, lvFragDepth(), gl_FragCoord.w)
";

const FEATURES: &str = include_str!("../glsl/feature.glsl");
const CLOUDS: &str = include_str!("../glsl/clouds.glsl");

pub const LIBRARY: &str = "
float lvShadowTexture(sampler2D s, vec3 p) {
    vec4 lit = step(vec4(p.z), textureGather(s, p.xy));
    vec2 f = fract(p.xy * vec2(textureSize(s, 0)) - 0.5);
    return mix(mix(lit.w, lit.z, f.x), mix(lit.x, lit.y, f.x), f.y);
}
float lvShadowTexture(sampler2D s, vec4 p) { return lvShadowTexture(s, p.xyz); }
float lvShadowTexture(sampler2D s, vec3 p, float bias) { return lvShadowTexture(s, p); }
vec4 lvShadow2D(sampler2D s, vec3 p) { return vec4(lvShadowTexture(s, p)); }
vec4 lvShadow2D(sampler2D s, vec3 p, float lod) { return vec4(lvShadowTexture(s, p)); }
";

pub const FOG: &str = "
struct LvFog { vec4 color; float density; float start; float end; float scale; };
#define lvFog LvFog(vec4(fogColor, 1.0), 0.0, fogStart, fogEnd, 1.0 / max(fogEnd - fogStart, 1e-4))
";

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

/// Rename identifiers that legacy GLSL allowed and GLSL 4.50 reserves or removed.
fn legacy(token: &str) -> Option<&'static str> {
    Some(match token {
        "texture2D" | "texture3D" => "texture",
        "texture2DLod" | "texture2DLodEXT" | "texture3DLod" => "textureLod",
        "texture2DGrad" | "texture2DGradARB" => "textureGrad",
        "texture2DProj" => "textureProj",
        "texelFetch2D" | "texelFetch3D" => "texelFetch",
        "shadow2D" | "shadow2DLod" => "lvShadow2D",
        "ftransform" => "lvTransform",
        "gl_Vertex" => "lvVertex",
        "gl_MultiTexCoord0" => "lvTexCoord",
        "gl_MultiTexCoord1" | "gl_MultiTexCoord2" => "lvLightCoord",
        "gl_Normal" => "lvNormal",
        "gl_Color" => "lvColor",
        "gl_ModelViewMatrix" => "lvModelView",
        "gl_ProjectionMatrix" => "lvProjection",
        "gl_ModelViewProjectionMatrix" => "(lvProjection*lvModelView)",
        "gl_NormalMatrix" => "mat3(lvModelView)",
        "gl_TextureMatrix" => "lvTextureMatrix",
        "gl_FragColor" => "lvOut0",
        "gl_Fog" => "lvFog",
        "gl_FragCoord" => "lvFragCoord",
        "gl_VertexID" => "gl_VertexIndex",
        "gl_InstanceID" => "gl_InstanceIndex",
        "sample" => "lv_sample",
        "sampler" => "lv_sampler",
        "buffer" => "lv_buffer",
        "shared" => "lv_shared",
        "patch" => "lv_patch",
        "resource" => "lv_resource",
        _ => return None,
    })
}

struct Varying {
    qualifiers: String,
    kind: String,
    array: String,
    slots: usize,
    /// Every float of a structure, as a path from the variable. Empty for plain types.
    parts: Vec<String>,
}

struct StorageImage {
    name: String,
    kind: String,
    memory: Vec<String>,
    format: Option<String>,
}

#[derive(Default)]
struct Stage {
    buffers: BTreeMap<u32, u32>,
    body: String,
    uniforms: Vec<(String, String)>,
    /// Name, resource and type.
    samplers: Vec<(String, String, String)>,
    /// Name, type, memory qualifiers and format of images the pack writes.
    images: Vec<StorageImage>,
    varyings: BTreeMap<String, Varying>,
    inputs: BTreeMap<String, Varying>,
    max_vertices: usize,
    triangles: bool,
    /// Name, type and explicit location.
    outputs: Vec<(String, String, Option<usize>)>,
    fragments: usize,
}

struct Statement<'a> {
    tokens: &'a [String],
    function: bool,
}

/// Split translated code into global declarations and function definitions.
fn statements(tokens: &[String]) -> Result<Vec<Statement<'_>>> {
    let mut list = Vec::new();
    let (mut start, mut parens, mut braces) = (0, 0i32, 0i32);
    let mut function = false;
    for (index, token) in tokens.iter().enumerate() {
        match token.as_str() {
            "(" | "[" => parens += 1,
            ")" | "]" => parens -= 1,
            "{" => {
                if braces == 0 {
                    function = index > start && tokens[index - 1] == ")";
                }
                braces += 1;
            }
            "}" => braces -= 1,
            _ => (),
        }
        if parens < 0 || braces < 0 {
            return Err("Unbalanced shader source".into());
        }
        let done = parens == 0
            && braces == 0
            && (token == ";" || (token == "}" && function && index > start));
        if done {
            if index > start {
                list.push(Statement {
                    tokens: &tokens[start..=index],
                    function,
                });
            }
            start = index + 1;
            function = false;
        }
    }
    if start != tokens.len() {
        return Err("Incomplete shader source".into());
    }
    Ok(list)
}

/// Split "a, b[2] = {..}, c" at top-level commas into name, array suffix and initializer.
fn declarators(tokens: &[String]) -> Result<Vec<(String, String, Option<String>)>> {
    let mut result = Vec::new();
    let mut depth = 0;
    for part in tokens.split(|t| {
        match t.as_str() {
            "(" | "[" | "{" => depth += 1,
            ")" | "]" | "}" => depth -= 1,
            _ => (),
        }
        depth == 0 && t == ","
    }) {
        let name = part.first().filter(|n| identifier(n));
        let name = name.ok_or("Invalid declaration")?.clone();
        let equals = part.iter().position(|t| t == "=").unwrap_or(part.len());
        let initializer = part.get(equals + 1..).map(|t| t.join(" "));
        result.push((name, part[1..equals].join(" "), initializer));
    }
    Ok(result)
}

/// Name and floats of a structure that only has float members. RenderPearl links no other kind of value
/// than numbers and vectors, so these travel packed into vec4s.
fn structure(tokens: &[String]) -> Option<(&str, Vec<String>)> {
    let [word, name, open, members @ .., close, _] = tokens else {
        return None;
    };
    if word != "struct" || open != "{" || close != "}" {
        return None;
    }
    let mut parts = Vec::new();
    for member in members.split(|t| t == ";").filter(|m| !m.is_empty()) {
        let (kind, names) = member.split_first()?;
        let lanes = ["float", "vec2", "vec3", "vec4"]
            .iter()
            .position(|k| k == kind)?;
        for name in names.split(|t| t == ",") {
            let [name] = name else {
                return None;
            };
            match lanes {
                0 => parts.push(format!(".{name}")),
                _ => parts.extend("xyzw"[..=lanes].chars().map(|c| format!(".{name}.{c}"))),
            }
        }
    }
    (!parts.is_empty() && parts.len() <= 4 * MAX_VARYINGS).then_some((name, parts))
}

/// Paths to every float of a plain float type.
fn floats(kind: &str) -> Vec<String> {
    let digits: Vec<usize> = kind
        .chars()
        .filter_map(|c| c.to_digit(10))
        .map(|d| d as usize)
        .collect();
    match (
        kind.trim_end_matches(|c: char| c.is_ascii_digit()),
        &*digits,
    ) {
        ("float", []) => vec![String::new()],
        ("vec", [n]) => (0..*n).map(|i| format!("[{i}]")).collect(),
        _ if kind.starts_with("mat") => {
            let (columns, rows) = (digits[0], digits[digits.len() - 1]);
            (0..columns * rows)
                .map(|i| format!("[{}][{}]", i / rows, i % rows))
                .collect()
        }
        _ => Vec::new(),
    }
}

fn slots(kind: &str, array: &str) -> Result<usize> {
    let base = match kind {
        "mat2" | "mat2x3" | "mat2x4" => 2,
        "mat3" | "mat3x2" | "mat3x4" => 3,
        "mat4" | "mat4x2" | "mat4x3" => 4,
        "float" | "int" | "uint" | "vec2" | "vec3" | "vec4" | "ivec2" | "ivec3" | "ivec4"
        | "uvec2" | "uvec3" | "uvec4" => 1,
        _ => return Err(format!("Unsupported varying type {kind}")),
    };
    if array.is_empty() {
        return Ok(base);
    }
    let count: usize = array
        .trim_matches(['[', ']', ' '])
        .parse()
        .ok()
        .filter(|n| (1..=16).contains(n))
        .ok_or("Unsupported varying array")?;
    Ok(base * count)
}

fn parse(
    source: &str,
    vertex: bool,
    geometry: bool,
    budget: &mut usize,
    scope: &Scope,
) -> Result<Stage> {
    let raw: Vec<String> = tokenize(source).into_iter().filter(|t| t != " ").collect();
    *budget = budget.checked_sub(raw.len()).ok_or("Shader too large")?;
    if raw.iter().any(|t| {
        !t.is_ascii()
            || t.strip_prefix("lv")
                .is_some_and(|r| r.starts_with(|c: char| c == '_' || c.is_ascii_uppercase()))
            || matches!(t.as_str(), "#" | "\\" | "\"" | "'" | "@" | "$" | "`")
    }) {
        return Err("Invalid or reserved shader token".into());
    }
    check_depth(&raw)?;
    let mut stage = Stage::default();
    // Shadow samplers become plain depth textures with an explicit comparison.
    let mut comparison: Vec<&str> = raw
        .windows(2)
        .filter(|w| w[0] == "sampler2DShadow")
        .map(|w| w[1].as_str())
        .collect();
    for group in raw.split(|t| t == ";") {
        if let Some(at) = group.iter().position(|t| t == "sampler2DShadow")
            && group.iter().any(|t| t == "uniform")
        {
            comparison.extend(group[at + 1..].iter().map(String::as_str));
        }
    }
    let mut tokens = Vec::with_capacity(raw.len());
    let mut index = 0;
    while index < raw.len() {
        let token = raw[index].as_str();
        let call = raw.get(index + 1).is_some_and(|t| t == "(");
        let compared = call
            && raw
                .get(index + 2)
                .is_some_and(|t| comparison.contains(&t.as_str()));
        if token == "gl_FragData" {
            let slot: usize = raw
                .get(index + 2)
                .and_then(|t| t.parse().ok())
                .filter(|n| *n < 8 && raw[index + 1] == "[")
                .ok_or("Unsupported gl_FragData index")?;
            stage.fragments = stage.fragments.max(slot + 1);
            tokens.push(format!("lvOut{slot}"));
            index += 4;
            continue;
        }
        let member = index > 0 && raw[index - 1] == ".";
        tokens.push(match token {
            "sampler2DShadow" => "sampler2D".into(),
            "texture" | "texture2D" | "textureLod" if compared => "lvShadowTexture".into(),
            "texture" if !call => "gtexture".into(),
            _ if member => token.into(),
            _ => legacy(token).unwrap_or(token).into(),
        });
        if token == "gl_FragColor" {
            stage.fragments = stage.fragments.max(1);
        }
        index += 1;
    }
    let mut unsupported: Vec<(String, String)> = Vec::new();
    let mut structures: HashMap<&str, Vec<String>> = HashMap::new();
    for statement in statements(&tokens)? {
        let mut words = statement.tokens;
        if statement.function {
            if words.len() > 2 && words[0] == "void" && words[1] == "main" {
                stage.body.push_str("void lvMain ");
                words = &words[2..];
            }
            emit(&mut stage.body, words);
            continue;
        }
        if geometry {
            let layout = words
                .iter()
                .take(14)
                .map(String::as_str)
                .collect::<String>();
            if layout == "layout(triangles)in;" {
                stage.triangles = true;
                continue;
            }
            if let Some(count) = layout
                .strip_prefix("layout(triangle_strip,max_vertices=")
                .and_then(|s| s.strip_suffix(")out;"))
            {
                stage.max_vertices = count
                    .parse()
                    .ok()
                    .filter(|v| (1..=12).contains(v))
                    .ok_or("Invalid geometry output limit")?;
                continue;
            }
        }
        let mut buffer = None;
        let mut location = None;
        let mut format = None;
        let mut memory: Vec<String> = Vec::new();
        let mut qualifiers = Vec::new();
        let mut storage = None;
        while let Some(word) = words.first() {
            match word.as_str() {
                "layout" => {
                    let end = words
                        .iter()
                        .position(|t| t == ")")
                        .ok_or("Invalid layout")?;
                    if words[..end].iter().any(|w| w == "std430") {
                        buffer = Some(words[2..end].join(""));
                    }
                    location = words[..end]
                        .windows(3)
                        .find(|w| w[0] == "location")
                        .and_then(|w| w[2].parse().ok());
                    format = words[..end].iter().find(|w| images::is_format(w)).cloned();
                    words = &words[end + 1..];
                    continue;
                }
                "flat" | "smooth" | "noperspective" | "centroid" | "invariant" => {
                    qualifiers.push(word.as_str());
                }
                "highp" | "mediump" | "lowp" => (),
                "uniform" | "in" | "out" | "varying" | "attribute" => {
                    storage = Some(word.as_str());
                }
                "readonly" | "writeonly" | "coherent" | "restrict" | "volatile" => {
                    memory.push(word.clone());
                }
                "lv_buffer" if buffer.is_some() && storage.is_none() => {
                    storage = Some("buffer");
                    words = &words[1..];
                    break;
                }
                "lv_buffer" | "lv_shared" => {
                    return Err("Storage resources are unsupported".into());
                }
                "precision" => {
                    storage = Some("precision");
                    break;
                }
                _ => break,
            }
            words = &words[1..];
        }
        let Some(storage) = storage else {
            structures.extend(structure(statement.tokens));
            emit(&mut stage.body, statement.tokens);
            continue;
        };
        if storage == "buffer" {
            let args = buffer.unwrap();
            let (slot, bytes) = crate::dispatch::storage(&args, scope.props)?;
            if words.get(1).is_none_or(|w| w != "{")
                || words
                    .iter()
                    .any(|w| matches!(w.as_str(), "layout" | "lv_buffer" | "uniform"))
            {
                return Err("Invalid storage block".into());
            }
            if stage.buffers.insert(slot, bytes).is_some() || stage.buffers.len() > 4 {
                return Err("Duplicate or excessive storage buffer".into());
            }
            stage.body.push_str(&format!(
                "layout(std430,set=0,binding={}) {} buffer ",
                48 + slot,
                memory.join(" ")
            ));
            emit(&mut stage.body, words);
            continue;
        }
        if storage == "precision" || words.first().is_none_or(|t| t == ";") {
            continue;
        }
        let kind = words[0].as_str();
        if !memory.is_empty() && (storage != "uniform" || !kind.contains("image")) {
            return Err("Storage resources are unsupported".into());
        }
        if words.iter().any(|t| t == "{") && !words.iter().any(|t| t == "=") {
            return Err("Interface blocks are unsupported".into());
        }
        for (name, array, initializer) in declarators(&words[1..words.len() - 1])? {
            match storage {
                "uniform" if images::sampler_type(kind).is_some() => {
                    if !array.is_empty() {
                        unsupported.push((name, "sampler array".into()));
                        continue;
                    }
                    let found = match scope.sampler(&name, kind) {
                        Ok(None) if kind == "sampler2D" => Ok(Some(resource(&name))),
                        other => other,
                    };
                    match found {
                        Ok(Some(source)) => stage.samplers.push((name, source, kind.into())),
                        Ok(None) => unsupported.push((name, kind.into())),
                        Err(reason) => unsupported.push((name, format!("({reason})"))),
                    }
                }
                "uniform" if images::image_type(kind).is_some() && array.is_empty() => {
                    stage.images.push(StorageImage {
                        name,
                        kind: kind.into(),
                        memory: memory.clone(),
                        format: format.clone(),
                    });
                }
                "uniform" if kind.contains("sampler") || kind.contains("image") => {
                    unsupported.push((name, kind.into()));
                }
                // An initializer is only a default for values the client does not supply.
                "uniform" if initializer.is_some() => {
                    emit(
                        &mut stage.body,
                        &[
                            kind.into(),
                            name,
                            "=".into(),
                            initializer.unwrap(),
                            ";".into(),
                        ],
                    );
                }
                "uniform" => {
                    if !array.is_empty() {
                        unsupported.push((name, "uniform array".into()));
                        continue;
                    }
                    stage.uniforms.push((name, kind.into()));
                }
                "attribute" | "in" if vertex => {
                    let known = matches!(
                        name.as_str(),
                        "mc_Entity" | "mc_midTexCoord" | "at_midBlock" | "at_tangent"
                    );
                    if !known {
                        return Err(format!("Unsupported vertex input {name}"));
                    }
                    stage
                        .body
                        .push_str(&format!("{kind} {name} = {kind}(lv_{name});\n"));
                    // Assigned again once the vertex has been decoded.
                    stage.outputs.push((name, kind.into(), None));
                }
                "out" if !vertex && !geometry => stage.outputs.push((name, kind.into(), location)),
                "varying" | "in" | "out" => {
                    let input = geometry && storage == "in";
                    if input && !matches!(array.as_str(), "[ ]" | "[ 3 ]") {
                        return Err("Expected triangle input array".into());
                    }
                    let array = if input { String::new() } else { array };
                    let parts = match structures.get(kind) {
                        Some(parts) if array.is_empty() => parts.clone(),
                        _ => Vec::new(),
                    };
                    let count = if parts.is_empty() {
                        slots(kind, &array)?
                    } else {
                        // The variable itself is a global, filled from or copied to the packed values.
                        stage.body.push_str(&format!("{kind} {name};\n"));
                        parts.len().div_ceil(4)
                    };
                    let varyings = if input {
                        &mut stage.inputs
                    } else {
                        &mut stage.varyings
                    };
                    varyings.insert(
                        name,
                        Varying {
                            qualifiers: qualifiers.join(" "),
                            kind: kind.into(),
                            array,
                            slots: count,
                            parts,
                        },
                    );
                }
                _ => return Err("Unsupported declaration".into()),
            }
        }
    }
    if !stage.body.contains("void lvMain ") {
        return Err("Expected void main".into());
    }
    // Shared includes declare far more than a program reads. Keep what the code mentions.
    let mut mentions: HashMap<&str, usize> = HashMap::new();
    for token in &tokens {
        *mentions.entry(token).or_default() += 1;
    }
    let mut declared: HashMap<String, usize> = HashMap::new();
    let names = stage.uniforms.iter().chain(&unsupported).map(|(n, _)| n);
    let names = names.chain(stage.samplers.iter().map(|(n, ..)| n));
    for name in names.chain(stage.images.iter().map(|i| &i.name)) {
        *declared.entry(name.clone()).or_default() += 1;
    }
    let used = |name: &String| mentions.get(name.as_str()) > declared.get(name);
    if let Some((name, kind)) = unsupported.iter().find(|(n, _)| used(n)) {
        return Err(format!("Unsupported resource {kind} {name}"));
    }
    stage
        .inputs
        .retain(|n, _| mentions.get(n.as_str()).copied().unwrap_or(0) > 1);
    stage.samplers.retain(|(n, ..)| used(n));
    stage.images.retain(|i| used(&i.name));
    stage.uniforms.retain(|(n, _)| used(n));
    if tokens.iter().any(|t| t == "lvFog") {
        for (name, kind) in [
            ("fogColor", "vec3"),
            ("fogStart", "float"),
            ("fogEnd", "float"),
        ] {
            stage.uniforms.push((name.into(), kind.into()));
        }
        stage.body.insert_str(0, FOG);
    }
    Ok(stage)
}

fn emit(out: &mut String, tokens: &[String]) {
    for token in tokens {
        out.push_str(token);
        out.push(match token.as_str() {
            ";" | "{" | "}" => '\n',
            _ => ' ',
        });
    }
}

/// Replace uniforms that differ between batched objects with values from their vertices.
/// Blocks have no entity, so programs that draw sections read zero.
fn identities(kind: Kind, vs: &mut Stage, fs: &mut Stage) -> (String, String) {
    let mut code = [String::new(), String::new()];
    if matches!(kind, Kind::Fullscreen | Kind::Sky) {
        return Default::default();
    }
    for (index, (stage, code)) in [vs, fs].into_iter().zip(&mut code).enumerate() {
        stage.uniforms.retain(|(name, kind_name)| {
            let value = match name.as_str() {
                _ if !kind.feature() => "0",
                "entityId" if index == 0 => "lvFindIds().x",
                "entityId" => "lvIds.x",
                "blockEntityId" if index == 0 => "lvFindIds().y",
                "blockEntityId" => "lvIds.y",
                "currentRenderedItemId" if index == 0 => "lvFindIds().z",
                "currentRenderedItemId" => "lvIds.z",
                "entityColor" if index == 0 => "lvFindOverlay()",
                _ => "lvEntityColor",
            };
            let known = matches!(
                name.as_str(),
                "entityId" | "blockEntityId" | "currentRenderedItemId" | "entityColor"
            );
            if known {
                code.push_str(&format!("{kind_name} {name} = {kind_name}({value});\n"));
            }
            !known
        });
    }
    let [vertex, fragment] = code;
    (vertex, fragment)
}

pub const DEFAULT_VERTEX: &str = "varying vec2 texcoord; varying vec2 texCoord; void main(){ gl_Position = ftransform(); texcoord = gl_MultiTexCoord0.xy; texCoord = texcoord; }";

/// Slots every Vulkan device can pass between the two stages.
const MAX_VARYINGS: usize = 16;

pub fn link(
    vertex: &str,
    fragment: &str,
    kind: Kind,
    geometry: Geometry,
    layout: &mut Layout,
    scope: &Scope,
) -> Result<Linked> {
    let mut budget = MAX_TOKENS;
    let mut vs =
        parse(vertex, true, false, &mut budget, scope).map_err(|e| format!("vertex: {e}"))?;
    let mut fs =
        parse(fragment, false, false, &mut budget, scope).map_err(|e| format!("fragment: {e}"))?;
    let mut gs = geometry
        .shader
        .map(|source| parse(source, false, true, &mut budget, scope))
        .transpose()?;
    let sections = matches!(kind, Kind::Terrain | Kind::Water | Kind::Shadow);
    let staged = |stage: &Stage| stage.uniforms.iter().any(|(name, _)| name == "renderStage");
    let reads_stage = sections && staged(&fs);
    let draw = if kind != Kind::Fullscreen {
        for stage in [&mut vs, &mut fs] {
            stage.uniforms.retain(|(name, _)| name != "renderStage");
        }
        if kind == Kind::Sky {
            SKY_DRAW
        } else if sections {
            "#define renderStage lvDraw.block.w\n"
        } else {
            FEATURE_DRAW
        }
    } else {
        ""
    };
    let (vertex_ids, fragment_ids) = identities(kind, &mut vs, &mut fs);

    let mut samplers: Vec<(String, u32)> = Vec::new();
    let mut images: Vec<(String, u32)> = Vec::new();
    let mut storage = BTreeMap::new();
    let mut declare = |stage: &Stage, own: &[(&str, &str)]| -> Result<String> {
        storage.extend(stage.buffers.iter().map(|(&slot, &bytes)| (slot, bytes)));
        if storage.len() > 4 {
            return Err("Too many storage buffers".into());
        }
        let mut text = String::new();
        // Members keep their pack names in global scope, so parameters and locals may shadow them.
        let mut members: BTreeMap<usize, String> = BTreeMap::new();
        let pack = stage.uniforms.iter().map(|(n, k)| (n.as_str(), k.as_str()));
        for (name, kind) in own.iter().copied().chain(pack) {
            let offset = layout.declare(name, kind)?;
            members.insert(offset, format!("{kind} {name}"));
        }
        let mut aliases = String::new();
        // std140 members must be declared in offset order.
        if !members.is_empty() {
            text.push_str(&format!(
                "layout(std140, set=0, binding={UNIFORM_BINDING}) uniform LvUniforms {{\n"
            ));
            for (offset, member) in &members {
                text.push_str(&format!("layout(offset={offset}) {member};\n"));
            }
            text.push_str("};\n");
        }
        let mut names = Vec::new();
        for (name, source, ty) in &stage.samplers {
            if names.contains(name) {
                continue;
            }
            names.push(name.clone());
            let binding = match samplers.iter().find(|(s, _)| s == source) {
                Some((_, binding)) => *binding,
                None => {
                    let binding = SAMPLER_BINDING + samplers.len() as u32;
                    if samplers.len() == MAX_SAMPLERS {
                        return Err("Too many samplers".into());
                    }
                    samplers.push((source.clone(), binding));
                    binding
                }
            };
            // Two names can refer to one image. Declare it once per stage.
            let first = stage
                .samplers
                .iter()
                .find(|(_, s, _)| s == source)
                .map(|(n, ..)| n)
                .unwrap();
            if first == name {
                text.push_str(&format!(
                    "layout(set=0, binding={binding}) uniform {ty} {name};\n"
                ));
            } else {
                aliases.push_str(&format!("#define {name} {first}\n"));
            }
        }
        for (index, image) in stage.images.iter().enumerate() {
            if stage.images[..index].iter().any(|i| i.name == image.name) {
                continue;
            }
            let next = images::BINDING + images.len() as u32;
            let memory: Vec<_> = image.memory.iter().map(String::as_str).collect();
            let declare = |binding| {
                let format = image.format.as_deref();
                scope.image(&image.name, &image.kind, &memory, format, binding)
            };
            let (source, mut code) = declare(next)?;
            if let Some((_, binding)) = images.iter().find(|(s, _)| *s == source) {
                code = declare(*binding)?.1;
            } else if images.len() == images::MAX_BOUND {
                return Err("Too many storage images".into());
            } else {
                images.push((source, next));
            }
            text.push_str(&code);
        }
        Ok(text + &aliases)
    };
    let camera = kind.camera();
    // These share the game's reversed depth target.
    let world = camera || kind == Kind::Sky;
    const DEPTH_TERMS: &[(&str, &str)] = &[("lvDepthTerms", "vec4")];
    const LIGHT: &[(&str, &str)] = &[("shadowModelView", "mat4"), ("shadowProjection", "mat4")];
    const CAMERA: &[(&str, &str)] = &[
        ("gbufferModelView", "mat4"),
        ("gbufferProjection", "mat4"),
        DEPTH_TERMS[0],
    ];
    const FEATURE: &[(&str, &str)] = &[
        ("lvBobbing", "mat4"),
        ("gbufferProjection", "mat4"),
        DEPTH_TERMS[0],
    ];
    const HAND: &[(&str, &str)] = &[("lvHandProjection", "mat4"), DEPTH_TERMS[0]];
    let own = match kind {
        Kind::Fullscreen => &[],
        Kind::Shadow | Kind::Caster => LIGHT,
        Kind::Terrain | Kind::Water | Kind::Clouds => CAMERA,
        Kind::Feature => FEATURE,
        Kind::Hand => HAND,
        Kind::Sky => &[("gbufferProjection", "mat4")],
    };
    let vertex_resources = declare(&vs, own)?;
    if kind == Kind::Water {
        fs.samplers
            .push(("lvWaterMask".into(), "watermask".into(), "sampler2D".into()));
    }
    let fragment_resources = declare(&fs, if world { DEPTH_TERMS } else { &[] })?;

    // Link the first boundary separately. Only the last pre-raster stage converts clip depth.
    let mut vertex_out = String::new();
    let mut geometry_in = String::new();
    let mut geometry_resources = String::new();
    let mut send_ids = "";
    if let Some(g) = &mut gs {
        if !kind.shadow() || !g.triangles || g.max_vertices == 0 || !fragment_ids.is_empty() {
            return Err("Expected a triangle shadow geometry shader".into());
        }
        let mut location = 0;
        for (name, out) in &vs.varyings {
            if !out.parts.is_empty() || !out.array.is_empty() {
                return Err("Unsupported geometry input".into());
            }
            let ty = &out.kind;
            if let Some(input) = g.inputs.get(name) {
                if input.kind != *ty {
                    return Err(format!("Mismatched geometry input {name}"));
                }
                vertex_out += &format!("layout(location={location}) out {ty} {name};\n");
                geometry_in += &format!("layout(location={location}) in {ty} {name}[3];\n");
                location += out.slots;
            } else {
                vertex_out += &format!("{ty} {name};\n");
            }
        }
        if let Some(name) = g.inputs.keys().find(|n| !vs.varyings.contains_key(*n)) {
            return Err(format!("Missing geometry input {name}"));
        }
        g.uniforms.retain(|(name, _)| name != "renderStage");
        if g.uniforms.iter().any(|(n, _)| n == "entityId") {
            g.uniforms.retain(|(n, _)| n != "entityId");
            if kind.feature() {
                vertex_out += &format!("layout(location={location}) flat out int lvOwner;\n");
                geometry_in += &format!(
                    "layout(location={location}) flat in int lvOwner[3];\n#define entityId lvOwner[0]\n"
                );
                send_ids = "lvOwner=lvFindIds().x;";
                location += 1;
            } else {
                geometry_in += "#define entityId 0\n";
            }
        }
        if location > MAX_VARYINGS || g.varyings.values().any(|v| !v.parts.is_empty()) {
            return Err("Unsupported geometry interface".into());
        }
        geometry_resources = declare(g, &[])?;
        vs.varyings = std::mem::take(&mut g.varyings);
    }
    // The fragment stage decides interpolation. Unread vertex outputs become globals.
    let (mut outs, mut ins) = (String::new(), String::new());
    // Values without interpolation can share slots when a program would otherwise need too many.
    let flat = |a: &Varying, b: &Varying| [a, b].iter().any(|v| v.qualifiers.contains("flat"));
    let linked = vs
        .varyings
        .iter()
        .filter(|(n, _)| fs.varyings.contains_key(*n));
    let tight = linked.map(|(_, v)| v.slots).sum::<usize>() > MAX_VARYINGS;
    let mut packed = 0usize;
    let (mut pack, mut unpack) = (String::new(), String::new());
    let mut location = 0;
    for (name, varying) in &vs.varyings {
        let Varying {
            kind,
            array,
            slots,
            parts,
            ..
        } = varying;
        let Some(read) = fs.varyings.get(name) else {
            if parts.is_empty() {
                outs.push_str(&format!("{kind} {name} {array};\n"));
            }
            continue;
        };
        if read.kind != *kind || read.array != *array || read.parts != *parts {
            return Err(format!("Mismatched varying {name}"));
        }
        let mut qualifiers = read.qualifiers.clone();
        if qualifiers.is_empty() {
            qualifiers = varying.qualifiers.clone();
        }
        if flat(varying, read) && (tight || !parts.is_empty()) {
            let own = floats(kind);
            if parts.is_empty() && !own.is_empty() && array.is_empty() {
                for text in [&mut outs, &mut ins] {
                    text.push_str(&format!("{kind} {name};\n"));
                }
            }
            let parts = if parts.is_empty() && array.is_empty() {
                &own
            } else {
                parts
            };
            for part in parts {
                let lane = format!("lvPack[{}][{}]", packed / 4, packed % 4);
                pack.push_str(&format!("{lane} = {name}{part}; "));
                unpack.push_str(&format!("{name}{part} = {lane}; "));
                packed += 1;
            }
            if !parts.is_empty() {
                continue;
            }
        }
        if !parts.is_empty() {
            return Err(format!("Varying {name} is a structure without flat"));
        }
        if !kind.contains("vec") && !kind.contains("mat") && kind != "float"
            || kind.starts_with(['i', 'u'])
        {
            qualifiers = "flat".into();
        }
        outs.push_str(&format!(
            "layout(location={location}) {qualifiers} out {kind} {name} {array};\n"
        ));
        ins.push_str(&format!(
            "layout(location={location}) {qualifiers} in {kind} {name} {array};\n"
        ));
        location += slots;
    }
    if packed > 0 {
        let slots = packed.div_ceil(4);
        for index in packed..slots * 4 {
            pack.push_str(&format!("lvPack[{}][{}] = 0.0; ", index / 4, index % 4));
        }
        for (stage, text) in [("out", &mut outs), ("in", &mut ins)] {
            text.push_str(&format!(
                "layout(location={location}) flat {stage} vec4 lvPack[{slots}];\n"
            ));
        }
        location += slots;
    }
    // The game supplies visibility per section. Match its fully visible near field.
    // A pack that already uses every slot keeps its terrain and only loses the fade.
    let sections = matches!(kind, Kind::Terrain | Kind::Water);
    let fades = sections && location < MAX_VARYINGS;
    let visibility = if fades {
        outs.push_str(&format!(
            "layout(location=1) in float lvSectionVisibility;\nlayout(location={location}) out float lvVisibility;\n"
        ));
        ins.push_str(&format!(
            "layout(location={location}) in float lvVisibility;\n"
        ));
        location += 1;
        "lvVisibility = mix(1.0, lvSectionVisibility, clamp(length(lvVertex.xyz) / 16.0 - 1.0, 0.0, 1.0));"
    } else {
        ""
    };
    let mut tagged = String::new();
    if fragment_ids.contains("lvIds") {
        outs.push_str(&format!(
            "layout(location={location}) flat out ivec4 lvIds;\n"
        ));
        ins.push_str(&format!(
            "layout(location={location}) flat in ivec4 lvIds;\n"
        ));
        tagged.push_str("lvIds = lvFindIds(); ");
        location += 1;
    }
    if fragment_ids.contains("lvEntityColor") {
        outs.push_str(&format!(
            "layout(location={location}) flat out vec4 lvEntityColor;\n"
        ));
        ins.push_str(&format!(
            "layout(location={location}) flat in vec4 lvEntityColor;\n"
        ));
        tagged.push_str("lvEntityColor = lvFindOverlay(); ");
        location += 1;
    }
    if location > MAX_VARYINGS {
        return Err("Too many varyings".into());
    }
    if let Some(name) = fs.varyings.keys().find(|n| !vs.varyings.contains_key(*n)) {
        return Err(format!("Varying {name} is not written"));
    }

    let mut results = String::new();
    let mut outputs = fs.fragments;
    let mut first = (fs.fragments > 0).then(|| "lvOut0".to_owned());
    for slot in 0..fs.fragments {
        results.push_str(&format!("layout(location={slot}) out vec4 lvOut{slot};\n"));
    }
    if !fs.outputs.is_empty() {
        if fs.fragments != 0 {
            return Err("Mixed fragment output styles".into());
        }
        for (index, (name, kind, location)) in fs.outputs.drain(..).enumerate() {
            let slot = location.unwrap_or(index);
            outputs = outputs.max(slot + 1);
            if slot == 0 && kind == "vec4" {
                first = Some(name.clone());
            }
            results.push_str(&format!("layout(location={slot}) out {kind} {name};\n"));
        }
    }
    if outputs == 0 && (kind != Kind::Fullscreen || images.is_empty()) {
        return Err("No fragment outputs".into());
    }

    let assign: String = vs
        .outputs
        .iter()
        .map(|(name, kind, _)| format!("{name} = {kind}(lv_{name}); "))
        .collect();
    let input = match kind {
        Kind::Fullscreen => {
            format!("{FULLSCREEN}const vec4 lvLightCoord = vec4(0.0, 240.0, 0.0, 1.0);\n")
        }
        Kind::Sky => SKY.into(),
        Kind::Clouds => format!(
            "#define lvModelView gbufferModelView\n#define lvProjection gbufferProjection\n{CLOUDS}"
        ),
        _ if kind.feature() => {
            // Entities arrive relative to the camera. The game keeps view bobbing in its projection.
            let (view, projection) = match kind {
                Kind::Feature => ("(lvBobbing * lvGameView)", "gbufferProjection"),
                Kind::Hand => ("lvGameView", "lvHandProjection"),
                _ => ("shadowModelView", "shadowProjection"),
            };
            format!("#define lvModelView {view}\n#define lvProjection {projection}\n{FEATURES}")
        }
        _ => {
            let view = if camera { "gbuffer" } else { "shadow" };
            format!(
                "{}{}#define lvModelView {view}ModelView\n#define lvProjection {view}Projection\n{TERRAIN}",
                if geometry.keep_shade {
                    "#define LV_KEEP_SHADE\n"
                } else {
                    ""
                },
                if geometry.separate_ao {
                    "#define LV_SEPARATE_AO\n"
                } else {
                    ""
                },
            )
        }
    };
    // The camera pass shares the game's reversed depth target, so rebuild its exact depth.
    let clip = match kind {
        Kind::Terrain | Kind::Water | Kind::Feature | Kind::Clouds => {
            "lvDepthTerms.y - lvDepthTerms.x * gl_Position.w"
        }
        // Packs recognize the hand by a depth range close to the camera. Store the depth that
        // converts back to it, which also keeps the hand in front of the world.
        Kind::Hand => {
            "(lvDepthTerms.y * (lvDepthTerms.w - (gl_Position.z / gl_Position.w * 0.5 + 0.5) * (lvDepthTerms.w - lvDepthTerms.z)) / (lvDepthTerms.z * lvDepthTerms.w) - lvDepthTerms.x) * gl_Position.w"
        }
        // Exactly the cleared depth, so only untouched background passes the test.
        Kind::Sky => "0.0",
        _ => "(gl_Position.z + gl_Position.w) * 0.5",
    };
    let matrices = if kind.feature() && kind != Kind::Clouds {
        ""
    } else {
        "const mat4 lvTextureMatrix[8] = mat4[8](mat4(1.0),lvLightMatrix,lvLightMatrix,mat4(1.0),mat4(1.0),mat4(1.0),mat4(1.0),mat4(1.0));"
    };
    // Glints and decals draw the same corners again and must land on the same depth.
    let exact = if kind.feature() {
        "invariant gl_Position;\n"
    } else {
        ""
    };
    let geometry_code = if let Some(g) = gs {
        if packed != 0 {
            return Err("Too many geometry outputs".into());
        }
        let block = if kind == Kind::Shadow {
            TERRAIN_DRAW
        } else {
            ""
        };
        let outputs = std::mem::replace(&mut outs, vertex_out);
        format!("#version 450\nlayout(triangles) in; layout(triangle_strip,max_vertices={}) out;\n{draw}{block}{geometry_resources}{geometry_in}{outputs}{LIBRARY}
void lvEmit() {{gl_Position.z = {clip}; EmitVertex();}}
#define EmitVertex lvEmit
{}
void main() {{lvMain();}}",g.max_vertices,g.body)
    } else {
        String::new()
    };
    let convert_depth = if geometry_code.is_empty() {
        format!("gl_Position.z = {clip};")
    } else {
        String::new()
    };
    let vertex = format!(
        "#version 450\n{exact}{draw}{vertex_resources}{outs}
const mat4 lvLightMatrix = mat4(1.0/256.0,0,0,0, 0,1.0/256.0,0,0, 0,0,1.0/256.0,0, 1.0/32.0,1.0/32.0,1.0/32.0,1);
{input}{matrices}{LIBRARY}{vertex_ids}
vec4 lvTransform() {{ return lvProjection * lvModelView * lvVertex; }}
{}
void main() {{
    lvLoad();
    {send_ids}{tagged}{visibility}
    {assign}
    lvMain();
    {pack}
    {convert_depth}
}}
",
        vs.body
    );
    // Geometry keeps the fixed-function alpha test packs rely on.
    let (limits, test) = match (first, geometry.alpha_test) {
        (Some(name), None) if sections => (
            TERRAIN_DRAW,
            format!("if (lvDraw.offset.w >= 0.0 && {name}.a <= lvDraw.offset.w) discard;"),
        ),
        (Some(name), Some(limit)) if kind != Kind::Fullscreen && limit >= 0.0 => {
            ("", format!("if ({name}.a <= {limit:?}) discard;"))
        }
        _ => ("", String::new()),
    };
    let limits = if reads_stage { TERRAIN_DRAW } else { limits };
    // Dither coverage instead of blending arbitrary pack outputs (normals, ids, depth).
    // Keep the pattern stable across frames and identical for water and opaque geometry.
    let fade = if fades {
        "if (lvVisibility < 1.0 && lvVisibility <= fract(52.9829189 * fract(dot(floor(gl_FragCoord.xy), vec2(0.06711056, 0.00583715))))) discard;"
    } else {
        ""
    };
    // Boats hide the water inside them.
    let mask = if kind == Kind::Water {
        "if (gl_FragCoord.z <= texelFetch(lvWaterMask, ivec2(gl_FragCoord.xy), 0).r) discard;"
    } else {
        ""
    };
    let position = if kind == Kind::Hand {
        HAND_DEPTH
    } else if world {
        DEPTH
    } else {
        "#define lvFragCoord gl_FragCoord\n"
    };
    let fragment = format!(
        "#version 450\n{draw}{limits}{fragment_resources}{ins}{results}{LIBRARY}{position}{fragment_ids}{}
void main() {{ {mask} {unpack} lvMain(); {test} {fade} }}
",
        fs.body
    );
    Ok(Linked {
        geometry: geometry_code,
        storage: storage.into_iter().collect(),
        vertex,
        fragment,
        samplers,
        images,
        outputs,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn links_legacy_stages() {
        let mut layout = Layout::default();
        let linked = link(
            "varying vec2 uv, unused; uniform mat4 gbufferModelView; attribute vec4 mc_Entity; void main(){ gl_Position = ftransform(); uv = gl_MultiTexCoord0.xy; }",
            "varying vec2 uv; uniform sampler2D gcolor, colortex0; uniform sampler2DShadow shadowtex0; uniform float viewWidth, sky; float pw = 1.0 / viewWidth;
             void main(){ gl_FragData[0] = sky * texture2D(gcolor, uv) * texture2D(colortex0, uv) * shadow2D(shadowtex0, vec3(uv, 1.0)).x; gl_FragData[1] = vec4(texture(shadowtex0, vec3(uv, pw))); }",
            Kind::Fullscreen,
            Geometry::default(),
            &mut layout,
            &Scope::default(),
        )
        .unwrap();
        assert_eq!(linked.outputs, 2);
        assert_eq!(
            linked.samplers,
            [("colortex0".into(), 3), ("shadowtex0".into(), 4)]
        );
        assert!(linked.fragment.contains("#define colortex0 gcolor"));
        assert!(linked.fragment.contains("lvShadow2D ( shadowtex0"));
        assert!(linked.fragment.contains("lvShadowTexture ( shadowtex0"));
        assert!(linked.vertex.contains("layout(location=0)  out vec2 uv"));
        assert!(linked.vertex.contains("\nvec2 unused ;"));
        assert_eq!(layout.missing().collect::<Vec<_>>(), ["sky"]);
    }

    #[test]
    fn links_terrain_stages() {
        let vertex = "attribute vec4 mc_Entity; varying vec2 lm; flat out int id; void main(){ gl_Position = ftransform(); lm = (gl_TextureMatrix[1] * gl_MultiTexCoord1).xy; id = int(mc_Entity.x); }";
        let fragment = "varying vec2 lm; flat in int id; uniform sampler2D lightmap; void main(){ gl_FragData[0] = texture2D(lightmap, lm) * gl_FragCoord.z * float(id); }";
        let build = |kind, geometry| {
            link(
                vertex,
                fragment,
                kind,
                geometry,
                &mut Layout::default(),
                &Scope::default(),
            )
            .unwrap()
        };
        let terrain = build(Kind::Terrain, Geometry::default());
        assert!(
            terrain
                .vertex
                .contains("#define lvProjection gbufferProjection")
        );
        assert!(terrain.vertex.contains("gl_Position.z = lvDepthTerms.y"));
        assert!(terrain.fragment.contains("if (lvOut0.a <= 0.1) discard;"));
        assert!(terrain.fragment.contains("#define lvFragCoord vec4("));
        assert!(
            terrain
                .vertex
                .contains("layout(location=1) in float lvSectionVisibility")
        );
        assert!(
            terrain
                .vertex
                .contains("layout(location=2) out float lvVisibility")
        );
        assert!(
            terrain
                .fragment
                .contains("layout(location=2) in float lvVisibility")
        );
        assert!(!terrain.fragment.contains("LvDraw"));
        let layered = Geometry {
            alpha_test: None,
            ..Default::default()
        };
        let layered = build(Kind::Terrain, layered).fragment;
        assert!(layered.contains("uniform LvDraw"));
        assert!(layered.contains("lvOut0.a <= lvDraw.offset.w) discard;"));
        let water = Geometry {
            alpha_test: Some(-1.0),
            separate_ao: true,
            ..Default::default()
        };
        let water = build(Kind::Water, water);
        assert!(water.vertex.contains("#define LV_SEPARATE_AO"));
        assert!(!water.fragment.contains("lvOut0.a"));
        assert!(water.fragment.contains("lvVisibility < 1.0"));
        assert_eq!(water.samplers[1], ("watermask".into(), 4));
        let shadow = build(Kind::Shadow, Geometry::default());
        assert!(
            shadow
                .vertex
                .contains("#define lvProjection shadowProjection")
        );
        assert!(shadow.fragment.contains("#define lvFragCoord gl_FragCoord"));
        assert!(!shadow.vertex.contains("lvSectionVisibility"));
        assert!(!shadow.fragment.contains("lvVisibility"));
    }

    #[test]
    fn links_features_with_ids_per_vertex() {
        let vertex = "uniform int currentRenderedItemId; uniform int entityId; attribute vec4 at_tangent; varying vec4 c; void main(){ gl_Position = ftransform(); c = gl_Color * float(entityId + currentRenderedItemId) + at_tangent; }";
        let fragment = "uniform int currentRenderedItemId; uniform int blockEntityId; uniform vec4 entityColor; uniform sampler2D tex; varying vec4 c; void main(){ vec4 a = texture2D(tex, c.xy); a.rgb = mix(a.rgb, entityColor.rgb, entityColor.a); gl_FragData[0] = blockEntityId + currentRenderedItemId == 7 ? c : a * gl_FragCoord.z; }";
        let build = |kind| {
            let mut layout = Layout::default();
            let linked = link(
                vertex,
                fragment,
                kind,
                Geometry::default(),
                &mut layout,
                &Scope::default(),
            )
            .unwrap();
            assert_eq!(layout.missing().count(), 0);
            linked
        };
        let entity = build(Kind::Feature);
        assert!(entity.vertex.contains("int entityId = int(lvFindIds().x);"));
        assert!(
            entity
                .vertex
                .contains("int currentRenderedItemId = int(lvFindIds().z);")
        );
        assert!(
            entity
                .fragment
                .contains("int currentRenderedItemId = int(lvIds.z);")
        );
        assert!(entity.vertex.contains("lvIds = lvFindIds();"));
        assert!(entity.fragment.contains("flat in ivec4 lvIds;"));
        assert!(
            entity
                .fragment
                .contains("int blockEntityId = int(lvIds.y);")
        );
        assert!(
            entity
                .fragment
                .contains("vec4 entityColor = vec4(lvEntityColor);")
        );
        assert!(entity.vertex.contains("(lvBobbing * lvGameView)"));
        assert!(!entity.vertex.contains("lvSectionVisibility"));
        let hand = build(Kind::Hand);
        assert!(hand.vertex.contains("lvProjection lvHandProjection"));
        assert!(hand.fragment.contains("gl_FragCoord.z + lvDepthTerms.x"));
        let caster = build(Kind::Caster);
        assert!(caster.vertex.contains("lvModelView shadowModelView"));
        // Blocks have no entity.
        let terrain = build(Kind::Terrain);
        assert!(terrain.vertex.contains("int entityId = int(0);"));
        assert!(!terrain.fragment.contains("lvIds"));
    }

    #[test]
    fn links_sky_with_values_per_draw() {
        let vertex = "uniform int renderStage; varying vec4 c; void main(){ gl_Position = ftransform(); c = renderStage == 6 ? vec4(0.0) : gl_Color; }";
        let fragment = "uniform int renderStage; uniform sampler2D tex; varying vec4 c; void main(){ gl_FragColor = renderStage == 4 ? texture2D(tex, c.xy) : c; }";
        let mut layout = Layout::default();
        let shape = Geometry {
            alpha_test: Some(-1.0),
            ..Geometry::default()
        };
        let sky = link(
            vertex,
            fragment,
            Kind::Sky,
            shape,
            &mut layout,
            &Scope::default(),
        )
        .unwrap();
        for stage in [&sky.vertex, &sky.fragment] {
            assert!(stage.contains("uniform LvSky"));
            assert!(!stage.contains("int renderStage;"));
        }
        assert!(sky.vertex.contains("gl_Position.z = 0.0;"));
        assert!(!sky.vertex.contains("lvSectionVisibility"));
        assert!(!sky.fragment.contains("discard"));
        assert_eq!(sky.samplers, [("atlas".into(), 3)]);
        assert_eq!(layout.missing().count(), 0);
    }

    #[test]
    fn packs_structures_and_flat_values_that_need_fewer_slots() {
        let values: String = (0..20).map(|i| format!("flat FLOW float a{i};")).collect();
        let outputs = format!(
            "struct Fog {{ vec3 color; float far; vec3 light; }}; flat FLOW Fog fog; {values} varying vec4 c;"
        );
        let vertex = format!(
            "{outputs} void main(){{ gl_Position = ftransform(); fog.color = gl_Color.rgb; fog.far = 1.0; fog.light = vec3(1.0); a3 = 2.0; c = gl_Color; }}"
        );
        let fragment = format!(
            "{outputs} void main(){{ gl_FragColor = vec4(fog.color * fog.far + fog.light, a3) * c; }}"
        );
        let linked = link(
            &vertex.replace("FLOW", "out"),
            &fragment.replace("FLOW", "in"),
            Kind::Fullscreen,
            Geometry::default(),
            &mut Layout::default(),
            &Scope::default(),
        )
        .unwrap();
        // Seven components and twenty values fill seven slots.
        assert!(
            linked.vertex.contains("flat out vec4 lvPack[7];"),
            "{}",
            linked.vertex
        );
        assert!(linked.fragment.contains("flat in vec4 lvPack[7];"));
        assert!(linked.fragment.contains("Fog fog;"));
    }

    #[test]
    fn terrain_stages_write_declared_images() {
        let declared = [(
            "image.voxels".to_owned(),
            "voxel_sampler red_integer r8ui unsigned_byte true false 8 8 8".to_owned(),
        )];
        let images = crate::images::Images::parse(&declared, &Default::default()).unwrap();
        let vertex = "uniform int renderStage; writeonly uniform uimage3D voxels; void main(){ gl_Position = ftransform(); if (renderStage == 8) imageStore(voxels, ivec3(1), uvec4(2u)); }";
        let build = |scope: &Scope| {
            link(
                vertex,
                "void main(){ gl_FragColor = vec4(1.0); }",
                Kind::Shadow,
                Geometry::default(),
                &mut Layout::default(),
                scope,
            )
        };
        let shadow = build(&images.scope("shadow")).unwrap();
        assert_eq!(shadow.images, [("image.voxels".into(), 40)]);
        assert!(shadow.vertex.contains("#define renderStage lvDraw.block.w"));
        assert!(shadow.vertex.contains("binding=40"));
        assert!(!shadow.fragment.contains("voxels"));
        assert!(build(&Scope::default()).is_err());
    }

    #[test]
    fn full_varyings_keep_terrain_without_fade() {
        let build = |count: usize| {
            let vertex = format!(
                "varying vec4 v[{count}]; void main(){{ gl_Position = ftransform(); v[0] = gl_Color; }}"
            );
            let fragment =
                format!("varying vec4 v[{count}]; void main(){{ gl_FragColor = v[0]; }}");
            link(
                &vertex,
                &fragment,
                Kind::Terrain,
                Geometry::default(),
                &mut Layout::default(),
                &Scope::default(),
            )
        };
        let spare = build(MAX_VARYINGS - 1).unwrap();
        assert!(spare.vertex.contains("lvSectionVisibility"));
        assert!(spare.fragment.contains("lvVisibility < 1.0"));
        let full = build(MAX_VARYINGS).unwrap();
        assert!(!full.vertex.contains("lvSectionVisibility"));
        assert!(!full.fragment.contains("lvVisibility"));
        assert!(build(MAX_VARYINGS + 1).is_err());
    }

    #[test]
    fn rejects_unsupported_resources() {
        for source in [
            "layout(rgba8) uniform image2D x; void main(){ gl_FragColor = imageLoad(x, ivec2(0)); }",
            "uniform sampler3D x; void main(){ gl_FragColor = texture3D(x, vec3(0.0)); }",
            "buffer B { float x; }; void main(){ gl_FragColor = vec4(0.0); }",
            "varying vec2 missing; void main(){ gl_FragColor = vec4(0.0); }",
            "void main(){ lvOut0 = vec4(0.0); }",
            "void main(){ }",
            "void main(){ gl_FragColor = vec4(0.0);",
        ] {
            assert!(
                link(
                    DEFAULT_VERTEX,
                    source,
                    Kind::Fullscreen,
                    Geometry::default(),
                    &mut Layout::default(),
                    &Scope::default()
                )
                .is_err(),
                "{source}"
            );
        }
    }
}
