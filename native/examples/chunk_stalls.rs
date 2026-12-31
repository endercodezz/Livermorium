//! Compare completed intervals from FrameSamples without launching a client.
//! Input is the numeric benchmark CSV with optional JFR overlap columns.
use std::{env, fs, path::Path, process::ExitCode};

const HEADER: &str = "start_ns,cpu_render_ns,gpu_ns,submit_ns,present_ns,between_ns,packets_ns,chunks_ns,tasks_ns,updates_ns,setup_ns,chunk_count,max_chunk_ns";
const PHASES: [&str; 8] = [
    "submit", "present", "between", "packets", "chunks", "tasks", "updates", "setup",
];

#[derive(Default, Debug)]
struct Summary {
    intervals: Vec<u64>,
    slow: usize,
    long: usize,
    chunks: u64,
    max_count: u64,
    max_handler: u64,
    peak: u64,
    worst: u64,
    dominant: &'static str,
    gc: Option<u64>,
    wait: Option<u64>,
}

fn read(csv: &str) -> Result<Summary, String> {
    let mut lines = csv.lines();
    let profile = match lines.next() {
        Some(HEADER) => false,
        Some(h) if h.strip_suffix(",gc_ns,wait_ns") == Some(HEADER) => true,
        _ => return Err("unrecognized FrameSamples header".into()),
    };
    let width = if profile { 15 } else { 13 };
    let mut result = Summary::default();
    let mut next = None;
    let mut rows = lines.peekable();
    let mut line = 1;
    while let Some(row) = rows.next() {
        line += 1;
        let last = rows.peek().is_none();
        let mut fields = row.split(',');
        let mut data = [0_u64; 15];
        for (i, value) in data.iter_mut().take(width).enumerate() {
            let raw = fields.next().ok_or_else(|| format!("short row {line}"))?;
            if last && i >= 3 && raw.is_empty() {
                continue;
            }
            *value = raw
                .parse()
                .map_err(|_| format!("invalid number on row {line}"))?;
        }
        if fields.next().is_some() || next.is_some_and(|n| n != data[0]) {
            return Err(format!("inconsistent frame trace on row {line}"));
        }
        if last {
            if row.split(',').skip(3).any(|field| !field.is_empty()) {
                return Err("missing final timestamp row".into());
            }
            break;
        }
        // GPU work and JFR events can overlap the CPU phases.
        let phases = &data[3..11];
        let interval = phases
            .iter()
            .try_fold(data[1], |n, &v| n.checked_add(v))
            .ok_or("interval overflow")?;
        next = Some(data[0].checked_add(interval).ok_or("timestamp overflow")?);
        if interval == 0 || data[12] > data[7] {
            return Err(format!("invalid timings on row {line}"));
        }
        result.intervals.push(interval);
        result.slow += usize::from(interval > 1_000_000_000 / 60);
        result.long += usize::from(interval > 50_000_000);
        result.chunks = result
            .chunks
            .checked_add(data[11])
            .ok_or("chunk count overflow")?;
        result.max_count = result.max_count.max(data[11]);
        result.max_handler = result.max_handler.max(data[12]);
        result.peak = result.peak.max(data[7]);
        if interval > result.worst {
            result.worst = interval;
            result.dominant = PHASES
                .into_iter()
                .zip(phases.iter().copied())
                .chain([("render", data[1])])
                .max_by_key(|p| p.1)
                .unwrap()
                .0;
            result.gc = profile.then_some(data[13]);
            result.wait = profile.then_some(data[14]);
        }
    }
    if result.intervals.is_empty() {
        return Err("no complete intervals".into());
    }
    result.intervals.sort_unstable();
    Ok(result)
}

fn ms(ns: u64) -> String {
    format!("{:.3}", ns as f64 / 1e6)
}

fn report(path: &Path) -> Result<(), String> {
    let s = read(&fs::read_to_string(path).map_err(|e| e.to_string())?)?;
    let p99 = s.intervals[s.intervals.len() * 99 / 100];
    let optional = |v: Option<u64>| v.map(ms).unwrap_or_else(|| "-".into());
    println!(
        "{}\t{}\t{}\t{}\t{}\t{}\t{}\t{}\t{}\t{}\t{}\t{}",
        path.display(),
        s.chunks,
        s.max_count,
        ms(s.max_handler),
        ms(s.peak),
        ms(p99),
        s.slow,
        s.long,
        ms(s.worst),
        s.dominant,
        optional(s.gc),
        optional(s.wait)
    );
    Ok(())
}

fn main() -> ExitCode {
    let mut files = env::args_os().skip(1).peekable();
    if files.peek().is_none() {
        eprintln!("Pass one or more benchmark CSV files.");
        return ExitCode::FAILURE;
    }
    println!(
        "trace\tchunks\tmax/frame\tsingle_ms\tchunks_ms\tp99_ms\t>16.67\t>50\tworst_ms\tphase\tgc_ms\twait_ms"
    );
    for file in files {
        let path = Path::new(&file);
        if let Err(e) = report(path) {
            eprintln!("{}: {e}", path.display());
            return ExitCode::FAILURE;
        }
    }
    ExitCode::SUCCESS
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn checks_phase_totals_and_excludes_gpu_and_overlaps() {
        let trace = format!(
            "{HEADER},gc_ns,wait_ns\n0,1,999,0,0,0,0,50000000,0,0,0,2,30000000,22,33\n50000001,1,1,,,,,,,,,,,,"
        );
        let s = read(&trace).unwrap();
        assert_eq!((s.long, s.slow, s.chunks), (1, 1, 2));
        assert_eq!(
            (s.worst, s.dominant, s.gc, s.wait),
            (50_000_001, "chunks", Some(22), Some(33))
        );
        assert!(read(&trace.replace("50000001", "50000002")).is_err());
    }

    #[test]
    fn accepts_unprofiled_rows_and_rejects_truncation() {
        let trace = format!("{HEADER}\n1,7,2,1,0,0,0,0,0,0,0,0,0\n9,1,1,,,,,,,,,,");
        let s = read(&trace).unwrap();
        assert_eq!((s.worst, s.dominant, s.gc), (8, "render", None));
        assert!(read(trace.trim_end_matches(',')).is_err());
        assert!(read(&trace.replace("9,1,1", "bad,1,1")).is_err());
    }
}
