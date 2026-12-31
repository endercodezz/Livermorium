//! Chooses the programs that draw the world: terrain, water, the sky, features and shadows.
use super::pack::Stages;
use super::program::Builder;
use super::{FRAGMENT, Feature, Pass, Programs, Result};
use crate::glsl::Kind;
use std::collections::BTreeSet;

/// What the game draws from its own vertex batches, and the programs that can draw it.
/// Later programs are used when earlier ones are missing.
const FEATURES: [(&str, Kind, &[&str]); 17] = [
    ("entity", Kind::Feature, &["gbuffers_entities"]),
    (
        "entity_blended",
        Kind::Feature,
        &["gbuffers_entities_translucent", "gbuffers_entities"],
    ),
    (
        "block",
        Kind::Feature,
        &["gbuffers_block", "gbuffers_terrain"],
    ),
    (
        "block_blended",
        Kind::Feature,
        &[
            "gbuffers_block_translucent",
            "gbuffers_block",
            "gbuffers_terrain",
        ],
    ),
    ("particle", Kind::Feature, &["gbuffers_particles"]),
    (
        "particle_blended",
        Kind::Feature,
        &["gbuffers_particles_translucent", "gbuffers_particles"],
    ),
    (
        "destroy",
        Kind::Feature,
        &["gbuffers_damagedblock", "gbuffers_terrain"],
    ),
    ("beacon", Kind::Feature, &["gbuffers_beaconbeam"]),
    (
        "lightning",
        Kind::Feature,
        &["gbuffers_lightning", "gbuffers_basic"],
    ),
    ("weather", Kind::Feature, &["gbuffers_weather"]),
    ("clouds", Kind::Clouds, &["gbuffers_clouds"]),
    ("eyes", Kind::Feature, &["gbuffers_spidereyes"]),
    ("glint", Kind::Feature, &["gbuffers_armor_glint"]),
    ("hand", Kind::Hand, &["gbuffers_hand"]),
    (
        "hand_blended",
        Kind::Hand,
        &["gbuffers_hand_water", "gbuffers_hand"],
    ),
    ("hand_eyes", Kind::Hand, &["gbuffers_spidereyes"]),
    ("hand_glint", Kind::Hand, &["gbuffers_armor_glint"]),
];

/// General programs, from the most specific to the plainest.
const SOLID: [&str; 4] = [
    "gbuffers_terrain",
    "gbuffers_textured_lit",
    "gbuffers_textured",
    "gbuffers_basic",
];

/// The first of these programs the pack has.
fn first(geometry: &BTreeSet<&str>, stems: &[&'static str]) -> Option<&'static str> {
    stems.iter().copied().find(|s| geometry.contains(s))
}

/// Programs of the shadow map.
#[derive(Default)]
pub(super) struct Shadows {
    pub(super) pass: Option<Pass>,
    pub(super) caster: Option<Pass>,
    pub(super) casts: Vec<&'static str>,
}

impl Builder<'_> {
    /// Build everything that draws into the frame. A broken fullscreen program refuses the pack,
    /// other broken programs leave their geometry to the game.
    pub(super) fn programs(
        &mut self,
        stages: Stages,
        dimension: &str,
        notes: &mut Vec<String>,
    ) -> Result<Programs> {
        let passes = self.fullscreen(&stages)?;
        let mut geometry = stages.geometry;
        let mut attempt = |stem: Option<&str>, kind| {
            let stem = stem?;
            self.build(stem, kind)
                .map_err(|e| notes.push(format!("{stem}: {e}")))
                .ok()
        };
        let solid = first(&geometry, &SOLID);
        let terrain = attempt(solid, Kind::Terrain);
        let water = if terrain.is_some() {
            let own = first(&geometry, &["gbuffers_water"]);
            attempt(own.or(solid), Kind::Water)
        } else {
            None
        };
        let basic = first(&geometry, &["gbuffers_skybasic", "gbuffers_basic"]);
        let mut sky_basic = attempt(basic, Kind::Sky);
        let textured = [
            "gbuffers_skytextured",
            "gbuffers_textured",
            "gbuffers_basic",
        ];
        let mut sky_textured = attempt(first(&geometry, &textured), Kind::Sky);
        // A pack draws all of a sky or none of it. The End has no untextured part.
        if sky_basic.is_none() && dimension != "minecraft:the_end" {
            sky_textured = None;
        }
        if sky_textured.is_none() {
            sky_basic = None;
        }
        // Packs with their own clouds turn the game's off with a property or an empty program.
        let own_clouds = geometry.contains("gbuffers_clouds") && self.discards("gbuffers_clouds");
        let (features, failed) = self.features(&geometry, own_clouds, notes);
        let programs = Programs {
            passes,
            terrain,
            water,
            sky_basic,
            sky_textured,
            features,
            own_clouds,
        };
        for pass in programs.world() {
            geometry.remove(pass.name.as_str());
        }
        if own_clouds {
            geometry.remove("gbuffers_clouds");
        }
        for stem in failed {
            geometry.remove(stem);
        }
        if !geometry.is_empty() {
            let names: Vec<_> = geometry.into_iter().collect();
            notes.push(format!("programs without geometry: {}", names.join(", ")));
        }
        Ok(programs)
    }

    fn fullscreen(&mut self, stages: &Stages) -> Result<Vec<Pass>> {
        let mut passes = Vec::new();
        for ((_, slot), name) in &stages.ranked {
            let kernel = format!("{name}.csh");
            let stem = if *slot == FRAGMENT { *name } else { &kernel };
            let pass = self
                .build(stem, Kind::Fullscreen)
                .map_err(|e| format!("{stem}: {e}"))?;
            if !pass.dispatch.as_ref().is_some_and(|d| d.empty) {
                passes.push(pass);
            }
        }
        if passes.is_empty() {
            return Err("No active passes".into());
        }
        Ok(passes)
    }

    /// Vertex batches fall back through the general programs, like the other geometry.
    /// Also returns the programs that do not work.
    fn features(
        &mut self,
        geometry: &BTreeSet<&str>,
        own_clouds: bool,
        notes: &mut Vec<String>,
    ) -> (Vec<Feature>, Vec<&'static str>) {
        let mut features: Vec<Feature> = Vec::new();
        let mut failed: Vec<(&'static str, Kind)> = Vec::new();
        for (name, kind, stems) in FEATURES {
            if kind == Kind::Clouds && own_clouds {
                continue;
            }
            // The game adds a glint inside its own programs. Without one from the pack it is left out.
            let general: &[_] = if name.ends_with("glint") {
                &[]
            } else if name == "eyes" || kind == Kind::Hand && name != "hand" {
                &SOLID[2..]
            } else {
                &SOLID[1..]
            };
            // A translucent variant that does not work falls back to the plain program of the same pack.
            let mut candidates: Vec<_> = stems
                .iter()
                .copied()
                .filter(|s| geometry.contains(s))
                .collect();
            if candidates.is_empty() {
                candidates.extend(first(geometry, general));
            }
            for stem in candidates {
                if let Some(known) = features
                    .iter_mut()
                    .find(|f| f.pass.name == stem && f.kind == kind)
                {
                    known.uses.push(name);
                    break;
                }
                if failed.contains(&(stem, kind)) {
                    continue;
                }
                match self.build(stem, kind) {
                    Ok(pass) => {
                        features.push(Feature {
                            uses: vec![name],
                            kind,
                            pass,
                        });
                        break;
                    }
                    Err(e) => {
                        failed.push((stem, kind));
                        let note = format!("{stem}: {e}");
                        if !notes.contains(&note) {
                            notes.push(note);
                        }
                    }
                }
            }
        }
        (features, failed.into_iter().map(|(stem, _)| stem).collect())
    }

    /// Without a shadow program the map stays empty, which reads as fully lit.
    /// Packs also use it to record blocks in their own images.
    pub(super) fn shadows(
        &mut self,
        programs: &Programs,
        notes: &mut Vec<String>,
    ) -> Result<Shadows> {
        let samples = |name: &str| {
            programs
                .all()
                .any(|p| p.samplers.iter().any(|(s, _)| s.starts_with(name)))
        };
        if !samples("shadow") && !samples("image.") {
            return Ok(Shadows::default());
        }
        let pass = self
            .build("shadow", Kind::Shadow)
            .map_err(|e| format!("shadow: {e}"))?;
        let everyone = self.pack.switch("shadowEntities", true);
        let casts: Vec<_> = [
            ("entity", everyone),
            ("player", self.pack.switch("shadowPlayer", everyone)),
            ("block", self.pack.switch("shadowBlockEntities", everyone)),
            ("translucent", self.pack.switch("shadowTranslucent", true)),
        ]
        .into_iter()
        .filter_map(|(name, wanted)| wanted.then_some(name))
        .collect();
        let mut caster = None;
        if casts.iter().any(|c| *c != "translucent") {
            caster = self
                .build("shadow", Kind::Caster)
                .map_err(|e| notes.push(format!("shadows of entities: {e}")))
                .ok();
        }
        // Sections may write fewer colors than features. One map needs one layout.
        if caster.as_ref().is_some_and(|c| c.targets != pass.targets) {
            notes.push("shadows of entities".into());
            caster = None;
        }
        Ok(Shadows {
            pass: Some(pass),
            caster,
            casts,
        })
    }
}
