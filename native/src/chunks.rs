//! Integrated server only. Decide once per ready batch, never per packet.
const MAX_BATCH: i32 = 32;
const TARGET_NS: i64 = 4_000_000;
const FRESH_NS: i64 = 1_000_000_000;

/// The game's send credit and acknowledgement window still apply. Handler time
/// comes from eight full chunks on the client thread, excluding queue waits.
/// Reduce the ceiling immediately on overload and raise it gradually on recovery.
pub fn limit(credit: f32, outstanding: i32, previous: i32, elapsed: i64, age: i64) -> i32 {
    if !credit.is_finite() || credit < 1.0 || outstanding < 0 {
        return 0; // Let the original sender decide.
    }
    let target = if (0..FRESH_NS).contains(&age) && elapsed > 0 {
        (TARGET_NS * 8 / elapsed).clamp(1, MAX_BATCH as i64) as i32
    } else {
        16
    };
    let window = MAX_BATCH / (1 + outstanding.min(3));
    let ramp = previous.clamp(1, MAX_BATCH) + 4;
    target.min(window).min(ramp).min(credit as i32)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn respects_credit_and_in_flight_batches() {
        assert_eq!(limit(9.9, 0, 32, 800_000, 1), 9);
        assert_eq!(limit(64., 0, 32, 800_000, 1), 32);
        assert_eq!(limit(64., 1, 32, 800_000, 1), 16);
        assert_eq!(limit(64., 3, 32, 800_000, 1), 8);
    }

    #[test]
    fn cuts_immediately_and_recovers_gradually() {
        let slow = limit(64., 0, 32, 4_000_000, 1);
        assert_eq!(slow, 8);
        assert_eq!(limit(64., 0, slow, 800_000, 1), 12);
        assert_eq!(limit(64., 0, 32, i64::MAX, 1), 1);
        assert_eq!(limit(64., 0, 32, 1, FRESH_NS), 16);
        assert_eq!(limit(64., 0, 32, 1, -1), 16);
    }

    #[test]
    fn invalid_inputs_fall_back_and_valid_batches_always_progress() {
        for credit in [f32::NAN, f32::INFINITY, -1., 0., 0.99] {
            assert_eq!(limit(credit, 0, 8, 0, 0), 0);
        }
        assert_eq!(limit(1., -1, 8, 0, 0), 0);
        for credit in 1..=64 {
            for count in [0, 1, i32::MAX] {
                for elapsed in [-1, 0, 1, 500_000, 10_000_000, i64::MAX] {
                    let n = limit(credit as f32, count, i32::MIN, elapsed, 0);
                    assert!((1..=credit.min(MAX_BATCH)).contains(&n));
                }
            }
        }
    }
}
