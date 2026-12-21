//! LAN phone remote: a tiny HTTP/1.1 + UDP-discovery server that lets the Pear Lite
//! Remote Android app see what is playing and control it. The wire format is fixed by
//! `docs/phone-remote.md` (protocol v2). Apart from pairing, everything is encrypted: see
//! `secure.rs`.
//!
//! The server runs on its own threads and never touches the WebView: page state flows in
//! through [`SharedState`] setters (called on the UI thread) and commands go out through the
//! sink installed by `main.rs`, which posts them to the tao event loop.

use crate::media::{Site, Track};
use crate::secure::{hex, unhex, PairError, Phone, Vault};
use serde_json::{json, Value};
use std::io::{self, Read, Write};
use std::net::{Ipv4Addr, TcpListener, TcpStream, UdpSocket};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::thread;
use std::time::{Duration, Instant};

/// Protocol version advertised in every response and in the discovery datagram.
pub const API: u32 = 2;
pub const APP_NAME: &str = "Pear Lite";
/// Discovery is a fixed port, unlike the HTTP port.
pub const DISCOVERY_PORT: u16 = 8766;
pub const DISCOVERY_REQUEST: &[u8] = b"PEARLITE_DISCOVER/2";

const MAX_HEADER_BYTES: usize = 16 * 1024;
const MAX_BODY_BYTES: usize = 64 * 1024;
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
    /// Open a song or video, resume it at the given second, and play it if `bool` is true.
    PlayVideo(Site, String, f64, bool),
}

type Sink = Box<dyn Fn(Command) + Send + Sync + 'static>;
type OnPaired = Box<dyn Fn(Phone) + Send + Sync + 'static>;

/// Everything the HTTP threads need: identity, credentials and the latest playback state.
pub struct SharedState {
    inner: Mutex<Inner>,
    vault: Mutex<Vault>,
    port: u16,
    device: String,
    sink: Sink,
    on_paired: OnPaired,
}

struct Inner {
    track: Track,
    playing: bool,
    position: f64,
    position_at: Instant,
    duration: f64,
    volume: u8,
    muted: bool,
}

impl SharedState {
    pub fn new(vault: Vault, port: u16, device: String, sink: Sink, on_paired: OnPaired) -> Self {
        Self {
            inner: Mutex::new(Inner {
                track: Track::default(),
                playing: false,
                position: 0.0,
                position_at: Instant::now(),
                duration: 0.0,
                volume: 100,
                muted: false,
            }),
            vault: Mutex::new(vault),
            port,
            device,
            sink,
            on_paired,
        }
    }

    fn vault(&self) -> MutexGuard<'_, Vault> {
        self.vault.lock().unwrap_or_else(|e| e.into_inner())
    }

    /// Accepts one new phone and returns the PIN to show.
    pub fn open_pairing(&self) -> String {
        self.vault().open_pairing()
    }

    pub fn phones(&self) -> Vec<Phone> {
        self.vault().phones()
    }

    pub fn forget_phones(&self) {
        self.vault().forget_phones();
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
                "site": i.track.site,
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

    /// What anyone on the network may know: enough to find this PC and start pairing.
    fn info_json(&self) -> Value {
        let vault = self.vault();
        json!({
            "ok": true,
            "app": APP_NAME,
            "api": API,
            "version": env!("CARGO_PKG_VERSION"),
            "device": self.device,
            "id": vault.pc_id,
            "boot": vault.boot,
            "port": self.port,
        })
    }

    fn handle(&self, req: &Request) -> Response {
        let method = match req.path.as_str() {
            "/api/info" => "GET",
            "/api/pair/start" | "/api/pair/finish" | "/api/secure" => "POST",
            _ => return Response::json(404, json!({ "ok": false, "error": "not_found" })),
        };
        if req.method != method {
            return Response::method_not_allowed();
        }
        match req.path.as_str() {
            "/api/info" => Response::json(200, self.info_json()),
            "/api/pair/start" => self.pair_start(&req.body),
            "/api/pair/finish" => self.pair_finish(&req.body),
            _ => self.handle_secure(&req.body),
        }
    }

    fn pair_start(&self, body: &[u8]) -> Response {
        #[derive(serde::Deserialize)]
        struct Start {
            pa: String,
            #[serde(default)]
            name: String,
        }
        let Ok(start) = serde_json::from_slice::<Start>(body) else { return Response::bad_request() };
        let Some(pa) = unhex(&start.pa) else { return Response::bad_request() };
        match self.vault().pair_start(&start.name, &pa) {
            Ok((session, pb)) => Response::json(200, json!({ "ok": true, "session": session, "pb": hex(&pb) })),
            Err(e) => pair_error(e),
        }
    }

    fn pair_finish(&self, body: &[u8]) -> Response {
        #[derive(serde::Deserialize)]
        struct Finish {
            session: String,
            proof: String,
        }
        let Ok(finish) = serde_json::from_slice::<Finish>(body) else { return Response::bad_request() };
        let Some(proof) = unhex(&finish.proof) else { return Response::bad_request() };
        let result = self.vault().pair_finish(&finish.session, &proof);
        match result {
            Ok((phone, answer)) => {
                let reply = json!({ "ok": true, "proof": hex(&answer), "phone": phone.id });
                (self.on_paired)(phone);
                Response::json(200, reply)
            }
            Err(e) => pair_error(e),
        }
    }

    /// The envelope around every request of a paired phone. The reply is encrypted too; only a
    /// request that can't be opened gets a plain error.
    fn handle_secure(&self, body: &[u8]) -> Response {
        #[derive(serde::Deserialize)]
        struct Envelope {
            phone: String,
            n: u64,
            data: String,
        }
        let Ok(envelope) = serde_json::from_slice::<Envelope>(body) else { return Response::bad_request() };
        let Some(data) = unhex(&envelope.data) else { return Response::bad_request() };
        let (opened, boot) = {
            let mut vault = self.vault();
            (vault.open(&envelope.phone, envelope.n, &data), vault.boot.clone())
        };
        let Some(plain) = opened else {
            // `boot` lets a phone notice that Pear Lite was restarted and try again.
            return Response::json(401, json!({ "ok": false, "error": "unauthorized", "boot": boot }));
        };
        let reply = self.handle_opened(&plain);
        let inner = format!("{{\"status\":{},\"body\":{}}}", reply.status, reply.body);
        match self.vault().seal(&envelope.phone, envelope.n, inner.as_bytes()) {
            Some(sealed) => Response::json(200, json!({ "ok": true, "data": hex(&sealed) })),
            None => Response::json(401, json!({ "ok": false, "error": "unauthorized", "boot": boot })),
        }
    }

    /// A decrypted request: `{"get":"state"}`, `{"get":"ping"}` or a command.
    fn handle_opened(&self, plain: &[u8]) -> Response {
        let get = serde_json::from_slice::<Value>(plain).ok().and_then(|v| v["get"].as_str().map(str::to_owned));
        match get.as_deref() {
            Some("state") => Response::json(200, self.state_json()),
            Some("ping") => Response::json(200, json!({ "ok": true })),
            Some(_) => Response::json(404, json!({ "ok": false, "error": "not_found" })),
            None => self.handle_command(plain),
        }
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
            #[serde(default)]
            site: Site,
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
                Command::PlayVideo(req.site, id, arg.unwrap_or(0.0).clamp(0.0, MAX_SEEK), req.play.unwrap_or(true))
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

fn pair_error(error: PairError) -> Response {
    let (status, code) = match error {
        PairError::Closed => (403, "pairing_closed"),
        PairError::WrongPin => (401, "invalid_pin"),
        PairError::Bad => (400, "bad_request"),
    };
    Response::json(status, json!({ "ok": false, "error": code }))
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

// ------------------------------------------------------------------ HTTP plumbing

struct Request {
    method: String,
    /// Path only: the query string (if any) is dropped.
    path: String,
    body: Vec<u8>,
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
            403 => "Forbidden",
            404 => "Not Found",
            405 => "Method Not Allowed",
            413 => "Payload Too Large",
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
    Ok(Request { method, path, body: body[..length].to_vec() })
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

/// Answers a discovery datagram. `None` for anything that isn't the exact request.
fn discovery_response(state: &SharedState, payload: &[u8]) -> Option<String> {
    (payload == DISCOVERY_REQUEST).then(|| state.info_json().to_string())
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

    use crate::secure::phone;
    use std::sync::atomic::AtomicU64;

    const DEVICE: &str = "TEST-PC";

    fn state() -> (SharedState, Arc<Mutex<Vec<Command>>>) {
        let commands = Arc::new(Mutex::new(Vec::new()));
        let sink = commands.clone();
        let state = SharedState::new(
            Vault::new("pc".into(), Vec::new()),
            8765,
            DEVICE.into(),
            Box::new(move |cmd| sink.lock().unwrap().push(cmd)),
            Box::new(|_| {}),
        );
        (state, commands)
    }

    fn request(method: &str, path: &str, body: &str) -> Vec<u8> {
        format!("{method} {path} HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: {}\r\n\r\n{body}", body.len()).into_bytes()
    }

    fn call(state: &SharedState, method: &str, path: &str, body: &str) -> (u16, Value) {
        let res = handle_bytes(state, &request(method, path, body));
        (res.status, serde_json::from_str(&res.body).unwrap_or(Value::Null))
    }

    /// Pairs the way a phone does, over the public endpoints.
    fn pair_with(state: &SharedState, pin: &str) -> Result<phone::Client, (u16, Value)> {
        let (_, info) = call(state, "GET", "/api/info", "");
        let attempt = phone::begin(pin, info["id"].as_str().unwrap());
        let (status, started) =
            call(state, "POST", "/api/pair/start", &json!({ "name": "Pixel 9", "pa": hex(&attempt.pa) }).to_string());
        if status != 200 {
            return Err((status, started));
        }
        let (proof, expected, key) = attempt.finish(&unhex(started["pb"].as_str().unwrap()).unwrap());
        let (status, done) = call(
            state,
            "POST",
            "/api/pair/finish",
            &json!({ "session": started["session"], "proof": hex(&proof) }).to_string(),
        );
        if status != 200 {
            return Err((status, done));
        }
        assert_eq!(done["proof"], hex(&expected));
        Ok(phone::Client { id: done["phone"].as_str().unwrap().into(), key, boot: info["boot"].as_str().unwrap().into() })
    }

    fn pair(state: &SharedState) -> phone::Client {
        let pin = state.open_pairing();
        pair_with(state, &pin).unwrap()
    }

    fn envelope(client: &phone::Client, n: u64, plain: &str) -> String {
        json!({ "phone": client.id, "n": n, "data": hex(&client.seal(n, plain)) }).to_string()
    }

    /// Sends an encrypted request and opens the reply.
    fn secure(state: &SharedState, client: &phone::Client, plain: &str) -> (u16, Value) {
        static COUNTER: AtomicU64 = AtomicU64::new(1);
        let n = COUNTER.fetch_add(1, Ordering::Relaxed);
        let (status, reply) = call(state, "POST", "/api/secure", &envelope(client, n, plain));
        assert_eq!(status, 200, "{reply}");
        let opened = client.open(n, &unhex(reply["data"].as_str().unwrap()).unwrap()).unwrap();
        let inner: Value = serde_json::from_slice(&opened).unwrap();
        (inner["status"].as_u64().unwrap() as u16, inner["body"].clone())
    }

    #[test]
    fn info_is_open_and_matches_protocol() {
        let (state, _) = state();
        let client = pair(&state);
        let (status, body) = call(&state, "GET", "/api/info", "");
        assert_eq!(status, 200);
        assert_eq!(body["app"], APP_NAME);
        assert_eq!(body["api"], 2);
        assert_eq!(body["version"], env!("CARGO_PKG_VERSION"));
        assert_eq!(body["device"], DEVICE);
        assert_eq!(body["id"], "pc");
        assert_eq!(body["port"], 8765);
        assert!(!body.to_string().contains(&client.key), "info must not leak keys");
    }

    #[test]
    fn pairing_is_only_open_while_a_pin_is_shown() {
        let (state, _) = state();
        let (status, body) = pair_with(&state, "000000").err().unwrap();
        assert_eq!((status, body["error"].as_str()), (403, Some("pairing_closed")));
        let pin = state.open_pairing();
        let wrong = if pin == "000000" { "000001" } else { "000000" };
        let (status, body) = pair_with(&state, wrong).err().unwrap();
        assert_eq!((status, body["error"].as_str()), (401, Some("invalid_pin")));
        assert!(pair_with(&state, &pin).is_ok());
        assert_eq!(pair_with(&state, &pin).err().unwrap().0, 403, "a PIN works once");
        assert_eq!(state.phones().len(), 1);
        for bad in ["", "{", r#"{"pa":5}"#, r#"{"pa":"xyz"}"#, r#"{"pa":"é"}"#] {
            state.open_pairing();
            assert_eq!(call(&state, "POST", "/api/pair/start", bad).0, 400, "{bad:?}");
        }
    }

    #[test]
    fn only_paired_phones_get_in() {
        let (state, commands) = state();
        let client = pair(&state);
        assert_eq!(secure(&state, &client, r#"{"get":"ping"}"#), (200, json!({ "ok": true })));
        assert_eq!(secure(&state, &client, r#"{"get":"secrets"}"#).0, 404);

        let next = envelope(&client, 5_000_000, r#"{"cmd":"next"}"#);
        assert_eq!(call(&state, "POST", "/api/secure", &next).0, 200);
        let (status, body) = call(&state, "POST", "/api/secure", &next);
        assert_eq!(status, 401, "a recorded request must not work again");
        assert_eq!(body["boot"], client.boot);
        assert_eq!(commands.lock().unwrap().len(), 1);

        let stranger = phone::Client { id: client.id.clone(), key: "00".repeat(32), boot: client.boot.clone() };
        assert_eq!(call(&state, "POST", "/api/secure", &envelope(&stranger, 6_000_000, r#"{"cmd":"next"}"#)).0, 401);
        for bad in ["", "{}", r#"{"phone":"x","n":1,"data":"zz"}"#, r#"{"phone":"x","n":-1,"data":""}"#] {
            assert_eq!(call(&state, "POST", "/api/secure", bad).0, 400, "{bad:?}");
        }
        state.forget_phones();
        assert_eq!(call(&state, "POST", "/api/secure", &envelope(&client, 7_000_000, r#"{"cmd":"next"}"#)).0, 401);
        assert_eq!(commands.lock().unwrap().len(), 1);
    }

    #[test]
    fn the_old_unencrypted_api_is_gone() {
        let (state, _) = state();
        for (method, path) in [("POST", "/api/pair"), ("GET", "/api/state"), ("POST", "/api/command"), ("GET", "/api/ping")] {
            assert_eq!(call(&state, method, path, "{}").0, 404, "{path}");
        }
    }

    #[test]
    fn state_reports_track_playback_and_volume() {
        let (state, _) = state();
        let client = pair(&state);
        state.set_track(Track {
            title: "Song".into(),
            artist: "Artist".into(),
            album: "Album".into(),
            art: "https://lh3.googleusercontent.com/art".into(),
            video_id: "song_id".into(),
            site: Site::Youtube,
        });
        state.set_playback(true, 41.0, 210.0);
        state.set_volume(55.4, true);
        let (status, body) = secure(&state, &client, r#"{"get":"state"}"#);
        assert_eq!(status, 200);
        assert_eq!(body["ok"], true);
        assert_eq!(body["hasTrack"], true);
        assert_eq!(body["track"]["title"], "Song");
        assert_eq!(body["track"]["artist"], "Artist");
        assert_eq!(body["track"]["album"], "Album");
        assert_eq!(body["track"]["art"], "https://lh3.googleusercontent.com/art");
        assert_eq!(body["track"]["videoId"], "song_id");
        assert_eq!(body["track"]["site"], "youtube");
        assert_eq!(body["playing"], true);
        let position = body["position"].as_f64().unwrap();
        assert!((41.0..42.0).contains(&position), "position extrapolated, got {position}");
        assert_eq!(body["duration"], 210.0);
        assert_eq!(body["volume"], 55);
        assert_eq!(body["muted"], true);
        assert_eq!(body["device"], DEVICE);
        assert_eq!(body["version"], env!("CARGO_PKG_VERSION"));
        assert_eq!(body["api"], 2);
    }

    #[test]
    fn state_without_a_track_is_empty_and_position_is_clamped() {
        let (state, _) = state();
        let client = pair(&state);
        let (_, body) = secure(&state, &client, r#"{"get":"state"}"#);
        assert_eq!(body["hasTrack"], false);
        assert_eq!(body["track"]["title"], "");
        assert_eq!(body["track"]["art"], "");
        assert_eq!(body["position"], 0.0);
        assert_eq!(body["duration"], 0.0);

        // Paused: the reported position is used verbatim.
        state.set_playback(false, 42.5, 0.0);
        let (_, body) = secure(&state, &client, r#"{"get":"state"}"#);
        assert_eq!(body["position"], 42.5);
        assert_eq!(body["duration"], 0.0);

        // Playing past the end: clamped to the duration instead of running away.
        state.set_playback(true, 250.0, 200.0);
        let (_, body) = secure(&state, &client, r#"{"get":"state"}"#);
        assert_eq!(body["position"], 200.0);
    }

    #[test]
    fn commands_are_parsed_and_forwarded() {
        let cases: [(&str, Command); 17] = [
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
            (r#"{"cmd":"play_video","videoId":"dQw4w9WgXcQ"}"#, Command::PlayVideo(Site::Music, "dQw4w9WgXcQ".into(), 0.0, true)),
            (r#"{"cmd":"play_video","videoId":"abc","site":"youtube"}"#, Command::PlayVideo(Site::Youtube, "abc".into(), 0.0, true)),
            (r#"{"cmd":"play_video","videoId":"a-b_c","arg":83.5,"play":false}"#, Command::PlayVideo(Site::Music, "a-b_c".into(), 83.5, false)),
        ];
        let (state, commands) = state();
        let client = pair(&state);
        for (body, expected) in cases {
            let (status, json) = secure(&state, &client, body);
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
        let client = pair(&state);
        for (body, expected) in [
            (r#"{"cmd":"mute"}"#, Command::Mute(None)),
            (r#"{"cmd":"mute","arg":null}"#, Command::Mute(None)),
            (r#"{"cmd":"mute","arg":1}"#, Command::Mute(Some(true))),
            (r#"{"cmd":"mute","arg":0}"#, Command::Mute(Some(false))),
        ] {
            assert_eq!(secure(&state, &client, body).0, 200, "{body}");
            assert_eq!(commands.lock().unwrap().pop(), Some(expected), "{body}");
        }
    }

    #[test]
    fn bad_commands_are_rejected_and_never_forwarded() {
        let (state, commands) = state();
        let client = pair(&state);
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
            r#"{"cmd":"play_video","videoId":"abc","site":"evil.com"}"#,
            r#"{"cmd":"play_video","videoId":"x';alert(1)//"}"#,
        ] {
            let (status, json) = secure(&state, &client, body);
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
        assert_eq!(call(&state, "GET", "/api/nope", "").0, 404);
        assert_eq!(call(&state, "GET", "/api/secure", "").0, 405);
        assert_eq!(call(&state, "GET", "/api/pair/start", "").0, 405);
        assert_eq!(call(&state, "POST", "/api/info", "").0, 405);

        // Body shorter than Content-Length.
        let raw = b"POST /api/pair/start HTTP/1.1\r\nHost: x\r\nContent-Length: 50\r\n\r\n{\"pin\":\"1\"}";
        assert_eq!(handle_bytes(&state, raw).status, 400);

        // Absurd Content-Length.
        let raw = format!("POST /api/pair/start HTTP/1.1\r\nHost: x\r\nContent-Length: {}\r\n\r\n", MAX_BODY_BYTES + 1);
        assert_eq!(handle_bytes(&state, raw.as_bytes()).status, 413);

        // Missing Content-Length means an empty body.
        let raw = b"POST /api/pair/start HTTP/1.1\r\nHost: x\r\n\r\n";
        assert_eq!(handle_bytes(&state, raw).status, 400);

        // Unsupported HTTP version and relative request target.
        assert_eq!(handle_bytes(&state, b"GET /api/info HTTP/2.0\r\n\r\n").status, 400);
        assert_eq!(handle_bytes(&state, b"GET api/info HTTP/1.1\r\n\r\n").status, 400);
    }

    /// Wi-Fi can deliver a request in pieces: the server must wait for the rest.
    #[test]
    fn a_request_split_across_packets_is_accepted() {
        let (state, commands) = state();
        let client = pair(&state);
        let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).unwrap();
        listener.set_nonblocking(true).unwrap(); // as in Server::start
        let mut connection = TcpStream::connect(listener.local_addr().unwrap()).unwrap();
        let stream = loop {
            match listener.accept() {
                Ok((stream, _)) => break stream,
                Err(e) if e.kind() == io::ErrorKind::WouldBlock => thread::sleep(Duration::from_millis(5)),
                Err(e) => panic!("{e}"),
            }
        };
        let server = thread::spawn(move || serve_connection(stream, Arc::new(state)));

        let raw = request("POST", "/api/secure", &envelope(&client, 1, r#"{"cmd":"next"}"#));
        let (head, body) = raw.split_at(find_headers_end(&raw).unwrap() + 4);
        for part in [head, body] {
            thread::sleep(Duration::from_millis(100));
            connection.write_all(part).unwrap();
        }
        let mut reply = String::new();
        connection.read_to_string(&mut reply).unwrap();
        server.join().unwrap();
        assert!(reply.starts_with("HTTP/1.1 200"), "{reply}");
        assert_eq!(commands.lock().unwrap().pop(), Some(Command::Next));
    }

    #[test]
    fn discovery_answers_only_its_own_payload() {
        let (state, _) = state();
        let payload = discovery_response(&state, DISCOVERY_REQUEST).expect("answered");
        let json: Value = serde_json::from_str(&payload).unwrap();
        assert_eq!(json["app"], APP_NAME);
        assert_eq!(json["api"], 2);
        assert_eq!(json["version"], env!("CARGO_PKG_VERSION"));
        assert_eq!(json["device"], DEVICE);
        assert_eq!(json["port"], 8765);
        assert_eq!(json["id"], "pc");
        assert!(discovery_response(&state, b"PEARLITE_DISCOVER/1").is_none());
        assert!(discovery_response(&state, b"PEARLITE_DISCOVER/2\n").is_none());
        assert!(discovery_response(&state, b"").is_none());
    }

    #[test]
    fn device_name_is_never_empty() {
        assert!(!device_name().trim().is_empty());
    }

    /// A real server for testing phone code against: `cargo test -- --ignored interop_server`.
    /// PINs are printed; it stops after 60 seconds.
    #[test]
    #[ignore]
    fn interop_server() {
        let port = 18765;
        let state = Arc::new(SharedState::new(
            Vault::new("ab".repeat(16), Vec::new()),
            port,
            DEVICE.into(),
            Box::new(|cmd| println!("command {cmd:?}")),
            Box::new(|phone| println!("paired {}", phone.name)),
        ));
        let _server = Server::start(state.clone()).unwrap();
        for _ in 0..30 {
            println!("pin {}", state.open_pairing());
            thread::sleep(Duration::from_secs(2));
        }
    }
}
