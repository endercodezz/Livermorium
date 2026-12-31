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
    match name {
        "Livermorium" => return Some(livermorium()),
        "RTX" => return Some(rtx()),
        _ => {}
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
                    include_str!("../../shaderpacks/sunlight/shaders/deferred.fsh")
                ),
            ),
            (
                "shadow.vsh",
                format!(
                    "{prefix}{}",
                    include_str!("../../shaderpacks/sunlight/shaders/shadow.vsh")
                ),
            ),
            (
                "shadow.fsh",
                include_str!("../../shaderpacks/sunlight/shaders/shadow.fsh").into(),
            ),
            (
                "shaders.properties",
                format!(
                    "{}{grid}",
                    include_str!("../../shaderpacks/sunlight/shaders/shaders.properties")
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

/// Vertex and fragment program of everything with geometry.
type Drawn<'a> = &'a [(&'a str, (&'a str, &'a str))];

/// Writes each program for the overworld and, with a define, for the other two dimensions.
fn worlds(files: &mut Sources, drawn: Drawn, screen: &[(&str, &str)]) {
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
        for (name, text) in screen {
            add((*name).into(), text);
        }
    }
}

fn table(files: &[(&str, &str)]) -> Sources {
    files
        .iter()
        .map(|(name, text)| ((*name).into(), (*text).into()))
        .collect()
}

macro_rules! own {
    ($name:literal) => {
        include_str!(concat!("../../shaderpacks/livermorium/shaders/", $name))
    };
}

/// The reference pack. It needs no ray tracing.
fn livermorium() -> Sources {
    let mut files = table(&[
        ("lib/clouds.glsl", own!("lib/clouds.glsl")),
        ("lib/common.glsl", own!("lib/common.glsl")),
        ("lib/lamps.glsl", own!("lib/lamps.glsl")),
        ("lib/night.glsl", own!("lib/night.glsl")),
        ("lib/reflect.glsl", own!("lib/reflect.glsl")),
        ("lib/settings.glsl", own!("lib/settings.glsl")),
        ("lib/shadow.glsl", own!("lib/shadow.glsl")),
        ("lib/sky.glsl", own!("lib/sky.glsl")),
        ("lib/wind.glsl", own!("lib/wind.glsl")),
        ("shaders.properties", own!("shaders.properties")),
        ("block.properties", own!("block.properties")),
    ]);
    let terrain = own!("gbuffers_terrain.vsh");
    let entities = (own!("gbuffers_entities.vsh"), own!("gbuffers_entities.fsh"));
    let blended = (own!("gbuffers_textured.vsh"), own!("gbuffers_textured.fsh"));
    let bright = (blended.0, own!("gbuffers_spidereyes.fsh"));
    let weather = (blended.0, own!("gbuffers_weather.fsh"));
    let drawn = [
        ("shadow", (own!("shadow.vsh"), own!("shadow.fsh"))),
        ("gbuffers_terrain", (terrain, own!("gbuffers_terrain.fsh"))),
        ("gbuffers_water", (terrain, own!("gbuffers_water.fsh"))),
        ("gbuffers_entities", entities),
        ("gbuffers_block", entities),
        ("gbuffers_hand", entities),
        ("gbuffers_textured", blended),
        ("gbuffers_weather", weather),
        ("gbuffers_entities_translucent", blended),
        ("gbuffers_block_translucent", blended),
        ("gbuffers_hand_water", blended),
        ("gbuffers_spidereyes", bright),
        ("gbuffers_beaconbeam", bright),
        ("gbuffers_lightning", bright),
    ];
    let screen = [
        ("shadowcomp.csh", own!("shadowcomp.csh")),
        ("prepare.fsh", own!("prepare.fsh")),
        ("prepare1.fsh", own!("prepare1.fsh")),
        ("deferred.fsh", own!("deferred.fsh")),
        ("deferred1.fsh", own!("deferred1.fsh")),
        ("composite.fsh", own!("composite.fsh")),
        ("composite1.fsh", own!("composite1.fsh")),
        ("composite2.fsh", own!("composite2.fsh")),
        ("final.fsh", own!("final.fsh")),
    ];
    worlds(&mut files, &drawn, &screen);
    files
}

/// The full renderer. Its light comes from the client's ray programs, so it only runs with them.
/// It shares the sky, the clouds and the exposure of the reference pack.
fn rtx() -> Sources {
    macro_rules! file {
        ($name:literal) => {
            include_str!(concat!("../../shaderpacks/rtx/shaders/", $name))
        };
    }
    let mut files = table(&[
        ("lib/common.glsl", file!("lib/common.glsl")),
        ("lib/sky.glsl", own!("lib/sky.glsl")),
        ("lib/clouds.glsl", own!("lib/clouds.glsl")),
        ("shaders.properties", file!("shaders.properties")),
        ("block.properties", file!("block.properties")),
    ]);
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
        ("prepare.fsh", own!("prepare.fsh")),
        ("prepare1.fsh", own!("prepare1.fsh")),
        ("deferred.fsh", file!("deferred.fsh")),
        ("composite.fsh", file!("composite.fsh")),
        ("composite1.fsh", own!("composite2.fsh")),
        ("final.fsh", file!("final.fsh")),
    ];
    worlds(&mut files, &drawn, &screen);
    files
}

/// "name", "zip:path", "options:path" or "options:builtin:name", then unit-separated dimension and key=value settings.
pub fn plan(request: &str) -> Result<String, String> {
    if request == "schema" {
        return Ok(crate::uniforms::schema());
    }
    if let Some(path) = request.strip_prefix("options:") {
        let own = path.strip_prefix("builtin:");
        let files = match own {
            // The options are in the library. Defines of single programs are not choices.
            Some(name) => builtin(name, "")
                .ok_or("Unknown effect")?
                .into_iter()
                .filter(|(file, _)| file.starts_with("lib/") || file == "shaders.properties")
                .collect(),
            None => shaderpack::load(path)?,
        };
        let mut lines: Vec<_> = pipeline::options(&files)
            .into_iter()
            .take(1024)
            .map(|(name, (default, values))| format!("{name} {default} {}", values.join(" ")))
            .collect();
        if own.is_none() {
            lines.insert(0, format!("{GAIN} 1.0 0.5 0.75 1.0 1.25 1.5"));
        }
        let profiles = pipeline::profiles(&files);
        if !profiles.is_empty() {
            // The options of a built-in pack start at its HIGH profile. Nobody promises that for a ZIP.
            let first = if own.is_some() { "HIGH" } else { "none none" };
            lines.insert(0, format!("PROFILE {first} {}", profiles.join(" ")));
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

    fn planned(request: &str) -> String {
        let text = plan(request).unwrap();
        release(text[6..].split(',').next().unwrap().parse().unwrap());
        text
    }

    #[test]
    fn the_reference_pack_plans_every_dimension_and_profile() {
        for world in ["overworld", "the_nether", "the_end"] {
            for profile in ["LOW", "MEDIUM", "HIGH", "ULTRA"] {
                let text = planned(&format!(
                    "Livermorium\x1fminecraft:{world}\x1fPROFILE={profile}"
                ));
                let notes = &text[text.rfind("\"notes\":").unwrap()..];
                assert_eq!(notes, "\"notes\":[]}", "{world} {profile}");
                assert!(!text.contains("\"terrain\":null") && !text.contains("\"water\":null"));
                let lamps = !matches!(profile, "LOW" | "MEDIUM");
                assert_eq!(text.contains("lampGrid"), lamps, "{world} {profile}");
            }
        }
    }

    #[test]
    fn the_defaults_of_the_reference_pack_are_its_high_profile() {
        let shape = |request: &str| planned(request).split_once(',').unwrap().1.to_owned();
        assert_eq!(
            shape("Livermorium"),
            shape("Livermorium\x1fminecraft:overworld\x1fPROFILE=HIGH")
        );
    }

    #[test]
    fn the_reference_pack_lists_every_option_in_its_menu() {
        let options = plan("options:builtin:Livermorium").unwrap();
        assert!(options.starts_with("PROFILE HIGH LOW MEDIUM HIGH ULTRA\n"));
        assert!(!options.contains("NETHER") && !options.contains(GAIN));
        let (pages, names): (Vec<_>, Vec<_>) = options.lines().partition(|l| l.starts_with('@'));
        for name in names.iter().filter_map(|l| l.split(' ').next()) {
            let shown = pages.iter().any(|p| p.split(' ').any(|w| w == name));
            assert!(shown, "{name} is on no page of the menu");
        }
    }
}
