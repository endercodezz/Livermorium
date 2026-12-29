//! Block and item ids a pack assigns. The client resolves them against the game.

const MAX_ENTRIES: usize = 1 << 16;

#[derive(Debug, PartialEq)]
pub struct Block {
    pub id: i32,
    /// Namespaced block name.
    pub name: String,
    /// Required state properties.
    pub states: Vec<(String, String)>,
}

fn word(text: &str) -> bool {
    !text.is_empty()
        && text.len() <= 128
        && text
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || b"_-./".contains(&c))
}

/// Read "block.<id>" entries such as "minecraft:oak_leaves:persistent=true". Invalid ones are skipped.
pub fn blocks(properties: &[(String, String)]) -> Vec<Block> {
    let mut blocks = Vec::new();
    for (key, value) in properties {
        let Some(id) = key.strip_prefix("block.").and_then(|v| v.parse().ok()) else {
            continue;
        };
        for entry in value.split_whitespace() {
            if blocks.len() == MAX_ENTRIES {
                return blocks;
            }
            let (states, names): (Vec<_>, Vec<_>) = entry.split(':').partition(|p| p.contains('='));
            let name = match names.as_slice() {
                [name] => format!("minecraft:{name}"),
                [space, name] => format!("{space}:{name}"),
                _ => continue,
            };
            let states: Vec<_> = states
                .into_iter()
                .filter_map(|s| s.split_once('='))
                .map(|(k, v)| (k.to_owned(), v.to_owned()))
                .collect();
            if names.iter().all(|n| word(n)) && states.iter().all(|(k, v)| word(k) && word(v)) {
                blocks.push(Block { id, name, states });
            }
        }
    }
    blocks
}

/// Items and entities have no state predicates. A missing namespace means Minecraft.
pub fn names(prefix: &str, properties: &[(String, String)]) -> Vec<(String, u16)> {
    let mut items = Vec::new();
    for (key, value) in properties {
        let Some(id) = key.strip_prefix(prefix).and_then(|v| v.parse().ok()) else {
            continue;
        };
        for entry in value.split_whitespace() {
            let (space, name) = entry.split_once(':').unwrap_or(("minecraft", entry));
            if word(space) && word(name) {
                items.push((format!("{space}:{name}"), id));
                if items.len() == MAX_ENTRIES {
                    return items;
                }
            }
        }
    }
    items
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reads_names_and_states() {
        let entry = |k: &str, v: &str| (k.to_owned(), v.to_owned());
        let blocks = blocks(&[
            entry(
                "block.31",
                "tall_grass:half=lower:x=1 mod:reed %tag a:b:c bad\"name",
            ),
            entry("block.x", "stone"),
            entry("layer.solid", "glass"),
        ]);
        assert_eq!(blocks.len(), 2);
        assert_eq!(blocks[0].name, "minecraft:tall_grass");
        assert_eq!(blocks[0].states[0], ("half".into(), "lower".into()));
        assert_eq!((blocks[1].id, blocks[1].name.as_str()), (31, "mod:reed"));
    }

    #[test]
    fn reads_item_groups_without_state_rules() {
        let entries = names(
            "item.",
            &[
                ("item.65535".into(), "torch mod:lamp a:b:c :bad x=y".into()),
                ("item.0".into(), "minecraft:stick".into()),
                ("block.1".into(), "glass".into()),
                ("item.65536".into(), "stone".into()),
                ("item.-1".into(), "dirt".into()),
            ],
        );
        assert_eq!(
            entries,
            [
                ("minecraft:torch".into(), 65535),
                ("mod:lamp".into(), 65535),
                ("minecraft:stick".into(), 0),
            ]
        );
    }
}
