//! Multi-threaded RVRP v1 socket server supporting Unix Domain Socket and TCP endpoints.

use crate::json::{parse_json, JsonValue};
use crate::plugin::{PluginAction, PluginRegistry, RequestCtx};
use crate::protocol::{
    write_frame_buffered, Frame, FrameReader, TYPE_ERROR, TYPE_PING, TYPE_PONG, TYPE_REQ_CALL,
    TYPE_RESP_CALL,
};
use std::io::{self, Read, Write};
use std::net::TcpListener;
use std::os::unix::net::UnixListener;
use std::path::Path;
use std::sync::Arc;
use std::thread;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SocketTarget {
    Unix(String),
    Tcp(String),
}

impl SocketTarget {
    pub fn parse(raw: &str) -> Result<Self, String> {
        let trimmed = raw.trim();
        if let Some(path) = trimmed.strip_prefix("unix://") {
            if !path.starts_with('/') || path.len() <= 1 {
                return Err(format!("Unix socket must be absolute (unix:///...): {}", raw));
            }
            return Ok(SocketTarget::Unix(path.to_string()));
        }
        if let Some(addr) = trimmed.strip_prefix("tcp://") {
            if addr.is_empty() || !addr.contains(':') {
                return Err(format!("TCP socket must be tcp://host:port: {}", raw));
            }
            return Ok(SocketTarget::Tcp(addr.to_string()));
        }
        Err(format!("socket must start with unix:/// or tcp://: {}", raw))
    }
}

pub fn serve(target: &SocketTarget, registry: Arc<PluginRegistry>) -> io::Result<()> {
    match target {
        SocketTarget::Unix(path) => {
            let sock_path = Path::new(path);
            if sock_path.exists() {
                let _ = std::fs::remove_file(sock_path);
            }
            if let Some(parent) = sock_path.parent() {
                if !parent.as_os_str().is_empty() {
                    std::fs::create_dir_all(parent)?;
                }
            }
            let listener = UnixListener::bind(sock_path)?;
            println!("READY unix://{}", path);
            let _ = io::stdout().flush();
            for incoming in listener.incoming() {
                match incoming {
                    Ok(stream) => {
                        let reg = Arc::clone(&registry);
                        thread::spawn(move || {
                            let _ = handle_connection(stream, &reg);
                        });
                    }
                    Err(err) => {
                        eprintln!("unix accept error: {}", err);
                    }
                }
            }
            Ok(())
        }
        SocketTarget::Tcp(addr) => {
            let listener = TcpListener::bind(addr)?;
            let local_addr = listener.local_addr()?;
            println!("READY tcp://{}", local_addr);
            let _ = io::stdout().flush();
            for incoming in listener.incoming() {
                match incoming {
                    Ok(stream) => {
                        let _ = stream.set_nodelay(true);
                        let reg = Arc::clone(&registry);
                        thread::spawn(move || {
                            let _ = handle_connection(stream, &reg);
                        });
                    }
                    Err(err) => {
                        eprintln!("tcp accept error: {}", err);
                    }
                }
            }
            Ok(())
        }
    }
}

/// Handles a single persistent connection until clean EOF or unrecoverable framing error.
pub fn handle_connection<S: Read + Write>(
    mut stream: S,
    registry: &PluginRegistry,
) -> io::Result<()> {
    let mut reader = FrameReader::with_capacity(8 * 1024);
    let mut write_buf = Vec::with_capacity(4 * 1024);
    while let Some(frame) = reader.read_frame(&mut stream)? {
        let (reply_type, reply_payload) = dispatch_frame(&frame, registry);
        write_frame_buffered(&mut stream, reply_type, &reply_payload, &mut write_buf)?;
    }
    Ok(())
}

pub fn dispatch_frame(frame: &Frame, registry: &PluginRegistry) -> (u8, Vec<u8>) {
    match frame.msg_type {
        TYPE_PING => (TYPE_PONG, Vec::new()),
        TYPE_REQ_CALL => match handle_req_call(&frame.payload, registry) {
            Ok(resp_json) => (TYPE_RESP_CALL, resp_json.to_json_string().into_bytes()),
            Err(err) => (TYPE_ERROR, error_payload(&err)),
        },
        other => (
            TYPE_ERROR,
            error_payload(&format!("unsupported message type: {}", other)),
        ),
    }
}

fn handle_req_call(payload: &[u8], registry: &PluginRegistry) -> Result<JsonValue, String> {
    let text = std::str::from_utf8(payload).map_err(|_| "REQ_CALL payload is not valid UTF-8")?;
    let root = parse_json(text).map_err(|e| format!("invalid REQ_CALL JSON: {}", e))?;
    let mut ctx = RequestCtx::from_request_json(&root)?;

    let empty_conf = JsonValue::Object(Vec::new());
    let conf_items = root
        .get("conf")
        .and_then(JsonValue::as_array)
        .ok_or_else(|| "REQ_CALL missing 'conf' array".to_string())?;

    for item in conf_items {
        let name = item
            .get("name")
            .and_then(JsonValue::as_str)
            .ok_or_else(|| "conf item missing string 'name'".to_string())?;
        let plugin = registry
            .get(name)
            .ok_or_else(|| format!("unknown rust plugin: {}", name))?;
        let value = item.get("value").unwrap_or(&empty_conf);
        if let PluginAction::Stop(stop) = plugin.execute(&mut ctx, value) {
            return Ok(stop.to_json());
        }
    }

    Ok(ctx.to_continue_json())
}

fn error_payload(message: &str) -> Vec<u8> {
    JsonValue::Object(vec![(
        "message".to_string(),
        JsonValue::String(message.to_string()),
    )])
    .to_json_string()
    .into_bytes()
}
