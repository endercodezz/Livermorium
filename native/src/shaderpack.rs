use crate::core::Graph;
use std::{
    collections::BTreeMap,
    fs::File,
    io::{Read, Seek},
    path::Path,
};
type Result<T> = std::result::Result<T, String>;
pub(crate) type Sources = BTreeMap<String, String>;

/// Bound untrusted text before it reaches a status line or log.
pub(crate) fn clip(text: &str) -> String {
    text.chars().filter(|c| !c.is_control()).take(64).collect()
}

pub fn inspect(path: &str) -> Result<String> {
    let files = load(path)?;
    let mut reports = Vec::new();
    for dir in ["", "world0/", "world-1/", "world1/"] {
        if files.keys().any(|k| {
            k.strip_prefix(dir)
                .is_some_and(|s| !s.contains('/') && s.ends_with(".fsh"))
        }) {
            let count = files
                .keys()
                .filter(|k| {
                    k.starts_with(dir) && k.ends_with(".fsh") && !k[dir.len()..].contains('/')
                })
                .count();
            let report = analyze(&files, dir)
                .unwrap_or_else(|e| format!("partial ({count} fragments): {e}"));
            reports.push(format!(
                "{} {}",
                if dir.is_empty() { "root" } else { dir },
                report
            ));
        }
    }
    if reports.is_empty() {
        return Err("No root or world fragment programs".into());
    }
    Ok(reports.join(" | "))
}

pub(crate) fn load(path: &str) -> Result<Sources> {
    let file = File::open(Path::new(path)).map_err(|e| e.to_string())?;
    if file.metadata().map_err(|e| e.to_string())?.len() > 64 << 20 {
        return Err("Archive exceeds 64 MiB".into());
    }
    read_pack(file)
}

/// Read one image named by a validated plan. Paths are relative to the shaders folder.
pub(crate) fn asset(path: &str, name: &str) -> Result<Vec<u8>> {
    let name = include_path("shaders.properties", name)?;
    let file = File::open(Path::new(path)).map_err(|e| e.to_string())?;
    if file.metadata().map_err(|e| e.to_string())?.len() > 64 << 20 {
        return Err("Archive exceeds 64 MiB".into());
    }
    let mut zip = zip::ZipArchive::new(file).map_err(|e| e.to_string())?;
    if zip.len() > 4096 {
        return Err("Too many entries".into());
    }
    for i in 0..zip.len() {
        let entry = zip.by_index(i).map_err(|e| e.to_string())?;
        let matches = entry.name().is_ok_and(|n| {
            n.split_once("shaders/")
                .is_some_and(|(p, r)| (p.is_empty() || p.ends_with('/')) && r == name)
        });
        if matches {
            let mut data = Vec::new();
            entry
                .take((16 << 20) + 1)
                .read_to_end(&mut data)
                .map_err(|e| e.to_string())?;
            if data.len() > 16 << 20 {
                return Err("Image exceeds 16 MiB".into());
            }
            return Ok(data);
        }
    }
    Err(format!("Missing image {}", clip(&name)))
}

fn read_pack(reader: impl Read + Seek) -> Result<Sources> {
    let mut zip = zip::ZipArchive::new(reader).map_err(|e| e.to_string())?;
    if zip.len() > 4096 {
        return Err("Too many entries".into());
    }
    let mut files = Sources::new();
    let mut budget = 16usize << 20;
    let mut root = None;
    for i in 0..zip.len() {
        let entry = zip.by_index(i).map_err(|e| e.to_string())?;
        if entry.is_dir() {
            continue;
        }
        let name = entry.name().map_err(|e| e.to_string())?;
        if name.len() > 512
            || name.contains(['\\', ':', '\0'])
            || name.split('/').any(|s| matches!(s, "" | "." | ".."))
        {
            return Err("Unsafe archive path".into());
        }
        let Some((prefix, relative)) = name.split_once("shaders/") else {
            continue;
        };
        if !prefix.is_empty() && !prefix.ends_with('/') {
            continue;
        }
        if root.get_or_insert_with(|| prefix.to_owned()) != prefix {
            return Err("Multiple shader roots".into());
        }
        if !matches!(
            relative.rsplit('.').next(),
            Some("vsh" | "fsh" | "gsh" | "csh" | "glsl" | "properties" | "mcmeta")
        ) {
            continue;
        }
        let key = relative.to_owned();
        let limit = budget.min(2 << 20);
        let mut data = String::new();
        entry
            .take(limit as u64 + 1)
            .read_to_string(&mut data)
            .map_err(|e| e.to_string())?;
        if data.len() > limit {
            return Err("Source budget exceeded".into());
        }
        budget -= data.len();
        if files.insert(key, data).is_some() {
            return Err("Duplicate source".into());
        }
    }
    Ok(files)
}

pub(crate) fn include_path(parent: &str, child: &str) -> Result<String> {
    let mut parts: Vec<_> = parent.split('/').collect();
    parts.pop();
    if child.starts_with('/') {
        parts.clear();
    }
    for part in child.split('/') {
        match part {
            "" | "." => (),
            ".." => {
                parts.pop().ok_or("Include escapes shader root")?;
            }
            _ => parts.push(part),
        }
    }
    Ok(parts.join("/"))
}

// Literal includes only. Conditional branches are deliberately not evaluated.
pub(crate) fn expand(
    files: &Sources,
    key: &str,
    stack: &mut Vec<String>,
    out: &mut String,
    steps: &mut usize,
    mut inventory: Option<&mut std::collections::BTreeSet<String>>,
) -> Result<()> {
    if stack.len() >= 32 || stack.iter().any(|p| p == key) {
        return Err(format!("Recursive or deep include {key}"));
    }
    // Inventory counts declarations once per file. Execution preserves repeated includes.
    if let Some(seen) = &mut inventory
        && !seen.insert(key.into())
    {
        return Ok(());
    }
    *steps = steps.checked_sub(1).ok_or("Include budget exceeded")?;
    stack.push(key.into());
    let src = files.get(key).ok_or_else(|| format!("Missing {key}"))?;
    for line in src.lines() {
        if let Some(path) = line
            .trim_start()
            .strip_prefix("#include")
            .and_then(|s| s.trim_start().strip_prefix('"'))
            .and_then(|s| s.split_once('"'))
            .map(|v| v.0)
        {
            expand(
                files,
                &include_path(key, path)?,
                stack,
                out,
                steps,
                inventory.as_deref_mut(),
            )?;
        } else {
            if out.len() + line.len() + 1 > 4 << 20 {
                return Err("Expanded source too large".into());
            }
            out.push_str(line);
            out.push('\n');
        }
    }
    stack.pop();
    Ok(())
}

fn analyze(files: &Sources, dir: &str) -> Result<String> {
    let properties: BTreeMap<_, _> = files
        .get("shaders.properties")
        .into_iter()
        .flat_map(|s| s.lines())
        .map(str::trim)
        .filter(|l| !l.starts_with(['#', '!']))
        .filter_map(|l| l.split_once('='))
        .map(|(k, v)| (k.trim(), v.trim()))
        .collect();
    let mut passes = Vec::new();
    for key in files.keys() {
        let Some(stem) = key.strip_prefix(dir).and_then(|s| s.strip_suffix(".fsh")) else {
            continue;
        };
        if stem.contains('/') {
            continue;
        }
        // Coarse inspection order. Geometry variants are selected per draw in a renderer.
        let numbered = |prefix: &str| {
            let suffix = stem.strip_prefix(prefix)?;
            if suffix.is_empty() {
                return Some(0u8);
            }
            suffix.parse::<u8>().ok().filter(|n| (1..=99).contains(n))
        };
        let phase = match stem {
            "shadow" | "shadow_solid" | "shadow_cutout" | "shadow_water" => (0, 0),
            "gbuffers_water"
            | "gbuffers_hand_water"
            | "gbuffers_weather"
            | "gbuffers_entities_translucent"
            | "gbuffers_block_translucent" => (3, 0),
            name if name.starts_with("gbuffers_") => (1, 0),
            "final" => (5, 0),
            _ => {
                if let Some(index) = numbered("deferred") {
                    (2, index)
                } else if let Some(index) = numbered("composite") {
                    (4, index)
                } else {
                    continue;
                }
            }
        };
        passes.push((phase.0, phase.1, stem));
    }
    if passes.is_empty() || passes.len() > 256 {
        return Err("Expected 1-256 recognized root fragment stages".into());
    }
    passes.sort_unstable();
    let mut graph = Graph::default();
    let mut previous = None;
    for (_, _, stem) in passes {
        graph
            .0
            .insert(stem.to_owned(), previous.take().into_iter().collect());
        previous = Some(stem.to_owned());
    }
    let order = graph.schedule()?;
    let mut expanded = String::new();
    let mut steps = 4096;
    let mut inventory = std::collections::BTreeSet::new();
    let mut remaining = 64usize << 20;
    let mut uniforms = 0;
    for name in &order {
        for ext in ["vsh", "fsh"] {
            let path = format!("{dir}{name}.{ext}");
            if files.contains_key(&path) {
                expanded.clear();
                expand(
                    files,
                    &path,
                    &mut vec![],
                    &mut expanded,
                    &mut steps,
                    Some(&mut inventory),
                )?;
                remaining = remaining
                    .checked_sub(expanded.len())
                    .ok_or("Inspection budget exceeded")?;
                uniforms += expanded
                    .lines()
                    .filter(|l| l.trim_start().starts_with("uniform "))
                    .count();
            }
        }
    }
    Ok(format!(
        "{} fragment stages, {} properties, {} uniform lines | {}",
        order.len(),
        properties.len(),
        uniforms,
        order.join(" > ")
    ))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn includes() {
        assert_eq!(include_path("a/b.fsh", "../lib/a").unwrap(), "lib/a");
        assert!(include_path("a", "../b").is_err());
        let files = Sources::from([("final.fsh".into(), "#include \"/final.fsh\"".into())]);
        assert!(analyze(&files, "").unwrap_err().contains("Recursive"));
    }
    #[test]
    fn transparency_boundary() {
        let files = [
            "gbuffers_water",
            "gbuffers_terrain",
            "deferred",
            "final",
            "final7",
        ]
        .into_iter()
        .map(|s| (format!("{s}.fsh"), String::new()))
        .collect();
        assert!(
            analyze(&files, "")
                .unwrap()
                .ends_with("gbuffers_terrain > deferred > gbuffers_water > final")
        );
    }
    #[test]
    fn archive() {
        use std::io::{Cursor, Write};
        let mut writer = zip::ZipWriter::new(Cursor::new(Vec::new()));
        for (key, value) in [
            ("final.fsh", "#include \"/lib/a.glsl\""),
            ("lib/a.glsl", "uniform float time;"),
            ("composite10.fsh", ""),
            ("composite2.fsh", ""),
            ("shaders.properties", "screen = QUALITY"),
        ] {
            writer
                .start_file(
                    format!("test/shaders/{key}"),
                    zip::write::SimpleFileOptions::default(),
                )
                .unwrap();
            writer.write_all(value.as_bytes()).unwrap();
        }
        assert_eq!(
            analyze(&read_pack(writer.finish().unwrap()).unwrap(), "").unwrap(),
            "3 fragment stages, 1 properties, 1 uniform lines | composite2 > composite10 > final"
        );
    }
}
