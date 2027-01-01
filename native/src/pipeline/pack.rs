//! The settings, properties and program files one plan starts from.
use super::names::{directory, properties, property, rank};
use super::options::options;
use super::{FRAGMENT, MAX_PASSES, Result};
use crate::ids::{self, Block};
use crate::preprocess::{self, Mode};
use crate::shaderpack::{Sources, clip};
use std::collections::{BTreeMap, BTreeSet};

/// Macros every program and property file sees.
pub(super) const BASE: [(&str, &str); 7] = [
    ("MC_VERSION", "260400"),
    ("MC_GL_VERSION", "460"),
    ("MC_GLSL_VERSION", "460"),
    ("MC_RENDER_QUALITY", "1.0"),
    ("MC_SHADOW_QUALITY", "1.0"),
    ("MC_HAND_DEPTH", "0.125"),
    // Packs ask for custom images and other extensions of the format by this name.
    ("IS_IRIS", ""),
];

pub(super) struct Pack<'a> {
    pub(super) files: &'a Sources,
    /// Explicit settings over the values of the selected preset.
    pub(super) settings: &'a BTreeMap<&'a str, &'a str>,
    /// Folder of the dimension, with a slash, or empty for the root.
    pub(super) dir: String,
    pub(super) props: Vec<(String, String)>,
    pub(super) blocks: Vec<Block>,
    pub(super) items: Option<Vec<(String, u16)>>,
    pub(super) entities: Vec<(String, u16)>,
    /// Current option values and the base macros, for conditions in properties.
    options: BTreeMap<String, String>,
}

/// Enabled programs of the dimension.
pub(super) struct Stages<'a> {
    /// Fullscreen and compute programs by their place in the frame.
    pub(super) ranked: BTreeMap<(u32, u8), &'a str>,
    pub(super) geometry: BTreeSet<&'a str>,
    pub(super) shadow: bool,
}

impl<'a> Pack<'a> {
    pub(super) fn open(
        files: &'a Sources,
        dimension: &str,
        settings: &'a mut BTreeMap<&'a str, &'a str>,
    ) -> Result<Self> {
        let declared = options(files);
        // A saved DLSS mode alone does not imply that the device can run it.
        // Only override boolean switches in this plan, before both properties and GLSL.
        if settings.get("@dlss") == Some(&"true") {
            for name in ["TAA", "FXAA"] {
                if let Some((_, choices)) = declared.get(name)
                    && choices == &["true", "false"]
                {
                    settings.insert(name, "false");
                }
            }
        }
        let mut options: BTreeMap<String, String> = declared
            .into_iter()
            .map(|(name, (default, values))| {
                let value = settings
                    .get(name.as_str())
                    .filter(|v| values.iter().any(|known| known == *v))
                    .map_or(default, |v| (*v).to_owned());
                (name, value)
            })
            .collect();
        let mut macros: Vec<(&str, &str)> = BASE.to_vec();
        macros.extend(
            options
                .iter()
                .filter(|(_, v)| *v != "false")
                .map(|(k, v)| (k.as_str(), if v == "true" { "" } else { v.as_str() })),
        );
        let read = |path: &str| -> Result<_> {
            if !files.contains_key(path) {
                return Ok(None);
            }
            let output = preprocess::run(files, path, &macros, &BTreeMap::new(), Mode::Properties)?;
            Ok(Some(properties(&output.code)))
        };
        let props = read("shaders.properties")?.unwrap_or_default();
        let blocks = ids::blocks(&read("block.properties")?.unwrap_or_default());
        let items = read("item.properties")?.map(|entries| ids::names("item.", &entries));
        let entities = read("entity.properties")?
            .map(|entries| ids::names("entity.", &entries))
            .unwrap_or_default();
        options.extend(BASE.map(|(k, v)| (k.to_owned(), v.to_owned())));
        Ok(Self {
            files,
            settings,
            dir: directory(files, dimension),
            props,
            blocks,
            items,
            entities,
            options,
        })
    }

    pub(super) fn property(&self, key: &str) -> Option<&str> {
        property(&self.props, key)
    }

    /// A switch in the properties. Other values keep the default.
    pub(super) fn switch(&self, key: &str, default: bool) -> bool {
        match self.property(key) {
            Some("false" | "off") => false,
            Some("true" | "on") => true,
            _ => default,
        }
    }

    fn enabled(&self, stem: &str) -> Result<bool> {
        for key in [
            format!("program.{}{stem}.enabled", self.dir),
            format!("program.{stem}.enabled"),
        ] {
            if let Some(value) = self.property(&key) {
                return preprocess::enabled(value, &self.options)
                    .map_err(|e| format!("{key}: {e}"));
            }
        }
        Ok(true)
    }

    pub(super) fn stages(&self) -> Result<Stages<'a>> {
        let mut ranked = BTreeMap::new();
        let mut geometry = BTreeSet::new();
        let mut shadow = false;
        for key in self.files.keys() {
            let Some(name) = key
                .strip_prefix(self.dir.as_str())
                .filter(|n| !n.contains('/'))
            else {
                continue;
            };
            let Some((stem, extension)) = name.rsplit_once('.') else {
                continue;
            };
            match extension {
                "csh" if self.enabled(stem)? => {
                    let order = crate::dispatch::order(stem)
                        .ok_or_else(|| format!("Unsupported compute stage {}", clip(stem)))?;
                    if ranked.insert(order, stem).is_some() {
                        return Err("Duplicate compute stage".into());
                    }
                }
                "gsh" if rank(stem).is_some() => {
                    return Err(format!("Geometry stage {} is unsupported", clip(stem)));
                }
                "fsh" if stem == "shadow" => shadow = self.enabled(stem)?,
                "fsh" if self.enabled(stem)? => {
                    let Some(order) = rank(stem) else {
                        geometry.insert(stem);
                        continue;
                    };
                    if ranked.insert((order + 100, FRAGMENT), stem).is_some() {
                        return Err("Duplicate program number".into());
                    }
                }
                _ => (),
            }
        }
        if ranked.is_empty() || ranked.len() > MAX_PASSES {
            return Err(format!("Expected 1-{MAX_PASSES} fullscreen passes"));
        }
        Ok(Stages {
            ranked,
            geometry,
            shadow,
        })
    }
}
