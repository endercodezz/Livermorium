use crate::core::Graph;
use std::collections::BTreeMap;

const HEADER: &str = r#"#version 450
layout(binding=0) uniform sampler2D colortex0;
layout(binding=1) uniform sampler2D depthtex0;
layout(push_constant) uniform Frame { vec4 data; } frame;
layout(location=0) out vec4 fragColor;
#define viewWidth frame.data.x
#define viewHeight frame.data.y
#define frameTimeCounter frame.data.z
#define strength frame.data.w
#define texcoord (gl_FragCoord.xy / frame.data.xy)
"#;

pub fn plan(source: &str) -> Result<String, String> {
    if let Some(path) = source.strip_prefix("zip:") {
        return schedule(crate::compatibility::programs(&crate::shaderpack::load(
            path,
        )?)?);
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
    let mut prev = None;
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
        .map(|(i, name)| format!("{name}\n{}\n{HEADER}{}", i % 2, sources[&name]))
        .collect::<Vec<_>>()
        .join("\x1e"))
}
