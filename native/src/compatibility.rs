//! Restricted fullscreen pack dialect. Reject unknown stages and directives before shaderc.
use crate::shaderpack::{Sources, expand};
use std::collections::{BTreeMap, BTreeSet};

type Result<T> = std::result::Result<T, String>;

// Numeric option lists use the conventional "#define NAME value // [a b c]" form.
fn option(line: &str) -> Option<(&str, &str, Vec<&str>)> {
    let (decl, comment) = line.split_once("//")?;
    let words = decl.split_whitespace().collect::<Vec<_>>();
    let ["#define", name, default] = words.as_slice() else {
        return None;
    };
    let values = comment
        .trim()
        .strip_prefix('[')?
        .split_once(']')?
        .0
        .split_whitespace()
        .collect::<Vec<_>>();
    if !identifier(name)
        || !values.contains(default)
        || !(2..=20).contains(&values.len())
        || !values
            .iter()
            .all(|v| v.len() <= 16 && v.parse::<f32>().is_ok_and(f32::is_finite))
    {
        return None;
    }
    Some((*name, *default, values))
}

pub fn options(files: &Sources) -> Result<String> {
    let mut found = BTreeMap::new();
    for (path, text) in files {
        if !path.ends_with(".glsl") && !path.ends_with(".fsh") {
            continue;
        }
        for (name, default, values) in text
            .lines()
            .filter(|s| s.len() < 1024 && s.contains("#define"))
            .filter_map(option)
        {
            found
                .entry(name)
                .or_insert_with(|| format!("{name} {default} {}", values.join(" ")));
            if found.len() > 128 {
                return Err("Too many pack options".into());
            }
        }
    }
    Ok(found.into_values().collect::<Vec<_>>().join("\n"))
}

pub fn programs(files: &Sources, settings: &BTreeMap<&str, &str>) -> Result<Vec<(String, String)>> {
    let props: BTreeMap<_, _> = files
        .get("shaders.properties")
        .into_iter()
        .flat_map(|s| s.lines())
        .map(str::trim)
        .filter(|s| !s.starts_with(['#', '!']))
        .filter_map(|s| s.split_once('='))
        .map(|(k, v)| (k.trim(), v.trim()))
        .collect();
    let mut passes = BTreeMap::new();
    for key in files.keys() {
        if key.starts_with("lib/") {
            continue;
        }
        if key.starts_with("world") && key.contains('/') {
            return Err("Dimension-specific programs require a world pipeline".into());
        }
        if key.ends_with(".gsh") || key.ends_with(".csh") {
            return Err(format!("Unsupported stage {key}"));
        }
        let Some(stem) = key.strip_suffix(".fsh") else {
            continue;
        };
        if stem.contains('/') {
            continue;
        }
        if props.get(format!("program.{stem}.enabled").as_str()) == Some(&"false") {
            continue;
        }
        let rank = if stem == "final" {
            200
        } else if let Some(s) = stem
            .strip_prefix("deferred")
            .or_else(|| stem.strip_prefix("composite"))
        {
            let base = if stem.starts_with("deferred") { 0 } else { 100 };
            if s.is_empty() {
                base
            } else {
                base + s
                    .parse::<u8>()
                    .ok()
                    .filter(|v| (1..=99).contains(v))
                    .ok_or("Invalid composite suffix")?
            }
        } else {
            return Err(format!("Unsupported world program {stem}"));
        };
        if passes.insert(rank, stem).is_some() {
            return Err("Duplicate program number".into());
        }
    }
    if passes.is_empty() || passes.len() > 8 {
        return Err("Expected 1-8 fullscreen passes".into());
    }
    let mut steps = 1024;
    let mut programs = Vec::new();
    for stem in passes.into_values() {
        if let Some(vertex) = files.get(&format!("{stem}.vsh")) {
            let code = vertex
                .lines()
                .map(|l| l.split("//").next().unwrap().trim())
                .filter(|l| !l.starts_with("#version"))
                .flat_map(str::split_whitespace)
                .collect::<String>();
            if !matches!(
                code.as_str(),
                "varyingvec2texcoord;voidmain(){gl_Position=ftransform();texcoord=gl_MultiTexCoord0.xy;}"
                    | "varyingvec2texcoord;voidmain(){texcoord=gl_MultiTexCoord0.xy;gl_Position=ftransform();}"
                    | "voidmain(){gl_Position=ftransform();}"
            ) {
                return Err(format!("Custom vertex transform in {stem}"));
            }
        }
        let mut text = String::new();
        expand(
            files,
            &format!("{stem}.fsh"),
            &mut vec![],
            &mut text,
            &mut steps,
            None,
        )?;
        if text.len() > 65536 {
            return Err("Program exceeds 64 KiB".into());
        }
        programs.push((
            stem.to_string(),
            translate(&text, settings).map_err(|e| format!("{stem}: {e}"))?,
        ));
    }
    Ok(programs)
}

fn identifier(s: &str) -> bool {
    s.len() <= 64
        && s.starts_with(|c: char| c.is_ascii_alphabetic() || c == '_')
        && s.chars().all(|c| c.is_ascii_alphanumeric() || c == '_')
}

fn translate(source: &str, settings: &BTreeMap<&str, &str>) -> Result<String> {
    let mut macros = BTreeMap::new();
    let mut branches = Vec::new();
    let mut active = true;
    let mut code = String::new();
    for line in source.lines() {
        let option = if line.contains("#define") {
            option(line)
        } else {
            None
        };
        let line = line.split("//").next().unwrap().trim();
        if line.is_empty() {
            continue;
        }
        if let Some(directive) = line.strip_prefix('#') {
            let args = directive.split_whitespace().collect::<Vec<_>>();
            match args.as_slice() {
                ["ifdef" | "ifndef", name] => {
                    if branches.len() == 16 {
                        return Err("Too many nested conditions".into());
                    }
                    branches.push((active, false));
                    active &= macros.contains_key(name) == (args[0] == "ifdef");
                }
                ["else"] => {
                    let (parent, seen) = branches.last_mut().ok_or("Unmatched else")?;
                    if *seen {
                        return Err("Repeated else".into());
                    }
                    *seen = true;
                    active = *parent && !active;
                }
                ["endif"] => active = branches.pop().ok_or("Unmatched endif")?.0,
                ["version", ..] => (),
                ["define", name, value]
                    if identifier(name) && value.parse::<f32>().is_ok_and(f32::is_finite) =>
                {
                    if active {
                        let chosen = option
                            .and_then(|(_, _, values)| {
                                let requested = settings.get(name)?;
                                values.into_iter().find(|v| v == requested)
                            })
                            .unwrap_or(value);
                        macros.insert(*name, chosen);
                    }
                }
                ["define", name] if identifier(name) => {
                    if active {
                        macros.insert(*name, "1");
                    }
                }
                _ => {
                    return Err(format!(
                        "Unsupported directive {}",
                        line.chars().take(64).collect::<String>()
                    ));
                }
            }
        } else if active {
            code.push_str(line);
            code.push('\n');
        }
    }
    if !branches.is_empty() {
        return Err("Unclosed conditional".into());
    }
    let (decl, body) = code.split_once("void main").ok_or("Expected void main")?;
    let mut output = "gl_FragColor";
    for d in decl.split(';').map(str::trim).filter(|s| !s.is_empty()) {
        let words = d.split_whitespace().collect::<Vec<_>>();
        match words.as_slice() {
            [
                "uniform",
                "sampler2D",
                "colortex0" | "depthtex0" | "gcolor" | "shadowtex0",
            ]
            | [
                "uniform",
                "float",
                "viewWidth" | "viewHeight" | "frameTimeCounter" | "strength",
            ]
            | ["in" | "varying", "vec2", "texcoord"] => (),
            ["out", "vec4", name] if identifier(name) => output = name,
            _ => {
                return Err(format!(
                    "Unsupported declaration {}",
                    d.chars().take(64).collect::<String>()
                ));
            }
        }
    }
    let (args, body) = body.split_once('{').ok_or("Missing main body")?;
    if !matches!(args.trim(), "()" | "(void)") {
        return Err("Invalid main".into());
    }
    let body = body
        .trim()
        .strip_suffix('}')
        .ok_or("Missing closing brace")?
        .replace("gl_FragData[0]", "gl_FragColor");
    // Straight-line scalar/vector expressions only. No arbitrary control flow,
    // functions, resource declarations, array indices or compiler directives.
    let mut result = String::from("void main(){\n");
    let mut variables = BTreeSet::new();
    let mut writes = false;
    let mut samples = 0;
    let mut tokens = 0;
    let mut depth = 0u32;
    let mut previous = "";
    let mut input = body.trim();
    while !input.is_empty() {
        tokens += 1;
        if tokens > 1024 {
            return Err("Expression budget exceeded".into());
        }
        let n = input
            .bytes()
            .take_while(|b| b.is_ascii_alphanumeric() || *b == b'_')
            .count();
        let token = input.get(..n.max(1)).ok_or("Non-ASCII shader token")?;
        input = input[n.max(1)..].trim_start();
        let word = match token {
            "while" | "do" | "for" | "discard" | "return" | "if" | "switch" => {
                return Err("Control flow is unsupported".into());
            }
            "(" => {
                depth += 1;
                if depth > 32 {
                    return Err("Expression too deep".into());
                }
                token
            }
            ")" => {
                depth = depth.checked_sub(1).ok_or("Invalid parentheses")?;
                token
            }
            "=" | ";" | "," | "." | "+" | "-" | "*" | "/" | "vec2" | "vec3" | "vec4" | "float"
            | "int" | "ivec2" | "texcoord" | "colortex0" | "depthtex0" | "strength"
            | "shadowtex0" | "lvShadow" | "frameTimeCounter" | "viewWidth" | "viewHeight"
            | "mix" | "clamp" | "dot" | "min" | "max" | "abs" | "sin" | "cos" | "pow" | "sqrt"
            | "smoothstep" | "length" | "normalize" | "floor" | "fract" => token,
            "gcolor" => "colortex0",
            "texture2D" | "texture" | "texelFetch" => {
                samples += 1;
                if samples > 16 {
                    return Err("Too many texture samples".into());
                }
                if token == "texture2D" {
                    "texture"
                } else {
                    token
                }
            }
            _ if token == output => {
                writes |= input.starts_with('=');
                "fragColor"
            }
            _ if previous == "."
                && token.len() <= 4
                && token.chars().all(|c| "xyzwrgba".contains(c)) =>
            {
                token
            }
            _ if token.bytes().all(|b| b.is_ascii_digit()) => token,
            _ if macros.contains_key(token) => macros[token],
            _ if identifier(token)
                && matches!(
                    previous,
                    "float" | "int" | "vec2" | "vec3" | "vec4" | "ivec2"
                ) =>
            {
                variables.insert(token);
                token
            }
            _ if variables.contains(token) => token,
            _ => {
                return Err(format!(
                    "Unsupported GLSL token {}",
                    token.chars().take(64).collect::<String>()
                ));
            }
        };
        if token != "." && previous != "." {
            result.push(' ');
        }
        result.push_str(word);
        previous = token;
    }
    if !writes || depth != 0 {
        return Err("Expected a balanced color assignment".into());
    }
    result.push_str("\n}");
    Ok(result)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn rejects_unbounded_work() {
        for token in [
            "while(true)",
            "for(;;)",
            "discard",
            "imageStore(x)",
            "#extension",
        ] {
            assert!(
                translate(
                    &format!("void main(){{{token};gl_FragColor=vec4(0.0);}}"),
                    &BTreeMap::new()
                )
                .is_err()
            );
        }
    }
    #[test]
    fn legacy_program() {
        let s=translate("#version 120\nuniform sampler2D gcolor;\n#define TEST 0.5\n#ifdef TEST\nvoid main(){gl_FragColor=texture2D(gcolor,texcoord)*TEST;}\n#else\ninvalid\n#endif",&BTreeMap::new()).unwrap();
        assert!(s.contains("fragColor = texture ( colortex0 , texcoord ) * 0.5"));
    }
}
