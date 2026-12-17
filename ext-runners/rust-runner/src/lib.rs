pub mod json;
pub mod plugin;
pub mod protocol;
pub mod runner;

#[cfg(test)]
mod tests {
    use crate::json::{parse_json, JsonValue};
    use crate::plugin::{Plugin, PluginAction, PluginRegistry, RequestCtx};
    use crate::protocol::{
        read_frame, write_frame, write_frame_buffered, Frame, FrameReader, HEADER_BYTES, MAGIC,
        MAX_FRAME_BYTES, TYPE_ERROR, TYPE_PING, TYPE_PONG, TYPE_REQ_CALL, TYPE_RESP_CALL,
        VERSION_1,
    };
    use crate::runner::{dispatch_frame, handle_connection, SocketTarget};
    use std::io::Cursor;
    use std::net::{TcpListener, TcpStream};
    use std::os::unix::net::{UnixListener, UnixStream};
    use std::sync::Arc;
    use std::thread;

    #[test]
    fn json_roundtrip_escapes_and_unicode() {
        let raw = r#"{"msg":"hello \"rust\"\n\u4e2d\u6587","num":42,"ok":true,"arr":[1,null,false]}"#;
        let parsed = parse_json(raw).expect("parse ok");
        assert_eq!(
            parsed.get("msg").and_then(JsonValue::as_str),
            Some("hello \"rust\"\n中文")
        );
        assert_eq!(parsed.get("num").and_then(JsonValue::as_i64), Some(42));
        assert_eq!(parsed.get("ok").and_then(JsonValue::as_bool), Some(true));

        let serialized = parsed.to_json_string();
        let reparsed = parse_json(&serialized).expect("reparse ok");
        assert_eq!(parsed, reparsed);
    }

    #[test]
    fn protocol_rejects_oversized_frame_before_allocation() {
        let mut raw = [0u8; HEADER_BYTES];
        raw[0..4].copy_from_slice(&MAGIC);
        raw[4] = VERSION_1;
        raw[5] = TYPE_REQ_CALL;
        let too_large = (MAX_FRAME_BYTES as u32) + 1;
        raw[6..10].copy_from_slice(&too_large.to_be_bytes());

        let mut cursor = Cursor::new(&raw[..]);
        let err = read_frame(&mut cursor).unwrap_err();
        assert!(err.to_string().contains("exceeds max"));
    }

    #[test]
    fn protocol_ping_pong_and_plugins_dispatch() {
        let registry = PluginRegistry::with_builtins();

        let (pong_type, pong_payload) = dispatch_frame(
            &Frame {
                msg_type: TYPE_PING,
                payload: Vec::new(),
            },
            &registry,
        );
        assert_eq!(pong_type, TYPE_PONG);
        assert!(pong_payload.is_empty());

        // rust-tag continues with mutated headers + URI + response headers
        let req = r#"{
            "conf": [{"name": "rust-tag", "value": {
                "setHeaders": {"X-From-Rust": "yes"},
                "removeHeaders": ["X-Drop"],
                "rewriteUri": "/v2/items?ok=1",
                "setRespHeaders": {"X-Resp-Rust": "1"}
            }}],
            "method": "GET",
            "path": "/v1/items",
            "uri": "/v1/items?ok=1",
            "clientIp": "127.0.0.1",
            "headers": {"X-Drop": "bye"}
        }"#;
        let (resp_type, resp_bytes) = dispatch_frame(
            &Frame {
                msg_type: TYPE_REQ_CALL,
                payload: req.as_bytes().to_vec(),
            },
            &registry,
        );
        assert_eq!(resp_type, TYPE_RESP_CALL);
        let resp_json = parse_json(std::str::from_utf8(&resp_bytes).unwrap()).unwrap();
        assert_eq!(
            resp_json.get("action").and_then(JsonValue::as_str),
            Some("continue")
        );
        assert_eq!(
            resp_json
                .get("setHeaders")
                .and_then(|o| o.get("X-From-Rust"))
                .and_then(JsonValue::as_str),
            Some("yes")
        );
        assert_eq!(
            resp_json.get("rewriteUri").and_then(JsonValue::as_str),
            Some("/v2/items?ok=1")
        );

        // rust-guard stops unauthorized requests with 403
        let blocked_req = r#"{
            "conf": [{"name": "rust-guard", "value": {"header": "X-Secret", "token": "s3cr3t"}}],
            "method": "POST",
            "path": "/admin",
            "uri": "/admin",
            "clientIp": "10.0.0.1",
            "headers": {"X-Secret": "wrong"}
        }"#;
        let (stop_type, stop_bytes) = dispatch_frame(
            &Frame {
                msg_type: TYPE_REQ_CALL,
                payload: blocked_req.as_bytes().to_vec(),
            },
            &registry,
        );
        assert_eq!(stop_type, TYPE_RESP_CALL);
        let stop_json = parse_json(std::str::from_utf8(&stop_bytes).unwrap()).unwrap();
        assert_eq!(stop_json.get("action").and_then(JsonValue::as_str), Some("stop"));
        assert_eq!(stop_json.get("status").and_then(JsonValue::as_i64), Some(403));

        // unknown plugin returns TYPE_ERROR
        let unknown_req = r#"{"conf":[{"name":"does-not-exist"}],"method":"GET","path":"/","uri":"/","clientIp":"","headers":{}}"#;
        let (err_type, _) = dispatch_frame(
            &Frame {
                msg_type: TYPE_REQ_CALL,
                payload: unknown_req.as_bytes().to_vec(),
            },
            &registry,
        );
        assert_eq!(err_type, TYPE_ERROR);
    }

    #[test]
    fn custom_plugin_trait_and_persistent_tcp_connection() {
        struct EchoIpPlugin;
        impl Plugin for EchoIpPlugin {
            fn name(&self) -> &str {
                "echo-ip"
            }
            fn execute(&self, ctx: &mut RequestCtx, _conf: &JsonValue) -> PluginAction {
                let ip = ctx.client_ip.clone();
                ctx.set_resp_header("X-Client-Ip", ip);
                PluginAction::Continue
            }
        }

        let mut registry = PluginRegistry::with_builtins();
        registry.register(Box::new(EchoIpPlugin));
        let registry = Arc::new(registry);

        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let server_reg = Arc::clone(&registry);
        let server = thread::spawn(move || {
            let (stream, _) = listener.accept().unwrap();
            handle_connection(stream, &server_reg).unwrap();
        });

        let mut client = TcpStream::connect(addr).unwrap();
        // Reuse the same persistent connection for PING + 2 REQ_CALL frames
        write_frame(&mut client, TYPE_PING, &[]).unwrap();
        let pong = read_frame(&mut client).unwrap().unwrap();
        assert_eq!(pong.msg_type, TYPE_PONG);

        for ip in ["10.1.1.1", "10.2.2.2"] {
            let req = format!(
                r#"{{"conf":[{{"name":"echo-ip","value":{{}}}}],"method":"GET","path":"/","uri":"/","clientIp":"{}","headers":{{}}}}"#,
                ip
            );
            write_frame(&mut client, TYPE_REQ_CALL, req.as_bytes()).unwrap();
            let resp = read_frame(&mut client).unwrap().unwrap();
            assert_eq!(resp.msg_type, TYPE_RESP_CALL);
            let parsed = parse_json(std::str::from_utf8(&resp.payload).unwrap()).unwrap();
            assert_eq!(
                parsed
                    .get("setRespHeaders")
                    .and_then(|o| o.get("X-Client-Ip"))
                    .and_then(JsonValue::as_str),
                Some(ip)
            );
        }
        drop(client);
        server.join().unwrap();
    }

    #[test]
    fn unix_domain_socket_end_to_end() {
        let sock_path = format!("/tmp/rover-rust-unit-{}.sock", std::process::id());
        let _ = std::fs::remove_file(&sock_path);
        assert_eq!(
            SocketTarget::parse(&format!("unix://{}", sock_path)).unwrap(),
            SocketTarget::Unix(sock_path.clone())
        );

        let listener = UnixListener::bind(&sock_path).unwrap();
        let registry = Arc::new(PluginRegistry::with_builtins());
        let server_reg = Arc::clone(&registry);
        let server = thread::spawn(move || {
            let (stream, _) = listener.accept().unwrap();
            handle_connection(stream, &server_reg).unwrap();
        });

        let mut client = UnixStream::connect(&sock_path).unwrap();
        let req = r#"{"conf":[{"name":"rust-guard","value":{"header":"X-Token","token":"ok"}},{"name":"rust-tag","value":{"tag":"edge"}}],"method":"GET","path":"/api","uri":"/api","clientIp":"127.0.0.1","headers":{"x-token":"ok"}}"#;
        write_frame(&mut client, TYPE_REQ_CALL, req.as_bytes()).unwrap();
        let resp = read_frame(&mut client).unwrap().unwrap();
        assert_eq!(resp.msg_type, TYPE_RESP_CALL);
        let parsed = parse_json(std::str::from_utf8(&resp.payload).unwrap()).unwrap();
        assert_eq!(
            parsed
                .get("setHeaders")
                .and_then(|o| o.get("X-Rust-Tag"))
                .and_then(JsonValue::as_str),
            Some("edge")
        );
        assert_eq!(
            parsed
                .get("setHeaders")
                .and_then(|o| o.get("X-Rust-Guard"))
                .and_then(JsonValue::as_str),
            Some("passed")
        );

        drop(client);
        server.join().unwrap();
        let _ = std::fs::remove_file(&sock_path);
    }

    #[test]
    fn buffered_frame_reader_handles_sticky_and_large_frames() {
        let mut wire = Vec::new();
        let mut scratch = Vec::new();
        let large_payload = vec![b'a'; 72 * 1024];
        write_frame_buffered(&mut wire, TYPE_PING, &[], &mut scratch).unwrap();
        write_frame_buffered(&mut wire, TYPE_REQ_CALL, &large_payload, &mut scratch).unwrap();
        write_frame_buffered(&mut wire, TYPE_PONG, b"ok", &mut scratch).unwrap();

        let mut cursor = Cursor::new(wire);
        let mut reader = FrameReader::with_capacity(64);
        let f1 = reader.read_frame(&mut cursor).unwrap().unwrap();
        assert_eq!(f1.msg_type, TYPE_PING);
        assert!(f1.payload.is_empty());

        let f2 = reader.read_frame(&mut cursor).unwrap().unwrap();
        assert_eq!(f2.msg_type, TYPE_REQ_CALL);
        assert_eq!(f2.payload.len(), 72 * 1024);
        assert!(f2.payload.iter().all(|&b| b == b'a'));

        let f3 = reader.read_frame(&mut cursor).unwrap().unwrap();
        assert_eq!(f3.msg_type, TYPE_PONG);
        assert_eq!(f3.payload, b"ok");

        assert!(reader.read_frame(&mut cursor).unwrap().is_none());
    }
}
