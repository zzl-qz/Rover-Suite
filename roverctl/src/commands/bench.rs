use std::io::Write;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::{Duration, Instant};

use crate::cli::{BenchArgs, GlobalOptions};
use crate::error::CliError;
use crate::http::{HttpConnection, HttpRequest, ParsedUrl, ADMIN_TOKEN_HEADER};
use crate::output::{format_bytes, format_bytes_per_sec, Style};

/// Computed latency percentiles in milliseconds.
#[derive(Debug, Clone, PartialEq)]
pub struct LatencyStats {
    pub count: usize,
    pub min_ms: f64,
    pub avg_ms: f64,
    pub p50_ms: f64,
    pub p90_ms: f64,
    pub p95_ms: f64,
    pub p99_ms: f64,
    pub max_ms: f64,
}

#[derive(Debug, Default, Clone)]
pub struct BenchSummary {
    pub total_requests: usize,
    pub completed: usize,
    pub status_2xx: usize,
    pub status_3xx: usize,
    pub status_4xx: usize,
    pub status_5xx: usize,
    pub status_other: usize,
    pub errors: usize,
    pub total_bytes_read: u64,
    pub keep_alive_reuses: usize,
    pub elapsed: Duration,
    pub latency: Option<LatencyStats>,
}

#[derive(Default)]
struct WorkerResult {
    latencies_us: Vec<u64>,
    status_2xx: usize,
    status_3xx: usize,
    status_4xx: usize,
    status_5xx: usize,
    status_other: usize,
    errors: usize,
    bytes_read: u64,
    keep_alive_reuses: usize,
    first_error: Option<String>,
}

pub fn run(args: &BenchArgs, global: &GlobalOptions, style: Style) -> Result<(), CliError> {
    let mut stdout = std::io::stdout().lock();
    run_with_writer(args, global, style, &mut stdout)
}

pub fn run_with_writer<W: Write>(
    args: &BenchArgs,
    global: &GlobalOptions,
    style: Style,
    out: &mut W,
) -> Result<(), CliError> {
    let summary = execute_bench(args, global)?;
    render_bench_report(args, &summary, style, out)?;

    if summary.completed == 0 && summary.errors > 0 {
        return Err(CliError::new(
            "all benchmark requests failed; check target URL and connectivity",
        ));
    }
    Ok(())
}

pub fn execute_bench(args: &BenchArgs, global: &GlobalOptions) -> Result<BenchSummary, CliError> {
    let url = ParsedUrl::parse(&args.url)
        .map_err(|e| CliError::usage(format!("invalid bench --url: {e}")))?;
    let addrs = Arc::new(
        url.resolve_addrs()
            .map_err(|e| CliError::new(format!("cannot resolve target {}: {e}", args.url)))?,
    );

    let mut req = HttpRequest::new(&args.method, url)
        .keep_alive(args.keep_alive)
        .body(args.body.clone());
    for (k, v) in &args.headers {
        req.headers.push((k.clone(), v.clone()));
    }
    if let Some(ref token) = global.token {
        if !req.has_header(ADMIN_TOKEN_HEADER) {
            req.headers
                .push((ADMIN_TOKEN_HEADER.to_string(), token.clone()));
        }
    }

    let encoded_req = Arc::new(req.encode());
    let method = Arc::new(args.method.clone());
    let timeout = Duration::from_millis(global.timeout_ms);
    let total_requests = args.requests;
    let worker_count = args.concurrency.min(total_requests).max(1);
    let keep_alive = args.keep_alive;
    let counter = Arc::new(AtomicUsize::new(0));

    let started = Instant::now();
    let mut handles = Vec::with_capacity(worker_count);

    for _ in 0..worker_count {
        let addrs = Arc::clone(&addrs);
        let encoded_req = Arc::clone(&encoded_req);
        let method = Arc::clone(&method);
        let counter = Arc::clone(&counter);
        let expected_per_worker = (total_requests / worker_count) + 8;

        handles.push(thread::spawn(move || {
            let mut local = WorkerResult {
                latencies_us: Vec::with_capacity(expected_per_worker),
                ..Default::default()
            };
            let mut conn: Option<HttpConnection> = None;

            loop {
                let idx = counter.fetch_add(1, Ordering::Relaxed);
                if idx >= total_requests {
                    break;
                }

                let req_start = Instant::now();
                let mut reused = false;

                let attempt_res = match conn.as_mut() {
                    Some(existing) => {
                        reused = true;
                        match existing.send_encoded(&encoded_req, &method) {
                            Ok(resp) => Ok(resp),
                            Err(err) if err.retryable_eof => {
                                // Server closed idle keep-alive socket; reconnect once transparently.
                                conn = None;
                                reused = false;
                                match HttpConnection::connect_addrs(&addrs, timeout) {
                                    Ok(mut fresh) => {
                                        let r = fresh.send_encoded(&encoded_req, &method);
                                        if r.is_ok() {
                                            conn = Some(fresh);
                                        }
                                        r
                                    }
                                    Err(connect_err) => Err(connect_err),
                                }
                            }
                            Err(err) => {
                                conn = None;
                                Err(err)
                            }
                        }
                    }
                    None => match HttpConnection::connect_addrs(&addrs, timeout) {
                        Ok(mut fresh) => {
                            let r = fresh.send_encoded(&encoded_req, &method);
                            if r.is_ok() {
                                conn = Some(fresh);
                            }
                            r
                        }
                        Err(err) => Err(err),
                    },
                };

                let elapsed_us = req_start.elapsed().as_micros() as u64;

                match attempt_res {
                    Ok(resp) => {
                        local.latencies_us.push(elapsed_us);
                        local.bytes_read += resp.raw_bytes_read as u64;
                        if reused {
                            local.keep_alive_reuses += 1;
                        }
                        match resp.status {
                            200..=299 => local.status_2xx += 1,
                            300..=399 => local.status_3xx += 1,
                            400..=499 => local.status_4xx += 1,
                            500..=599 => local.status_5xx += 1,
                            _ => local.status_other += 1,
                        }
                        if !keep_alive || !resp.keep_alive {
                            conn = None;
                        }
                    }
                    Err(err) => {
                        local.errors += 1;
                        if local.first_error.is_none() {
                            local.first_error = Some(err.message);
                        }
                        conn = None;
                    }
                }
            }
            local
        }));
    }

    let mut all_latencies: Vec<u64> = Vec::with_capacity(total_requests);
    let mut summary = BenchSummary {
        total_requests,
        ..Default::default()
    };

    for handle in handles {
        let worker = handle
            .join()
            .map_err(|_| CliError::new("benchmark worker thread panicked"))?;
        summary.status_2xx += worker.status_2xx;
        summary.status_3xx += worker.status_3xx;
        summary.status_4xx += worker.status_4xx;
        summary.status_5xx += worker.status_5xx;
        summary.status_other += worker.status_other;
        summary.errors += worker.errors;
        summary.total_bytes_read += worker.bytes_read;
        summary.keep_alive_reuses += worker.keep_alive_reuses;
        all_latencies.extend(worker.latencies_us);
    }

    summary.elapsed = started.elapsed();
    summary.completed = all_latencies.len();
    summary.latency = compute_percentiles(&mut all_latencies);

    Ok(summary)
}

/// Computes exact latency distribution stats (ms) from raw microsecond samples.
pub fn compute_percentiles(samples_us: &mut [u64]) -> Option<LatencyStats> {
    if samples_us.is_empty() {
        return None;
    }
    samples_us.sort_unstable();
    let count = samples_us.len();
    let sum_us: u128 = samples_us.iter().map(|&v| v as u128).sum();

    Some(LatencyStats {
        count,
        min_ms: us_to_ms(samples_us[0]),
        avg_ms: (sum_us as f64) / (count as f64) / 1_000.0,
        p50_ms: us_to_ms(percentile_value(samples_us, 50.0)),
        p90_ms: us_to_ms(percentile_value(samples_us, 90.0)),
        p95_ms: us_to_ms(percentile_value(samples_us, 95.0)),
        p99_ms: us_to_ms(percentile_value(samples_us, 99.0)),
        max_ms: us_to_ms(samples_us[count - 1]),
    })
}

fn percentile_value(sorted: &[u64], pct: f64) -> u64 {
    debug_assert!(!sorted.is_empty());
    let rank = ((pct / 100.0) * sorted.len() as f64).ceil() as usize;
    let idx = rank.saturating_sub(1).min(sorted.len() - 1);
    sorted[idx]
}

fn us_to_ms(us: u64) -> f64 {
    (us as f64) / 1_000.0
}

fn render_bench_report<W: Write>(
    args: &BenchArgs,
    s: &BenchSummary,
    style: Style,
    out: &mut W,
) -> Result<(), CliError> {
    let elapsed_secs = s.elapsed.as_secs_f64().max(1e-9);
    let qps = (s.completed as f64) / elapsed_secs;
    let bytes_per_sec = (s.total_bytes_read as f64) / elapsed_secs;

    writeln!(
        out,
        "{} {} {}",
        style.bold("Rover Benchmark"),
        style.cyan(&args.method),
        args.url
    )?;
    writeln!(out, "{}", "-".repeat(64))?;
    writeln!(
        out,
        "  Concurrency:   {} workers ({})",
        args.concurrency,
        if args.keep_alive {
            "HTTP/1.1 Keep-Alive"
        } else {
            "Connection: close"
        }
    )?;
    writeln!(
        out,
        "  Requests:      {} completed / {} planned (errors: {})",
        s.completed, s.total_requests, s.errors
    )?;
    writeln!(out, "  Total Time:    {:.3} s", elapsed_secs)?;
    writeln!(
        out,
        "  QPS:           {} req/s",
        style.green(&format!("{qps:.2}"))
    )?;
    writeln!(
        out,
        "  Throughput:    {} ({} total read)",
        format_bytes_per_sec(bytes_per_sec),
        format_bytes(s.total_bytes_read)
    )?;
    if args.keep_alive {
        writeln!(out, "  Conn Reuses:   {}", s.keep_alive_reuses)?;
    }

    writeln!(out, "{}", "-".repeat(64))?;
    writeln!(
        out,
        "  Status Codes:  2xx={}  3xx={}  4xx={}  5xx={}  errors={}",
        style.green(&s.status_2xx.to_string()),
        s.status_3xx,
        if s.status_4xx > 0 {
            style.yellow(&s.status_4xx.to_string())
        } else {
            "0".to_string()
        },
        if s.status_5xx > 0 {
            style.red(&s.status_5xx.to_string())
        } else {
            "0".to_string()
        },
        if s.errors > 0 {
            style.red(&s.errors.to_string())
        } else {
            "0".to_string()
        },
    )?;

    if let Some(ref lat) = s.latency {
        writeln!(out, "{}", "-".repeat(64))?;
        writeln!(out, "  Latency Distribution (ms):")?;
        writeln!(
            out,
            "    Min: {:>8.2}   Avg: {:>8.2}   Max: {:>8.2}",
            lat.min_ms, lat.avg_ms, lat.max_ms
        )?;
        writeln!(
            out,
            "    P50: {:>8.2}   P90: {:>8.2}   P95: {:>8.2}   P99: {:>8.2}",
            lat.p50_ms, lat.p90_ms, lat.p95_ms, lat.p99_ms
        )?;
    }
    writeln!(out, "{}", "-".repeat(64))?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn computes_exact_latency_percentiles() {
        // 100 samples: 1ms, 2ms, ..., 100ms in reverse order to verify sorting.
        let mut samples: Vec<u64> = (1..=100).rev().map(|ms| ms * 1_000).collect();
        let stats = compute_percentiles(&mut samples).unwrap();
        assert_eq!(stats.count, 100);
        assert!((stats.min_ms - 1.0).abs() < 1e-6);
        assert!((stats.avg_ms - 50.5).abs() < 1e-6);
        assert!((stats.p50_ms - 50.0).abs() < 1e-6);
        assert!((stats.p90_ms - 90.0).abs() < 1e-6);
        assert!((stats.p95_ms - 95.0).abs() < 1e-6);
        assert!((stats.p99_ms - 99.0).abs() < 1e-6);
        assert!((stats.max_ms - 100.0).abs() < 1e-6);
    }

    #[test]
    fn returns_none_for_empty_samples() {
        let mut empty: Vec<u64> = Vec::new();
        assert!(compute_percentiles(&mut empty).is_none());
    }
}
