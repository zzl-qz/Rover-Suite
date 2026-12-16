use std::collections::HashMap;
use std::io::{BufRead, BufReader, Cursor, Read, Write};
use std::net::{SocketAddr, TcpListener, TcpStream};
use std::path::PathBuf;
use std::process::Command;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use roverctl::cli::{ApplyArgs, BenchArgs, DiffArgs, DoctorArgs, GlobalOptions};
use roverctl::commands;
use roverctl::json::JsonValue;
use roverctl::output::Style;

/// Captured HTTP request received by the mock server.
#[derive(Debug, Clone)]
struct RecordedRequest {
    method: String,
    path: String,
    headers: HashMap<String, String>,
    body: String,
}

#[derive(Debug, Clone)]
struct MockResponse {
    status: u16,
    reason: &'static str,
    body: String,
    chunked: bool,
    keep_alive: bool,
}

impl MockResponse {
    fn json(status: u16, reason: &'static str, body: impl Into<String>) -> Self {
        Self {
            status,
            reason,
            body: body.into(),
            chunked: false,
            keep_alive: true,
        }
    }

    fn chunked_json(body: impl Into<String>) -> Self {
        Self {
            status: 200,
            reason: "OK",
            body: body.into(),
            chunked: true,
            keep_alive: true,
        }
    }
}

type HandlerFn = dyn Fn(&RecordedRequest) -> MockResponse + Send + Sync + 'static;

/// Lightweight multi-threaded HTTP/1.1 Keep-Alive mock server written purely in Rust std.
struct MockHttpServer {
    addr: SocketAddr,
    shutdown: Arc<AtomicBool>,
    recorded: Arc<Mutex<Vec<RecordedRequest>>>,
    connections_accepted: Arc<AtomicUsize>,
    accept_thread: Option<thread::JoinHandle<()>>,
}

impl MockHttpServer {
    fn start<F>(handler: F) -> Self
    where
        F: Fn(&RecordedRequest) -> MockResponse + Send + Sync + 'static,
    {
        let listener = TcpListener::bind("127.0.0.1:0").expect("bind ephemeral port");
        let addr = listener.local_addr().unwrap();
        listener.set_nonblocking(true).unwrap();

        let shutdown = Arc::new(AtomicBool::new(false));
        let recorded = Arc::new(Mutex::new(Vec::new()));
        let connections_accepted = Arc::new(AtomicUsize::new(0));
        let handler: Arc<HandlerFn> = Arc::new(handler);

        let shutdown_bg = Arc::clone(&shutdown);
        let recorded_bg = Arc::clone(&recorded);
        let conns_bg = Arc::clone(&connections_accepted);
        let handler_bg = Arc::clone(&handler);

        let accept_thread = thread::spawn(move || {
            while !shutdown_bg.load(Ordering::Relaxed) {
                match listener.accept() {
                    Ok((stream, _)) => {
                        conns_bg.fetch_add(1, Ordering::Relaxed);
                        let rec = Arc::clone(&recorded_bg);
                        let h = Arc::clone(&handler_bg);
                        let sd = Arc::clone(&shutdown_bg);
                        thread::spawn(move || handle_client(stream, h, rec, sd));
                    }
                    Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                        thread::sleep(Duration::from_millis(2));
                    }
                    Err(_) => break,
                }
            }
        });

        Self {
            addr,
            shutdown,
            recorded,
            connections_accepted,
            accept_thread: Some(accept_thread),
        }
    }

    fn base_url(&self) -> String {
        format!("http://{}", self.addr)
    }

    fn requests(&self) -> Vec<RecordedRequest> {
        self.recorded.lock().unwrap().clone()
    }

    fn connection_count(&self) -> usize {
        self.connections_accepted.load(Ordering::Relaxed)
    }
}

impl Drop for MockHttpServer {
    fn drop(&mut self) {
        self.shutdown.store(true, Ordering::Relaxed);
        let _ = TcpStream::connect(self.addr);
        if let Some(handle) = self.accept_thread.take() {
            let _ = handle.join();
        }
    }
}

fn handle_client(
    stream: TcpStream,
    handler: Arc<HandlerFn>,
    recorded: Arc<Mutex<Vec<RecordedRequest>>>,
    shutdown: Arc<AtomicBool>,
) {
    // On macOS/BSD, sockets accepted from a non-blocking listener inherit O_NONBLOCK.
    let _ = stream.set_nonblocking(false);
    let _ = stream.set_nodelay(true);
    let _ = stream.set_read_timeout(Some(Duration::from_secs(2)));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(2)));
    let mut reader = BufReader::new(stream);

    while !shutdown.load(Ordering::Relaxed) {
        let mut req_line = String::new();
        match reader.read_line(&mut req_line) {
            Ok(0) => break,
            Ok(_) => {}
            Err(_) => break,
        }
        let parts: Vec<&str> = req_line.split_whitespace().collect();
        if parts.len() < 2 {
            break;
        }
        let method = parts[0].to_string();
        let path = parts[1].to_string();

        let mut headers = HashMap::new();
        loop {
            let mut line = String::new();
            if reader.read_line(&mut line).unwrap_or(0) == 0 {
                return;
            }
            let trimmed = line.trim_end_matches(['\r', '\n']);
            if trimmed.is_empty() {
                break;
            }
            if let Some((k, v)) = trimmed.split_once(':') {
                headers.insert(k.trim().to_ascii_lowercase(), v.trim().to_string());
            }
        }

        let content_len: usize = headers
            .get("content-length")
            .and_then(|v| v.parse().ok())
            .unwrap_or(0);
        let mut body_bytes = vec![0u8; content_len];
        if content_len > 0 && reader.read_exact(&mut body_bytes).is_err() {
            break;
        }
        let client_close = headers
            .get("connection")
            .is_some_and(|v| v.eq_ignore_ascii_case("close"));

        let req = RecordedRequest {
            method,
            path,
            headers,
            body: String::from_utf8_lossy(&body_bytes).into_owned(),
        };
        recorded.lock().unwrap().push(req.clone());

        let resp = handler(&req);
        let keep_alive = resp.keep_alive && !client_close;
        let conn_hdr = if keep_alive { "keep-alive" } else { "close" };

        let mut wire = Vec::new();
        if resp.chunked {
            wire.extend_from_slice(
                format!(
                    "HTTP/1.1 {} {}\r\nContent-Type: application/json\r\nTransfer-Encoding: chunked\r\nConnection: {}\r\n\r\n",
                    resp.status, resp.reason, conn_hdr
                )
                .as_bytes(),
            );
            let bytes = resp.body.as_bytes();
            let mid = bytes.len() / 2;
            if mid > 0 {
                wire.extend_from_slice(format!("{:x}\r\n", mid).as_bytes());
                wire.extend_from_slice(&bytes[..mid]);
                wire.extend_from_slice(b"\r\n");
            }
            if bytes.len() > mid {
                wire.extend_from_slice(format!("{:x}\r\n", bytes.len() - mid).as_bytes());
                wire.extend_from_slice(&bytes[mid..]);
                wire.extend_from_slice(b"\r\n");
            }
            wire.extend_from_slice(b"0\r\n\r\n");
        } else {
            wire.extend_from_slice(
                format!(
                    "HTTP/1.1 {} {}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: {}\r\n\r\n",
                    resp.status,
                    resp.reason,
                    resp.body.len(),
                    conn_hdr
                )
                .as_bytes(),
            );
            wire.extend_from_slice(resp.body.as_bytes());
        }

        if reader.get_mut().write_all(&wire).is_err() || reader.get_mut().flush().is_err() {
            break;
        }
        if !keep_alive {
            break;
        }
    }
}

fn write_temp_file(prefix: &str, content: &str) -> PathBuf {
    static COUNTER: AtomicUsize = AtomicUsize::new(0);
    let ts = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_nanos();
    let seq = COUNTER.fetch_add(1, Ordering::Relaxed);
    let path = std::env::temp_dir().join(format!("roverctl-{prefix}-{ts}-{seq}.json"));
    std::fs::write(&path, content).expect("write temp routes file");
    path
}

fn make_global(gateway: String, nameserver: String, ns_explicit: bool, token: Option<&str>) -> GlobalOptions {
    GlobalOptions {
        gateway,
        nameserver,
        nameserver_explicit: ns_explicit,
        token: token.map(str::to_string),
        timeout_ms: 3_000,
        no_color: true,
    }
}

#[test]
fn diff_renders_add_update_remove_and_handles_validation_errors() {
    let server = MockHttpServer::start(|req| {
        if req.headers.get("x-rover-admin-token").map(String::as_str) != Some("gw-secret") {
            return MockResponse::json(401, "Unauthorized", r#"{"message":"token mismatch"}"#);
        }
        assert_eq!(req.method, "POST");
        assert_eq!(req.path, "/_manage/routes/preview");
        let parsed = JsonValue::parse(&req.body).expect("valid JSON request body");
        let routes = parsed.get_array("routes").expect("routes array");
        if routes.is_empty() {
            return MockResponse::json(
                400,
                "Bad Request",
                r#"{"message":"routes cannot be empty in test"}"#,
            );
        }
        if routes[0].get_str("id") == Some("unchanged") {
            return MockResponse::chunked_json(
                r#"{"revision":4,"changes":[],"changeCount":0,"message":"no diff"}"#,
            );
        }
        MockResponse::chunked_json(
            r#"{
                "revision": 4,
                "changes": [
                    {"kind":"ADDED","routeId":"pay-api","businessPrefix":"/api/pay","detail":""},
                    {"kind":"MODIFIED","routeId":"order-api","businessPrefix":"/api/orders","detail":"weight: 50 -> 100"},
                    {"kind":"REMOVED","routeId":"legacy","businessPrefix":"/legacy","detail":""}
                ],
                "changeCount": 3
            }"#,
        )
    });

    // Test array input [...]
    let file_arr = write_temp_file(
        "diff-arr",
        r#"[{"id":"pay-api","businessPrefix":"/api/pay"}]"#,
    );
    let global = make_global(server.base_url(), "http://127.0.0.1:8889".into(), false, Some("gw-secret"));
    let mut out = Vec::new();
    commands::diff::run_with_writer(
        &DiffArgs {
            file: file_arr.to_string_lossy().into_owned(),
        },
        &global,
        Style::plain(),
        &mut out,
    )
    .expect("diff should succeed");
    let text = String::from_utf8(out).unwrap();
    assert!(text.contains("+ ADD"));
    assert!(text.contains("pay-api (/api/pay)"));
    assert!(text.contains("~ UPDATE"));
    assert!(text.contains("weight: 50 -> 100"));
    assert!(text.contains("- REMOVE"));
    assert!(text.contains("+1 added, ~1 updated, -1 removed"));

    // Test wrapped object {"routes": [...]} returning No changes
    let file_obj = write_temp_file(
        "diff-obj",
        r#"{"routes":[{"id":"unchanged","businessPrefix":"/same"}]}"#,
    );
    let mut out2 = Vec::new();
    commands::diff::run_with_writer(
        &DiffArgs {
            file: file_obj.to_string_lossy().into_owned(),
        },
        &global,
        Style::plain(),
        &mut out2,
    )
    .expect("no-change diff should succeed");
    assert!(String::from_utf8(out2).unwrap().contains("No changes"));

    // Test validation error -> non-zero error
    let file_empty = write_temp_file("diff-empty", r#"[]"#);
    let mut out3 = Vec::new();
    let err = commands::diff::run_with_writer(
        &DiffArgs {
            file: file_empty.to_string_lossy().into_owned(),
        },
        &global,
        Style::plain(),
        &mut out3,
    )
    .expect_err("400 validation must fail");
    assert!(err.message.contains("400"));
    assert!(err.message.contains("routes cannot be empty"));

    let _ = std::fs::remove_file(file_arr);
    let _ = std::fs::remove_file(file_obj);
    let _ = std::fs::remove_file(file_empty);
}

#[test]
fn apply_fetches_revision_sends_token_handles_replay_and_conflict() {
    let revision = Arc::new(Mutex::new(7i64));
    let seen_ops = Arc::new(Mutex::new(HashMap::<String, i64>::new()));

    let rev_clone = Arc::clone(&revision);
    let ops_clone = Arc::clone(&seen_ops);

    let server = MockHttpServer::start(move |req| {
        if req.headers.get("x-rover-admin-token").map(String::as_str) != Some("apply-token") {
            return MockResponse::json(401, "Unauthorized", r#"{"message":"bad admin token"}"#);
        }
        match (req.method.as_str(), req.path.as_str()) {
            ("GET", "/_manage/routes") => {
                let cur = *rev_clone.lock().unwrap();
                MockResponse::json(
                    200,
                    "OK",
                    format!(r#"{{"revision":{cur},"routeCount":1,"routes":[]}}"#),
                )
            }
            ("PUT", "/_manage/routes") => {
                let body = JsonValue::parse(&req.body).unwrap();
                let req_rev = body.get_i64("revision").unwrap();
                let op_id = body.get_str("operationId").unwrap().to_string();
                let routes = body.get_array("routes").unwrap();

                let mut ops = ops_clone.lock().unwrap();
                if let Some(&applied_rev) = ops.get(&op_id) {
                    return MockResponse::json(
                        200,
                        "OK",
                        format!(
                            r#"{{"status":"REPLAYED","revision":{applied_rev},"operationId":"{op_id}","routeCount":{},"message":"idempotent replay"}}"#,
                            routes.len()
                        ),
                    );
                }

                let mut cur = rev_clone.lock().unwrap();
                if routes
                    .first()
                    .and_then(|r| r.get_str("id"))
                    == Some("force-conflict")
                {
                    return MockResponse::json(
                        409,
                        "Conflict",
                        format!(r#"{{"message":"revision conflict","currentRevision":{}}}"#, *cur + 2),
                    );
                }
                if req_rev != *cur {
                    return MockResponse::json(
                        409,
                        "Conflict",
                        format!(r#"{{"message":"stale revision","currentRevision":{}}}"#, *cur),
                    );
                }
                *cur += 1;
                let next = *cur;
                ops.insert(op_id.clone(), next);
                MockResponse::json(
                    200,
                    "OK",
                    format!(
                        r#"{{"status":"APPLIED","revision":{next},"operationId":"{op_id}","routeCount":{},"message":"applied"}}"#,
                        routes.len()
                    ),
                )
            }
            _ => MockResponse::json(404, "Not Found", r#"{"message":"not found"}"#),
        }
    });

    let file = write_temp_file(
        "apply-ok",
        r#"{"routes":[{"id":"user-api","businessPrefix":"/api/users"}]}"#,
    );
    let global = make_global(
        server.base_url(),
        "http://127.0.0.1:8889".into(),
        false,
        Some("apply-token"),
    );

    // 1. Apply with --yes and explicit operation-id -> APPLIED revision 8
    let mut out = Vec::new();
    let mut err_buf = Vec::new();
    let mut empty_in = Cursor::new(Vec::<u8>::new());
    commands::apply::run_with_io(
        &ApplyArgs {
            file: file.to_string_lossy().into_owned(),
            operation_id: Some("op-fixed-1".to_string()),
            yes: true,
        },
        &global,
        Style::plain(),
        &mut empty_in,
        &mut out,
        &mut err_buf,
    )
    .expect("apply should succeed");
    let text = String::from_utf8(out).unwrap();
    assert!(text.contains("status=APPLIED"));
    assert!(text.contains("revision=8"));
    assert!(text.contains("operationId=op-fixed-1"));

    // 2. Replay same operation-id via interactive confirmation ("y\n") -> REPLAYED
    let mut out_replay = Vec::new();
    let mut err_replay = Vec::new();
    let mut yes_in = Cursor::new(b"y\n".to_vec());
    commands::apply::run_with_io(
        &ApplyArgs {
            file: file.to_string_lossy().into_owned(),
            operation_id: Some("op-fixed-1".to_string()),
            yes: false,
        },
        &global,
        Style::plain(),
        &mut yes_in,
        &mut out_replay,
        &mut err_replay,
    )
    .expect("replayed apply should succeed");
    assert!(String::from_utf8(out_replay).unwrap().contains("status=REPLAYED"));
    assert!(String::from_utf8(err_replay).unwrap().contains("[y/N]"));

    // 3. Abort when user answers "n"
    let mut out_abort = Vec::new();
    let mut err_abort = Vec::new();
    let mut no_in = Cursor::new(b"n\n".to_vec());
    let abort_err = commands::apply::run_with_io(
        &ApplyArgs {
            file: file.to_string_lossy().into_owned(),
            operation_id: None,
            yes: false,
        },
        &global,
        Style::plain(),
        &mut no_in,
        &mut out_abort,
        &mut err_abort,
    )
    .expect_err("n must abort");
    assert!(abort_err.message.contains("aborted"));

    // 4. Conflict (HTTP 409) surfaces currentRevision clearly
    let file_conflict = write_temp_file(
        "apply-conflict",
        r#"[{"id":"force-conflict","businessPrefix":"/conflict"}]"#,
    );
    let mut out_c = Vec::new();
    let mut err_c = Vec::new();
    let mut empty_in2 = Cursor::new(Vec::<u8>::new());
    let conflict_err = commands::apply::run_with_io(
        &ApplyArgs {
            file: file_conflict.to_string_lossy().into_owned(),
            operation_id: None,
            yes: true,
        },
        &global,
        Style::plain(),
        &mut empty_in2,
        &mut out_c,
        &mut err_c,
    )
    .expect_err("409 conflict must fail");
    assert!(conflict_err.message.contains("409"));
    assert!(conflict_err.message.contains("currentRevision=10"));

    // Verify GET + PUT requests carried X-Rover-Admin-Token header
    let reqs = server.requests();
    assert!(reqs
        .iter()
        .all(|r| r.headers.get("x-rover-admin-token").map(String::as_str) == Some("apply-token")));

    let _ = std::fs::remove_file(file);
    let _ = std::fs::remove_file(file_conflict);
}

#[test]
fn doctor_reports_healthy_and_degraded_states_accurately() {
    let selfcheck_ok = Arc::new(AtomicBool::new(true));
    let sc_flag = Arc::clone(&selfcheck_ok);

    let gw_server = MockHttpServer::start(move |req| match req.path.as_str() {
        "/_manage/status" => MockResponse::json(
            200,
            "OK",
            r#"{"component":"gateway","up":true,"port":80,"discoveryType":"NAMESERVER","inflightUsed":3,"maxInflight":1024,"loadBalanceStrategy":"ROUND_ROBIN"}"#,
        ),
        "/_manage/routes" => MockResponse::json(
            200,
            "OK",
            r#"{"revision":12,"routeCount":4,"appliedOperationId":"op-12","routes":[]}"#,
        ),
        "/_manage/plugins" => MockResponse::json(
            200,
            "OK",
            r#"{"count":2,"plugins":[{"name":"jwt-auth"},{"name":"rate-limit"}],"pluginConfigs":{"public-api":{}}}"#,
        ),
        "/_manage/routes/instances/isolations" => MockResponse::json(
            200,
            "OK",
            r#"{"total":0,"isolations":[],"durable":true}"#,
        ),
        "/_manage/metrics/selfcheck" => {
            if sc_flag.load(Ordering::Relaxed) {
                MockResponse::json(
                    200,
                    "OK",
                    r#"{"ok":true,"checks":[{"name":"status_sum_equals_total","ok":true,"detail":"ok"}]}"#,
                )
            } else {
                MockResponse::json(
                    200,
                    "OK",
                    r#"{"ok":false,"checks":[{"name":"status_sum_equals_total","ok":false,"detail":"sum=9 total=10"}]}"#,
                )
            }
        }
        _ => MockResponse::json(404, "Not Found", r#"{"message":"unknown"}"#),
    });

    let ns_server = MockHttpServer::start(|req| match req.path.as_str() {
        "/_manage/status" => MockResponse::json(
            200,
            "OK",
            r#"{"component":"nameserver","up":true,"port":8888,"managePort":8889,"instanceCount":6,"pushEnabled":true}"#,
        ),
        _ => MockResponse::json(404, "Not Found", r#"{"message":"unknown"}"#),
    });

    let global = make_global(gw_server.base_url(), ns_server.base_url(), true, None);

    // 1. Healthy run -> exit 0
    let mut out_ok = Vec::new();
    commands::doctor::run_with_writer(
        &DoctorArgs {
            skip_nameserver: false,
        },
        &global,
        Style::plain(),
        &mut out_ok,
    )
    .expect("healthy cluster must return Ok");
    let ok_text = String::from_utf8(out_ok).unwrap();
    assert!(ok_text.contains("Overall: HEALTHY"));
    assert!(ok_text.contains("4 route(s), revision=12"));
    assert!(ok_text.contains("2 registered, 1 template(s)"));
    assert!(ok_text.contains("instances=6"));

    // 2. Degraded selfcheck -> exit 1 with warning detail
    selfcheck_ok.store(false, Ordering::Relaxed);
    let mut out_bad = Vec::new();
    let err = commands::doctor::run_with_writer(
        &DoctorArgs {
            skip_nameserver: false,
        },
        &global,
        Style::plain(),
        &mut out_bad,
    )
    .expect_err("failed selfcheck must return exit code 1");
    assert_eq!(err.exit_code, 1);
    let bad_text = String::from_utf8(out_bad).unwrap();
    assert!(bad_text.contains("Overall: DEGRADED"));
    assert!(bad_text.contains("status_sum_equals_total"));
}

#[test]
fn bench_runs_concurrent_keep_alive_traffic_and_reuses_connections() {
    let counter = Arc::new(AtomicUsize::new(0));
    let cnt = Arc::clone(&counter);

    let server = MockHttpServer::start(move |req| {
        assert_eq!(req.headers.get("x-bench-tag").map(String::as_str), Some("rover"));
        let n = cnt.fetch_add(1, Ordering::Relaxed);
        if n.rem_euclid(25) == 0 {
            MockResponse::json(404, "Not Found", r#"{"ok":false}"#)
        } else {
            MockResponse::json(200, "OK", r#"{"ok":true,"payload":"hello-rover"}"#)
        }
    });

    let bench_args = BenchArgs {
        url: format!("{}/api/ping", server.base_url()),
        concurrency: 8,
        requests: 200,
        method: "GET".to_string(),
        headers: vec![("X-Bench-Tag".to_string(), "rover".to_string())],
        body: Vec::new(),
        keep_alive: true,
    };
    let global = make_global("http://127.0.0.1:80".into(), "http://127.0.0.1:8889".into(), false, None);

    let summary = commands::bench::execute_bench(&bench_args, &global).expect("bench ok");
    assert_eq!(summary.completed, 200);
    assert_eq!(summary.errors, 0);
    assert_eq!(summary.status_4xx, 8);
    assert_eq!(summary.status_2xx, 192);
    assert!(summary.total_bytes_read > 0);
    // Keep-alive MUST dramatically reduce TCP connection count vs 200 requests.
    assert!(
        server.connection_count() <= 16,
        "expected keep-alive connection reuse, got {} connections for 200 requests",
        server.connection_count()
    );
    assert!(summary.keep_alive_reuses >= 180);

    let lat = summary.latency.expect("latency stats present");
    assert_eq!(lat.count, 200);
    assert!(lat.min_ms <= lat.p50_ms);
    assert!(lat.p50_ms <= lat.p90_ms);
    assert!(lat.p90_ms <= lat.p95_ms);
    assert!(lat.p95_ms <= lat.p99_ms);
    assert!(lat.p99_ms <= lat.max_ms);
}

#[test]
fn cli_binary_help_version_and_live_bench_smoke() {
    let bin = env!("CARGO_BIN_EXE_roverctl");

    let ver = Command::new(bin).arg("--version").output().expect("run --version");
    assert!(ver.status.success());
    assert!(String::from_utf8_lossy(&ver.stdout).contains("roverctl 0.1.0"));

    let help = Command::new(bin).arg("--help").output().expect("run --help");
    assert!(help.status.success());
    let help_str = String::from_utf8_lossy(&help.stdout);
    assert!(help_str.contains("diff"));
    assert!(help_str.contains("apply"));
    assert!(help_str.contains("doctor"));
    assert!(help_str.contains("bench"));

    let server = MockHttpServer::start(|_| MockResponse::json(200, "OK", r#"{"pong":true}"#));
    let out = Command::new(bin)
        .args([
            "bench",
            "--url",
            &format!("{}/ping", server.base_url()),
            "-c",
            "4",
            "-n",
            "40",
            "--no-color",
        ])
        .output()
        .expect("run roverctl bench");
    assert!(out.status.success(), "stderr: {}", String::from_utf8_lossy(&out.stderr));
    let stdout = String::from_utf8_lossy(&out.stdout);
    assert!(stdout.contains("40 completed / 40 planned"));
    assert!(stdout.contains("2xx=40"));
    assert!(stdout.contains("P99:"));
}

#[test]
fn doctor_static_discovery_skips_unreachable_nameserver_and_surfaces_active_isolations() {
    let gw_server = MockHttpServer::start(|req| match req.path.as_str() {
        "/_manage/status" => MockResponse::json(
            200,
            "OK",
            r#"{"component":"gateway","up":true,"port":80,"discoveryType":"STATIC","inflightUsed":0,"maxInflight":512,"loadBalanceStrategy":"ROUND_ROBIN"}"#,
        ),
        "/_manage/routes" => MockResponse::json(
            200,
            "OK",
            r#"{"revision":2,"routeCount":1,"routes":[]}"#,
        ),
        "/_manage/plugins" => MockResponse::json(
            200,
            "OK",
            r#"{"count":1,"plugins":[{"name":"cors"}],"pluginConfigs":{}}"#,
        ),
        "/_manage/routes/instances/isolations" => MockResponse::json(
            200,
            "OK",
            r#"{"total":1,"isolations":[{"routeId":"order-api","serviceName":"order-svc","host":"10.0.0.5","port":8080,"state":"ISOLATED","lifecycle":"ACTIVE","reason":"high-5xx"}],"durable":true}"#,
        ),
        "/_manage/metrics/selfcheck" => MockResponse::json(
            200,
            "OK",
            r#"{"ok":true,"checks":[{"name":"status_sum_equals_total","ok":true,"detail":"ok"}]}"#,
        ),
        _ => MockResponse::json(404, "Not Found", r#"{"message":"unknown"}"#),
    });

    // Bind & immediately release an unused port so nameserver is guaranteed unreachable.
    let dead_port = TcpListener::bind("127.0.0.1:0").unwrap().local_addr().unwrap().port();
    let global = make_global(
        gw_server.base_url(),
        format!("http://127.0.0.1:{dead_port}"),
        false,
        None,
    );

    let mut out = Vec::new();
    commands::doctor::run_with_writer(
        &DoctorArgs {
            skip_nameserver: false,
        },
        &global,
        Style::plain(),
        &mut out,
    )
    .expect("STATIC discovery with unreachable optional nameserver should remain healthy");

    let text = String::from_utf8(out).unwrap();
    assert!(text.contains("Overall: HEALTHY"));
    assert!(text.contains("1 active (durable=true)"));
    assert!(text.contains("Active isolation: route=order-api"));
    assert!(text.contains("SKIP"));
}

#[test]
fn cli_binary_env_vars_and_exit_codes_for_doctor_and_diff() {
    let bin = env!("CARGO_BIN_EXE_roverctl");
    let gw_server = MockHttpServer::start(|req| {
        if req.headers.get("x-rover-admin-token").map(String::as_str) != Some("env-tok") {
            return MockResponse::json(401, "Unauthorized", r#"{"message":"missing token"}"#);
        }
        match (req.method.as_str(), req.path.as_str()) {
            ("POST", "/_manage/routes/preview") => MockResponse::json(
                200,
                "OK",
                r#"{"revision":1,"changes":[{"kind":"ADDED","routeId":"demo","businessPrefix":"/demo","detail":""}],"changeCount":1}"#,
            ),
            ("GET", "/_manage/status") => MockResponse::json(
                200,
                "OK",
                r#"{"component":"gateway","up":true,"port":80,"discoveryType":"STATIC","inflightUsed":0,"maxInflight":128,"loadBalanceStrategy":"ROUND_ROBIN"}"#,
            ),
            ("GET", "/_manage/routes") => MockResponse::json(200, "OK", r#"{"revision":1,"routeCount":1,"routes":[]}"#),
            ("GET", "/_manage/plugins") => MockResponse::json(200, "OK", r#"{"count":0,"plugins":[],"pluginConfigs":{}}"#),
            ("GET", "/_manage/routes/instances/isolations") => {
                MockResponse::json(200, "OK", r#"{"total":0,"isolations":[],"durable":true}"#)
            }
            ("GET", "/_manage/metrics/selfcheck") => {
                MockResponse::json(200, "OK", r#"{"ok":true,"checks":[]}"#)
            }
            _ => MockResponse::json(404, "Not Found", r#"{"message":"not found"}"#),
        }
    });

    let routes_file = write_temp_file("bin-diff", r#"[{"id":"demo","businessPrefix":"/demo"}]"#);

    // Diff with ROVER_GATEWAY_URL + ROVER_ADMIN_TOKEN env vars -> exit 0
    let ok_diff = Command::new(bin)
        .args(["diff", "-f", &routes_file.to_string_lossy(), "--no-color"])
        .env("ROVER_GATEWAY_URL", gw_server.base_url())
        .env("ROVER_ADMIN_TOKEN", "env-tok")
        .output()
        .expect("run roverctl diff");
    assert!(ok_diff.status.success(), "stderr: {}", String::from_utf8_lossy(&ok_diff.stderr));
    assert!(String::from_utf8_lossy(&ok_diff.stdout).contains("+ ADD"));

    // Doctor with wrong token -> exit 1 (DEGRADED)
    let bad_doc = Command::new(bin)
        .args(["doctor", "--skip-nameserver", "--no-color"])
        .env("ROVER_GATEWAY_URL", gw_server.base_url())
        .env("ROVER_ADMIN_TOKEN", "wrong")
        .output()
        .expect("run roverctl doctor");
    assert_eq!(bad_doc.status.code(), Some(1));
    assert!(String::from_utf8_lossy(&bad_doc.stdout).contains("Overall: DEGRADED"));

    let _ = std::fs::remove_file(routes_file);
}
