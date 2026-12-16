use std::fmt;
use std::io::{self, BufRead, BufReader, Write};
use std::net::{SocketAddr, TcpStream, ToSocketAddrs};
use std::time::Duration;

pub const ADMIN_TOKEN_HEADER: &str = "X-Rover-Admin-Token";
const USER_AGENT: &str = concat!("roverctl/", env!("CARGO_PKG_VERSION"));
const MAX_HEADER_COUNT: usize = 128;
const MAX_LINE_BYTES: usize = 64 * 1024;

/// HTTP client/transport error.
#[derive(Debug)]
pub struct HttpError {
    pub message: String,
    pub retryable_eof: bool,
}

impl HttpError {
    fn new(message: impl Into<String>) -> Self {
        Self {
            message: message.into(),
            retryable_eof: false,
        }
    }

    fn eof(message: impl Into<String>) -> Self {
        Self {
            message: message.into(),
            retryable_eof: true,
        }
    }
}

impl fmt::Display for HttpError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.message)
    }
}

impl std::error::Error for HttpError {}

impl From<io::Error> for HttpError {
    fn from(err: io::Error) -> Self {
        let retryable_eof = matches!(
            err.kind(),
            io::ErrorKind::UnexpectedEof
                | io::ErrorKind::ConnectionReset
                | io::ErrorKind::BrokenPipe
                | io::ErrorKind::ConnectionAborted
        );
        Self {
            message: err.to_string(),
            retryable_eof,
        }
    }
}

/// Parsed HTTP URL supporting IPv4, hostnames, and bracketed IPv6 literals.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ParsedUrl {
    pub host: String,
    pub port: u16,
    pub path_and_query: String,
}

impl ParsedUrl {
    pub fn parse(raw: &str) -> Result<Self, HttpError> {
        let trimmed = raw.trim();
        let rest = if let Some(after) = trimmed.strip_prefix("http://") {
            after
        } else if trimmed.starts_with("https://") {
            return Err(HttpError::new(
                "https:// is not supported by zero-dependency roverctl; target the HTTP endpoint directly or use a local proxy/tunnel",
            ));
        } else {
            return Err(HttpError::new(format!(
                "invalid URL '{trimmed}': must start with http://"
            )));
        };

        // Strip fragment (#...) if present.
        let without_frag = rest.split('#').next().unwrap_or(rest);
        let (authority, path_and_query) = match without_frag.find(['/', '?']) {
            Some(idx) => {
                let (auth, tail) = without_frag.split_at(idx);
                let normalized = if tail.starts_with('?') {
                    format!("/{tail}")
                } else {
                    tail.to_string()
                };
                (auth, normalized)
            }
            None => (without_frag, "/".to_string()),
        };

        if authority.is_empty() {
            return Err(HttpError::new(format!(
                "invalid URL '{trimmed}': missing host"
            )));
        }

        let (host, port) = parse_authority(authority)?;
        Ok(Self {
            host,
            port,
            path_and_query,
        })
    }

    /// Joins a sub-path (e.g. `/_manage/status`) onto this base URL.
    pub fn with_path(&self, path: &str) -> Self {
        let base = self.path_and_query.split('?').next().unwrap_or("/");
        let base_trimmed = base.trim_end_matches('/');
        let path_trimmed = path.trim_start_matches('/');
        let combined = if base_trimmed.is_empty() {
            format!("/{path_trimmed}")
        } else {
            format!("{base_trimmed}/{path_trimmed}")
        };
        Self {
            host: self.host.clone(),
            port: self.port,
            path_and_query: combined,
        }
    }

    pub fn host_header(&self) -> String {
        let formatted_host = if self.host.contains(':') {
            format!("[{}]", self.host)
        } else {
            self.host.clone()
        };
        if self.port == 80 {
            formatted_host
        } else {
            format!("{formatted_host}:{}", self.port)
        }
    }

    pub fn resolve_addrs(&self) -> Result<Vec<SocketAddr>, HttpError> {
        let addrs: Vec<SocketAddr> = (self.host.as_str(), self.port)
            .to_socket_addrs()
            .map_err(|e| HttpError::new(format!("DNS resolve failed for {}:{} ({e})", self.host, self.port)))?
            .collect();
        if addrs.is_empty() {
            return Err(HttpError::new(format!(
                "no socket addresses resolved for {}:{}",
                self.host, self.port
            )));
        }
        Ok(addrs)
    }
}

fn parse_authority(authority: &str) -> Result<(String, u16), HttpError> {
    if let Some(after_open) = authority.strip_prefix('[') {
        let close_idx = after_open
            .find(']')
            .ok_or_else(|| HttpError::new(format!("invalid IPv6 host in '{authority}'")))?;
        let host = after_open[..close_idx].to_string();
        if host.is_empty() {
            return Err(HttpError::new("empty IPv6 host"));
        }
        let remainder = &after_open[close_idx + 1..];
        let port = if remainder.is_empty() {
            80
        } else if let Some(port_str) = remainder.strip_prefix(':') {
            parse_port(port_str)?
        } else {
            return Err(HttpError::new(format!(
                "unexpected characters after IPv6 host in '{authority}'"
            )));
        };
        return Ok((host, port));
    }

    if let Some((host, port_str)) = authority.rsplit_once(':') {
        if host.is_empty() {
            return Err(HttpError::new(format!("missing host in '{authority}'")));
        }
        return Ok((host.to_string(), parse_port(port_str)?));
    }

    Ok((authority.to_string(), 80))
}

fn parse_port(port_str: &str) -> Result<u16, HttpError> {
    let port: u16 = port_str
        .parse()
        .map_err(|_| HttpError::new(format!("invalid port '{port_str}'")))?;
    if port == 0 {
        return Err(HttpError::new("port must be between 1 and 65535"));
    }
    Ok(port)
}

/// Outbound HTTP/1.1 request.
#[derive(Debug, Clone)]
pub struct HttpRequest {
    pub method: String,
    pub url: ParsedUrl,
    pub headers: Vec<(String, String)>,
    pub body: Vec<u8>,
    pub keep_alive: bool,
}

impl HttpRequest {
    pub fn new(method: impl Into<String>, url: ParsedUrl) -> Self {
        Self {
            method: method.into(),
            url,
            headers: Vec::new(),
            body: Vec::new(),
            keep_alive: true,
        }
    }

    pub fn header(mut self, name: impl Into<String>, value: impl Into<String>) -> Self {
        self.headers.push((name.into(), value.into()));
        self
    }

    pub fn body(mut self, body: impl Into<Vec<u8>>) -> Self {
        self.body = body.into();
        self
    }

    pub fn keep_alive(mut self, keep_alive: bool) -> Self {
        self.keep_alive = keep_alive;
        self
    }

    pub fn has_header(&self, name: &str) -> bool {
        self.headers.iter().any(|(k, _)| k.eq_ignore_ascii_case(name))
    }

    /// Serializes this request into an HTTP/1.1 wire buffer for single-write transmission.
    pub fn encode(&self) -> Vec<u8> {
        let mut buf = Vec::with_capacity(256 + self.body.len());
        buf.extend_from_slice(self.method.as_bytes());
        buf.push(b' ');
        buf.extend_from_slice(self.url.path_and_query.as_bytes());
        buf.extend_from_slice(b" HTTP/1.1\r\n");

        if !self.has_header("Host") {
            buf.extend_from_slice(b"Host: ");
            buf.extend_from_slice(self.url.host_header().as_bytes());
            buf.extend_from_slice(b"\r\n");
        }
        if !self.has_header("User-Agent") {
            buf.extend_from_slice(b"User-Agent: ");
            buf.extend_from_slice(USER_AGENT.as_bytes());
            buf.extend_from_slice(b"\r\n");
        }
        if !self.has_header("Connection") {
            if self.keep_alive {
                buf.extend_from_slice(b"Connection: keep-alive\r\n");
            } else {
                buf.extend_from_slice(b"Connection: close\r\n");
            }
        }

        let needs_content_length = !self.body.is_empty()
            || matches!(self.method.as_str(), "POST" | "PUT" | "PATCH");
        if needs_content_length && !self.has_header("Content-Length") {
            buf.extend_from_slice(b"Content-Length: ");
            buf.extend_from_slice(self.body.len().to_string().as_bytes());
            buf.extend_from_slice(b"\r\n");
        }

        for (k, v) in &self.headers {
            buf.extend_from_slice(k.as_bytes());
            buf.extend_from_slice(b": ");
            buf.extend_from_slice(v.as_bytes());
            buf.extend_from_slice(b"\r\n");
        }
        buf.extend_from_slice(b"\r\n");
        buf.extend_from_slice(&self.body);
        buf
    }
}

/// Parsed HTTP/1.1 response.
#[derive(Debug, Clone)]
pub struct HttpResponse {
    pub status: u16,
    pub reason: String,
    pub headers: Vec<(String, String)>,
    pub body: Vec<u8>,
    pub raw_bytes_read: usize,
    pub keep_alive: bool,
}

impl HttpResponse {
    pub fn header(&self, name: &str) -> Option<&str> {
        self.headers
            .iter()
            .rev()
            .find(|(k, _)| k.eq_ignore_ascii_case(name))
            .map(|(_, v)| v.as_str())
    }

    pub fn body_text(&self) -> String {
        String::from_utf8_lossy(&self.body).into_owned()
    }
}

/// Persistent HTTP/1.1 TCP connection supporting keep-alive reuse.
pub struct HttpConnection {
    reader: BufReader<TcpStream>,
}

impl HttpConnection {
    pub fn connect(url: &ParsedUrl, timeout: Duration) -> Result<Self, HttpError> {
        let addrs = url.resolve_addrs()?;
        Self::connect_addrs(&addrs, timeout)
    }

    pub fn connect_addrs(addrs: &[SocketAddr], timeout: Duration) -> Result<Self, HttpError> {
        let mut last_err = None;
        for addr in addrs {
            match TcpStream::connect_timeout(addr, timeout) {
                Ok(stream) => {
                    let _ = stream.set_nodelay(true);
                    stream.set_read_timeout(Some(timeout))?;
                    stream.set_write_timeout(Some(timeout))?;
                    return Ok(Self {
                        reader: BufReader::with_capacity(16 * 1024, stream),
                    });
                }
                Err(err) => last_err = Some(err),
            }
        }
        let err = last_err
            .map(|e| e.to_string())
            .unwrap_or_else(|| "no addresses available".to_string());
        Err(HttpError::new(format!("TCP connect failed: {err}")))
    }

    pub fn send(&mut self, req: &HttpRequest) -> Result<HttpResponse, HttpError> {
        let encoded = req.encode();
        self.send_encoded(&encoded, &req.method)
    }

    /// Sends a pre-encoded HTTP/1.1 request over this connection and reads the full response.
    pub fn send_encoded(&mut self, encoded: &[u8], method: &str) -> Result<HttpResponse, HttpError> {
        {
            let stream = self.reader.get_mut();
            stream.write_all(encoded)?;
            stream.flush()?;
        }
        read_response(&mut self.reader, method)
    }
}

/// High-level stateless HTTP/1.1 client for management API operations.
#[derive(Debug, Clone)]
pub struct HttpClient {
    timeout: Duration,
    token: Option<String>,
}

impl HttpClient {
    pub fn new(timeout: Duration, token: Option<String>) -> Self {
        let cleaned = token.and_then(|t| {
            let trimmed = t.trim().to_string();
            if trimmed.is_empty() {
                None
            } else {
                Some(trimmed)
            }
        });
        Self {
            timeout,
            token: cleaned,
        }
    }

    pub fn get(&self, url: &ParsedUrl) -> Result<HttpResponse, HttpError> {
        let req = HttpRequest::new("GET", url.clone()).keep_alive(false);
        self.execute(req)
    }

    pub fn post_json(&self, url: &ParsedUrl, json_body: &str) -> Result<HttpResponse, HttpError> {
        let req = HttpRequest::new("POST", url.clone())
            .header("Content-Type", "application/json; charset=utf-8")
            .body(json_body.as_bytes().to_vec())
            .keep_alive(false);
        self.execute(req)
    }

    pub fn put_json(&self, url: &ParsedUrl, json_body: &str) -> Result<HttpResponse, HttpError> {
        let req = HttpRequest::new("PUT", url.clone())
            .header("Content-Type", "application/json; charset=utf-8")
            .body(json_body.as_bytes().to_vec())
            .keep_alive(false);
        self.execute(req)
    }

    pub fn delete(&self, url: &ParsedUrl) -> Result<HttpResponse, HttpError> {
        let req = HttpRequest::new("DELETE", url.clone()).keep_alive(false);
        self.execute(req)
    }

    pub fn execute(&self, mut req: HttpRequest) -> Result<HttpResponse, HttpError> {
        if let Some(ref token) = self.token {
            if !req.has_header(ADMIN_TOKEN_HEADER) {
                req.headers
                    .push((ADMIN_TOKEN_HEADER.to_string(), token.clone()));
            }
        }
        let mut conn = HttpConnection::connect(&req.url, self.timeout)?;
        conn.send(&req)
    }
}

/// Parses a single HTTP/1.1 response from any `BufRead` stream (used by live sockets and tests).
pub fn read_response<R: BufRead>(reader: &mut R, method: &str) -> Result<HttpResponse, HttpError> {
    let mut raw_bytes_read: usize = 0;

    loop {
        let mut status_line = String::new();
        let n = read_bounded_line(reader, &mut status_line)?;
        if n == 0 {
            return Err(HttpError::eof("connection closed before status line"));
        }
        raw_bytes_read += n;

        let trimmed = status_line.trim_end_matches(['\r', '\n']);
        let (version, status, reason) = parse_status_line(trimmed)?;

        let mut headers = Vec::new();
        loop {
            if headers.len() >= MAX_HEADER_COUNT {
                return Err(HttpError::new("response exceeded maximum header count"));
            }
            let mut line = String::new();
            let hn = read_bounded_line(reader, &mut line)?;
            if hn == 0 {
                return Err(HttpError::eof("connection closed while reading headers"));
            }
            raw_bytes_read += hn;
            let trimmed_header = line.trim_end_matches(['\r', '\n']);
            if trimmed_header.is_empty() {
                break;
            }
            let (name, value) = trimmed_header.split_once(':').ok_or_else(|| {
                HttpError::new(format!("malformed response header: '{trimmed_header}'"))
            })?;
            headers.push((name.trim().to_string(), value.trim().to_string()));
        }

        // Skip 1xx interim responses (e.g. 100 Continue) except 101 Switching Protocols.
        if (100..200).contains(&status) && status != 101 {
            continue;
        }

        let no_body = method.eq_ignore_ascii_case("HEAD")
            || (100..200).contains(&status)
            || status == 204
            || status == 304;

        let is_chunked = headers.iter().any(|(k, v)| {
            k.eq_ignore_ascii_case("Transfer-Encoding")
                && v.to_ascii_lowercase().contains("chunked")
        });

        let content_length = headers
            .iter()
            .rev()
            .find(|(k, _)| k.eq_ignore_ascii_case("Content-Length"))
            .map(|(_, v)| {
                v.parse::<usize>()
                    .map_err(|_| HttpError::new(format!("invalid Content-Length '{v}'")))
            })
            .transpose()?;

        let mut eof_delimited = false;
        let body = if no_body {
            Vec::new()
        } else if is_chunked {
            let (decoded, wire_bytes) = read_chunked_body(reader)?;
            raw_bytes_read += wire_bytes;
            decoded
        } else if let Some(len) = content_length {
            let mut buf = vec![0u8; len];
            reader.read_exact(&mut buf)?;
            raw_bytes_read += len;
            buf
        } else {
            eof_delimited = true;
            let mut buf = Vec::new();
            reader.read_to_end(&mut buf)?;
            raw_bytes_read += buf.len();
            buf
        };

        let conn_header = headers
            .iter()
            .rev()
            .find(|(k, _)| k.eq_ignore_ascii_case("Connection"))
            .map(|(_, v)| v.to_ascii_lowercase());

        let keep_alive = if eof_delimited {
            false
        } else if version == "HTTP/1.1" {
            !conn_header
                .as_deref()
                .is_some_and(|v| v.split(',').any(|tok| tok.trim() == "close"))
        } else {
            conn_header
                .as_deref()
                .is_some_and(|v| v.split(',').any(|tok| tok.trim() == "keep-alive"))
        };

        return Ok(HttpResponse {
            status,
            reason,
            headers,
            body,
            raw_bytes_read,
            keep_alive,
        });
    }
}

fn parse_status_line(line: &str) -> Result<(String, u16, String), HttpError> {
    let mut parts = line.splitn(3, ' ');
    let version = parts
        .next()
        .filter(|v| v.starts_with("HTTP/"))
        .ok_or_else(|| HttpError::new(format!("invalid HTTP status line: '{line}'")))?;
    let status_str = parts
        .next()
        .ok_or_else(|| HttpError::new(format!("missing status code in: '{line}'")))?;
    let status: u16 = status_str
        .parse()
        .map_err(|_| HttpError::new(format!("invalid status code '{status_str}'")))?;
    let reason = parts.next().unwrap_or("").to_string();
    Ok((version.to_string(), status, reason))
}

fn read_chunked_body<R: BufRead>(reader: &mut R) -> Result<(Vec<u8>, usize), HttpError> {
    let mut out = Vec::new();
    let mut wire_bytes: usize = 0;

    loop {
        let mut size_line = String::new();
        let n = read_bounded_line(reader, &mut size_line)?;
        if n == 0 {
            return Err(HttpError::eof("unexpected EOF in chunked body"));
        }
        wire_bytes += n;
        let trimmed = size_line.trim_end_matches(['\r', '\n']);
        // Strip optional chunk extension (`;ext=val`).
        let size_hex = trimmed.split(';').next().unwrap_or("").trim();
        let chunk_size = usize::from_str_radix(size_hex, 16)
            .map_err(|_| HttpError::new(format!("invalid chunk size '{size_hex}'")))?;

        if chunk_size == 0 {
            // Consume trailing headers until empty line.
            loop {
                let mut trailer = String::new();
                let tn = read_bounded_line(reader, &mut trailer)?;
                if tn == 0 {
                    break;
                }
                wire_bytes += tn;
                if trailer.trim_end_matches(['\r', '\n']).is_empty() {
                    break;
                }
            }
            break;
        }

        let start = out.len();
        out.resize(start + chunk_size, 0);
        reader.read_exact(&mut out[start..])?;
        wire_bytes += chunk_size;

        // Consume terminating CRLF (or LF) after chunk data.
        let mut crlf = String::new();
        let cn = read_bounded_line(reader, &mut crlf)?;
        wire_bytes += cn;
    }

    Ok((out, wire_bytes))
}

fn read_bounded_line<R: BufRead>(reader: &mut R, buf: &mut String) -> Result<usize, HttpError> {
    buf.clear();
    let mut total = 0;
    loop {
        let available = reader.fill_buf()?;
        if available.is_empty() {
            return Ok(total);
        }
        let (consume, found_nl) = match available.iter().position(|&b| b == b'\n') {
            Some(pos) => (pos + 1, true),
            None => (available.len(), false),
        };
        if total + consume > MAX_LINE_BYTES {
            return Err(HttpError::new("HTTP header/status line exceeds 64 KiB limit"));
        }
        let chunk = std::str::from_utf8(&available[..consume])
            .map_err(|_| HttpError::new("non-UTF-8 bytes in HTTP header line"))?;
        buf.push_str(chunk);
        reader.consume(consume);
        total += consume;
        if found_nl {
            return Ok(total);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Cursor;

    #[test]
    fn parses_http_urls_and_joins_paths() {
        let u1 = ParsedUrl::parse("http://127.0.0.1:8080/api/v1?x=1#frag").unwrap();
        assert_eq!(u1.host, "127.0.0.1");
        assert_eq!(u1.port, 8080);
        assert_eq!(u1.path_and_query, "/api/v1?x=1");
        assert_eq!(u1.host_header(), "127.0.0.1:8080");

        let u2 = ParsedUrl::parse("http://gateway.local").unwrap();
        assert_eq!(u2.port, 80);
        assert_eq!(u2.path_and_query, "/");
        assert_eq!(u2.host_header(), "gateway.local");
        assert_eq!(u2.with_path("/_manage/status").path_and_query, "/_manage/status");

        let u3 = ParsedUrl::parse("http://[::1]:8889/_manage/status").unwrap();
        assert_eq!(u3.host, "::1");
        assert_eq!(u3.port, 8889);
        assert_eq!(u3.host_header(), "[::1]:8889");

        assert!(ParsedUrl::parse("https://example.com").is_err());
        assert!(ParsedUrl::parse("ftp://example.com").is_err());
    }

    #[test]
    fn decodes_chunked_response_with_extensions_and_trailers() {
        let raw = concat!(
            "HTTP/1.1 200 OK\r\n",
            "Transfer-Encoding: chunked\r\n",
            "Content-Type: application/json\r\n",
            "\r\n",
            "5;ext=1\r\nhello\r\n",
            "7\r\n world!\r\n",
            "0\r\n",
            "X-Trailer: done\r\n",
            "\r\n"
        );
        let mut cursor = Cursor::new(raw.as_bytes());
        let resp = read_response(&mut cursor, "GET").unwrap();
        assert_eq!(resp.status, 200);
        assert!(resp.keep_alive);
        assert_eq!(resp.body_text(), "hello world!");
        assert_eq!(resp.raw_bytes_read, raw.len());
    }

    #[test]
    fn reads_two_keep_alive_responses_sequentially_from_one_stream() {
        let stream_data = concat!(
            "HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nfirst",
            "HTTP/1.1 201 Created\r\nContent-Length: 6\r\nConnection: close\r\n\r\nsecond"
        );
        let mut cursor = Cursor::new(stream_data.as_bytes());
        let r1 = read_response(&mut cursor, "GET").unwrap();
        assert_eq!(r1.status, 200);
        assert_eq!(r1.body_text(), "first");
        assert!(r1.keep_alive);

        let r2 = read_response(&mut cursor, "POST").unwrap();
        assert_eq!(r2.status, 201);
        assert_eq!(r2.body_text(), "second");
        assert!(!r2.keep_alive);
    }

    #[test]
    fn skips_100_continue_and_handles_204_no_content() {
        let raw = concat!(
            "HTTP/1.1 100 Continue\r\n\r\n",
            "HTTP/1.1 204 No Content\r\nConnection: keep-alive\r\n\r\n"
        );
        let mut cursor = Cursor::new(raw.as_bytes());
        let resp = read_response(&mut cursor, "PUT").unwrap();
        assert_eq!(resp.status, 204);
        assert!(resp.body.is_empty());
        assert!(resp.keep_alive);
    }

    #[test]
    fn encodes_request_with_admin_token_and_content_length() {
        let url = ParsedUrl::parse("http://127.0.0.1:80/_manage/routes").unwrap();
        let req = HttpRequest::new("PUT", url)
            .header(ADMIN_TOKEN_HEADER, "secret-token")
            .header("Content-Type", "application/json")
            .body(b"{\"routes\":[]}".to_vec());
        let wire = String::from_utf8(req.encode()).unwrap();
        assert!(wire.starts_with("PUT /_manage/routes HTTP/1.1\r\n"));
        assert!(wire.contains("Host: 127.0.0.1\r\n"));
        assert!(wire.contains("Connection: keep-alive\r\n"));
        assert!(wire.contains("Content-Length: 13\r\n"));
        assert!(wire.contains("X-Rover-Admin-Token: secret-token\r\n"));
        assert!(wire.ends_with("\r\n\r\n{\"routes\":[]}"));
    }
}
