//! Reads one stage of a pack: translates old names and collects every declaration.
use super::{MAX_VARYINGS, Result, resource, snippets::FOG};
use crate::images::{self, Scope};
use crate::preprocess::{check_depth, identifier, tokenize};
use std::collections::{BTreeMap, HashMap};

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

pub(super) struct Varying {
    pub(super) qualifiers: String,
    pub(super) kind: String,
    pub(super) array: String,
    pub(super) slots: usize,
    /// Every float of a structure, as a path from the variable. Empty for plain types.
    pub(super) parts: Vec<String>,
}

pub(super) struct StorageImage {
    pub(super) name: String,
    pub(super) kind: String,
    pub(super) memory: Vec<String>,
    pub(super) format: Option<String>,
}

#[derive(Default)]
pub(super) struct Stage {
    pub(super) buffers: BTreeMap<u32, u32>,
    pub(super) body: String,
    pub(super) uniforms: Vec<(String, String)>,
    /// Name, resource and type.
    pub(super) samplers: Vec<(String, String, String)>,
    /// Name, type, memory qualifiers and format of images the pack writes.
    pub(super) images: Vec<StorageImage>,
    pub(super) varyings: BTreeMap<String, Varying>,
    pub(super) inputs: BTreeMap<String, Varying>,
    pub(super) max_vertices: usize,
    pub(super) triangles: bool,
    /// Name, type and explicit location.
    pub(super) outputs: Vec<(String, String, Option<usize>)>,
    pub(super) fragments: usize,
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
pub(super) fn floats(kind: &str) -> Vec<String> {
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

pub(super) fn parse(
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
