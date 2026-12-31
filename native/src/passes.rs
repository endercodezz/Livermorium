//! Requests from the client: built-in effects and packs share one planning path.
use crate::pipeline::{self, Pass, Plan};
use crate::shaderpack::{self, Sources};
use crate::uniforms::Layout;
use std::collections::{BTreeMap, HashMap};
use std::fmt::Write;
use std::sync::Mutex;

/// Uniform state of live plans. The client releases an entry when it drops the plan.
static LAYOUTS: Mutex<Option<(i64, HashMap<i64, Layout>)>> = Mutex::new(None);

/// Not a pack option. Scales the game's display-referred color on its way into a pack.
const GAIN: &str = "SCENE_GAIN";

fn builtin(name: &str, mode: &str) -> Option<Sources> {
    if name == "RTX" {
        return Some(rtx());
    }
    let rays = mode == "true";
    let prefix = if rays { "#define VOXEL_RT\n" } else { "" };
    let grid = if rays {
        "\nimage.sunVoxels = sunGrid red_integer r32ui unsigned_int true false 96 96 96"
    } else {
        ""
    };
    let sampler = "varying vec2 texcoord; uniform sampler2D colortex0, depthtex0; uniform float strength; void main(){ vec4 c = texture2D(colortex0, texcoord);";
    let files: &[(&str, String)] = &match name {
        "Identity" => vec![("final.fsh", format!("{sampler} gl_FragColor = c; }}"))],
        "Depth" => vec![(
            "final.fsh",
            format!(
                "{sampler} float d = 1.0 - texture2D(depthtex0, texcoord).r; gl_FragColor = vec4(mix(c.rgb, vec3(pow(clamp(d, 0.0, 1.0), 0.25)), strength), c.a); }}"
            ),
        )],
        "Monochrome" => vec![(
            "final.fsh",
            format!(
                "{sampler} gl_FragColor = vec4(mix(c.rgb, vec3(dot(c.rgb, vec3(0.2126, 0.7152, 0.0722))), strength), c.a); }}"
            ),
        )],
        "Sunlight" => vec![
            (
                "deferred.fsh",
                format!(
                    "{prefix}{}",
                    include_str!("../../shaderpacks/livermorium/shaders/deferred.fsh")
                ),
            ),
            (
                "shadow.vsh",
                format!(
                    "{prefix}{}",
                    include_str!("../../shaderpacks/livermorium/shaders/shadow.vsh")
                ),
            ),
            (
                "shadow.fsh",
                include_str!("../../shaderpacks/livermorium/shaders/shadow.fsh").into(),
            ),
            (
                "shaders.properties",
                format!(
                    "{}{grid}",
                    include_str!("../../shaderpacks/livermorium/shaders/shaders.properties")
                ),
            ),
        ],
        _ => return None,
    };
    Some(
        files
            .iter()
            .map(|(k, v)| ((*k).to_owned(), v.clone()))
            .collect(),
    )
}

/// The full renderer. Its light comes from the client's ray programs, so it only runs with them.
fn rtx() -> Sources {
    macro_rules! file {
        ($name:literal) => {
            include_str!(concat!("../../shaderpacks/rtx/shaders/", $name))
        };
    }
    let mut files = Sources::new();
    let shared = [
        ("lib/common.glsl", file!("lib/common.glsl")),
        ("lib/sky.glsl", file!("lib/sky.glsl")),
        ("shaders.properties", file!("shaders.properties")),
        ("block.properties", file!("block.properties")),
    ];
    for (name, text) in shared {
        files.insert(name.into(), text.into());
    }
    let entities = (
        file!("gbuffers_entities.vsh"),
        file!("gbuffers_entities.fsh"),
    );
    let blended = (
        file!("gbuffers_textured.vsh"),
        file!("gbuffers_textured.fsh"),
    );
    let bright = (blended.0, file!("gbuffers_spidereyes.fsh"));
    let drawn = [
        ("shadow", (file!("shadow.vsh"), file!("shadow.fsh"))),
        (
            "gbuffers_terrain",
            (file!("gbuffers_terrain.vsh"), file!("gbuffers_terrain.fsh")),
        ),
        (
            "gbuffers_water",
            (file!("gbuffers_terrain.vsh"), file!("gbuffers_water.fsh")),
        ),
        ("gbuffers_entities", entities),
        ("gbuffers_block", entities),
        ("gbuffers_hand", entities),
        ("gbuffers_textured", blended),
        ("gbuffers_entities_translucent", blended),
        ("gbuffers_block_translucent", blended),
        ("gbuffers_hand_water", blended),
        ("gbuffers_spidereyes", bright),
        ("gbuffers_beaconbeam", bright),
        ("gbuffers_lightning", bright),
    ];
    let screen = [
        ("prepare", file!("prepare.fsh")),
        ("prepare1", file!("prepare1.fsh")),
        ("deferred", file!("deferred.fsh")),
        ("composite", file!("composite.fsh")),
        ("composite1", file!("composite1.fsh")),
        ("final", file!("final.fsh")),
    ];
    for (folder, define) in [("", ""), ("world-1/", "NETHER"), ("world1/", "END")] {
        let mut add = |name: String, text: &str| {
            let text = match text.split_once('\n') {
                Some((version, rest)) if !define.is_empty() => {
                    format!("{version}\n#define {define}\n{rest}")
                }
                _ => text.to_owned(),
            };
            files.insert(format!("{folder}{name}"), text);
        };
        for (name, (vertex, fragment)) in drawn {
            add(format!("{name}.vsh"), vertex);
            add(format!("{name}.fsh"), fragment);
        }
        for (name, fragment) in screen {
            add(format!("{name}.fsh"), fragment);
        }
    }
    files
}

/// "name", "zip:path" or "options:path", then unit-separated dimension and key=value settings.
pub fn plan(request: &str) -> Result<String, String> {
    if request == "schema" {
        return Ok(crate::uniforms::schema());
    }
    if let Some(path) = request.strip_prefix("options:") {
        let files = shaderpack::load(path)?;
        let mut lines: Vec<_> = pipeline::options(&files)
            .into_iter()
            .take(1024)
            .map(|(name, (default, values))| format!("{name} {default} {}", values.join(" ")))
            .collect();
        lines.insert(0, format!("{GAIN} 1.0 0.5 0.75 1.0 1.25 1.5"));
        let profiles = pipeline::profiles(&files);
        if !profiles.is_empty() {
            lines.insert(0, format!("PROFILE none none {}", profiles.join(" ")));
        }
        lines.extend(pipeline::screens(&files, &lines));
        return Ok(lines.join("\n"));
    }
    let mut parts = request.split('\x1f');
    let source = parts.next().unwrap_or_default();
    let dimension = parts.next().unwrap_or("minecraft:overworld");
    let settings: BTreeMap<_, _> = parts.filter_map(|s| s.split_once('=')).collect();
    let files = match source.strip_prefix("zip:") {
        Some(path) => shaderpack::load(path)?,
        None => builtin(source, settings.get("@rays").copied().unwrap_or_default())
            .ok_or("Unknown effect")?,
    };
    let plan = pipeline::plan(&files, dimension, &settings)?;
    let gain = match settings.get(GAIN).and_then(|v| v.parse::<f32>().ok()) {
        Some(value) if (0.05..=4.0).contains(&value) => value,
        _ => 1.0,
    };
    let mut guard = LAYOUTS.lock().map_err(|_| "Layout lock")?;
    let (next, layouts) = guard.get_or_insert_with(Default::default);
    if layouts.len() >= 16 {
        return Err("Too many live plans".into());
    }
    *next += 1;
    let text = serialize(&plan, *next, gain);
    layouts.insert(*next, plan.layout);
    Ok(text)
}

pub fn uniforms(id: i64, values: &[f32]) -> Result<Vec<u8>, String> {
    let mut guard = LAYOUTS.lock().map_err(|_| "Layout lock")?;
    guard
        .as_mut()
        .and_then(|(_, layouts)| layouts.get_mut(&id))
        .ok_or("Unknown plan")?
        .write(values)
}

/// Drop one plan, or every plan for a negative id.
pub fn release(id: i64) {
    if let Ok(mut guard) = LAYOUTS.lock()
        && let Some((_, layouts)) = guard.as_mut()
    {
        if id < 0 {
            layouts.clear();
        } else {
            layouts.remove(&id);
        }
    }
}

fn quote(text: &str) -> String {
    let mut out = String::with_capacity(text.len() + 2);
    out.push('"');
    for c in text.chars() {
        match c {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            // Modified UTF-8 and JSON both dislike raw control characters.
            c if c.is_control() => {
                let _ = write!(out, "\\u{:04x}", c as u32);
            }
            c => out.push(c),
        }
    }
    out.push('"');
    out
}

fn list<T>(items: impl IntoIterator<Item = T>, text: impl Fn(T) -> String) -> String {
    let items: Vec<_> = items.into_iter().map(text).collect();
    format!("[{}]", items.join(","))
}

fn pass(p: &Pass) -> String {
    let dispatch = p.dispatch.as_ref().map_or_else(
        || "null".to_owned(),
        |d| {
            format!(
                r#"{{"local":{:?},"groups":{:?},"scale":{:?},"buffers":{}}}"#,
                d.local,
                d.groups,
                d.scale,
                list(&d.buffers, |(id, size)| format!(
                    r#"{{"slot":{id},"bytes":{size}}}"#
                ))
            )
        },
    );
    let bound = |v: &[(String, u32)]| {
        list(v, |(name, binding)| {
            format!(r#"{{"name":{},"binding":{binding}}}"#, quote(name))
        })
    };
    let numbers = |v: &[u8]| list(v, ToString::to_string);
    format!(
        r#"{{"dispatch":{dispatch},"name":{},"vertex":{},"geometry":{},"storage":{},"fragment":{},"samplers":{},"images":{},"targets":{},"mipmaps":{},"flips":{},"blend":{}}}"#,
        quote(&p.name),
        quote(&p.vertex),
        quote(&p.geometry),
        list(&p.storage, |(id, size)| format!(
            r#"{{"slot":{id},"bytes":{size}}}"#
        )),
        quote(&p.fragment),
        bound(&p.samplers),
        bound(&p.images),
        numbers(&p.targets),
        numbers(&p.mipmaps),
        numbers(&p.flips),
        list(&p.blend, |b| quote(b)),
    )
}

fn serialize(plan: &Plan, id: i64, gain: f32) -> String {
    let shadow = plan.shadow.as_ref().map_or("null".into(), |s| {
        format!(
            r#"{{"pass":{},"size":{},"distance":{}}}"#,
            pass(&s.pass),
            s.size,
            s.distance
        )
    });
    let optional = |p: &Option<Pass>| p.as_ref().map_or("null".into(), pass);
    format!(
        r#"{{"id":{id},"gain":{gain},"shadow":{shadow},"terrain":{},"water":{},"skyBasic":{},"skyTextured":{},"features":{},"caster":{},"casts":{},"entities":{},"hidden":{},"blocks":{},"items":{},"passes":{},"buffers":{},"textures":{},"images":{},"noise":{},"sunRotation":{},"notes":{}}}"#,
        optional(&plan.terrain),
        optional(&plan.water),
        optional(&plan.sky_basic),
        optional(&plan.sky_textured),
        list(&plan.features, |f| format!(
            r#"{{"uses":{},"pass":{}}}"#,
            list(&f.uses, |u| quote(u)),
            pass(&f.pass)
        )),
        optional(&plan.caster),
        list(&plan.casts, |c| quote(c)),
        list(&plan.entities, |(name, id)| {
            format!(r#"{{"id":{id},"name":{}}}"#, quote(name))
        }),
        list(&plan.hidden, |h| quote(h)),
        list(&plan.blocks, |b| format!(
            r#"{{"id":{},"name":{},"states":{}}}"#,
            b.id,
            quote(&b.name),
            list(&b.states, |(k, v)| quote(&format!("{k}={v}")))
        )),
        plan.items.as_ref().map_or_else(
            || "null".into(),
            |items| list(items, |(name, id)| {
                format!(r#"{{"id":{id},"name":{}}}"#, quote(name))
            })
        ),
        list(&plan.passes, pass),
        list(&plan.buffers, |(index, b)| format!(
            r#"{{"index":{index},"format":{},"width":{},"height":{},"scale":{:?},"clear":{}}}"#,
            quote(&b.format),
            b.extent[0],
            b.extent[1],
            b.scale,
            b.clear
        )),
        list(&plan.textures, |t| {
            let volume = t.volume.as_ref();
            let ([w, h, d], format) = volume.map_or(([0; 3], ""), |v| (v.size, v.format));
            let clamp = volume.is_some_and(|v| v.clamp);
            let blur = volume.is_none_or(|v| v.blur);
            format!(
                r#"{{"resource":{},"prefix":{},"path":{},"width":{w},"height":{h},"depth":{d},"format":{},"clamp":{clamp},"blur":{blur}}}"#,
                quote(&t.resource),
                quote(&t.prefix),
                quote(&t.path),
                quote(format)
            )
        }),
        list(&plan.images, |i| {
            let [w, h, d] = i.size;
            format!(
                r#"{{"name":{},"width":{w},"height":{h},"depth":{d},"format":{},"clear":{}}}"#,
                quote(&i.resource()),
                quote(i.format),
                i.clear
            )
        }),
        plan.noise,
        plan.sun_rotation,
        list(&plan.notes, |n| quote(n)),
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn builtins_share_the_pack_path() {
        for name in ["Identity", "Depth", "Monochrome", "Sunlight"] {
            let text = plan(name).unwrap();
            assert_eq!(text.contains(r#""shadow":null"#), name != "Sunlight");
            assert!(text.contains(r#""notes":[]"#), "{text}");
        }
        let traced = plan("Sunlight\x1fminecraft:overworld\x1f@rays=true").unwrap();
        assert!(
            traced.contains("imageAtomicOr") && traced.contains("sunGrid"),
            "{traced}"
        );
        assert!(!plan("Sunlight").unwrap().contains("sunVoxels"));
    }

    #[test]
    fn the_ray_traced_effect_plans_every_dimension() {
        for (world, passes) in [("overworld", 6), ("the_nether", 6), ("the_end", 6)] {
            let text = plan(&format!("RTX\x1fminecraft:{world}")).unwrap();
            let id = text[6..].split(',').next().unwrap().parse().unwrap();
            release(id);
            let notes = &text[text.rfind("\"notes\":").unwrap()..];
            assert_eq!(notes, "\"notes\":[]}", "{world}");
            assert_eq!(
                text.matches("\"dispatch\":null,\"name\":\"prepare").count(),
                2
            );
            assert!(!text.contains("\"terrain\":null") && !text.contains("\"water\":null"));
            assert!(text.matches("RGBA16_FLOAT").count() >= passes);
        }
    }
}
