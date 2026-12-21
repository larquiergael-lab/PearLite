//! LAN phone remote: a tiny HTTP/1.1 + UDP-discovery server that lets the Pear Lite
//! Remote Android app see what is playing and control it. The wire format is fixed by
//! `docs/phone-remote.md` (protocol v1).
//!
//! The server runs on its own threads and never touches the WebView: page state flows in
//! through [`SharedState`] setters (called on the UI thread) and commands go out through the
//! sink installed by `main.rs`, which posts them to the tao event loop.

use crate::media::Track;
use serde_json::{json, Value};
use std::io::{self, Read, Write};
use std::net::{Ipv4Addr, TcpListener, TcpStream, UdpSocket};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::thread;
use std::time::{Duration, Instant};

/// Protocol version advertised in every response and in the discovery datagram.
pub const API: u32 = 1;
pub const APP_NAME: &str = "Pear Lite";
/// Discovery is a fixed port, unlike the HTTP port.
pub const DISCOVERY_PORT: u16 = 8766;
pub const DISCOVERY_REQUEST: &[u8] = b"PEARLITE_DISCOVER/1";

const MAX_HEADER_BYTES: usize = 16 * 1024;
const MAX_BODY_BYTES: usize = 64 * 1024;
/// Wrong PINs in a row before the pair endpoint locks out.
const PIN_ATTEMPTS: u32 = 5;
const PIN_LOCKOUT: Duration = Duration::from_secs(30);
const IO_TIMEOUT: Duration = Duration::from_secs(5);
/// Upper bound for absolute seeks; the page clamps to the real duration anyway.
const MAX_SEEK: f64 = 86_400.0;

/// Playback command from the phone. Executed on the UI thread through the injected page.
#[derive(Clone, Debug, PartialEq)]
pub enum Command {
    Play,
    Pause,
    Toggle,
    Next,
    Prev,
    Seek(f64),
    Back(f64),
    Forward(f64),
    Volume(u8),
    /// `None` = toggle, `Some(true)` = mute, `Some(false)` = unmute.
    Mute(Option<bool>),
    Show,
    /// Load and play a specific YouTube Music video ID on the desktop player.
    /// Open a song, resume it at the given second, and play it if `bool` is true.
    PlayVideo(String, f64, bool),
}

type Sink = Box<dyn Fn(Command) + Send + Sync + 'static>;

/// Everything the HTTP threads need: identity, credentials and the latest playback state.
pub struct SharedState {
    inner: Mutex<Inner>,
    pin: String,
    token: String,
    port: u16,
    device: String,
    sink: Sink,
}

struct Inner {
    track: Track,
    playing: bool,
    position: f64,
    position_at: Instant,
    duration: f64,
    volume: u8,
    muted: bool,
    /// Pairing failures in a row (reset by a good PIN).
    failures: u32,
    blocked_until: Option<Instant>,
    paired_with: Option<String>,
}

impl SharedState {
    pub fn new(pin: String, token: String, port: u16, device: String, sink: Sink) -> Self {
        Self {
            inner: Mutex::new(Inner {
                track: Track::default(),
                playing: false,
                position: 0.0,
                position_at: Instant::now(),
                duration: 0.0,
                volume: 100,
                muted: false,
                failures: 0,
                blocked_until: None,
                paired_with: None,
            }),
            pin,
            token,
            port,
            device,
            sink,
        }
    }

    pub fn port(&self) -> u16 {
        self.port
    }

    /// New metadata from the page (already validated by `win::artwork_url`).
    pub fn set_track(&self, track: Track) {
        self.lock().track = track;
    }

    /// Playback update from the page. `position` is the position when the page reported it;
    /// later requests extrapolate from `position_at` while playing.
    pub fn set_playback(&self, playing: bool, position: f64, duration: f64) {
        let mut i = self.lock();
        i.playing = playing;
        i.position = if position.is_finite() { position.max(0.0) } else { 0.0 };
        i.position_at = Instant::now();
        i.duration = if duration.is_finite() { duration.max(0.0) } else { 0.0 };
    }

    pub fn set_volume(&self, volume: f64, muted: bool) {
        let mut i = self.lock();
        i.volume = if volume.is_finite() { volume.clamp(0.0, 100.0).round() as u8 } else { i.volume };
        i.muted = muted;
    }

    fn lock(&self) -> MutexGuard<'_, Inner> {
        // A panic in another thread must not take the whole remote down.
        self.inner.lock().unwrap_or_else(|e| e.into_inner())
    }

    fn state_json(&self) -> Value {
        let i = self.lock();
        let position = live_position(&i);
        json!({
            "ok": true,
            "hasTrack": !i.track.title.is_empty(),
            "track": {
                "title": i.track.title,
                "artist": i.track.artist,
                "album": i.track.album,
                "art": i.track.art,
                "videoId": i.track.video_id,
            },
            "playing": i.playing,
            "position": position,
            "duration": i.duration,
            "volume": i.volume,
            "muted": i.muted,
            "device": self.device,
            "version": env!("CARGO_PKG_VERSION"),
            "api": API,
        })
    }

    fn info_json(&self) -> Value {
        json!({
            "ok": true,
            "app": APP_NAME,
            "api": API,
            "version": env!("CARGO_PKG_VERSION"),
            "device": self.device,
            "port": self.port,
            "pairing": true,
        })
    }

    fn discovery_json(&self) -> String {
        // Same shape as /api/info without `ok`; the phone parses a datagram, not a response.
        json!({
            "app": APP_NAME,
            "api": API,
            "version": env!("CARGO_PKG_VERSION"),
            "device": self.device,
            "port": self.port,
            "pairing": true,
        })
        .to_string()
    }

    fn authorized(&self, req: &Request) -> bool {
        req.header("x-pear-token").is_some_and(|t| token_eq(t, &self.token))
    }

    fn handle(&self, req: &Request) -> Response {
        const ROUTES: [&str; 5] = ["/api/info", "/api/pair", "/api/state", "/api/command", "/api/ping"];
        if !ROUTES.contains(&req.path.as_str()) {
            return Response::json(404, json!({ "ok": false, "error": "not_found" }));
        }
        let method_ok = match req.path.as_str() {
            "/api/pair" | "/api/command" => req.method == "POST",
            _ => req.method == "GET",
        };
        if !method_ok {
            return Response::method_not_allowed();
        }
        match req.path.as_str() {
            // Open to the LAN: enough to validate an address and to pair.
            "/api/info" => Response::json(200, self.info_json()),
            "/api/pair" => self.handle_pair(&req.body),
            _ if !self.authorized(req) => {
                Response::json(401, json!({ "ok": false, "error": "unauthorized" }))
            }
            "/api/state" => Response::json(200, self.state_json()),
            "/api/command" => self.handle_command(&req.body),
            _ => Response::json(200, json!({ "ok": true })),
        }
    }

    fn handle_pair(&self, body: &[u8]) -> Response {
        #[derive(serde::Deserialize)]
        struct Pair {
            pin: String,
            #[serde(default)]
            name: String,
        }
        let Ok(pair) = serde_json::from_slice::<Pair>(body) else {
            return Response::json(400, json!({ "ok": false, "error": "bad_request" }));
        };
        if pair.pin.len() != 6 || !pair.pin.bytes().all(|b| b.is_ascii_digit()) {
            return Response::json(400, json!({ "ok": false, "error": "bad_request" }));
        }

        let mut i = self.lock();
        let now = Instant::now();
        if let Some(until) = i.blocked_until {
            if until > now {
                return lockout_response((until - now).as_secs_f64().ceil() as u64);
            }
            i.blocked_until = None;
        }
        if token_eq(&pair.pin, &self.pin) {
            i.failures = 0;
            if !pair.name.is_empty() {
                i.paired_with = Some(pair.name);
            }
            return Response::json(200, json!({
                "ok": true,
                "token": self.token,
                "device": self.device,
                "api": API,
            }));
        }
        i.failures += 1;
        if i.failures >= PIN_ATTEMPTS {
            i.failures = 0;
            i.blocked_until = Some(now + PIN_LOCKOUT);
            return lockout_response(PIN_LOCKOUT.as_secs());
        }
        Response::json(401, json!({ "ok": false, "error": "invalid_pin" }))
    }

    fn handle_command(&self, body: &[u8]) -> Response {
        #[derive(serde::Deserialize)]
        struct Req {
            cmd: String,
            arg: Option<f64>,
            #[serde(default, rename = "videoId")]
            video_id: Option<String>,
            #[serde(default)]
            play: Option<bool>,
        }
        let Ok(req) = serde_json::from_slice::<Req>(body) else {
            return Response::json(400, json!({ "ok": false, "error": "bad_command" }));
        };
        let bad = || Response::json(400, json!({ "ok": false, "error": "bad_command" }));
        let arg = req.arg.filter(|v| v.is_finite());
        let command = match req.cmd.as_str() {
            "play" => Command::Play,
            "pause" => Command::Pause,
            "toggle" => Command::Toggle,
            "next" => Command::Next,
            "prev" => Command::Prev,
            "show" => Command::Show,
            "play_video" => {
                let Some(id) = req.video_id.filter(|id| {
                    !id.is_empty() && id.len() <= 32 && id.chars().all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_')
                }) else { return bad() };
                Command::PlayVideo(id, arg.unwrap_or(0.0).clamp(0.0, MAX_SEEK), req.play.unwrap_or(true))
            }
            "seek" => {
                let Some(a) = arg else { return bad() };
                Command::Seek(a.clamp(0.0, MAX_SEEK))
            }
            "back" | "forward" => {
                let a = arg.unwrap_or(10.0).clamp(0.0, 3600.0);
                if req.cmd == "back" { Command::Back(a) } else { Command::Forward(a) }
            }
            "volume" => {
                let Some(a) = arg else { return bad() };
                Command::Volume(a.clamp(0.0, 100.0).round() as u8)
            }
            "mute" => match req.arg {
                None => Command::Mute(None),
                Some(a) if a.is_finite() => Command::Mute(Some(a != 0.0)),
                Some(_) => return bad(),
            },
            _ => return bad(),
        };
        (self.sink)(command);
        Response::json(200, json!({ "ok": true, "cmd": req.cmd }))
    }
}

fn lockout_response(retry_after: u64) -> Response {
    Response::json(
        429,
        json!({ "ok": false, "error": "too_many_attempts", "retry_after": retry_after }),
    )
}

/// Current position in seconds: extrapolated to "now" while playing, clamped to the duration.
fn live_position(inner: &Inner) -> f64 {
    let mut position = inner.position;
    if inner.playing {
        position += inner.position_at.elapsed().as_secs_f64();
    }
    if inner.duration > 0.0 {
        position = position.min(inner.duration);
    }
    position = position.max(0.0);
    // Keep the JSON tidy; the phone only needs millisecond precision.
    (position * 1000.0).round() / 1000.0
}

/// Constant-time comparison, so a bad token can't be guessed byte by byte from timings.
fn token_eq(a: &str, b: &str) -> bool {
    let (a, b) = (a.as_bytes(), b.as_bytes());
    if a.len() != b.len() {
        return false;
    }
    a.iter().zip(b).fold(0u8, |acc, (x, y)| acc | (x ^ y)) == 0
}

// ------------------------------------------------------------------ HTTP plumbing

struct Request {
    method: String,
    /// Path only: the query string (if any) is dropped.
    path: String,
    headers: Vec<(String, String)>,
    body: Vec<u8>,
}

impl Request {
    fn header(&self, name: &str) -> Option<&str> {
        self.headers.iter().find(|(k, _)| k == name).map(|(_, v)| v.as_str())
    }
}

struct Response {
    status: u16,
    body: String,
}

impl Response {
    fn json(status: u16, body: Value) -> Self {
        Self { status, body: body.to_string() }
    }

    fn method_not_allowed() -> Self {
        Self::json(405, json!({ "ok": false, "error": "method_not_allowed" }))
    }

    fn bad_request() -> Self {
        Self::json(400, json!({ "ok": false, "error": "bad_request" }))
    }

    fn too_large() -> Self {
        Self::json(413, json!({ "ok": false, "error": "too_large" }))
    }

    fn http_bytes(&self) -> Vec<u8> {
        let reason = match self.status {
            200 => "OK",
            400 => "Bad Request",
            401 => "Unauthorized",
            404 => "Not Found",
            405 => "Method Not Allowed",
            413 => "Payload Too Large",
            429 => "Too Many Requests",
            _ => "Internal Server Error",
        };
        let mut out = format!(
            "HTTP/1.1 {} {}\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: {}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n",
            self.status,
            reason,
            self.body.len()
        )
        .into_bytes();
        out.extend_from_slice(self.body.as_bytes());
        out
    }
}

enum ParseError {
    BadRequest,
    TooLarge,
}

fn find_headers_end(buf: &[u8]) -> Option<usize> {
    buf.windows(4).position(|w| w == b"\r\n\r\n")
}

fn parse_head(head: &[u8]) -> Result<(String, String, Vec<(String, String)>), ParseError> {
    let text = std::str::from_utf8(head).map_err(|_| ParseError::BadRequest)?;
    let mut lines = text.split("\r\n");
    let request_line = lines.next().ok_or(ParseError::BadRequest)?;
    let mut parts = request_line.split_whitespace();
    let (Some(method), Some(target), Some(version)) = (parts.next(), parts.next(), parts.next()) else {
        return Err(ParseError::BadRequest);
    };
    if !version.starts_with("HTTP/1.") || parts.next().is_some() {
        return Err(ParseError::BadRequest);
    }
    // Origin-form targets only; `http://host/path` and `*` are not used by the phone.
    let path = target.split(['?', '#']).next().unwrap_or("");
    if !path.starts_with('/') {
        return Err(ParseError::BadRequest);
    }
    let mut headers = Vec::new();
    for line in lines {
        if line.is_empty() {
            continue;
        }
        let Some((name, value)) = line.split_once(':') else {
            return Err(ParseError::BadRequest);
        };
        headers.push((name.trim().to_ascii_lowercase(), value.trim().to_string()));
    }
    Ok((method.to_string(), path.to_string(), headers))
}

fn content_length(headers: &[(String, String)]) -> Result<usize, ParseError> {
    for (name, value) in headers {
        if name == "content-length" {
            return value.parse::<usize>().map_err(|_| ParseError::BadRequest);
        }
    }
    Ok(0)
}

fn parse_request(raw: &[u8]) -> Result<Request, ParseError> {
    let end = find_headers_end(raw).ok_or(ParseError::BadRequest)?;
    let (method, path, headers) = parse_head(&raw[..end])?;
    let length = content_length(&headers)?;
    if length > MAX_BODY_BYTES {
        return Err(ParseError::TooLarge);
    }
    let body = &raw[end + 4..];
    if body.len() < length {
        return Err(ParseError::BadRequest);
    }
    Ok(Request { method, path, headers, body: body[..length].to_vec() })
}

/// Parses one raw HTTP request and produces the response. Kept free of sockets so it can be
/// unit-tested with plain byte literals.
fn handle_bytes(state: &SharedState, raw: &[u8]) -> Response {
    match parse_request(raw) {
        Ok(req) => state.handle(&req),
        Err(ParseError::TooLarge) => Response::too_large(),
        Err(ParseError::BadRequest) => Response::bad_request(),
    }
}

/// Reads exactly one request: headers, then `Content-Length` bytes of body.
fn read_request(stream: &mut TcpStream) -> Result<Vec<u8>, ParseError> {
    let mut buf = Vec::with_capacity(2048);
    let mut chunk = [0u8; 8192];
    loop {
        if let Some(end) = find_headers_end(&buf) {
            let (_, _, headers) = parse_head(&buf[..end])?;
            let length = content_length(&headers)?;
            if length > MAX_BODY_BYTES {
                return Err(ParseError::TooLarge);
            }
            if buf.len() >= end + 4 + length {
                buf.truncate(end + 4 + length);
                return Ok(buf);
            }
        }
        if buf.len() > MAX_HEADER_BYTES + MAX_BODY_BYTES {
            return Err(ParseError::TooLarge);
        }
        // EOF, a reset or a timeout before the request is complete are just bad requests.
        let n = stream.read(&mut chunk).map_err(|_| ParseError::BadRequest)?;
        if n == 0 {
            return Err(ParseError::BadRequest);
        }
        buf.extend_from_slice(&chunk[..n]);
    }
}

fn serve_connection(mut stream: TcpStream, state: Arc<SharedState>) {
    // On Windows an accepted socket inherits the listener's non-blocking mode, which would
    // reject any request that hasn't fully arrived yet.
    let _ = stream.set_nonblocking(false);
    let _ = stream.set_read_timeout(Some(IO_TIMEOUT));
    let _ = stream.set_write_timeout(Some(IO_TIMEOUT));
    let response = match read_request(&mut stream) {
        Ok(raw) => handle_bytes(&state, &raw),
        Err(ParseError::TooLarge) => Response::too_large(),
        Err(ParseError::BadRequest) => Response::bad_request(),
    };
    let _ = stream.write_all(&response.http_bytes());
    let _ = stream.flush();
    let _ = stream.shutdown(std::net::Shutdown::Write);
}

// ------------------------------------------------------------------ discovery + server

/// Answers a discovery datagram. `None` for anything that isn't the exact v1 request.
fn discovery_response(state: &SharedState, payload: &[u8]) -> Option<String> {
    (payload == DISCOVERY_REQUEST).then(|| state.discovery_json())
}

/// Windows computer name, shown by the phone's discovery list.
pub fn device_name() -> String {
    std::env::var("COMPUTERNAME")
        .ok()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| "Windows PC".into())
}

/// Owns the accept and discovery threads. Dropping it shuts the remote down.
pub struct Server {
    stop: Arc<AtomicBool>,
    threads: Vec<thread::JoinHandle<()>>,
}

impl Server {
    pub fn start(state: Arc<SharedState>) -> io::Result<Self> {
        let listener = TcpListener::bind((Ipv4Addr::UNSPECIFIED, state.port()))?;
        listener.set_nonblocking(true)?;
        let stop = Arc::new(AtomicBool::new(false));

        let accept_stop = stop.clone();
        let accept_state = state.clone();
        let accept = thread::spawn(move || {
            while !accept_stop.load(Ordering::Relaxed) {
                match listener.accept() {
                    Ok((stream, _)) => {
                        let state = accept_state.clone();
                        // One short-lived thread per request; the phone only overlaps a poll
                        // and a command at most.
                        thread::spawn(move || serve_connection(stream, state));
                    }
                    Err(e) if e.kind() == io::ErrorKind::WouldBlock => thread::sleep(Duration::from_millis(25)),
                    Err(_) => thread::sleep(Duration::from_millis(100)),
                }
            }
        });

        let mut threads = vec![accept];
        match spawn_discovery(state.clone(), stop.clone()) {
            Ok(handle) => threads.push(handle),
            // A missing discovery socket only breaks auto-discovery, not the HTTP API.
            Err(e) => log!("phone remote discovery: {e}"),
        }
        log!("phone remote: listening on port {}", state.port());
        Ok(Self { stop, threads })
    }
}

impl Drop for Server {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Relaxed);
        for handle in self.threads.drain(..) {
            let _ = handle.join();
        }
    }
}

fn spawn_discovery(state: Arc<SharedState>, stop: Arc<AtomicBool>) -> io::Result<thread::JoinHandle<()>> {
    let socket = UdpSocket::bind((Ipv4Addr::UNSPECIFIED, DISCOVERY_PORT))?;
    socket.set_read_timeout(Some(Duration::from_millis(250)))?;
    Ok(thread::spawn(move || {
        let mut buf = [0u8; 512];
        while !stop.load(Ordering::Relaxed) {
            match socket.recv_from(&mut buf) {
                Ok((n, source)) => {
                    if let Some(reply) = discovery_response(&state, &buf[..n]) {
                        let _ = socket.send_to(reply.as_bytes(), source);
                        log!("phone remote: discovery answer to {source}");
                    }
                }
                Err(e) if matches!(e.kind(), io::ErrorKind::WouldBlock | io::ErrorKind::TimedOut) => {}
                Err(_) => thread::sleep(Duration::from_millis(100)),
            }
        }
    }))
}

#[cfg(test)]
mod tests {
    use super::*;

    const TOKEN: &str = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    const DEVICE: &str = "TEST-PC";

    fn state_with(commands: Arc<Mutex<Vec<Command>>>) -> SharedState {
        SharedState::new(
            "123456".into(),
            TOKEN.into(),
            8765,
            DEVICE.into(),
            Box::new(move |cmd| commands.lock().unwrap().push(cmd)),
        )
    }

    fn state() -> (SharedState, Arc<Mutex<Vec<Command>>>) {
        let commands = Arc::new(Mutex::new(Vec::new()));
        (state_with(commands.clone()), commands)
    }

    fn request(method: &str, path: &str, token: Option<&str>, body: &str) -> Vec<u8> {
        let mut raw = format!("{method} {path} HTTP/1.1\r\nHost: 127.0.0.1\r\n");
        if let Some(token) = token {
            raw.push_str(&format!("X-Pear-Token: {token}\r\n"));
        }
        raw.push_str(&format!("Content-Length: {}\r\n\r\n", body.len()));
        raw.push_str(body);
        raw.into_bytes()
    }

    fn call(state: &SharedState, method: &str, path: &str, token: Option<&str>, body: &str) -> (u16, Value) {
        let res = handle_bytes(state, &request(method, path, token, body));
        let json = serde_json::from_str(&res.body).unwrap_or(Value::Null);
        (res.status, json)
    }

    fn get(state: &SharedState, path: &str, token: Option<&str>) -> (u16, Value) {
        call(state, "GET", path, token, "")
    }

    fn post(state: &SharedState, path: &str, token: Option<&str>, body: &str) -> (u16, Value) {
        call(state, "POST", path, token, body)
    }

    #[test]
    fn info_is_open_and_matches_protocol() {
        let (state, _) = state();
        let (status, body) = get(&state, "/api/info", None);
        assert_eq!(status, 200);
        assert_eq!(body["ok"], true);
        assert_eq!(body["app"], APP_NAME);
        assert_eq!(body["api"], 1);
        assert_eq!(body["version"], env!("CARGO_PKG_VERSION"));
        assert_eq!(body["device"], DEVICE);
        assert_eq!(body["port"], 8765);
        assert_eq!(body["pairing"], true);
        assert!(body.get("token").is_none(), "info must not leak the token");
    }

    #[test]
    fn pairing_checks_the_pin() {
        let (state, _) = state();
        let (status, body) = post(&state, "/api/pair", None, r#"{"pin":"000000","name":"Pixel 9"}"#);
        assert_eq!(status, 401);
        assert_eq!(body["error"], "invalid_pin");

        // Not 6 digits / not a string / malformed body are plain bad requests, not auth failures.
        for bad in ["", "{", r#"{"pin":"12345"}"#, r#"{"pin":123456}"#, r#"{"pin":"12345a"}"#] {
            let (status, body) = post(&state, "/api/pair", None, bad);
            assert_eq!(status, 400, "body {bad:?}");
            assert_eq!(body["error"], "bad_request", "body {bad:?}");
        }

        let (status, body) = post(&state, "/api/pair", None, r#"{"pin":"123456","name":"Pixel 9"}"#);
        assert_eq!(status, 200);
        assert_eq!(body["ok"], true);
        assert_eq!(body["token"], TOKEN);
        assert_eq!(body["device"], DEVICE);
        assert_eq!(body["api"], 1);
        assert_eq!(body["token"].as_str().unwrap().len(), 64);
    }

    #[test]
    fn pairing_locks_out_after_five_wrong_pins() {
        let (state, _) = state();
        let wrong = r#"{"pin":"000000"}"#;
        for attempt in 1..=4 {
            let (status, _) = post(&state, "/api/pair", None, wrong);
            assert_eq!(status, 401, "attempt {attempt}");
        }
        // The fifth failure starts the lockout and is reported as such.
        let (status, body) = post(&state, "/api/pair", None, wrong);
        assert_eq!(status, 429);
        assert_eq!(body["error"], "too_many_attempts");
        assert_eq!(body["retry_after"], 30);
        // Locked out even with the right PIN.
        let (status, body) = post(&state, "/api/pair", None, r#"{"pin":"123456"}"#);
        assert_eq!(status, 429);
        assert!(body["retry_after"].as_u64().unwrap() <= 30);
    }

    #[test]
    fn pairing_resets_the_failure_count() {
        let (state, _) = state();
        let wrong = r#"{"pin":"000000"}"#;
        for _ in 0..4 {
            assert_eq!(post(&state, "/api/pair", None, wrong).0, 401);
        }
        assert_eq!(post(&state, "/api/pair", None, r#"{"pin":"123456"}"#).0, 200);
        // The counter starts over, so one more miss is still an ordinary 401.
        assert_eq!(post(&state, "/api/pair", None, wrong).0, 401);
    }

    #[test]
    fn token_is_required() {
        let (state, _) = state();
        for path in ["/api/state", "/api/command", "/api/ping"] {
            let method = if path == "/api/command" { "POST" } else { "GET" };
            let body = if method == "POST" { r#"{"cmd":"toggle"}"# } else { "" };
            let (status, json) = call(&state, method, path, None, body);
            assert_eq!(status, 401, "{path}");
            assert_eq!(json["error"], "unauthorized", "{path}");
            let (status, _) = call(&state, method, path, Some("deadbeef"), body);
            assert_eq!(status, 401, "{path} with a wrong token");
            let (status, json) = call(&state, method, path, Some(TOKEN), body);
            assert_eq!(status, 200, "{path} with the token");
            assert_eq!(json["ok"], true, "{path}");
        }
    }

    #[test]
    fn state_reports_track_playback_and_volume() {
        let (state, _) = state();
        state.set_track(Track {
            title: "Song".into(),
            artist: "Artist".into(),
            album: "Album".into(),
            art: "https://lh3.googleusercontent.com/art".into(),
            video_id: "song_id".into(),
        });
        state.set_playback(true, 41.0, 210.0);
        state.set_volume(55.4, true);
        let (status, body) = get(&state, "/api/state", Some(TOKEN));
        assert_eq!(status, 200);
        assert_eq!(body["ok"], true);
        assert_eq!(body["hasTrack"], true);
        assert_eq!(body["track"]["title"], "Song");
        assert_eq!(body["track"]["artist"], "Artist");
        assert_eq!(body["track"]["album"], "Album");
        assert_eq!(body["track"]["art"], "https://lh3.googleusercontent.com/art");
        assert_eq!(body["track"]["videoId"], "song_id");
        assert_eq!(body["playing"], true);
        let position = body["position"].as_f64().unwrap();
        assert!((41.0..42.0).contains(&position), "position extrapolated, got {position}");
        assert_eq!(body["duration"], 210.0);
        assert_eq!(body["volume"], 55);
        assert_eq!(body["muted"], true);
        assert_eq!(body["device"], DEVICE);
        assert_eq!(body["version"], env!("CARGO_PKG_VERSION"));
        assert_eq!(body["api"], 1);
    }

    #[test]
    fn state_without_a_track_is_empty_and_position_is_clamped() {
        let (state, _) = state();
        let (_, body) = get(&state, "/api/state", Some(TOKEN));
        assert_eq!(body["hasTrack"], false);
        assert_eq!(body["track"]["title"], "");
        assert_eq!(body["track"]["art"], "");
        assert_eq!(body["position"], 0.0);
        assert_eq!(body["duration"], 0.0);

        // Paused: the reported position is used verbatim.
        state.set_playback(false, 42.5, 0.0);
        let (_, body) = get(&state, "/api/state", Some(TOKEN));
        assert_eq!(body["position"], 42.5);
        assert_eq!(body["duration"], 0.0);

        // Playing past the end: clamped to the duration instead of running away.
        state.set_playback(true, 250.0, 200.0);
        let (_, body) = get(&state, "/api/state", Some(TOKEN));
        assert_eq!(body["position"], 200.0);
    }

    #[test]
    fn commands_are_parsed_and_forwarded() {
        let cases: [(&str, Command); 16] = [
            (r#"{"cmd":"play"}"#, Command::Play),
            (r#"{"cmd":"pause"}"#, Command::Pause),
            (r#"{"cmd":"toggle"}"#, Command::Toggle),
            (r#"{"cmd":"next"}"#, Command::Next),
            (r#"{"cmd":"prev"}"#, Command::Prev),
            (r#"{"cmd":"seek","arg":42.5}"#, Command::Seek(42.5)),
            (r#"{"cmd":"seek","arg":-3}"#, Command::Seek(0.0)),
            (r#"{"cmd":"back"}"#, Command::Back(10.0)),
            (r#"{"cmd":"back","arg":30}"#, Command::Back(30.0)),
            (r#"{"cmd":"forward"}"#, Command::Forward(10.0)),
            (r#"{"cmd":"forward","arg":5}"#, Command::Forward(5.0)),
            (r#"{"cmd":"volume","arg":130}"#, Command::Volume(100)),
            (r#"{"cmd":"volume","arg":-5}"#, Command::Volume(0)),
            (r#"{"cmd":"show"}"#, Command::Show),
            (r#"{"cmd":"play_video","videoId":"dQw4w9WgXcQ"}"#, Command::PlayVideo("dQw4w9WgXcQ".into(), 0.0, true)),
            (r#"{"cmd":"play_video","videoId":"a-b_c","arg":83.5,"play":false}"#, Command::PlayVideo("a-b_c".into(), 83.5, false)),
        ];
        let (state, commands) = state();
        for (body, expected) in cases {
            let (status, json) = post(&state, "/api/command", Some(TOKEN), body);
            assert_eq!(status, 200, "{body}");
            assert_eq!(json["ok"], true, "{body}");
            let expected_name = body.split('"').nth(3).unwrap();
            assert_eq!(json["cmd"], expected_name, "{body}");
            assert_eq!(commands.lock().unwrap().pop(), Some(expected), "{body}");
        }
        assert!(commands.lock().unwrap().is_empty());
    }

    #[test]
    fn mute_toggle_and_absolute() {
        let (state, commands) = state();
        for (body, expected) in [
            (r#"{"cmd":"mute"}"#, Command::Mute(None)),
            (r#"{"cmd":"mute","arg":null}"#, Command::Mute(None)),
            (r#"{"cmd":"mute","arg":1}"#, Command::Mute(Some(true))),
            (r#"{"cmd":"mute","arg":0}"#, Command::Mute(Some(false))),
        ] {
            assert_eq!(post(&state, "/api/command", Some(TOKEN), body).0, 200, "{body}");
            assert_eq!(commands.lock().unwrap().pop(), Some(expected), "{body}");
        }
    }

    #[test]
    fn bad_commands_are_rejected_and_never_forwarded() {
        let (state, commands) = state();
        for body in [
            "",
            "{",
            r#"{}"#,
            r#"{"cmd":"explode"}"#,
            r#"{"cmd":""}"#,
            r#"{"cmd":"seek"}"#,
            r#"{"cmd":"volume"}"#,
            r#"{"cmd":"seek","arg":"ten"}"#,
            r#"{"cmd":"mute","arg":"yes"}"#,
            r#"{"cmd":"play_video"}"#,
            r#"{"cmd":"play_video","videoId":""}"#,
            r#"{"cmd":"play_video","videoId":"x';alert(1)//"}"#,
        ] {
            let (status, json) = post(&state, "/api/command", Some(TOKEN), body);
            assert_eq!(status, 400, "{body}");
            assert_eq!(json["error"], "bad_command", "{body}");
        }
        assert!(commands.lock().unwrap().is_empty(), "rejected commands must not reach the page");
    }

    #[test]
    fn bad_http_requests_get_json_errors() {
        let (state, _) = state();
        let raw = b"nonsense\r\n\r\n".to_vec();
        assert_eq!(handle_bytes(&state, &raw).status, 400);

        // Unknown path and unsupported methods.
        assert_eq!(get(&state, "/api/nope", Some(TOKEN)).0, 404);
        assert_eq!(post(&state, "/api/ping", Some(TOKEN), "").0, 405);
        assert_eq!(get(&state, "/api/command", Some(TOKEN)).0, 405);
        assert_eq!(post(&state, "/api/state", Some(TOKEN), "").0, 405);
        assert_eq!(post(&state, "/api/info", Some(TOKEN), "").0, 405);

        // Body shorter than Content-Length.
        let raw = b"POST /api/pair HTTP/1.1\r\nHost: x\r\nContent-Length: 50\r\n\r\n{\"pin\":\"1\"}";
        assert_eq!(handle_bytes(&state, raw).status, 400);

        // Absurd Content-Length.
        let raw = format!("POST /api/pair HTTP/1.1\r\nHost: x\r\nContent-Length: {}\r\n\r\n", MAX_BODY_BYTES + 1);
        assert_eq!(handle_bytes(&state, raw.as_bytes()).status, 413);

        // Missing Content-Length means an empty body.
        let raw = b"POST /api/pair HTTP/1.1\r\nHost: x\r\n\r\n";
        assert_eq!(handle_bytes(&state, raw).status, 400);

        // Unsupported HTTP version and relative request target.
        assert_eq!(handle_bytes(&state, b"GET /api/info HTTP/2.0\r\n\r\n").status, 400);
        assert_eq!(handle_bytes(&state, b"GET api/info HTTP/1.1\r\n\r\n").status, 400);
    }

    /// Wi-Fi can deliver a request in pieces: the server must wait for the rest.
    #[test]
    fn a_request_split_across_packets_is_accepted() {
        let (state, commands) = state();
        let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).unwrap();
        listener.set_nonblocking(true).unwrap(); // as in Server::start
        let mut client = TcpStream::connect(listener.local_addr().unwrap()).unwrap();
        let stream = loop {
            match listener.accept() {
                Ok((stream, _)) => break stream,
                Err(e) if e.kind() == io::ErrorKind::WouldBlock => thread::sleep(Duration::from_millis(5)),
                Err(e) => panic!("{e}"),
            }
        };
        let server = thread::spawn(move || serve_connection(stream, Arc::new(state)));

        let raw = request("POST", "/api/command", Some(TOKEN), r#"{"cmd":"next"}"#);
        let (head, body) = raw.split_at(find_headers_end(&raw).unwrap() + 4);
        for part in [head, body] {
            thread::sleep(Duration::from_millis(100));
            client.write_all(part).unwrap();
        }
        let mut reply = String::new();
        client.read_to_string(&mut reply).unwrap();
        server.join().unwrap();
        assert!(reply.starts_with("HTTP/1.1 200"), "{reply}");
        assert_eq!(commands.lock().unwrap().pop(), Some(Command::Next));
    }

    #[test]
    fn discovery_answers_only_the_v1_payload() {
        let (state, _) = state();
        let payload = discovery_response(&state, DISCOVERY_REQUEST).expect("v1 payload answered");
        let json: Value = serde_json::from_str(&payload).unwrap();
        assert_eq!(json["app"], APP_NAME);
        assert_eq!(json["api"], 1);
        assert_eq!(json["version"], env!("CARGO_PKG_VERSION"));
        assert_eq!(json["device"], DEVICE);
        assert_eq!(json["port"], 8765);
        assert_eq!(json["pairing"], true);
        assert!(json.get("ok").is_none());
        assert!(discovery_response(&state, b"PEARLITE_DISCOVER/2").is_none());
        assert!(discovery_response(&state, b"PEARLITE_DISCOVER/1\n").is_none());
        assert!(discovery_response(&state, b"").is_none());
    }

    #[test]
    fn device_name_is_never_empty() {
        assert!(!device_name().trim().is_empty());
    }

    #[test]
    fn token_comparison() {
        assert!(token_eq(TOKEN, TOKEN));
        assert!(!token_eq(TOKEN, "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcde"));
        assert!(!token_eq(TOKEN, &TOKEN.to_uppercase()));
        assert!(!token_eq("", TOKEN));
    }
}
