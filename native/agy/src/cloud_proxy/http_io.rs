use std::io::{BufRead, BufReader, Write};
use std::net::TcpStream;

pub const MAX_META_BODY: usize = 4 * 1024 * 1024;
pub const MAX_GEN_BODY: usize = 32 * 1024 * 1024;
const MAX_HEADER_BYTES: usize = 64 * 1024;

pub struct HttpRequest {
    pub method: String,
    pub path: String,
    pub headers: Vec<(String, String)>,
    pub body: Vec<u8>,
}

impl HttpRequest {
    pub fn header(&self, name: &str) -> Option<&str> {
        self.headers
            .iter()
            .find(|(k, _)| k.eq_ignore_ascii_case(name))
            .map(|(_, v)| v.as_str())
    }
}

pub fn read_http_request(stream: &mut TcpStream) -> Result<HttpRequest, (u16, String)> {
    let mut reader = BufReader::new(&*stream);
    read_http_request_from_reader(&mut reader)
}

pub fn read_http_request_from_reader<R: BufRead>(reader: &mut R) -> Result<HttpRequest, (u16, String)> {
    let mut head = Vec::new();
    let mut line = String::new();

    loop {
        line.clear();
        let n = reader.read_line(&mut line).map_err(|e| (400, format!("read failed: {e}")))?;
        if n == 0 {
            return Err((400, "unexpected EOF".to_string()));
        }
        if head.len() + n > MAX_HEADER_BYTES {
            return Err((431, "headers too large".to_string()));
        }
        if line == "\r\n" || line == "\n" {
            break;
        }
        head.extend_from_slice(line.as_bytes());
    }

    let head_str = String::from_utf8_lossy(&head);
    let mut lines = head_str.lines();
    let req_line = lines.next().ok_or((400, "missing request line".to_string()))?;
    let mut parts = req_line.split_whitespace();
    let method = parts.next().ok_or((400, "missing method".to_string()))?.to_string();
    let path = parts.next().ok_or((400, "missing path".to_string()))?.to_string();

    if !path.starts_with('/') || path.starts_with("//") {
        return Err((400, "invalid request target".to_string()));
    }

    let mut headers = Vec::new();
    let mut content_length: Option<usize> = None;
    let mut is_chunked = false;

    for raw in lines {
        if let Some((k, v)) = raw.split_once(':') {
            let key = k.trim().to_string();
            let val = v.trim().to_string();
            if key.eq_ignore_ascii_case("content-length") {
                content_length = val.parse::<usize>().ok();
            } else if key.eq_ignore_ascii_case("transfer-encoding")
                && val.to_ascii_lowercase().contains("chunked")
            {
                is_chunked = true;
            }
            headers.push((key, val));
        }
    }

    let max_body = if path.starts_with("/v1internal:fetchAvailableModels")
        || path.starts_with("/v1internal:listExperiments")
    {
        MAX_META_BODY
    } else {
        MAX_GEN_BODY
    };

    let body = if is_chunked {
        read_chunked_body(reader, max_body)?
    } else if let Some(len) = content_length {
        if len > max_body {
            return Err((413, "request body too large".to_string()));
        }
        let mut buf = vec![0u8; len];
        reader
            .read_exact(&mut buf)
            .map_err(|e| (400, format!("incomplete body: {e}")))?;
        buf
    } else {
        Vec::new()
    };

    Ok(HttpRequest { method, path, headers, body })
}

fn read_chunked_body<R: BufRead>(reader: &mut R, max_body: usize) -> Result<Vec<u8>, (u16, String)> {
    let mut out = Vec::new();
    let mut line = String::new();
    loop {
        line.clear();
        let n = reader.read_line(&mut line).map_err(|e| (400, format!("chunk header read: {e}")))?;
        if n == 0 {
            return Err((400, "unexpected EOF in chunked body".to_string()));
        }
        let size_hex = line.trim().split(';').next().unwrap_or("").trim();
        let size = usize::from_str_radix(size_hex, 16)
            .map_err(|_| (400, format!("invalid chunk size: {size_hex}")))?;
        if size == 0 {
            loop {
                line.clear();
                let tn = reader.read_line(&mut line).map_err(|_| (400, "chunk trailer read".to_string()))?;
                if tn == 0 || line == "\r\n" || line == "\n" {
                    break;
                }
            }
            break;
        }
        if out.len() + size > max_body {
            return Err((413, "chunked request body too large".to_string()));
        }
        let mut chunk = vec![0u8; size];
        reader
            .read_exact(&mut chunk)
            .map_err(|e| (400, format!("chunk data read: {e}")))?;
        out.extend_from_slice(&chunk);
        line.clear();
        let _ = reader.read_line(&mut line);
    }
    Ok(out)
}

pub fn write_json(stream: &mut TcpStream, status: u16, body: &[u8]) {
    write_json_conn(stream, status, body, false);
}

pub fn write_json_conn(stream: &mut TcpStream, status: u16, body: &[u8], keep_alive: bool) {
    let reason = match status {
        200 => "OK",
        400 => "Bad Request",
        401 => "Unauthorized",
        403 => "Forbidden",
        404 => "Not Found",
        413 => "Payload Too Large",
        429 => "Too Many Requests",
        500 => "Internal Server Error",
        502 => "Bad Gateway",
        503 => "Service Unavailable",
        504 => "Gateway Timeout",
        _ => "Error",
    };
    let conn = if keep_alive { "keep-alive" } else { "close" };
    let head = format!(
        "HTTP/1.1 {status} {reason}\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: {}\r\nConnection: {conn}\r\n\r\n",
        body.len()
    );
    let _ = stream.write_all(head.as_bytes());
    let _ = stream.write_all(body);
    let _ = stream.flush();
}

pub fn write_sse_headers(stream: &mut TcpStream) -> std::io::Result<()> {
    stream.write_all(
        b"HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\nCache-Control: no-cache\r\nConnection: close\r\n\r\n",
    )?;
    stream.flush()
}

pub fn write_sse_event(stream: &mut TcpStream, json_payload: &str) -> std::io::Result<()> {
    stream.write_all(b"data: ")?;
    stream.write_all(json_payload.as_bytes())?;
    stream.write_all(b"\r\n\r\n")?;
    stream.flush()
}
