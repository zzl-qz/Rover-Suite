use std::collections::hash_map::RandomState;
use std::hash::{BuildHasher, Hasher};
use std::io::{BufRead, Write};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

use crate::cli::{ApplyArgs, GlobalOptions};
use crate::commands::{
    build_http_client, format_api_error, load_routes_file, parse_base_url, PATH_ROUTES,
};
use crate::error::CliError;
use crate::json::JsonValue;
use crate::output::Style;

static OP_SEQ: AtomicU64 = AtomicU64::new(0);

pub fn run(args: &ApplyArgs, global: &GlobalOptions, style: Style) -> Result<(), CliError> {
    let mut stdout = std::io::stdout().lock();
    let mut stdin = std::io::stdin().lock();
    let mut stderr = std::io::stderr().lock();
    run_with_io(args, global, style, &mut stdin, &mut stdout, &mut stderr)
}

pub fn run_with_io<R: BufRead, W: Write, E: Write>(
    args: &ApplyArgs,
    global: &GlobalOptions,
    style: Style,
    input: &mut R,
    out: &mut W,
    err_out: &mut E,
) -> Result<(), CliError> {
    let routes = load_routes_file(&args.file)?;
    let gateway_url = parse_base_url("gateway", &global.gateway)?;
    let routes_url = gateway_url.with_path(PATH_ROUTES);
    let client = build_http_client(global);

    // 1. Fetch active revision for optimistic locking.
    let get_resp = client
        .get(&routes_url)
        .map_err(|e| CliError::new(format!("failed to fetch current routes from {PATH_ROUTES}: {e}")))?;

    if get_resp.status != 200 {
        return Err(CliError::new(format_api_error(
            "fetch current routes",
            &get_resp,
        )));
    }

    let current_state = JsonValue::parse(&get_resp.body_text())
        .map_err(|e| CliError::new(format!("invalid JSON from GET {PATH_ROUTES}: {e}")))?;

    let revision = current_state.get_i64("revision").ok_or_else(|| {
        CliError::new(format!(
            "GET {PATH_ROUTES} response missing integer 'revision' field"
        ))
    })?;

    let operation_id = args
        .operation_id
        .clone()
        .unwrap_or_else(generate_operation_id);

    // 2. Confirm unless --yes was explicitly supplied.
    if !args.yes {
        write!(
            err_out,
            "Apply {} route(s) at revision {} (operationId={}) to {}? [y/N]: ",
            routes.len(),
            revision,
            operation_id,
            global.gateway
        )?;
        err_out.flush()?;

        let mut answer = String::new();
        input.read_line(&mut answer)?;
        let normalized = answer.trim().to_ascii_lowercase();
        if normalized != "y" && normalized != "yes" {
            return Err(CliError::new(
                "apply aborted (pass --yes / -y to skip confirmation)",
            ));
        }
    }

    // 3. Submit atomic route table replacement via PUT /_manage/routes.
    let payload = JsonValue::Object(vec![
        ("revision".to_string(), JsonValue::Int(revision)),
        (
            "operationId".to_string(),
            JsonValue::String(operation_id.clone()),
        ),
        ("routes".to_string(), JsonValue::Array(routes)),
    ])
    .to_compact_string();

    let put_resp = client
        .put_json(&routes_url, &payload)
        .map_err(|e| CliError::new(format!("failed to submit PUT {PATH_ROUTES}: {e}")))?;

    if put_resp.status != 200 {
        let label = match put_resp.status {
            409 => "route apply conflict",
            400 => "route validation",
            401 => "gateway authentication",
            _ => "route apply",
        };
        return Err(CliError::new(format_api_error(label, &put_resp)));
    }

    let result = JsonValue::parse(&put_resp.body_text())
        .map_err(|e| CliError::new(format!("invalid JSON from PUT {PATH_ROUTES}: {e}")))?;

    let status = result.get_str("status").unwrap_or("APPLIED");
    let applied_rev = result.get_i64("revision").unwrap_or(revision + 1);
    let applied_op = result.get_str("operationId").unwrap_or(&operation_id);
    let route_count = result.get_i64("routeCount");
    let message = result.get_str("message").unwrap_or("");

    let status_badge = match status {
        "APPLIED" => style.green(status),
        "REPLAYED" => style.yellow(status),
        other => style.cyan(other),
    };

    writeln!(
        out,
        "{} status={} revision={} operationId={}{}",
        style.bold("Routes Apply:"),
        status_badge,
        applied_rev,
        applied_op,
        route_count
            .map(|c| format!(" routeCount={c}"))
            .unwrap_or_default()
    )?;
    if !message.is_empty() {
        writeln!(out, "  {}", style.dim(message))?;
    }

    Ok(())
}

/// Generates a unique Rover-compatible operationId matching `[A-Za-z0-9._:-]{1,128}`.
pub fn generate_operation_id() -> String {
    let ts_ms = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis())
        .unwrap_or(0);
    let seq = OP_SEQ.fetch_add(1, Ordering::Relaxed);
    let mut hasher = RandomState::new().build_hasher();
    hasher.write_u128(ts_ms);
    hasher.write_u32(std::process::id());
    hasher.write_u64(seq);
    let rand_hex = (hasher.finish() & 0xffff_ffff) as u32;
    format!("roverctl-{ts_ms}-{rand_hex:08x}")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn generates_unique_valid_operation_ids() {
        let a = generate_operation_id();
        let b = generate_operation_id();
        assert!(a.starts_with("roverctl-"));
        assert_ne!(a, b);
        assert!(a.len() <= 128);
        assert!(a
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, b'.' | b'_' | b':' | b'-')));
    }
}
