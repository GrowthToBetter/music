//! Zero-dependency HTTP/1.1 client over std::net::TcpStream for LAN/USB local LokalFM server.

use crate::json::{parse_json, Json};
use std::io::{Read, Write};
use std::net::{TcpStream, ToSocketAddrs};
use std::time::Duration;

pub struct ApiClient {
    base_url: String,
}

impl ApiClient {
    pub fn new(base_url: impl Into<String>) -> Self {
        Self {
            base_url: base_url.into().trim_end_matches('/').to_string(),
        }
    }

    pub fn set_base_url(&mut self, url: impl Into<String>) {
        self.base_url = url.into().trim_end_matches('/').to_string();
    }

    pub fn base_url(&self) -> &str {
        &self.base_url
    }

    pub fn stream_url(&self, track_id: &str) -> String {
        format!("{}/api/stream/{}", self.base_url, url_encode(track_id))
    }

    pub fn get_json(&self, path_and_query: &str) -> Result<Json, String> {
        let body = self.request("GET", path_and_query, None)?;
        parse_json(&body)
    }

    pub fn post_empty(&self, path_and_query: &str) -> Result<String, String> {
        self.request("POST", path_and_query, Some("{}"))
    }

    fn request(&self, method: &str, path_and_query: &str, body: Option<&str>) -> Result<String, String> {
        let stripped = self
            .base_url
            .strip_prefix("http://")
            .unwrap_or(&self.base_url);
        let (host_port, base_path) = match stripped.find('/') {
            Some(i) => (&stripped[..i], &stripped[i..]),
            None => (stripped, ""),
        };
        let addr_str = if host_port.contains(':') {
            host_port.to_string()
        } else {
            format!("{host_port}:80")
        };

        let mut addrs = addr_str
            .to_socket_addrs()
            .map_err(|e| format!("DNS/Addr gagal ({addr_str}): {e}"))?;
        let sock_addr = addrs.next().ok_or_else(|| format!("Host tidak ditemukan: {addr_str}"))?;

        let mut stream = TcpStream::connect_timeout(&sock_addr, Duration::from_secs(5))
            .map_err(|e| format!("Gagal konek ke {addr_str}: {e}"))?;
        let _ = stream.set_read_timeout(Some(Duration::from_secs(20)));
        let _ = stream.set_write_timeout(Some(Duration::from_secs(6)));

        let full_path = format!("{base_path}{path_and_query}");
        let body_bytes = body.unwrap_or("").as_bytes();
        let req = if body.is_some() {
            format!(
                "{method} {full_path} HTTP/1.1\r\nHost: {host_port}\r\nAccept-Encoding: identity\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                body_bytes.len()
            )
        } else {
            format!(
                "{method} {full_path} HTTP/1.1\r\nHost: {host_port}\r\nAccept-Encoding: identity\r\nConnection: close\r\n\r\n"
            )
        };

        stream
            .write_all(req.as_bytes())
            .and_then(|_| stream.write_all(body_bytes))
            .map_err(|e| format!("Write gagal: {e}"))?;

        let mut raw = Vec::with_capacity(8192);
        stream
            .read_to_end(&mut raw)
            .map_err(|e| format!("Read gagal: {e}"))?;

        let header_end = raw
            .windows(4)
            .position(|w| w == b"\r\n\r\n")
            .ok_or_else(|| "Respons HTTP tidak valid".to_string())?;
        let headers_str = String::from_utf8_lossy(&raw[..header_end]);
        let status_code: u16 = headers_str
            .lines()
            .next()
            .and_then(|l| l.split_whitespace().nth(1))
            .and_then(|c| c.parse().ok())
            .unwrap_or(0);

        let is_chunked = headers_str
            .to_ascii_lowercase()
            .contains("transfer-encoding: chunked");
        let body_raw = &raw[header_end + 4..];
        let body_bytes = if is_chunked {
            decode_chunked(body_raw)
        } else {
            body_raw.to_vec()
        };
        let text = String::from_utf8_lossy(&body_bytes).into_owned();
        if status_code >= 400 || status_code == 0 {
            return Err(format!("HTTP {status_code}: {}", &text[..text.len().min(160)]));
        }
        Ok(text)
    }
}

fn decode_chunked(mut data: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(data.len());
    loop {
        let Some(pos) = data.windows(2).position(|w| w == b"\r\n") else {
            break;
        };
        let size_str = String::from_utf8_lossy(&data[..pos]);
        let size = usize::from_str_radix(size_str.trim().split(';').next().unwrap_or("0"), 16)
            .unwrap_or(0);
        data = &data[pos + 2..];
        if size == 0 || data.len() < size {
            break;
        }
        out.extend_from_slice(&data[..size]);
        data = if data.len() >= size + 2 {
            &data[size + 2..]
        } else {
            &[]
        };
    }
    out
}

pub fn url_encode(input: &str) -> String {
    let mut out = String::with_capacity(input.len() * 2);
    for b in input.bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(b as char);
            }
            b' ' => out.push_str("%20"),
            _ => {
                use std::fmt::Write;
                let _ = write!(&mut out, "%{b:02X}");
            }
        }
    }
    out
}
