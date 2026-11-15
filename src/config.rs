use serde::{Deserialize, Serialize};
use std::collections::hash_map::RandomState;
use std::hash::{BuildHasher, Hasher};
use std::path::PathBuf;

pub const HOME_URL: &str = "https://music.youtube.com/";
/// LAN phone remote defaults (see `remote.rs` and `docs/phone-remote.md`).
pub const DEFAULT_REMOTE_PORT: u16 = 8765;

/// Persistent settings, stored as JSON in `%APPDATA%\PearLite\config.json`.
/// Unknown/missing keys fall back to defaults so the file can be hand-edited safely.
#[derive(Serialize, Deserialize, Clone, Debug)]
#[serde(default)]
pub struct Config {
    /// Hide to the tray instead of quitting when the window is closed.
    pub close_to_tray: bool,
    /// Strip ads from player responses and skip any that slip through.
    pub ad_block: bool,
    /// Show "Listening to ..." in Discord.
    pub discord_rpc: bool,
    pub discord_client_id: String,
    /// Reopen the last visited YouTube Music page on start.
    pub resume_last_url: bool,
    pub last_url: Option<String>,
    /// Ask WebView2 to trim memory while the window is hidden or minimized.
    pub low_memory_when_hidden: bool,
    /// GPU rendering and video decoding. Off by default: in testing that halved memory
    /// (~580 -> ~255 MB committed while playing) at similar CPU use.
    pub hardware_acceleration: bool,
    /// Extra Chromium switches appended verbatim, e.g. "--disable-gpu-vsync".
    pub extra_browser_args: String,
    pub devtools: bool,
    pub window: WindowState,
    /// Where the mini player was last left (physical pixels); `None` = next to the tray icon.
    pub mini_position: Option<(i32, i32)>,
    /// Run the LAN phone remote server (HTTP + UDP discovery) at launch.
    pub remote_enabled: bool,
    /// HTTP port for the phone remote; applies on restart.
    pub remote_port: u16,
    /// 6-digit PIN the phone asks for when pairing. Generated on first run.
    pub remote_pin: String,
    /// 64 lowercase hex chars handed out by `/api/pair`. Generated on first run.
    pub remote_token: String,
}

#[derive(Serialize, Deserialize, Clone, Debug)]
#[serde(default)]
pub struct WindowState {
    pub x: Option<i32>,
    pub y: Option<i32>,
    pub width: u32,
    pub height: u32,
    pub maximized: bool,
}

impl Default for WindowState {
    fn default() -> Self {
        Self { x: None, y: None, width: 1100, height: 760, maximized: false }
    }
}

impl Default for Config {
    fn default() -> Self {
        Self {
            close_to_tray: true,
            ad_block: true,
            discord_rpc: false,
            // Application registered by the pear-desktop team (shows as "YouTube Music").
            discord_client_id: "1177081335727267940".into(),
            resume_last_url: true,
            last_url: None,
            low_memory_when_hidden: true,
            hardware_acceleration: false,
            extra_browser_args: String::new(),
            devtools: false,
            window: WindowState::default(),
            mini_position: None,
            remote_enabled: true,
            remote_port: DEFAULT_REMOTE_PORT,
            // Generated and persisted by `ensure_remote_credentials` on first run.
            remote_pin: String::new(),
            remote_token: String::new(),
        }
    }
}

/// `%APPDATA%\PearLite` — settings and optional user `custom.css` / `custom.js`.
pub fn config_dir() -> PathBuf {
    let base = std::env::var_os("APPDATA").map(PathBuf::from).unwrap_or_else(|| ".".into());
    base.join("PearLite")
}

/// `%LOCALAPPDATA%\PearLite` — WebView2 profile (cookies, cache, login).
pub fn data_dir() -> PathBuf {
    let base = std::env::var_os("LOCALAPPDATA").map(PathBuf::from).unwrap_or_else(config_dir);
    base.join("PearLite")
}

fn config_path() -> PathBuf {
    config_dir().join("config.json")
}

impl Config {
    pub fn load() -> Self {
        let path = config_path();
        let Ok(text) = std::fs::read_to_string(&path) else { return Self::default() };
        // Notepad and PowerShell like to save UTF-8 with a BOM, which serde_json rejects.
        match serde_json::from_str(text.trim_start_matches('\u{feff}')) {
            Ok(cfg) => cfg,
            Err(_) => {
                // Keep a hand-edited file with a typo instead of overwriting it on exit.
                let _ = std::fs::rename(&path, config_dir().join("config.invalid.json"));
                Self::default()
            }
        }
    }

    pub fn save(&self) {
        let dir = config_dir();
        let _ = std::fs::create_dir_all(&dir);
        if let Ok(json) = serde_json::to_string_pretty(self) {
            // Write-then-rename so a crash mid-write never leaves a truncated config.
            let tmp = dir.join("config.json.tmp");
            if std::fs::write(&tmp, json).is_ok() {
                let _ = std::fs::rename(&tmp, config_path());
            }
        }
    }

    /// URL to open at startup. A last `/watch` page is not restored: with autoplay allowed
    /// it would start blasting music on login.
    pub fn start_url(&self) -> String {
        match &self.last_url {
            Some(u) if self.resume_last_url && crate::win::is_ytm_url(u) && !u.contains("/watch") => u.clone(),
            _ => HOME_URL.into(),
        }
    }

    /// Fills in the phone-remote PIN/token on first run and repairs missing or invalid ones
    /// (a hand-edited config, an older app version). Returns true when the config changed and
    /// should be saved once.
    pub fn ensure_remote_credentials(&mut self) -> bool {
        let mut changed = false;
        if self.remote_port == 0 {
            self.remote_port = DEFAULT_REMOTE_PORT;
            changed = true;
        }
        if !valid_pin(&self.remote_pin) {
            self.remote_pin = random_pin();
            changed = true;
        }
        if !valid_token(&self.remote_token) {
            self.remote_token = random_hex(32);
            changed = true;
        }
        changed
    }
}

/// The pairing PIN is exactly six ASCII digits.
pub fn valid_pin(pin: &str) -> bool {
    pin.len() == 6 && pin.bytes().all(|b| b.is_ascii_digit())
}

/// Tokens are exactly 64 lowercase hex characters (32 random bytes).
pub fn valid_token(token: &str) -> bool {
    token.len() == 64 && token.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

fn random_pin() -> String {
    // 4 random bytes form a u32; reducing mod 10^6 is uniform enough for a 20-bit PIN.
    let value = u32::from_str_radix(&random_hex(4), 16).unwrap_or(0) % 1_000_000;
    format!("{value:06}")
}

/// `bytes` cryptographically-seeded random bytes as lowercase hex. The seed material comes
/// from the OS randomness std uses to key hash maps (`RandomState`), so no extra crate and no
/// Win32 crypto API is needed.
fn random_hex(bytes: usize) -> String {
    let mut out = String::with_capacity(bytes * 2);
    let mut counter: u64 = 0;
    while out.len() < bytes * 2 {
        counter = counter.wrapping_add(1);
        let mut hasher = RandomState::new().build_hasher();
        hasher.write_u64(counter);
        hasher.write_u64(std::process::id().into());
        let nanos = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        hasher.write_u128(nanos);
        out.push_str(&format!("{:016x}", hasher.finish()));
    }
    out.truncate(bytes * 2);
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pin_and_token_shapes() {
        assert!(valid_pin("123456"));
        assert!(valid_pin("000000"));
        assert!(!valid_pin("12345"));
        assert!(!valid_pin("1234567"));
        assert!(!valid_pin("12345a"));
        assert!(!valid_pin(""));
        assert!(valid_token(&"a".repeat(64)));
        assert!(valid_token(&"0123456789abcdef".repeat(4)));
        assert!(!valid_token(&"a".repeat(63)));
        assert!(!valid_token(&"A".repeat(64)));
        assert!(!valid_token(&"g".repeat(64)));
    }

    #[test]
    fn first_run_credentials_are_generated_once() {
        let mut cfg = Config::default();
        assert!(cfg.ensure_remote_credentials());
        assert!(valid_pin(&cfg.remote_pin));
        assert!(valid_token(&cfg.remote_token));
        let (pin, token) = (cfg.remote_pin.clone(), cfg.remote_token.clone());
        // Second pass is a no-op: the token survives restarts.
        assert!(!cfg.ensure_remote_credentials());
        assert_eq!((cfg.remote_pin, cfg.remote_token), (pin, token));
    }

    #[test]
    fn invalid_credentials_are_repaired() {
        let mut cfg = Config::default();
        cfg.remote_port = 0;
        cfg.remote_pin = "12".into();
        cfg.remote_token = "not-a-token".into();
        assert!(cfg.ensure_remote_credentials());
        assert_eq!(cfg.remote_port, DEFAULT_REMOTE_PORT);
        assert!(valid_pin(&cfg.remote_pin));
        assert!(valid_token(&cfg.remote_token));
    }

    #[test]
    fn random_values_do_not_repeat() {
        assert_ne!(random_pin(), random_pin());
        assert_ne!(random_hex(32), random_hex(32));
    }
}
