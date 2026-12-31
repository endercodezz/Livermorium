//! Options, presets and menu pages of a pack.
use super::names::properties;
use crate::preprocess;
use crate::shaderpack::Sources;
use std::collections::{BTreeMap, BTreeSet};

/// Conventional options found in GLSL sources: name to (default, choices).
pub fn options(files: &Sources) -> BTreeMap<String, (String, Vec<String>)> {
    let mut found = BTreeMap::new();
    let mut toggles = BTreeMap::new();
    let mut tested = BTreeSet::new();
    for (path, text) in files {
        if path.ends_with(".properties") {
            continue;
        }
        for line in text.lines().filter(|l| l.len() < 1024) {
            let line = line.trim();
            let (disabled, body) = match line.strip_prefix("//") {
                Some(rest) => (true, rest.trim_start()),
                None => (false, line),
            };
            if let Some(name) = line
                .strip_prefix("#ifdef")
                .or_else(|| line.strip_prefix("#ifndef"))
            {
                tested.insert(name.split_whitespace().next().unwrap_or_default());
            } else if line.starts_with("#if") || line.starts_with("#elif") {
                tested.extend(
                    line.split(|c: char| !(c.is_ascii_alphanumeric() || c == '_'))
                        .filter(|w| preprocess::identifier(w)),
                );
            }
            let Some(define) = body.strip_prefix("#define ") else {
                continue;
            };
            let (code, comment) = define.split_once("//").unwrap_or((define, ""));
            let words = code.split_whitespace().collect::<Vec<_>>();
            match words.as_slice() {
                [name] if preprocess::identifier(name) => {
                    toggles.entry(*name).or_insert(!disabled);
                }
                [name, default] if !disabled && preprocess::identifier(name) => {
                    let values = comment
                        .split_once('[')
                        .and_then(|(_, s)| s.split_once(']'))
                        .map(|(s, _)| s.split_whitespace().collect::<Vec<_>>())
                        .unwrap_or_default();
                    if (2..=256).contains(&values.len())
                        && values.contains(default)
                        && values.iter().all(|v| {
                            v.len() <= 32
                                && v.bytes()
                                    .all(|c| c.is_ascii_alphanumeric() || b"+-._".contains(&c))
                        })
                    {
                        found.entry((*name).to_owned()).or_insert_with(|| {
                            (
                                (*default).to_owned(),
                                values.into_iter().map(str::to_owned).collect(),
                            )
                        });
                    }
                }
                _ => (),
            }
        }
    }
    // A bare define is an option only when some source tests it. Others are include guards.
    for (name, on) in toggles {
        if tested.contains(name) && !name.ends_with("_GLSL") {
            found
                .entry(name.to_owned())
                .or_insert_with(|| (on.to_string(), vec!["true".to_owned(), "false".to_owned()]));
        }
    }
    found
}

/// Extra rows in the option response start with @. Links only target screens with reachable options.
pub fn screens(files: &Sources, options: &[String]) -> Vec<String> {
    let Some(text) = files.get("shaders.properties") else {
        return vec![];
    };
    let available: BTreeSet<_> = options
        .iter()
        .filter_map(|s| s.split_whitespace().next())
        .collect();
    let mut pages = BTreeMap::new();
    let joined = text.replace("\\\r\n", " ").replace("\\\n", " ");
    for (key, value) in properties(&joined) {
        let name = if key == "screen" {
            ""
        } else if let Some(n) = key
            .strip_prefix("screen.")
            .filter(|n| preprocess::identifier(n) && n.len() <= 96)
        {
            n
        } else {
            continue;
        };
        if pages.len() >= 128 {
            return vec![];
        }
        let words: Vec<String> = value
            .split_whitespace()
            .take(256)
            .filter(|s| s.len() <= 128)
            .map(|s| if s == "<profile>" { "PROFILE" } else { s })
            .map(str::to_owned)
            .collect();
        pages.insert(name.to_owned(), words);
    }
    if !pages.contains_key("") {
        return vec![];
    }
    let link = |s: &str| s.strip_prefix('[')?.strip_suffix(']').map(str::to_owned);
    let mut live = BTreeSet::new();
    for _ in 0..16 {
        let before = live.len();
        for (name, words) in &pages {
            if words.iter().any(|s| {
                available.contains(s.as_str())
                    || s == "*"
                    || link(s).is_some_and(|n| live.contains(&n))
            }) {
                live.insert(name.clone());
            }
        }
        if before == live.len() {
            break;
        }
    }
    if !live.contains("") {
        return vec![];
    }
    let mut rows = Vec::new();
    for (name, words) in pages {
        if !live.contains(&name) {
            continue;
        }
        let mut row = format!("@{name}");
        for word in words {
            if available.contains(word.as_str())
                || matches!(word.as_str(), "*" | "<empty>")
                || link(&word).is_some_and(|n| live.contains(&n))
            {
                row.push(' ');
                row += &word;
            }
        }
        rows.push(row);
    }
    rows
}

/// Names of the "profile.<name>" presets a pack declares.
pub fn profiles(files: &Sources) -> Vec<String> {
    let text = files.get("shaders.properties").map_or("", String::as_str);
    let mut names: Vec<String> = Vec::new();
    for (key, _) in properties(text) {
        if let Some(name) = key.strip_prefix("profile.")
            && preprocess::identifier(name)
            && !names.iter().any(|n| n == name)
            && names.len() < 32
        {
            names.push(name.to_owned());
        }
    }
    names
}

/// Option values a preset selects. Presets can include others, later entries win.
/// "budget" bounds the words of all included presets together.
fn profile(
    files: &Sources,
    name: &str,
    depth: usize,
    budget: &mut usize,
    chosen: &mut BTreeMap<String, String>,
) {
    let text = files.get("shaders.properties").map_or("", String::as_str);
    let key = format!("profile.{name}");
    let Some((_, value)) = properties(text).into_iter().rev().find(|(k, _)| *k == key) else {
        return;
    };
    for word in value.split_whitespace() {
        let Some(rest) = budget.checked_sub(1) else {
            return;
        };
        *budget = rest;
        if let Some(parent) = word.strip_prefix("profile.") {
            if depth < 8 {
                profile(files, parent, depth + 1, budget, chosen);
            }
        } else if let Some((option, value)) = word.split_once(['=', ':']) {
            chosen.insert(option.into(), value.into());
        } else if let Some(option) = word.strip_prefix('!') {
            chosen.insert(option.into(), "false".into());
        } else {
            chosen.insert(word.into(), "true".into());
        }
    }
}

/// What a quality level sets on top of the profile it selects.
pub(super) struct Quality {
    pub(super) shadow_size: u32,
    pub(super) shadow_distance: f32,
    /// Profile names packs use for this level.
    profiles: [&'static str; 3],
}

pub(super) fn quality(settings: &BTreeMap<&str, &str>) -> Option<Quality> {
    let (shadow_size, shadow_distance, profiles) = match settings.get("@quality").copied() {
        Some("performance") => (1024, 80.0, ["LOW", "PERFORMANCE", "FAST"]),
        Some("balanced") => (2048, 128.0, ["MEDIUM", "BALANCED", "NORMAL"]),
        Some("ultra") => (4096, 192.0, ["ULTRA", "VERY_HIGH", "HIGH"]),
        _ => return None,
    };
    Some(Quality {
        shadow_size,
        shadow_distance,
        profiles,
    })
}

/// Option values of the profile the quality level or the player selects.
pub(super) fn preset(
    files: &Sources,
    settings: &BTreeMap<&str, &str>,
    quality: Option<&Quality>,
) -> BTreeMap<String, String> {
    let known = profiles(files);
    let selected = quality.and_then(|quality| {
        quality
            .profiles
            .iter()
            .find_map(|name| known.iter().find(|p| p.eq_ignore_ascii_case(name)))
    });
    let mut chosen = BTreeMap::new();
    if let Some(name) = selected
        .map(String::as_str)
        .or_else(|| settings.get("PROFILE").copied())
    {
        profile(files, name, 0, &mut 1024, &mut chosen);
    }
    chosen
}
