//! Extensible `Plugin` trait and two ready-to-use built-in Rust plugins (`rust-tag`, `rust-guard`).

use crate::json::JsonValue;
use std::collections::HashMap;

/// Request context passed to Rust plugins; mutations are collected into the `RESP_CALL` payload.
#[derive(Debug, Clone)]
pub struct RequestCtx {
    pub method: String,
    pub path: String,
    pub uri: String,
    pub client_ip: String,
    pub headers: Vec<(String, String)>,
    pub set_headers: Vec<(String, String)>,
    pub add_headers: Vec<(String, String)>,
    pub remove_headers: Vec<String>,
    pub rewrite_uri: Option<String>,
    pub set_resp_headers: Vec<(String, String)>,
    pub add_resp_headers: Vec<(String, String)>,
    pub remove_resp_headers: Vec<String>,
}

impl RequestCtx {
    pub fn from_request_json(root: &JsonValue) -> Result<Self, String> {
        let method = root
            .get("method")
            .and_then(JsonValue::as_str)
            .unwrap_or("")
            .to_string();
        let path = root
            .get("path")
            .and_then(JsonValue::as_str)
            .unwrap_or("")
            .to_string();
        let uri = root
            .get("uri")
            .and_then(JsonValue::as_str)
            .unwrap_or(path.as_str())
            .to_string();
        let client_ip = root
            .get("clientIp")
            .and_then(JsonValue::as_str)
            .unwrap_or("")
            .to_string();

        let mut headers = Vec::new();
        if let Some(entries) = root.get("headers").and_then(JsonValue::as_object) {
            for (k, v) in entries {
                if let Some(val) = v.as_str() {
                    headers.push((k.clone(), val.to_string()));
                }
            }
        }

        Ok(Self {
            method,
            path,
            uri,
            client_ip,
            headers,
            set_headers: Vec::new(),
            add_headers: Vec::new(),
            remove_headers: Vec::new(),
            rewrite_uri: None,
            set_resp_headers: Vec::new(),
            add_resp_headers: Vec::new(),
            remove_resp_headers: Vec::new(),
        })
    }

    /// Case-insensitive request header lookup (reflects mutations made by earlier plugins).
    pub fn header(&self, name: &str) -> Option<&str> {
        for (k, v) in self.set_headers.iter().rev() {
            if k.eq_ignore_ascii_case(name) {
                return Some(v.as_str());
            }
        }
        if self
            .remove_headers
            .iter()
            .any(|removed| removed.eq_ignore_ascii_case(name))
        {
            return None;
        }
        for (k, v) in self.headers.iter().rev() {
            if k.eq_ignore_ascii_case(name) {
                return Some(v.as_str());
            }
        }
        None
    }

    pub fn set_header(&mut self, name: impl Into<String>, value: impl Into<String>) {
        let name = name.into();
        let value = value.into();
        self.set_headers.retain(|(k, _)| !k.eq_ignore_ascii_case(&name));
        self.set_headers.push((name, value));
    }

    pub fn add_header(&mut self, name: impl Into<String>, value: impl Into<String>) {
        self.add_headers.push((name.into(), value.into()));
    }

    pub fn remove_header(&mut self, name: impl Into<String>) {
        self.remove_headers.push(name.into());
    }

    pub fn set_rewrite_uri(&mut self, uri: impl Into<String>) {
        self.rewrite_uri = Some(uri.into());
    }

    pub fn set_resp_header(&mut self, name: impl Into<String>, value: impl Into<String>) {
        let name = name.into();
        let value = value.into();
        self.set_resp_headers
            .retain(|(k, _)| !k.eq_ignore_ascii_case(&name));
        self.set_resp_headers.push((name, value));
    }

    pub fn add_resp_header(&mut self, name: impl Into<String>, value: impl Into<String>) {
        self.add_resp_headers.push((name.into(), value.into()));
    }

    pub fn remove_resp_header(&mut self, name: impl Into<String>) {
        self.remove_resp_headers.push(name.into());
    }

    pub fn to_continue_json(&self) -> JsonValue {
        let mut fields = vec![("action".to_string(), JsonValue::String("continue".to_string()))];
        if !self.set_headers.is_empty() {
            fields.push(("setHeaders".to_string(), pairs_to_object(&self.set_headers)));
        }
        if !self.add_headers.is_empty() {
            fields.push(("addHeaders".to_string(), pairs_to_object(&self.add_headers)));
        }
        if !self.remove_headers.is_empty() {
            fields.push((
                "removeHeaders".to_string(),
                strings_to_array(&self.remove_headers),
            ));
        }
        if let Some(ref uri) = self.rewrite_uri {
            fields.push(("rewriteUri".to_string(), JsonValue::String(uri.clone())));
        }
        if !self.set_resp_headers.is_empty() {
            fields.push((
                "setRespHeaders".to_string(),
                pairs_to_object(&self.set_resp_headers),
            ));
        }
        if !self.add_resp_headers.is_empty() {
            fields.push((
                "addRespHeaders".to_string(),
                pairs_to_object(&self.add_resp_headers),
            ));
        }
        if !self.remove_resp_headers.is_empty() {
            fields.push((
                "removeRespHeaders".to_string(),
                strings_to_array(&self.remove_resp_headers),
            ));
        }
        JsonValue::Object(fields)
    }
}

#[derive(Debug, Clone)]
pub struct StopResponse {
    pub status: u16,
    pub content_type: String,
    pub headers: Vec<(String, String)>,
    pub body: String,
}

impl StopResponse {
    pub fn to_json(&self) -> JsonValue {
        let mut fields = vec![
            ("action".to_string(), JsonValue::String("stop".to_string())),
            ("status".to_string(), JsonValue::Number(self.status as f64)),
            (
                "contentType".to_string(),
                JsonValue::String(self.content_type.clone()),
            ),
            ("body".to_string(), JsonValue::String(self.body.clone())),
        ];
        if !self.headers.is_empty() {
            fields.push(("headers".to_string(), pairs_to_object(&self.headers)));
        }
        JsonValue::Object(fields)
    }
}

#[derive(Debug, Clone)]
pub enum PluginAction {
    Continue,
    Stop(StopResponse),
}

/// Implement this trait to author a new Rust Gateway plugin in ~15 lines.
pub trait Plugin: Send + Sync {
    fn name(&self) -> &str;
    fn execute(&self, ctx: &mut RequestCtx, conf: &JsonValue) -> PluginAction;
}

/// Thread-safe registry of Rust plugins.
pub struct PluginRegistry {
    plugins: HashMap<String, Box<dyn Plugin>>,
}

impl PluginRegistry {
    pub fn with_builtins() -> Self {
        let mut registry = Self {
            plugins: HashMap::new(),
        };
        registry.register(Box::new(RustTagPlugin));
        registry.register(Box::new(RustGuardPlugin));
        registry
    }

    pub fn register(&mut self, plugin: Box<dyn Plugin>) {
        self.plugins.insert(plugin.name().to_string(), plugin);
    }

    pub fn get(&self, name: &str) -> Option<&dyn Plugin> {
        self.plugins.get(name).map(|b| b.as_ref())
    }
}

/// Example plugin 1: `rust-tag` — injects request/response headers and optional URI rewrite.
pub struct RustTagPlugin;

impl Plugin for RustTagPlugin {
    fn name(&self) -> &str {
        "rust-tag"
    }

    fn execute(&self, ctx: &mut RequestCtx, conf: &JsonValue) -> PluginAction {
        let mut applied_req = false;
        if let Some(entries) = conf.get("setHeaders").and_then(JsonValue::as_object) {
            for (k, v) in entries {
                if let Some(s) = v.as_str() {
                    ctx.set_header(k.clone(), s.to_string());
                    applied_req = true;
                }
            }
        }
        if let Some(entries) = conf.get("addHeaders").and_then(JsonValue::as_object) {
            for (k, v) in entries {
                if let Some(s) = v.as_str() {
                    ctx.add_header(k.clone(), s.to_string());
                    applied_req = true;
                }
            }
        }
        if let Some(items) = conf.get("removeHeaders").and_then(JsonValue::as_array) {
            for item in items {
                if let Some(s) = item.as_str() {
                    ctx.remove_header(s.to_string());
                    applied_req = true;
                }
            }
        }
        if let Some(tag) = conf.get("tag").and_then(JsonValue::as_str) {
            ctx.set_header("X-Rust-Tag", tag.to_string());
            applied_req = true;
        }
        if !applied_req {
            ctx.set_header("X-Ext-Runner", "rust-runner");
        }

        if let Some(uri) = conf.get("rewriteUri").and_then(JsonValue::as_str) {
            if !uri.is_empty() {
                ctx.set_rewrite_uri(uri.to_string());
            }
        } else if let Some(strip) = conf.get("stripPrefix").and_then(JsonValue::as_str) {
            if let Some(rest) = ctx.uri.strip_prefix(strip) {
                let prefix = conf
                    .get("addPrefix")
                    .and_then(JsonValue::as_str)
                    .unwrap_or("");
                let rewritten = format!("{}{}", prefix, rest);
                ctx.set_rewrite_uri(if rewritten.is_empty() {
                    "/".to_string()
                } else {
                    rewritten
                });
            }
        }

        let mut applied_resp = false;
        if let Some(entries) = conf.get("setRespHeaders").and_then(JsonValue::as_object) {
            for (k, v) in entries {
                if let Some(s) = v.as_str() {
                    ctx.set_resp_header(k.clone(), s.to_string());
                    applied_resp = true;
                }
            }
        }
        if let Some(entries) = conf.get("addRespHeaders").and_then(JsonValue::as_object) {
            for (k, v) in entries {
                if let Some(s) = v.as_str() {
                    ctx.add_resp_header(k.clone(), s.to_string());
                    applied_resp = true;
                }
            }
        }
        if let Some(items) = conf.get("removeRespHeaders").and_then(JsonValue::as_array) {
            for item in items {
                if let Some(s) = item.as_str() {
                    ctx.remove_resp_header(s.to_string());
                    applied_resp = true;
                }
            }
        }
        if !applied_resp {
            ctx.set_resp_header("X-Ext-Plugin-Lang", "rust");
        }

        PluginAction::Continue
    }
}

/// Example plugin 2: `rust-guard` — blocks requests missing a required token/header with 403.
pub struct RustGuardPlugin;

impl Plugin for RustGuardPlugin {
    fn name(&self) -> &str {
        "rust-guard"
    }

    fn execute(&self, ctx: &mut RequestCtx, conf: &JsonValue) -> PluginAction {
        let header_name = conf
            .get("header")
            .and_then(JsonValue::as_str)
            .unwrap_or("X-Api-Token");
        let expected = conf
            .get("token")
            .or_else(|| conf.get("expected"))
            .and_then(JsonValue::as_str);

        let actual = ctx.header(header_name);
        let authorized = match (actual, expected) {
            (Some(val), Some(exp)) => val == exp,
            (Some(val), None) => !val.trim().is_empty(),
            (None, _) => false,
        };

        if authorized {
            ctx.set_header("X-Rust-Guard", "passed");
            return PluginAction::Continue;
        }

        let status = conf
            .get("status")
            .and_then(JsonValue::as_i64)
            .filter(|&s| (100..=599).contains(&s))
            .unwrap_or(403) as u16;
        let content_type = conf
            .get("contentType")
            .and_then(JsonValue::as_str)
            .unwrap_or("application/json; charset=UTF-8")
            .to_string();
        let body = conf
            .get("body")
            .or_else(|| conf.get("message"))
            .and_then(JsonValue::as_str)
            .unwrap_or("{\"error\":\"forbidden by rust-guard\"}")
            .to_string();

        let mut headers = vec![("X-Blocked-By".to_string(), "rust-guard".to_string())];
        if let Some(entries) = conf.get("headers").and_then(JsonValue::as_object) {
            for (k, v) in entries {
                if let Some(s) = v.as_str() {
                    headers.push((k.clone(), s.to_string()));
                }
            }
        }

        PluginAction::Stop(StopResponse {
            status,
            content_type,
            headers,
            body,
        })
    }
}

fn pairs_to_object(pairs: &[(String, String)]) -> JsonValue {
    JsonValue::Object(
        pairs
            .iter()
            .map(|(k, v)| (k.clone(), JsonValue::String(v.clone())))
            .collect(),
    )
}

fn strings_to_array(items: &[String]) -> JsonValue {
    JsonValue::Array(
        items
            .iter()
            .map(|s| JsonValue::String(s.clone()))
            .collect(),
    )
}
