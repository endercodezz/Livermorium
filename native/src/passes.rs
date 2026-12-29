use crate::core::Graph;
use std::collections::BTreeMap;

const HEADER: &str = r#"#version 450
layout(binding=0) uniform sampler2D colortex0;
layout(binding=1) uniform sampler2D depthtex0;
layout(push_constant) uniform Frame { vec4 data; mat4 inverseViewProjection; vec4 sun; } frame;
layout(location=0) out vec4 fragColor;
#define viewWidth frame.data.x
#define viewHeight frame.data.y
#define frameTimeCounter frame.data.z
#define strength frame.data.w
#define texcoord (gl_FragCoord.xy / frame.data.xy)
"#;

pub fn plan(source: &str) -> Result<String, String> {
    if source == "Sunlight" {
        return schedule(vec![(
            "deferred".into(),
            include_str!("../glsl/deferred.fsh").into(),
        )]);
    }
    if let Some(path) = source.strip_prefix("options:") {
        return crate::compatibility::options(&crate::shaderpack::load(path)?);
    }
    if let Some(request) = source.strip_prefix("zip:") {
        let mut parts = request.split('\x1f');
        let path = parts.next().unwrap();
        let settings = parts.filter_map(|s| s.split_once('=')).collect();
        return schedule(crate::compatibility::programs(
            &crate::shaderpack::load(path)?,
            &settings,
        )?);
    }
    let body = match source {
        "Identity" => "fragColor = texelFetch(colortex0, ivec2(gl_FragCoord.xy), 0);",
        "Depth" => {
            "vec4 c=texture(colortex0,texcoord); float d=texture(depthtex0,texcoord).r;
            fragColor=vec4(mix(c.rgb,vec3(pow(clamp(d,0.0,1.0),0.25)),strength),c.a);"
        }
        "Monochrome" => {
            "vec4 c=texture(colortex0,texcoord); fragColor=vec4(mix(c.rgb,vec3(dot(c.rgb,vec3(0.2126,0.7152,0.0722))),strength),c.a);"
        }
        _ => return Err("Unknown effect".into()),
    };
    schedule(vec![("final".into(), format!("void main(){{{body}}}"))])
}

// JNI protocol: one record per draw. Target indices alternate to avoid feedback.
// The last result is copied only after all render passes have succeeded.
fn schedule(programs: Vec<(String, String)>) -> Result<String, String> {
    let mut graph = Graph::default();
    let mut sources = BTreeMap::new();
    let shadow = programs
        .iter()
        .any(|(_, body)| body.contains("lvShadow") || body.contains("shadowtex0"));
    let mut prev = None;
    if shadow {
        graph.0.insert("shadow".into(), Default::default());
        prev = Some("shadow".to_owned());
    }
    for (name, body) in programs {
        if body.contains('\x1e') || sources.insert(name.clone(), body).is_some() {
            return Err("Invalid pass".into());
        }
        graph.0.insert(name.clone(), prev.into_iter().collect());
        prev = Some(name);
    }
    Ok(graph
        .schedule()?
        .into_iter()
        .enumerate()
        .map(|(i, name)| {
            let light = include_str!("../glsl/light.glsl");
            if name == "shadow" {
                let vertex_header = HEADER
                    .replace("layout(location=0) out vec4 fragColor;", "")
                    .replace("layout(binding=0) uniform sampler2D colortex0;", "");
                return format!(
                    "shadow\n-1\n{vertex_header}{light}\n{}",
                    include_str!("../glsl/shadow.vert")
                );
            }
            let extra = if shadow {
                format!("{light}\n{}\n", include_str!("../glsl/visibility.glsl"))
            } else {
                String::new()
            };
            format!(
                "{name}\n{}\n{HEADER}{extra}{}",
                (i - usize::from(shadow)) % 2,
                sources[&name]
            )
        })
        .collect::<Vec<_>>()
        .join("\x1e"))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::shaderpack::Sources;

    #[test]
    fn deferred_precedes_composite_and_reuses_targets() {
        let files: Sources = [
            "final",
            "deferred",
            "composite2",
            "composite10",
            "composite",
            "deferred1",
        ]
        .into_iter()
        .map(|stem| {
            (
                format!("{stem}.fsh"),
                "void main(){gl_FragColor=texture2D(colortex0,texcoord);}".to_owned(),
            )
        })
        .collect();
        let plan =
            schedule(crate::compatibility::programs(&files, &BTreeMap::new()).unwrap()).unwrap();
        let draws: Vec<_> = plan
            .split('\x1e')
            .map(|record| {
                let mut fields = record.lines();
                (fields.next().unwrap(), fields.next().unwrap())
            })
            .collect();
        assert_eq!(
            draws,
            [
                ("deferred", "0"),
                ("deferred1", "1"),
                ("composite", "0"),
                ("composite2", "1"),
                ("composite10", "0"),
                ("final", "1")
            ]
        );
    }

    #[test]
    fn rejects_world_programs_and_empty_chains() {
        for file in [
            "gbuffers_water.fsh",
            "world0/final.fsh",
            "shadow.fsh",
            "final.csh",
            "readme.glsl",
        ] {
            let files =
                Sources::from([(file.into(), "void main(){gl_FragColor=vec4(1.0);}".into())]);
            assert!(crate::compatibility::programs(&files, &BTreeMap::new()).is_err());
        }
    }
}
