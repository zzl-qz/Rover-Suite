use std::io::Write;

use crate::cli::{DiffArgs, GlobalOptions};
use crate::commands::{
    build_http_client, format_api_error, load_routes_file, parse_base_url, PATH_ROUTES_PREVIEW,
};
use crate::error::CliError;
use crate::json::JsonValue;
use crate::output::Style;

pub fn run(args: &DiffArgs, global: &GlobalOptions, style: Style) -> Result<(), CliError> {
    let mut stdout = std::io::stdout().lock();
    run_with_writer(args, global, style, &mut stdout)
}

pub fn run_with_writer<W: Write>(
    args: &DiffArgs,
    global: &GlobalOptions,
    style: Style,
    out: &mut W,
) -> Result<(), CliError> {
    let routes = load_routes_file(&args.file)?;
    let gateway_url = parse_base_url("gateway", &global.gateway)?;
    let preview_url = gateway_url.with_path(PATH_ROUTES_PREVIEW);

    let payload = JsonValue::Object(vec![("routes".to_string(), JsonValue::Array(routes))])
        .to_compact_string();

    let client = build_http_client(global);
    let resp = client
        .post_json(&preview_url, &payload)
        .map_err(|e| CliError::new(format!("failed to call {PATH_ROUTES_PREVIEW}: {e}")))?;

    if resp.status != 200 {
        return Err(CliError::new(format_api_error("route preview", &resp)));
    }

    let body = JsonValue::parse(&resp.body_text())
        .map_err(|e| CliError::new(format!("invalid JSON from {PATH_ROUTES_PREVIEW}: {e}")))?;

    render_diff(&body, &global.gateway, style, out)?;
    Ok(())
}

fn render_diff<W: Write>(
    body: &JsonValue,
    gateway: &str,
    style: Style,
    out: &mut W,
) -> Result<(), CliError> {
    let revision = body.get_i64("revision").unwrap_or(0);
    let changes = body.get_array("changes").unwrap_or(&[]);

    writeln!(
        out,
        "{} {} {}",
        style.bold("Route Preview"),
        style.dim(&format!("({gateway})")),
        style.cyan(&format!("[current revision: {revision}]"))
    )?;

    if changes.is_empty() {
        writeln!(out, "{}", style.green("No changes"))?;
        return Ok(());
    }

    let mut added = 0usize;
    let mut updated = 0usize;
    let mut removed = 0usize;

    for change in changes {
        let kind = change.get_str("kind").unwrap_or("UNKNOWN");
        let route_id = change.get_str("routeId").unwrap_or("");
        let prefix = change.get_str("businessPrefix").unwrap_or("");
        let detail = change.get_str("detail").unwrap_or("");

        let tag = match kind.to_ascii_uppercase().as_str() {
            "ADDED" | "ADD" => {
                added += 1;
                style.green("+ ADD   ")
            }
            "MODIFIED" | "UPDATE" | "UPDATED" => {
                updated += 1;
                style.yellow("~ UPDATE")
            }
            "REMOVED" | "REMOVE" | "DELETED" => {
                removed += 1;
                style.red("- REMOVE")
            }
            other => style.cyan(&format!("? {other:<6}")),
        };

        let target = format_route_identity(route_id, prefix);
        if detail.is_empty() {
            writeln!(out, "  {tag}  {target}")?;
        } else {
            writeln!(out, "  {tag}  {target}  {}", style.dim(&format!("({detail})")))?;
        }
    }

    writeln!(
        out,
        "Summary: {} added, {} updated, {} removed (total {}) — preview only, not applied.",
        style.green(&format!("+{added}")),
        style.yellow(&format!("~{updated}")),
        style.red(&format!("-{removed}")),
        changes.len()
    )?;
    Ok(())
}

fn format_route_identity(route_id: &str, prefix: &str) -> String {
    match (route_id.is_empty(), prefix.is_empty()) {
        (false, false) => format!("{route_id} ({prefix})"),
        (false, true) => route_id.to_string(),
        (true, false) => prefix.to_string(),
        (true, true) => "<unnamed-route>".to_string(),
    }
}
