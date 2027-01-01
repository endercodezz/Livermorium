//! One step per completed window. Level 0 is Quality, 1 Balanced and 2 Performance.
pub const WINDOW: usize = 24;

pub fn choose(fps: i32, level: i32, mut gpu_ns: [i64; WINDOW]) -> i32 {
    if !(30..=240).contains(&fps)
        || !(0..=2).contains(&level)
        || gpu_ns.iter().any(|&ns| !(1..=1_000_000_000).contains(&ns))
    {
        return level;
    }
    gpu_ns.sort_unstable();
    // Leave some budget for the HUD and presentation. Raising quality adds up to
    // 39% more pixels, so require enough headroom to avoid reversing immediately.
    let load = gpu_ns[WINDOW * 3 / 4 - 1] * i64::from(fps);
    match load {
        950_000_001.. => (level + 1).min(2),
        ..600_000_000 => (level - 1).max(0),
        _ => level,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn follows_the_target_one_step_at_a_time() {
        let frame = [8_000_000; WINDOW];
        assert_eq!(choose(60, 2, frame), 1);
        assert_eq!(choose(60, 0, frame), 0);
        assert_eq!(choose(90, 1, frame), 1);
        assert_eq!(choose(144, 0, frame), 1);
        assert_eq!(choose(144, 2, frame), 2);
    }

    #[test]
    fn ignores_spikes_and_invalid_timestamps() {
        let mut frames = [13_000_000; WINDOW];
        frames[..6].fill(50_000_000);
        assert_eq!(choose(60, 1, frames), 1);
        frames[6] = 50_000_000;
        assert_eq!(choose(60, 1, frames), 2);
        for invalid in [0, -1, i64::MAX] {
            frames[0] = invalid;
            assert_eq!(choose(60, 1, frames), 1);
        }
        assert_eq!(choose(0, 1, [1; WINDOW]), 1);
    }
}
