use crate::error::CliError;

pub const DEFAULT_GATEWAY_URL: &str = "http://127.0.0.1:80";
pub const DEFAULT_NAMESERVER_URL: &str = "http://127.0.0.1:8889";
pub const DEFAULT_TIMEOUT_MS: u64 = 5_000;
pub const DEFAULT_BENCH_CONCURRENCY: usize = 16;
pub const DEFAULT_BENCH_REQUESTS: usize = 2_000;
pub const DEFAULT_BENCH_METHOD: &str = "GET";

pub const ENV_GATEWAY_URL: &str = "ROVER_GATEWAY_URL";
pub const ENV_NAMESERVER_URL: &str = "ROVER_NAMESERVER_URL";
pub const ENV_ADMIN_TOKEN: &str = "ROVER_ADMIN_TOKEN";

const ALLOWED_BENCH_METHODS: &[&str] = &["GET", "POST", "PUT", "DELETE", "HEAD", "PATCH"];

/// Environment variable reader trait so CLI parsing tests never mutate process env.
pub trait EnvProvider {
    fn get(&self, key: &str) -> Option<String>;
}

pub struct ProcessEnv;

impl EnvProvider for ProcessEnv {
    fn get(&self, key: &str) -> Option<String> {
        std::env::var(key).ok().filter(|v| !v.trim().is_empty())
    }
}

/// Global options shared across subcommands.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct GlobalOptions {
    pub gateway: String,
    pub nameserver: String,
    pub nameserver_explicit: bool,
    pub token: Option<String>,
    pub timeout_ms: u64,
    pub no_color: bool,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DiffArgs {
    pub file: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ApplyArgs {
    pub file: String,
    pub operation_id: Option<String>,
    pub yes: bool,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DoctorArgs {
    pub skip_nameserver: bool,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BenchArgs {
    pub url: String,
    pub concurrency: usize,
    pub requests: usize,
    pub method: String,
    pub headers: Vec<(String, String)>,
    pub body: Vec<u8>,
    pub keep_alive: bool,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Command {
    Diff(DiffArgs),
    Apply(ApplyArgs),
    Doctor(DoctorArgs),
    Bench(BenchArgs),
    Help(Option<String>),
    Version,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ParsedCli {
    pub global: GlobalOptions,
    pub command: Command,
}

pub fn parse_from_env(args: &[String]) -> Result<ParsedCli, CliError> {
    parse_args(args, &ProcessEnv)
}

pub fn parse_args(args: &[String], env: &dyn EnvProvider) -> Result<ParsedCli, CliError> {
    let mut global = GlobalOptions {
        gateway: env
            .get(ENV_GATEWAY_URL)
            .unwrap_or_else(|| DEFAULT_GATEWAY_URL.to_string()),
        nameserver: env
            .get(ENV_NAMESERVER_URL)
            .unwrap_or_else(|| DEFAULT_NAMESERVER_URL.to_string()),
        nameserver_explicit: env.get(ENV_NAMESERVER_URL).is_some(),
        token: env.get(ENV_ADMIN_TOKEN),
        timeout_ms: DEFAULT_TIMEOUT_MS,
        no_color: false,
    };

    // Skip argv[0] if present.
    let raw = if args.is_empty() { &[][..] } else { &args[1..] };
    if raw.is_empty() {
        return Ok(ParsedCli {
            global,
            command: Command::Help(None),
        });
    }

    let mut idx = 0;
    let mut subcommand: Option<String> = None;
    let mut sub_args: Vec<String> = Vec::new();

    // First pass: extract leading global options until subcommand is encountered.
    while idx < raw.len() {
        let arg = &raw[idx];
        if subcommand.is_none() {
            if arg == "-h" || arg == "--help" {
                return Ok(ParsedCli {
                    global,
                    command: Command::Help(None),
                });
            }
            if arg == "-V" || arg == "--version" {
                return Ok(ParsedCli {
                    global,
                    command: Command::Version,
                });
            }
            if let Some(consumed) = try_consume_global(raw, idx, &mut global)? {
                idx += consumed;
                continue;
            }
            if arg.starts_with('-') {
                return Err(CliError::usage(format!(
                    "unknown global option '{arg}'. Run `roverctl --help` for usage."
                )));
            }
            subcommand = Some(arg.clone());
            idx += 1;
        } else {
            sub_args.push(arg.clone());
            idx += 1;
        }
    }

    let Some(cmd_name) = subcommand else {
        return Ok(ParsedCli {
            global,
            command: Command::Help(None),
        });
    };

    if cmd_name == "help" {
        let topic = sub_args.first().cloned();
        return Ok(ParsedCli {
            global,
            command: Command::Help(topic),
        });
    }

    // Check if user requested help on this subcommand.
    if sub_args.iter().any(|a| a == "-h" || a == "--help") {
        return Ok(ParsedCli {
            global,
            command: Command::Help(Some(cmd_name)),
        });
    }

    let command = match cmd_name.as_str() {
        "diff" => Command::Diff(parse_diff(&sub_args, &mut global)?),
        "apply" => Command::Apply(parse_apply(&sub_args, &mut global)?),
        "doctor" => Command::Doctor(parse_doctor(&sub_args, &mut global)?),
        "bench" => Command::Bench(parse_bench(&sub_args, &mut global)?),
        other => {
            return Err(CliError::usage(format!(
                "unknown subcommand '{other}'. Available commands: diff, apply, doctor, bench"
            )));
        }
    };

    Ok(ParsedCli { global, command })
}

fn try_consume_global(
    args: &[String],
    idx: usize,
    global: &mut GlobalOptions,
) -> Result<Option<usize>, CliError> {
    let arg = &args[idx];
    if arg == "--no-color" {
        global.no_color = true;
        return Ok(Some(1));
    }
    if let Some((val, step)) = take_option_value(args, idx, "--gateway", None)? {
        global.gateway = val;
        return Ok(Some(step));
    }
    if let Some((val, step)) = take_option_value(args, idx, "--nameserver", None)? {
        global.nameserver = val;
        global.nameserver_explicit = true;
        return Ok(Some(step));
    }
    if let Some((val, step)) = take_option_value(args, idx, "--token", None)? {
        global.token = if val.trim().is_empty() {
            None
        } else {
            Some(val)
        };
        return Ok(Some(step));
    }
    if let Some((val, step)) = take_option_value(args, idx, "--timeout-ms", None)? {
        let ms: u64 = val
            .parse()
            .map_err(|_| CliError::usage(format!("invalid --timeout-ms value '{val}'")))?;
        if ms == 0 {
            return Err(CliError::usage("--timeout-ms must be greater than 0"));
        }
        global.timeout_ms = ms;
        return Ok(Some(step));
    }
    Ok(None)
}

fn parse_diff(args: &[String], global: &mut GlobalOptions) -> Result<DiffArgs, CliError> {
    let mut file: Option<String> = None;
    let mut idx = 0;
    while idx < args.len() {
        if let Some(step) = try_consume_global(args, idx, global)? {
            idx += step;
            continue;
        }
        if let Some((val, step)) = take_option_value(args, idx, "--file", Some("-f"))? {
            file = Some(val);
            idx += step;
            continue;
        }
        return Err(CliError::usage(format!(
            "unexpected argument '{}' for `roverctl diff`. Run `roverctl diff --help`.",
            args[idx]
        )));
    }
    let file = file.ok_or_else(|| {
        CliError::usage("missing required option `-f <routes.json>` for `roverctl diff`")
    })?;
    Ok(DiffArgs { file })
}

fn parse_apply(args: &[String], global: &mut GlobalOptions) -> Result<ApplyArgs, CliError> {
    let mut file: Option<String> = None;
    let mut operation_id: Option<String> = None;
    let mut yes = false;
    let mut idx = 0;
    while idx < args.len() {
        if let Some(step) = try_consume_global(args, idx, global)? {
            idx += step;
            continue;
        }
        if args[idx] == "--yes" || args[idx] == "-y" {
            yes = true;
            idx += 1;
            continue;
        }
        if let Some((val, step)) = take_option_value(args, idx, "--file", Some("-f"))? {
            file = Some(val);
            idx += step;
            continue;
        }
        if let Some((val, step)) = take_option_value(args, idx, "--operation-id", None)? {
            if val.trim().is_empty() {
                return Err(CliError::usage("--operation-id cannot be empty"));
            }
            operation_id = Some(val);
            idx += step;
            continue;
        }
        return Err(CliError::usage(format!(
            "unexpected argument '{}' for `roverctl apply`. Run `roverctl apply --help`.",
            args[idx]
        )));
    }
    let file = file.ok_or_else(|| {
        CliError::usage("missing required option `-f <routes.json>` for `roverctl apply`")
    })?;
    Ok(ApplyArgs {
        file,
        operation_id,
        yes,
    })
}

fn parse_doctor(args: &[String], global: &mut GlobalOptions) -> Result<DoctorArgs, CliError> {
    let mut skip_nameserver = false;
    let mut idx = 0;
    while idx < args.len() {
        if let Some(step) = try_consume_global(args, idx, global)? {
            idx += step;
            continue;
        }
        if args[idx] == "--skip-nameserver" {
            skip_nameserver = true;
            idx += 1;
            continue;
        }
        return Err(CliError::usage(format!(
            "unexpected argument '{}' for `roverctl doctor`. Run `roverctl doctor --help`.",
            args[idx]
        )));
    }
    Ok(DoctorArgs { skip_nameserver })
}

fn parse_bench(args: &[String], global: &mut GlobalOptions) -> Result<BenchArgs, CliError> {
    let mut url: Option<String> = None;
    let mut concurrency = DEFAULT_BENCH_CONCURRENCY;
    let mut requests = DEFAULT_BENCH_REQUESTS;
    let mut method = DEFAULT_BENCH_METHOD.to_string();
    let mut headers: Vec<(String, String)> = Vec::new();
    let mut body: Vec<u8> = Vec::new();
    let mut keep_alive = true;

    let mut idx = 0;
    while idx < args.len() {
        if let Some(step) = try_consume_global(args, idx, global)? {
            idx += step;
            continue;
        }
        if args[idx] == "--close" {
            keep_alive = false;
            idx += 1;
            continue;
        }
        if let Some((val, step)) = take_option_value(args, idx, "--url", Some("-u"))? {
            url = Some(val);
            idx += step;
            continue;
        }
        if let Some((val, step)) = take_option_value(args, idx, "--concurrency", Some("-c"))? {
            let c: usize = val
                .parse()
                .map_err(|_| CliError::usage(format!("invalid concurrency '{val}'")))?;
            if c == 0 {
                return Err(CliError::usage("concurrency (-c) must be >= 1"));
            }
            concurrency = c;
            idx += step;
            continue;
        }
        if let Some((val, step)) = take_option_value(args, idx, "--requests", Some("-n"))? {
            let n: usize = val
                .parse()
                .map_err(|_| CliError::usage(format!("invalid requests count '{val}'")))?;
            if n == 0 {
                return Err(CliError::usage("requests (-n) must be >= 1"));
            }
            requests = n;
            idx += step;
            continue;
        }
        if let Some((val, step)) = take_option_value(args, idx, "--method", Some("-m"))? {
            let upper = val.trim().to_ascii_uppercase();
            if !ALLOWED_BENCH_METHODS.contains(&upper.as_str()) {
                return Err(CliError::usage(format!(
                    "unsupported HTTP method '{val}'. Allowed: {}",
                    ALLOWED_BENCH_METHODS.join(", ")
                )));
            }
            method = upper;
            idx += step;
            continue;
        }
        if let Some((val, step)) = take_option_value(args, idx, "--header", Some("-H"))? {
            let (name, hval) = parse_header_pair(&val)?;
            headers.push((name, hval));
            idx += step;
            continue;
        }
        if let Some((val, step)) = take_option_value(args, idx, "--body", Some("-b"))? {
            body = val.into_bytes();
            idx += step;
            continue;
        }
        return Err(CliError::usage(format!(
            "unexpected argument '{}' for `roverctl bench`. Run `roverctl bench --help`.",
            args[idx]
        )));
    }

    let url = url.ok_or_else(|| {
        CliError::usage("missing required option `--url <http://...>` for `roverctl bench`")
    })?;

    Ok(BenchArgs {
        url,
        concurrency,
        requests,
        method,
        headers,
        body,
        keep_alive,
    })
}

fn parse_header_pair(raw: &str) -> Result<(String, String), CliError> {
    let (name, value) = raw.split_once(':').ok_or_else(|| {
        CliError::usage(format!(
            "invalid header '{raw}': expected format 'Key: Value'"
        ))
    })?;
    let name = name.trim();
    if name.is_empty() {
        return Err(CliError::usage(format!("empty header name in '{raw}'")));
    }
    Ok((name.to_string(), value.trim().to_string()))
}

/// Parses `--long value`, `--long=value`, `-s value`, or `-s=value`.
fn take_option_value(
    args: &[String],
    idx: usize,
    long: &str,
    short: Option<&str>,
) -> Result<Option<(String, usize)>, CliError> {
    let arg = &args[idx];
    if arg == long || short.is_some_and(|s| arg == s) {
        let Some(val) = args.get(idx + 1) else {
            return Err(CliError::usage(format!("option '{arg}' requires a value")));
        };
        return Ok(Some((val.clone(), 2)));
    }
    if let Some(rest) = arg.strip_prefix(long).and_then(|r| r.strip_prefix('=')) {
        return Ok(Some((rest.to_string(), 1)));
    }
    if let Some(s) = short {
        if let Some(rest) = arg.strip_prefix(s).and_then(|r| r.strip_prefix('=')) {
            return Ok(Some((rest.to_string(), 1)));
        }
    }
    Ok(None)
}

pub fn version_string() -> String {
    format!("roverctl {}", env!("CARGO_PKG_VERSION"))
}

pub fn help_text(topic: Option<&str>) -> String {
    match topic {
        Some("diff") => concat!(
            "Preview route table changes against Rover Gateway without persisting.\n\n",
            "USAGE:\n",
            "  roverctl diff -f <routes.json> [GLOBAL OPTIONS]\n\n",
            "OPTIONS:\n",
            "  -f, --file <path>         Path to routes JSON file ([...] or {\"routes\": [...]})\n",
            "      --gateway <url>       Gateway URL (default: http://127.0.0.1:80, env: ROVER_GATEWAY_URL)\n",
            "      --token <token>       Admin token sent via X-Rover-Admin-Token (env: ROVER_ADMIN_TOKEN)\n",
            "      --timeout-ms <ms>     HTTP timeout in milliseconds (default: 5000)\n",
            "      --no-color            Disable ANSI colors\n",
        )
        .to_string(),
        Some("apply") => concat!(
            "Atomically apply a route table to Rover Gateway using optimistic locking (revision).\n\n",
            "USAGE:\n",
            "  roverctl apply -f <routes.json> [--operation-id <id>] [--yes] [GLOBAL OPTIONS]\n\n",
            "OPTIONS:\n",
            "  -f, --file <path>         Path to routes JSON file ([...] or {\"routes\": [...]})\n",
            "      --operation-id <id>   Idempotent operation ID (default: roverctl-<ts>-<rand>)\n",
            "  -y, --yes                 Skip interactive confirmation prompt\n",
            "      --gateway <url>       Gateway URL (default: http://127.0.0.1:80, env: ROVER_GATEWAY_URL)\n",
            "      --token <token>       Admin token sent via X-Rover-Admin-Token (env: ROVER_ADMIN_TOKEN)\n",
            "      --timeout-ms <ms>     HTTP timeout in milliseconds (default: 5000)\n",
            "      --no-color            Disable ANSI colors\n",
        )
        .to_string(),
        Some("doctor") => concat!(
            "Run a comprehensive health diagnostic against Rover Gateway and Nameserver.\n\n",
            "USAGE:\n",
            "  roverctl doctor [--gateway <url>] [--nameserver <url>] [--skip-nameserver]\n\n",
            "OPTIONS:\n",
            "      --gateway <url>       Gateway URL (default: http://127.0.0.1:80, env: ROVER_GATEWAY_URL)\n",
            "      --nameserver <url>    Nameserver URL (default: http://127.0.0.1:8889, env: ROVER_NAMESERVER_URL)\n",
            "      --skip-nameserver     Skip Nameserver status probe\n",
            "      --token <token>       Admin token sent via X-Rover-Admin-Token (env: ROVER_ADMIN_TOKEN)\n",
            "      --timeout-ms <ms>     HTTP timeout in milliseconds (default: 5000)\n",
            "      --no-color            Disable ANSI colors\n",
        )
        .to_string(),
        Some("bench") => concat!(
            "High-concurrency HTTP/1.1 Keep-Alive benchmark engine.\n\n",
            "USAGE:\n",
            "  roverctl bench --url <http://...> [-c 16] [-n 2000] [-m GET] [-H \"K: V\"]\n\n",
            "OPTIONS:\n",
            "  -u, --url <http://...>    Target HTTP URL (required)\n",
            "  -c, --concurrency <n>     Concurrent worker threads (default: 16)\n",
            "  -n, --requests <n>        Total requests to execute (default: 2000)\n",
            "  -m, --method <METHOD>     HTTP method (default: GET)\n",
            "  -H, --header <K: V>       Custom request header (repeatable)\n",
            "  -b, --body <string>       Optional request payload\n",
            "      --timeout-ms <ms>     Per-request read/write/connect timeout (default: 5000)\n",
            "      --close               Disable HTTP keep-alive (new connection per request)\n",
            "      --token <token>       Optional X-Rover-Admin-Token header (env: ROVER_ADMIN_TOKEN)\n",
            "      --no-color            Disable ANSI colors\n",
        )
        .to_string(),
        _ => concat!(
            "roverctl — Zero-dependency single-binary operations CLI for Rover-Suite\n\n",
            "USAGE:\n",
            "  roverctl [GLOBAL OPTIONS] <COMMAND> [COMMAND OPTIONS]\n\n",
            "COMMANDS:\n",
            "  diff       Preview route table diff via POST /_manage/routes/preview\n",
            "  apply      Fetch revision and apply routes via PUT /_manage/routes\n",
            "  doctor     Diagnose Gateway & Nameserver health, plugins, isolations, and selfcheck\n",
            "  bench      Run multi-threaded HTTP/1.1 Keep-Alive latency & QPS benchmark\n\n",
            "GLOBAL OPTIONS:\n",
            "      --gateway <url>       Gateway URL (default: http://127.0.0.1:80, env: ROVER_GATEWAY_URL)\n",
            "      --nameserver <url>    Nameserver URL (default: http://127.0.0.1:8889, env: ROVER_NAMESERVER_URL)\n",
            "      --token <token>       Admin token sent as X-Rover-Admin-Token (env: ROVER_ADMIN_TOKEN)\n",
            "      --timeout-ms <ms>     HTTP timeout in milliseconds (default: 5000)\n",
            "      --no-color            Disable ANSI color output\n",
            "  -h, --help                Print help information\n",
            "  -V, --version             Print version information\n\n",
            "Run `roverctl <COMMAND> --help` for subcommand-specific options.\n",
        )
        .to_string(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::HashMap;

    struct FakeEnv(HashMap<String, String>);

    impl FakeEnv {
        fn empty() -> Self {
            Self(HashMap::new())
        }

        fn with(pairs: &[(&str, &str)]) -> Self {
            Self(
                pairs
                    .iter()
                    .map(|(k, v)| ((*k).to_string(), (*v).to_string()))
                    .collect(),
            )
        }
    }

    impl EnvProvider for FakeEnv {
        fn get(&self, key: &str) -> Option<String> {
            self.0.get(key).cloned().filter(|v| !v.trim().is_empty())
        }
    }

    fn s(items: &[&str]) -> Vec<String> {
        items.iter().map(|v| (*v).to_string()).collect()
    }

    #[test]
    fn parses_env_defaults_and_cli_overrides() {
        let env = FakeEnv::with(&[
            (ENV_GATEWAY_URL, "http://gw.internal:8080"),
            (ENV_NAMESERVER_URL, "http://ns.internal:8889"),
            (ENV_ADMIN_TOKEN, "env-secret"),
        ]);
        let parsed = parse_args(&s(&["roverctl", "doctor", "--token", "cli-secret"]), &env).unwrap();
        assert_eq!(parsed.global.gateway, "http://gw.internal:8080");
        assert_eq!(parsed.global.nameserver, "http://ns.internal:8889");
        assert!(parsed.global.nameserver_explicit);
        assert_eq!(parsed.global.token.as_deref(), Some("cli-secret"));
        assert_eq!(
            parsed.command,
            Command::Doctor(DoctorArgs {
                skip_nameserver: false
            })
        );
    }

    #[test]
    fn parses_diff_and_apply_with_global_flags_in_either_position() {
        let env = FakeEnv::empty();
        let diff = parse_args(
            &s(&[
                "roverctl",
                "--gateway=http://127.0.0.1:9000",
                "diff",
                "-f",
                "routes.json",
            ]),
            &env,
        )
        .unwrap();
        assert_eq!(diff.global.gateway, "http://127.0.0.1:9000");
        assert_eq!(
            diff.command,
            Command::Diff(DiffArgs {
                file: "routes.json".to_string()
            })
        );

        let apply = parse_args(
            &s(&[
                "roverctl",
                "apply",
                "-f=routes.json",
                "--operation-id",
                "op-123",
                "--yes",
                "--gateway",
                "http://127.0.0.1:9001",
            ]),
            &env,
        )
        .unwrap();
        assert_eq!(apply.global.gateway, "http://127.0.0.1:9001");
        assert_eq!(
            apply.command,
            Command::Apply(ApplyArgs {
                file: "routes.json".to_string(),
                operation_id: Some("op-123".to_string()),
                yes: true,
            })
        );
    }

    #[test]
    fn parses_bench_options_and_validates_bounds() {
        let env = FakeEnv::empty();
        let bench = parse_args(
            &s(&[
                "roverctl",
                "bench",
                "--url",
                "http://127.0.0.1:80/api/ping",
                "-c",
                "32",
                "-n",
                "5000",
                "-m",
                "post",
                "-H",
                "X-Env: prod",
                "-H",
                "Content-Type: application/json",
                "--timeout-ms",
                "3000",
            ]),
            &env,
        )
        .unwrap();
        assert_eq!(bench.global.timeout_ms, 3000);
        match bench.command {
            Command::Bench(b) => {
                assert_eq!(b.url, "http://127.0.0.1:80/api/ping");
                assert_eq!(b.concurrency, 32);
                assert_eq!(b.requests, 5000);
                assert_eq!(b.method, "POST");
                assert_eq!(b.headers.len(), 2);
                assert!(b.keep_alive);
            }
            other => panic!("unexpected command: {other:?}"),
        }

        assert!(parse_args(&s(&["roverctl", "bench", "--url", "http://a", "-c", "0"]), &env).is_err());
        assert!(parse_args(&s(&["roverctl", "bench", "--url", "http://a", "-n", "0"]), &env).is_err());
        assert!(parse_args(&s(&["roverctl", "bench", "--url", "http://a", "-H", "badheader"]), &env).is_err());
    }
}
