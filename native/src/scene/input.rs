//! What the client sends every frame: sections, batches of objects and lights. Checked before anything reads it.
use super::*;

#[derive(Clone, Copy)]
pub(super) struct Row {
    pub(super) id: i64,
    pub(super) buffer: u64,
    pub(super) start: i32,
    pub(super) models: i32,
    pub(super) faces: u32,
    pub(super) cutout: bool,
    pub(super) origin: [i32; 3],
}

impl Row {
    pub(super) fn parse(row: &[i64; ROW]) -> Option<Self> {
        let faces = u32::try_from(row[4] >> 1).ok()?;
        Some(Self {
            id: row[0],
            buffer: row[1] as u64,
            start: i32::try_from(row[2]).ok()?,
            models: i32::try_from(row[3]).ok()?,
            faces,
            cutout: row[4] & 1 != 0,
            origin: [row[5] as i32, row[6] as i32, row[7] as i32],
        })
        .filter(|r| (1..=MAX_FACES).contains(&faces) && r.buffer != 0 && r.start >= 0)
    }

    /// Squared distance from the camera's block to the middle of the section.
    pub(super) fn distance(&self) -> i64 {
        self.origin.iter().map(|v| i64::from(v + 8).pow(2)).sum()
    }
}

/// Quads of one draw call of the game.
#[derive(Clone, Copy, Debug, PartialEq)]
pub(super) struct Batch {
    pub(super) buffer: u64,
    pub(super) first: i32,
    pub(super) stride: i32,
    pub(super) faces: u32,
    pub(super) parts: i32,
    pub(super) kind: i32,
}

impl Batch {
    pub(super) fn parse(row: &[i64; OBJECT]) -> Option<Self> {
        Some(Self {
            buffer: row[0] as u64,
            first: i32::try_from(row[1]).ok()?,
            stride: i32::try_from(row[2]).ok()?,
            faces: u32::try_from(row[3]).ok()?,
            parts: row[4] as i32,
            kind: i32::try_from(row[5]).ok()?,
        })
        .filter(|b| {
            b.buffer != 0
                && b.first >= 0
                && (3..=64).contains(&b.stride)
                && b.faces > 0
                && (0..=SKINS as i32).contains(&(b.kind & 0xff))
        })
    }
}

/// Batches within the budget, the last one cut to fit.
pub(super) fn fit(rows: &[[i64; OBJECT]]) -> Vec<Batch> {
    let mut left = OBJECT_FACES;
    rows.iter()
        .filter_map(Batch::parse)
        .map_while(|mut b| {
            b.faces = b.faces.min(left);
            left -= b.faces;
            (b.faces > 0).then_some(b)
        })
        .collect()
}

/// Missing sections to build now, nearest first.
pub(super) fn choose(rows: &mut [Row], known: impl Fn(i64) -> bool) -> Vec<Row> {
    rows.sort_by_key(Row::distance);
    let mut left = FACES_PER_FRAME;
    let mut chosen = Vec::new();
    for row in rows.iter().filter(|r| !known(r.id)) {
        if row.faces > left && !chosen.is_empty() {
            break;
        }
        left = left.saturating_sub(row.faces);
        chosen.push(*row);
    }
    chosen
}

/// Lists for every cell the lights that reach it, the strongest first when there are too many.
pub(super) fn grid(lights: &[[f32; LIGHT]]) -> Vec<u32> {
    let mut cells = vec![0u32; CELLS * CELLS * CELLS * CELL];
    let half = (CELLS * 8 / 2) as f32;
    let mut scores = vec![0f32; cells.len()];
    for (index, light) in lights.iter().enumerate() {
        let reach = light[4];
        if !(reach > 0.0 && light[..3].iter().all(|v| v.is_finite())) {
            continue;
        }
        let range = [0, 1, 2].map(|i| {
            let cell = |v: f32| ((light[i] + half + v) / 8.0).floor().clamp(-1.0, 16.0) as i32;
            cell(-reach).max(0)..=cell(reach).min(CELLS as i32 - 1)
        });
        for z in range[2].clone() {
            for y in range[1].clone() {
                for x in range[0].clone() {
                    let far: f32 = [x, y, z]
                        .iter()
                        .zip(light)
                        .map(|(c, p)| {
                            let low = *c as f32 * 8.0 - half;
                            (low - p).max(p - low - 8.0).max(0.0).powi(2)
                        })
                        .sum();
                    if far > reach * reach {
                        continue;
                    }
                    let at = ((z as usize * CELLS + y as usize) * CELLS + x as usize) * CELL;
                    let score = reach / (far + 1.0);
                    let count = cells[at] as usize;
                    let slot = if count < CELL - 1 {
                        cells[at] += 1;
                        count + 1
                    } else {
                        let weakest = (at + 1..at + CELL)
                            .min_by(|a, b| scores[*a].total_cmp(&scores[*b]))
                            .unwrap_or(at + 1);
                        if scores[weakest] >= score {
                            continue;
                        }
                        weakest - at
                    };
                    cells[at + slot] = index as u32;
                    scores[at + slot] = score;
                }
            }
        }
    }
    cells
}

#[cfg(test)]
mod tests {
    use super::*;

    fn row(id: i64, faces: i64, x: i64) -> [i64; ROW] {
        [id, 7, 0, 64, faces << 1, x, -8, -8]
    }

    #[test]
    fn rows_reject_empty_oversized_and_broken_sections() {
        assert!(Row::parse(&row(1, 6, 0)).is_some_and(|r| r.faces == 6 && !r.cutout));
        assert!(Row::parse(&row(1, 0, 0)).is_none());
        assert!(Row::parse(&row(1, i64::from(MAX_FACES) + 1, 0)).is_none());
        let mut broken = row(1, 6, 0);
        broken[1] = 0;
        assert!(Row::parse(&broken).is_none());
        broken = row(1, 6, 0);
        broken[2] = -1;
        assert!(Row::parse(&broken).is_none());
    }

    #[test]
    fn builds_take_missing_sections_nearest_first_within_the_budget() {
        let big = i64::from(FACES_PER_FRAME) / 2;
        let mut rows: Vec<Row> = [
            row(1, big, 160),
            row(2, big, -8),
            row(3, 5, 16),
            row(4, big, 32),
        ]
        .iter()
        .filter_map(Row::parse)
        .collect();
        let ids = |rows: Vec<Row>| rows.iter().map(|r| r.id).collect::<Vec<_>>();
        assert_eq!(ids(choose(&mut rows, |id| id == 2)), [3, 4]);
        assert_eq!(ids(choose(&mut rows, |_| false)), [2, 3]);
        assert!(choose(&mut rows, |_| true).is_empty());
    }

    #[test]
    fn batches_are_checked_and_cut_to_the_budget() {
        let batch = |faces: i64| [9, 36, 9, faces, 0, 1];
        let many = i64::from(OBJECT_FACES) - 10;
        let kept = fit(&[batch(many), batch(0), batch(30), batch(5)]);
        assert_eq!(
            kept.iter().map(|b| i64::from(b.faces)).collect::<Vec<_>>(),
            [many, 10]
        );
        for (at, value) in [
            (0, 0),
            (1, -1),
            (2, 2),
            (2, 65),
            (3, -4),
            (5, SKINS as i64 + 1),
            (5, 1 << 40),
        ] {
            let mut broken = batch(6);
            broken[at] = value;
            assert_eq!(Batch::parse(&broken), None, "{at} {value}");
        }
    }

    #[test]
    fn the_light_grid_lists_reachable_cells_and_keeps_the_strongest() {
        let light = |x: f32, reach: f32| [x, 0.5, 0.5, 0.0, reach, 0.0, 0.0, 0.0];
        let at = |x: usize| ((8 * CELLS + 8) * CELLS + x) * CELL;
        let cells = grid(&[light(0.5, 7.0), light(1000.0, 15.0), light(f32::NAN, 15.0)]);
        assert_eq!(cells[at(8)..][..2], [1, 0]);
        assert_eq!(cells[at(7)], 1);
        assert_eq!(cells[at(9)], 0);
        let mut many = vec![light(20.5, 14.0); 20];
        many.push(light(0.5, 15.0));
        let cells = grid(&many);
        assert_eq!(cells[at(8)], 15);
        assert!(cells[at(8) + 1..][..15].contains(&20));
    }

    #[test]
    fn frame_block_holds_the_shader_layout() {
        assert_eq!(FRAME, 6 * 64 + 6 * 16);
        assert_eq!(HEAD % 256, 0);
        assert_eq!(mem::size_of::<vk::AccelerationStructureInstanceKHR>(), 64);
    }
}
