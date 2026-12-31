//! Joins the stages of a program: resources, values between the stages and depth.
use super::{
    Geometry, Kind, Linked, MAX_SAMPLERS, MAX_TOKENS, MAX_VARYINGS, Result, SAMPLER_BINDING,
    UNIFORM_BINDING,
    parse::{Stage, Varying, floats, parse},
    snippets::*,
};
use crate::images::{self, Scope};
use crate::uniforms::Layout;
use std::collections::BTreeMap;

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

/// Everything both stages can bind, with the bindings given out so far.
struct Resources<'a, 'b> {
    layout: &'a mut Layout,
    scope: &'a Scope<'b>,
    samplers: Vec<(String, u32)>,
    images: Vec<(String, u32)>,
    storage: BTreeMap<u32, u32>,
}

impl Resources<'_, '_> {
    /// Declarations of one stage. "own" are uniforms the generated code reads.
    fn declare(&mut self, stage: &Stage, own: &[(&str, &str)]) -> Result<String> {
        self.storage
            .extend(stage.buffers.iter().map(|(&slot, &bytes)| (slot, bytes)));
        if self.storage.len() > 4 {
            return Err("Too many self.storage buffers".into());
        }
        let mut text = String::new();
        // Members keep their pack names in global scope, so parameters and locals may shadow them.
        let mut members: BTreeMap<usize, String> = BTreeMap::new();
        let pack = stage.uniforms.iter().map(|(n, k)| (n.as_str(), k.as_str()));
        for (name, kind) in own.iter().copied().chain(pack) {
            let offset = self.layout.declare(name, kind)?;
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
            let binding = match self.samplers.iter().find(|(s, _)| s == source) {
                Some((_, binding)) => *binding,
                None => {
                    let binding = SAMPLER_BINDING + self.samplers.len() as u32;
                    if self.samplers.len() == MAX_SAMPLERS {
                        return Err("Too many samplers".into());
                    }
                    self.samplers.push((source.clone(), binding));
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
            let next = images::BINDING + self.images.len() as u32;
            let memory: Vec<_> = image.memory.iter().map(String::as_str).collect();
            let declare = |binding| {
                let format = image.format.as_deref();
                self.scope
                    .image(&image.name, &image.kind, &memory, format, binding)
            };
            let (source, mut code) = declare(next)?;
            if let Some((_, binding)) = self.images.iter().find(|(s, _)| *s == source) {
                code = declare(*binding)?.1;
            } else if self.images.len() == images::MAX_BOUND {
                return Err("Too many self.storage images".into());
            } else {
                self.images.push((source, next));
            }
            text.push_str(&code);
        }
        Ok(text + &aliases)
    }
}

/// Values the vertex stage passes on, as declarations of both stages.
struct Passed {
    outs: String,
    ins: String,
    /// Statements that move flat values into shared slots and back.
    pack: String,
    unpack: String,
    packed: usize,
    location: usize,
}

fn pass_values(vs: &Stage, fs: &Stage) -> Result<Passed> {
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
    Ok(Passed {
        outs,
        ins,
        pack,
        unpack,
        packed,
        location,
    })
}

/// Declared outputs, how many there are and the one the alpha test reads.
fn outputs(fs: &mut Stage) -> Result<(String, usize, Option<String>)> {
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
    Ok((results, outputs, first))
}

/// Loads a vertex into the names legacy shaders read.
fn input(kind: Kind, geometry: Geometry) -> String {
    match kind {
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
            let view = if kind.camera() { "gbuffer" } else { "shadow" };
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
    }
}

/// Converts the pack's clip depth to what the target of this kind stores.
fn clip_depth(kind: Kind) -> &'static str {
    // The camera pass shares the game's reversed depth target, so rebuild its exact depth.
    match kind {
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
    }
}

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

    let mut resources = Resources {
        layout,
        scope,
        samplers: Vec::new(),
        images: Vec::new(),
        storage: BTreeMap::new(),
    };
    // These share the game's reversed depth target.
    let world = kind.camera() || kind == Kind::Sky;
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
    let vertex_resources = resources.declare(&vs, own)?;
    if kind == Kind::Water {
        fs.samplers
            .push(("lvWaterMask".into(), "watermask".into(), "sampler2D".into()));
    }
    let fragment_resources = resources.declare(&fs, if world { DEPTH_TERMS } else { &[] })?;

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
        geometry_resources = resources.declare(g, &[])?;
        vs.varyings = std::mem::take(&mut g.varyings);
    }
    let Passed {
        mut outs,
        mut ins,
        pack,
        unpack,
        packed,
        mut location,
    } = pass_values(&vs, &fs)?;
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

    let (results, outputs, first) = outputs(&mut fs)?;
    if outputs == 0 && (kind != Kind::Fullscreen || resources.images.is_empty()) {
        return Err("No fragment outputs".into());
    }

    let assign: String = vs
        .outputs
        .iter()
        .map(|(name, kind, _)| format!("{name} = {kind}(lv_{name}); "))
        .collect();
    let input = input(kind, geometry);
    let clip = clip_depth(kind);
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
        storage: resources.storage.into_iter().collect(),
        vertex,
        fragment,
        samplers: resources.samplers,
        images: resources.images,
        outputs,
    })
}
