use std::collections::{BTreeMap, BTreeSet};

#[derive(Default)]
pub struct FrameStats {
    extent: (i32, i32),
    generation: u64,
    samples: Vec<i64>,
}

impl FrameStats {
    pub fn submit(&mut self, width: i32, height: i32, reset: bool, times: &[i64]) -> String {
        if reset || self.extent != (width, height) {
            self.generation += 1;
            self.extent = (width, height);
            self.samples.clear();
        }
        self.samples
            .extend(times.iter().copied().filter(|t| *t > 0));
        let n = self.samples.len();
        if n > 240 {
            self.samples.drain(..n - 240);
        }
        let mut sorted = self.samples.clone();
        sorted.sort_unstable();
        let p95 = sorted
            .get((sorted.len() * 95).div_ceil(100).saturating_sub(1))
            .copied()
            .unwrap_or_default();
        format!(
            "{width}x{height} | gen {} | {} frames | p95 {:.2} ms",
            self.generation,
            sorted.len(),
            p95 as f64 / 1e6
        )
    }
}

// Dependency ordering for candidate passes. No implicit ordering by ZIP entry.
#[derive(Default)]
pub struct Graph(pub BTreeMap<String, BTreeSet<String>>);
impl Graph {
    pub fn schedule(mut self) -> Result<Vec<String>, String> {
        let mut order = Vec::new();
        while !self.0.is_empty() {
            let key = self
                .0
                .iter()
                .find(|(_, deps)| deps.is_empty())
                .map(|(name, _)| name.clone())
                .ok_or("Cycle or missing pass")?;
            self.0.remove(&key);
            for deps in self.0.values_mut() {
                deps.remove(&key);
            }
            order.push(key);
        }
        Ok(order)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn reset_and_percentile() {
        let mut s = FrameStats::default();
        assert!(
            s.submit(1, 1, false, &[2000000; 300])
                .contains("240 frames | p95 2.00")
        );
        assert!(s.submit(2, 1, false, &[]).contains("gen 2 | 0 frames"));
        assert!(s.submit(2, 1, true, &[]).contains("gen 3"));
    }
    #[test]
    fn cycle() {
        let mut g = Graph::default();
        g.0.insert("a".into(), ["a".into()].into());
        assert!(g.schedule().is_err());
    }
}
