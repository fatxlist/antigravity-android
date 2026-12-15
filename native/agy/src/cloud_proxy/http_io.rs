use std::io::{BufRead, Read, Write};
use std::net::TcpStream;

pub const MAX_META_BODY: usize = 4 * 1024 * 1024;
pub const MAX_GEN_BODY: usize = 32 * 1024 * 1024;
const MAX_HEADER_BYTES: usize = 64 * 1024;
const MAX_CHUNK_LINE_BYTES: usize = 8192;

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
                && val.as_bytes().windows(7).any(|w| w.eq_ignore_ascii_case(b"chunked"))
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

fn read_bounded_line<R: BufRead>(reader: &mut R, line: &mut String, max_bytes: usize, label: &str) -> Result<usize, (u16, String)> {
    line.clear();
    let n = reader
        .by_ref()
        .take((max_bytes + 1) as u64)
        .read_line(line)
        .map_err(|e| (400, format!("{label}: {e}")))?;
    if n > max_bytes {
        return Err((400, format!("{label} exceeded {max_bytes} bytes")));
    }
    Ok(n)
}

fn read_chunked_body<R: BufRead>(reader: &mut R, max_body: usize) -> Result<Vec<u8>, (u16, String)> {
    let mut out = Vec::new();
    let mut line = String::new();
    loop {
        let n = read_bounded_line(reader, &mut line, MAX_CHUNK_LINE_BYTES, "chunk header read")?;
        if n == 0 {
            return Err((400, "unexpected EOF in chunked body".to_string()));
        }
        let size_hex = line.trim().split(';').next().unwrap_or("").trim();
        let size = usize::from_str_radix(size_hex, 16)
            .map_err(|_| (400, format!("invalid chunk size: {size_hex}")))?;
        if size == 0 {
            loop {
                let tn = read_bounded_line(reader, &mut line, MAX_CHUNK_LINE_BYTES, "chunk trailer read")?;
                if tn == 0 || line == "\r\n" || line == "\n" {
                    break;
                }
            }
            break;
        }
        if size > max_body.saturating_sub(out.len()) {
            return Err((413, "chunked request body too large".to_string()));
        }
        out.reserve(size);
        let start_len = out.len();
        let n_read = reader
            .by_ref()
            .take(size as u64)
            .read_to_end(&mut out)
            .map_err(|e| (400, format!("chunk data read: {e}")))?;
        if n_read < size || out.len() - start_len < size {
            return Err((400, "incomplete chunk data".to_string()));
        }
        let _ = read_bounded_line(reader, &mut line, MAX_CHUNK_LINE_BYTES, "chunk crlf read")?;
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
    let mut head = Vec::with_capacity(140);
    let _ = write!(
        head,
        "HTTP/1.1 {status} {reason}\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: {}\r\nConnection: {conn}\r\n\r\n",
        body.len()
    );
    let _ = stream.write_all(&head);
    if !body.is_empty() {
        let _ = stream.write_all(body);
    }
    let _ = stream.flush();
}

pub fn write_sse_headers(stream: &mut TcpStream) -> std::io::Result<()> {
    stream.write_all(
        b"HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\nCache-Control: no-cache\r\nConnection: close\r\n\r\n",
    )?;
    stream.flush()
}

fn write_sse_event_to<W: std::io::Write>(w: &mut W, json_payload: &str) -> std::io::Result<()> {
    thread_local! {
        static SSE_BUF: std::cell::RefCell<Vec<u8>> = const { std::cell::RefCell::new(Vec::new()) };
    }
    SSE_BUF.with(|cell| {
        let mut buf = cell.borrow_mut();
        buf.clear();
        buf.reserve(json_payload.len() + 10);
        buf.extend_from_slice(b"data: ");
        buf.extend_from_slice(json_payload.as_bytes());
        buf.extend_from_slice(b"\r\n\r\n");
        let res = w.write_all(&buf).and_then(|_| w.flush());
        if buf.capacity() > 256 * 1024 {
            buf.shrink_to(16 * 1024);
        }
        res
    })
}

pub fn write_sse_event(stream: &mut TcpStream, json_payload: &str) -> std::io::Result<()> {
    write_sse_event_to(stream, json_payload)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{Cursor, Write};

    struct WriteSpy {
        buf: Vec<u8>,
        writes: usize,
    }

    impl Write for WriteSpy {
        fn write(&mut self, data: &[u8]) -> std::io::Result<usize> {
            self.writes += 1;
            self.buf.extend_from_slice(data);
            Ok(data.len())
        }

        fn flush(&mut self) -> std::io::Result<()> {
            Ok(())
        }
    }

    #[test]
    fn write_sse_event_coalesces_into_single_write() {
        let mut spy = WriteSpy {
            buf: Vec::new(),
            writes: 0,
        };
        write_sse_event_to(&mut spy, r#"{"ok":true}"#).unwrap();
        assert_eq!(spy.writes, 1);
        assert_eq!(spy.buf, b"data: {\"ok\":true}\r\n\r\n");
    }

    #[test]
    fn chunked_body_rejects_usize_max_overflow_and_truncation() {
        let mut cur = Cursor::new(b"ffffffffffffffff\r\nabcd\r\n0\r\n\r\n".to_vec());
        let err = read_chunked_body(&mut cur, MAX_GEN_BODY).err().unwrap();
        assert_eq!(err.0, 413);

        let mut trunc = Cursor::new(b"5\r\nab\r\n0\r\n\r\n".to_vec());
        let err2 = read_chunked_body(&mut trunc, MAX_GEN_BODY).err().unwrap();
        assert_eq!(err2.0, 400);
    }
}
