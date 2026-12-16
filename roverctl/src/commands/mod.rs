pub mod apply;
pub mod bench;
pub mod diff;
pub mod doctor;

use std::fs;
use std::time::Duration;

use crate::cli::GlobalOptions;
use crate::error::CliError;
use crate::http::{HttpClient, HttpResponse, ParsedUrl};
use crate::json::JsonValue;

pub const PATH_STATUS: &str = "/_manage/status";
pub const PATH_ROUTES: &str = "/_manage/routes";
pub const PATH_ROUTES_PREVIEW: &str = "/_manage/routes/preview";
pub const PATH_PLUGINS: &str = "/_manage/plugins";
pub const PATH_ISOLATIONS: &str = "/_manage/routes/instances/isolations";
pub const PATH_METRICS_SELFCHECK: &str = "/_manage/metrics/selfcheck";

pub fn build_http_client(global: &GlobalOptions) -> HttpClient {
    HttpClient::new(
        Duration::from_millis(global.timeout_ms),
        global.token.clone(),
    )
}

pub fn parse_base_url(label: &str, raw: &str) -> Result<ParsedUrl, CliError> {
    ParsedUrl::parse(raw).map_err(|e| CliError::usage(format!("invalid {label} URL: {e}")))
}

/// Loads routes from a JSON file accepting either `[...]` or `{"routes": [...]}`.
pub fn load_routes_file(path: &str) -> Result<Vec<JsonValue>, CliError> {
    let content = fs::read_to_string(path)
        .map_err(|e| CliError::new(format!("failed to read routes file '{path}': {e}")))?;
    parse_routes_payload(&content)
        .map_err(|msg| CliError::new(format!("invalid routes file '{path}': {msg}")))
}

/// Parses routes JSON accepting either top-level array `[...]` or object `{"routes": [...]}`.
pub fn parse_routes_payload(raw: &str) -> Result<Vec<JsonValue>, String> {
    let parsed = JsonValue::parse(raw).map_err(|e| e.to_string())?;
    let items = match parsed {
        JsonValue::Array(arr) => arr,
        JsonValue::Object(_) => match parsed.get("routes") {
            Some(JsonValue::Array(arr)) => arr.clone(),
            Some(_) => return Err("field 'routes' must be a JSON array".to_string()),
            None => {
                return Err(
                    "JSON object must contain a 'routes' array (or provide a top-level array [...])"
                        .to_string(),
                )
            }
        },
        _ => return Err("expected a JSON array [...] or object {\"routes\": [...]}".to_string()),
    };

    for (idx, item) in items.iter().enumerate() {
        if item.as_object().is_none() {
            return Err(format!("route entry at index {idx} must be a JSON object"));
        }
    }
    Ok(items)
}

/// Extracts a concise human-readable error message from a non-2xx management API response.
pub fn format_api_error(action: &str, resp: &HttpResponse) -> String {
    let body_text = resp.body_text();
    if let Ok(json) = JsonValue::parse(&body_text) {
        let msg = json
            .get_str("message")
            .or_else(|| json.get_str("error"))
            .unwrap_or(&resp.reason);
        if let Some(cur_rev) = json.get_i64("currentRevision") {
            return format!(
                "{action} failed (HTTP {} {}): {} [currentRevision={}]",
                resp.status, resp.reason, msg, cur_rev
            );
        }
        return format!("{action} failed (HTTP {} {}): {}", resp.status, resp.reason, msg);
    }
    let detail = body_text.trim();
    if detail.is_empty() {
        format!("{action} failed (HTTP {} {})", resp.status, resp.reason)
    } else {
        format!("{action} failed (HTTP {} {}): {}", resp.status, resp.reason, detail)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn accepts_both_array_and_wrapped_routes_object() {
        let arr = parse_routes_payload(r#"[{"id":"r1","businessPrefix":"/a"}]"#).unwrap();
        assert_eq!(arr.len(), 1);

        let wrapped =
            parse_routes_payload(r#"{"routes":[{"id":"r1","businessPrefix":"/a"}]}"#).unwrap();
        assert_eq!(wrapped.len(), 1);
        assert_eq!(arr, wrapped);
    }

    #[test]
    fn rejects_malformed_routes_payloads() {
        assert!(parse_routes_payload(r#"{"other":[]}"#).is_err());
        assert!(parse_routes_payload(r#"{"routes":"not-array"}"#).is_err());
        assert!(parse_routes_payload(r#"[123]"#).is_err());
        assert!(parse_routes_payload(r#""string""#).is_err());
    }
}
