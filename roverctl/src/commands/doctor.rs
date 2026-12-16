use std::io::Write;

use crate::cli::{DoctorArgs, GlobalOptions};
use crate::commands::{
    build_http_client, format_api_error, parse_base_url, PATH_ISOLATIONS, PATH_METRICS_SELFCHECK,
    PATH_PLUGINS, PATH_ROUTES, PATH_STATUS,
};
use crate::error::{CliError, EXIT_ERROR};
use crate::http::{HttpClient, ParsedUrl};
use crate::json::JsonValue;
use crate::output::Style;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum CheckLevel {
    Ok,
    Warn,
    Fail,
    Skip,
}

struct CheckRow {
    component: String,
    level: CheckLevel,
    detail: String,
}

pub fn run(args: &DoctorArgs, global: &GlobalOptions, style: Style) -> Result<(), CliError> {
    let mut stdout = std::io::stdout().lock();
    run_with_writer(args, global, style, &mut stdout)
}

pub fn run_with_writer<W: Write>(
    args: &DoctorArgs,
    global: &GlobalOptions,
    style: Style,
    out: &mut W,
) -> Result<(), CliError> {
    let gateway_url = parse_base_url("gateway", &global.gateway)?;
    let nameserver_url = parse_base_url("nameserver", &global.nameserver)?;
    let client = build_http_client(global);

    let mut rows: Vec<CheckRow> = Vec::new();
    let mut warnings: Vec<String> = Vec::new();
    let mut degraded = false;

    // 1. Gateway /_manage/status
    let mut discovery_type = String::new();
    match fetch_json(&client, &gateway_url.with_path(PATH_STATUS), "gateway status") {
        Ok(json) => {
            let up = json.get_bool("up").unwrap_or(false);
            let port = json.get_i64("port").unwrap_or(0);
            discovery_type = json.get_str("discoveryType").unwrap_or("UNKNOWN").to_string();
            let lb = json.get_str("loadBalanceStrategy").unwrap_or("-");
            let inflight = json.get_i64("inflightUsed").unwrap_or(0);
            let max_inflight = json.get_i64("maxInflight").unwrap_or(0);
            let level = if up {
                CheckLevel::Ok
            } else {
                degraded = true;
                CheckLevel::Fail
            };
            rows.push(CheckRow {
                component: "Gateway Status".to_string(),
                level,
                detail: format!(
                    "{} (port={port}, discovery={discovery_type}, inflight={inflight}/{max_inflight}, lb={lb})",
                    if up { "UP" } else { "DOWN" }
                ),
            });
        }
        Err(err) => {
            degraded = true;
            rows.push(CheckRow {
                component: "Gateway Status".to_string(),
                level: CheckLevel::Fail,
                detail: err,
            });
        }
    }

    // 2. Gateway /_manage/routes
    match fetch_json(&client, &gateway_url.with_path(PATH_ROUTES), "gateway routes") {
        Ok(json) => {
            let revision = json.get_i64("revision").unwrap_or(0);
            let count = json
                .get_i64("routeCount")
                .or_else(|| json.get_array("routes").map(|a| a.len() as i64))
                .unwrap_or(0);
            let op_id = json.get_str("appliedOperationId").unwrap_or("");
            let op_suffix = if op_id.is_empty() {
                String::new()
            } else {
                format!(", lastOp={op_id}")
            };
            rows.push(CheckRow {
                component: "Gateway Routes".to_string(),
                level: CheckLevel::Ok,
                detail: format!("{count} route(s), revision={revision}{op_suffix}"),
            });
        }
        Err(err) => {
            degraded = true;
            rows.push(CheckRow {
                component: "Gateway Routes".to_string(),
                level: CheckLevel::Fail,
                detail: err,
            });
        }
    }

    // 3. Gateway /_manage/plugins
    match fetch_json(&client, &gateway_url.with_path(PATH_PLUGINS), "gateway plugins") {
        Ok(json) => {
            let plugins = json.get_array("plugins").unwrap_or(&[]);
            let count = json
                .get_i64("count")
                .map(|v| v as usize)
                .unwrap_or(plugins.len());
            let templates = json
                .get("pluginConfigs")
                .and_then(JsonValue::as_object)
                .map(|m| m.len())
                .unwrap_or(0);
            let names: Vec<&str> = plugins
                .iter()
                .filter_map(|p| p.get_str("name"))
                .take(6)
                .collect();
            let list_preview = if names.is_empty() {
                String::new()
            } else if count > names.len() {
                format!(" [{}, ...]", names.join(", "))
            } else {
                format!(" [{}]", names.join(", "))
            };
            rows.push(CheckRow {
                component: "Gateway Plugins".to_string(),
                level: CheckLevel::Ok,
                detail: format!("{count} registered, {templates} template(s){list_preview}"),
            });
        }
        Err(err) => {
            degraded = true;
            rows.push(CheckRow {
                component: "Gateway Plugins".to_string(),
                level: CheckLevel::Fail,
                detail: err,
            });
        }
    }

    // 4. Gateway /_manage/routes/instances/isolations
    match fetch_json(
        &client,
        &gateway_url.with_path(PATH_ISOLATIONS),
        "instance isolations",
    ) {
        Ok(json) => {
            let isolations = json.get_array("isolations").unwrap_or(&[]);
            let active_items: Vec<&JsonValue> = isolations
                .iter()
                .filter(|item| {
                    let state = item.get_str("state").unwrap_or("");
                    let lifecycle = item.get_str("lifecycle").unwrap_or("");
                    state.eq_ignore_ascii_case("ISOLATED")
                        || lifecycle.eq_ignore_ascii_case("ACTIVE")
                        || (state.is_empty() && lifecycle.is_empty())
                })
                .collect();
            let active_count = active_items.len();
            let durable = json.get_bool("durable").unwrap_or(true);

            let level = if !durable {
                degraded = true;
                warnings.push("Instance isolation store is not durable/healthy".to_string());
                CheckLevel::Fail
            } else if active_count > 0 {
                for item in &active_items {
                    let route = item.get_str("routeId").unwrap_or("-");
                    let svc = item.get_str("serviceName").unwrap_or("-");
                    let host = item.get_str("host").unwrap_or("-");
                    let port = item.get_i64("port").unwrap_or(0);
                    let reason = item.get_str("reason").unwrap_or("");
                    warnings.push(format!(
                        "Active isolation: route={route} service={svc} instance={host}:{port}{}",
                        if reason.is_empty() {
                            String::new()
                        } else {
                            format!(" reason=\"{reason}\"")
                        }
                    ));
                }
                CheckLevel::Warn
            } else {
                CheckLevel::Ok
            };

            rows.push(CheckRow {
                component: "Instance Isolations".to_string(),
                level,
                detail: format!("{active_count} active (durable={durable})"),
            });
        }
        Err(err) => {
            degraded = true;
            rows.push(CheckRow {
                component: "Instance Isolations".to_string(),
                level: CheckLevel::Fail,
                detail: err,
            });
        }
    }

    // 5. Gateway /_manage/metrics/selfcheck
    match fetch_json(
        &client,
        &gateway_url.with_path(PATH_METRICS_SELFCHECK),
        "metrics selfcheck",
    ) {
        Ok(json) => {
            let checks = json.get_array("checks").unwrap_or(&[]);
            let mut passed = 0usize;
            let mut failed_checks = Vec::new();
            for item in checks {
                let ok = item.get_bool("ok").unwrap_or(false);
                if ok {
                    passed += 1;
                } else {
                    let name = item.get_str("name").unwrap_or("unknown_check");
                    let detail = item.get_str("detail").unwrap_or("");
                    failed_checks.push(format!("Selfcheck failed: {name} ({detail})"));
                }
            }
            let overall_ok = json.get_bool("ok").unwrap_or(failed_checks.is_empty())
                && failed_checks.is_empty();
            let level = if overall_ok {
                CheckLevel::Ok
            } else {
                degraded = true;
                warnings.extend(failed_checks);
                CheckLevel::Fail
            };
            rows.push(CheckRow {
                component: "Metrics Selfcheck".to_string(),
                level,
                detail: format!(
                    "{}/{} checks passed{}",
                    passed,
                    checks.len(),
                    if overall_ok { "" } else { " (inconsistency detected)" }
                ),
            });
        }
        Err(err) => {
            degraded = true;
            rows.push(CheckRow {
                component: "Metrics Selfcheck".to_string(),
                level: CheckLevel::Fail,
                detail: err,
            });
        }
    }

    // 6. Optional / Required Nameserver /_manage/status
    if args.skip_nameserver {
        rows.push(CheckRow {
            component: "Nameserver Status".to_string(),
            level: CheckLevel::Skip,
            detail: "skipped (--skip-nameserver)".to_string(),
        });
    } else {
        let ns_required =
            global.nameserver_explicit || discovery_type.eq_ignore_ascii_case("NAMESERVER");
        match fetch_json(
            &client,
            &nameserver_url.with_path(PATH_STATUS),
            "nameserver status",
        ) {
            Ok(json) => {
                let up = json.get_bool("up").unwrap_or(false);
                let port = json.get_i64("port").unwrap_or(0);
                let manage_port = json.get_i64("managePort").unwrap_or(0);
                let instances = json.get_i64("instanceCount").unwrap_or(0);
                let push = json.get_bool("pushEnabled").unwrap_or(false);
                let level = if up {
                    CheckLevel::Ok
                } else {
                    if ns_required {
                        degraded = true;
                        CheckLevel::Fail
                    } else {
                        CheckLevel::Warn
                    }
                };
                rows.push(CheckRow {
                    component: "Nameserver Status".to_string(),
                    level,
                    detail: format!(
                        "{} (port={port}, manage={manage_port}, instances={instances}, push={push})",
                        if up { "UP" } else { "DOWN" }
                    ),
                });
            }
            Err(err) => {
                if ns_required {
                    degraded = true;
                    rows.push(CheckRow {
                        component: "Nameserver Status".to_string(),
                        level: CheckLevel::Fail,
                        detail: err,
                    });
                } else {
                    rows.push(CheckRow {
                        component: "Nameserver Status".to_string(),
                        level: CheckLevel::Skip,
                        detail: format!(
                            "unreachable (optional; gateway discoveryType={})",
                            if discovery_type.is_empty() {
                                "UNKNOWN"
                            } else {
                                &discovery_type
                            }
                        ),
                    });
                }
            }
        }
    }

    render_doctor_table(&rows, &warnings, degraded, global, style, out)?;

    if degraded {
        // Exit code 1 without printing an extra duplicate "Error:" banner.
        return Err(CliError::with_code("", EXIT_ERROR));
    }
    Ok(())
}

fn fetch_json(client: &HttpClient, url: &ParsedUrl, label: &str) -> Result<JsonValue, String> {
    let resp = client.get(url).map_err(|e| format!("unreachable: {e}"))?;
    if resp.status != 200 {
        return Err(format_api_error(label, &resp));
    }
    JsonValue::parse(&resp.body_text()).map_err(|e| format!("invalid JSON: {e}"))
}

fn render_doctor_table<W: Write>(
    rows: &[CheckRow],
    warnings: &[String],
    degraded: bool,
    global: &GlobalOptions,
    style: Style,
    out: &mut W,
) -> Result<(), CliError> {
    writeln!(
        out,
        "{} {}",
        style.bold("Rover-Suite Doctor"),
        style.dim(&format!("(gateway={})", global.gateway))
    )?;
    writeln!(out, "{}", "-".repeat(78))?;
    writeln!(out, "{:<22} {:<8} DETAIL", "CHECK", "STATUS")?;
    writeln!(out, "{}", "-".repeat(78))?;

    for row in rows {
        let status_plain = match row.level {
            CheckLevel::Ok => "OK",
            CheckLevel::Warn => "WARN",
            CheckLevel::Fail => "FAIL",
            CheckLevel::Skip => "SKIP",
        };
        let padded = format!("{status_plain:<8}");
        let status_styled = match row.level {
            CheckLevel::Ok => style.green(&padded),
            CheckLevel::Warn => style.yellow(&padded),
            CheckLevel::Fail => style.red(&padded),
            CheckLevel::Skip => style.dim(&padded),
        };
        writeln!(out, "{:<22} {} {}", row.component, status_styled, row.detail)?;
    }

    writeln!(out, "{}", "-".repeat(78))?;
    if !warnings.is_empty() {
        writeln!(out, "{}", style.yellow("Diagnostics & Warnings:"))?;
        for w in warnings {
            writeln!(out, "  - {w}")?;
        }
    }

    let summary = if degraded {
        style.red("DEGRADED")
    } else {
        style.green("HEALTHY")
    };
    writeln!(out, "Overall: {summary}")?;
    Ok(())
}
