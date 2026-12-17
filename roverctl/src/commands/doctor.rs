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
            rows.push(build_ssl_provider_row(&json));
            rows.push(build_io_transport_row(&json));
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
            rows.push(build_builtin_plugins_row(plugins, count));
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

fn build_ssl_provider_row(status_json: &JsonValue) -> CheckRow {
    match status_json.get_str("sslProvider") {
        Some(provider) => {
            let openssl_avail = status_json.get_bool("openSslAvailable");
            if provider.eq_ignore_ascii_case("OPENSSL") {
                CheckRow {
                    component: "SSL Provider".to_string(),
                    level: CheckLevel::Ok,
                    detail: format!(
                        "OPENSSL (BoringSSL, native={})",
                        openssl_avail.unwrap_or(true)
                    ),
                }
            } else if provider.eq_ignore_ascii_case("JDK") {
                CheckRow {
                    component: "SSL Provider".to_string(),
                    level: CheckLevel::Warn,
                    detail: format!(
                        "JDK (native BoringSSL unavailable, openSslAvailable={})",
                        openssl_avail.unwrap_or(false)
                    ),
                }
            } else {
                CheckRow {
                    component: "SSL Provider".to_string(),
                    level: CheckLevel::Ok,
                    detail: provider.to_string(),
                }
            }
        }
        None => CheckRow {
            component: "SSL Provider".to_string(),
            level: CheckLevel::Skip,
            detail: "not reported by gateway".to_string(),
        },
    }
}

fn build_io_transport_row(status_json: &JsonValue) -> CheckRow {
    match status_json.get_str("ioTransport") {
        Some(transport) => {
            let upper = transport.to_ascii_uppercase();
            let is_native = upper == "EPOLL" || upper == "KQUEUE";
            let level = if is_native {
                CheckLevel::Ok
            } else {
                CheckLevel::Warn
            };
            let mode = if is_native { "native" } else { "fallback" };
            let reuse_port = status_json.get_bool("reusePort").unwrap_or(false);
            let tcp_fast_open = status_json.get_i64("tcpFastOpen").unwrap_or(0);
            let gc_list: Vec<&str> = status_json
                .get_array("gcCollectors")
                .map(|arr| arr.iter().filter_map(JsonValue::as_str).collect())
                .unwrap_or_default();
            let gc_suffix = if gc_list.is_empty() {
                String::new()
            } else {
                format!(", gc=[{}]", gc_list.join(", "))
            };
            CheckRow {
                component: "IO Transport".to_string(),
                level,
                detail: format!(
                    "{upper} ({mode}, reusePort={reuse_port}, tcpFastOpen={tcp_fast_open}{gc_suffix})"
                ),
            }
        }
        None => CheckRow {
            component: "IO Transport".to_string(),
            level: CheckLevel::Skip,
            detail: "not reported by gateway".to_string(),
        },
    }
}

fn build_builtin_plugins_row(plugins: &[JsonValue], total_count: usize) -> CheckRow {
    let has_source = plugins.iter().any(|p| p.get_str("source").is_some());
    if !has_source {
        return CheckRow {
            component: "Built-in Plugins".to_string(),
            level: CheckLevel::Ok,
            detail: format!("{total_count} registered (source metadata not reported)"),
        };
    }
    let builtin_names: Vec<&str> = plugins
        .iter()
        .filter(|p| {
            p.get_str("source")
                .map(|s| s.eq_ignore_ascii_case("BUILTIN"))
                .unwrap_or(false)
        })
        .filter_map(|p| p.get_str("name"))
        .collect();
    let preview: Vec<&str> = builtin_names.iter().copied().take(8).collect();
    let list_preview = if preview.is_empty() {
        String::new()
    } else if builtin_names.len() > preview.len() {
        format!(" [{}, ...]", preview.join(", "))
    } else {
        format!(" [{}]", preview.join(", "))
    };
    CheckRow {
        component: "Built-in Plugins".to_string(),
        level: CheckLevel::Ok,
        detail: format!("{} built-in{list_preview}", builtin_names.len()),
    }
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

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ssl_provider_row_formats_boringssl_jdk_and_missing() {
        let boring = JsonValue::parse(r#"{"sslProvider":"OPENSSL","openSslAvailable":true}"#)
            .expect("valid json");
        let row_ok = build_ssl_provider_row(&boring);
        assert_eq!(row_ok.component, "SSL Provider");
        assert_eq!(row_ok.level, CheckLevel::Ok);
        assert!(row_ok.detail.contains("OPENSSL (BoringSSL"));
        assert!(row_ok.detail.contains("native=true"));

        let jdk = JsonValue::parse(r#"{"sslProvider":"JDK","openSslAvailable":false}"#)
            .expect("valid json");
        let row_warn = build_ssl_provider_row(&jdk);
        assert_eq!(row_warn.level, CheckLevel::Warn);
        assert!(row_warn.detail.contains("JDK"));
        assert!(row_warn.detail.contains("openSslAvailable=false"));

        let legacy = JsonValue::parse(r#"{"up":true}"#).expect("valid json");
        let row_skip = build_ssl_provider_row(&legacy);
        assert_eq!(row_skip.level, CheckLevel::Skip);
    }

    #[test]
    fn io_transport_row_formats_native_fallback_and_gc_collectors() {
        let epoll = JsonValue::parse(
            r#"{"ioTransport":"EPOLL","reusePort":true,"tcpFastOpen":256,"gcCollectors":["ZGC Minor Cycles","ZGC Major Cycles"]}"#,
        )
        .expect("valid json");
        let row_epoll = build_io_transport_row(&epoll);
        assert_eq!(row_epoll.component, "IO Transport");
        assert_eq!(row_epoll.level, CheckLevel::Ok);
        assert!(row_epoll.detail.contains("EPOLL (native"));
        assert!(row_epoll.detail.contains("reusePort=true"));
        assert!(row_epoll.detail.contains("tcpFastOpen=256"));
        assert!(row_epoll.detail.contains("ZGC Minor Cycles, ZGC Major Cycles"));

        let nio = JsonValue::parse(r#"{"ioTransport":"NIO","reusePort":false,"tcpFastOpen":0}"#)
            .expect("valid json");
        let row_nio = build_io_transport_row(&nio);
        assert_eq!(row_nio.level, CheckLevel::Warn);
        assert!(row_nio.detail.contains("NIO (fallback"));

        let legacy = JsonValue::parse(r#"{"up":true}"#).expect("valid json");
        let row_skip = build_io_transport_row(&legacy);
        assert_eq!(row_skip.level, CheckLevel::Skip);
    }

    #[test]
    fn builtin_plugins_row_filters_builtin_source_and_handles_legacy() {
        let payload = JsonValue::parse(
            r#"{"plugins":[{"name":"jwt-auth","source":"BUILTIN"},{"name":"waf","source":"BUILTIN"},{"name":"my-custom","source":"CUSTOM"}]}"#,
        )
        .expect("valid json");
        let plugins = payload.get_array("plugins").expect("array");
        let row = build_builtin_plugins_row(plugins, 3);
        assert_eq!(row.component, "Built-in Plugins");
        assert_eq!(row.level, CheckLevel::Ok);
        assert!(row.detail.contains("2 built-in"));
        assert!(row.detail.contains("jwt-auth, waf"));
        assert!(!row.detail.contains("my-custom"));

        let legacy = JsonValue::parse(r#"{"plugins":[{"name":"cors"}]}"#).expect("valid json");
        let legacy_row = build_builtin_plugins_row(legacy.get_array("plugins").unwrap(), 1);
        assert_eq!(legacy_row.level, CheckLevel::Ok);
        assert!(legacy_row.detail.contains("1 registered"));
    }
}
