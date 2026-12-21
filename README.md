# Pear Lite

A small, native YouTube Music player for Windows, written in Rust, with an Android companion app that
controls it over Wi-Fi and moves songs between phone and PC.
It's a lean port of [pear-desktop](https://github.com/pear-devs/pear-desktop) (the "YouTube Music" desktop app).

Instead of bundling its own Chromium and Node.js the way Electron does, Pear Lite is a single
**~1.4 MB exe** that drives the **Microsoft Edge WebView2 runtime** already built into Windows 10/11.

> Unofficial. Not affiliated with Google, YouTube or the pear-devs team.

**Contents:** [Install](#install) · [Features](#what-it-does) · [Phone app](#phone-app-android) ·
[Resource usage](#resource-usage) · [Settings](#settings) · [Build](#build-from-source) ·
[Contributing](#contributing) · [Licenses](#credits-and-licenses)

## Install

You need Windows 10 or 11 with the WebView2 runtime (Windows 11 includes it).

1. Download `PearLite.exe` from the [latest release](https://github.com/larquiergael-lab/PearLite/releases/latest).
   The release notes show its SHA-256 checksum, so you can check the download with
   `Get-FileHash .\PearLite.exe -Algorithm SHA256`. Put it anywhere, for example `%LOCALAPPDATA%\Programs\PearLite\`.
   To build it yourself instead, see [Build from source](#build-from-source).
2. Run it. Optionally pin it to the taskbar, or tick **Start with Windows** in the tray menu.

There's no installer. Settings live in `%APPDATA%\PearLite`, and the browser
profile (login, cookies, cache) lives in `%LOCALAPPDATA%\PearLite`. To uninstall, untick **Start with Windows** if you
turned it on, quit the app, then delete the exe and those two folders.

## What it does

| Feature | Notes |
|---|---|
| YouTube Music in a native window | Dark title bar; size, position and last page remembered |
| Stays signed in | Persistent WebView2 profile |
| Mini player | Left-click the tray icon (also inside "Show hidden icons") for a small always-on-top player: artwork, title, artist, a seekable progress bar, and previous / back 10 s / play-pause / forward 10 s / next. Keys: Space, ←/→. Drag it anywhere; it reopens where you left it. It stays until you press its ⌄ button. The ⤢ button or the artwork opens the full window |
| System tray | Right-click menu: now playing, play/pause, next, previous, show/hide window, settings |
| Close to tray | On by default (tray menu toggle) |
| Media keys + Windows media flyout | Shows title, artist and artwork, with working play/pause/next/previous/seek (Windows SMTC) |
| Ad blocking | Ad hosts blocked at the network level, ad payloads stripped from player responses, and a skip/fast-forward fallback |
| Low-memory mode when hidden | Rendering stops and WebView2 trims memory while the window is minimized or in the tray. Audio keeps playing |
| Discord Rich Presence | "Listening to …" with artwork and progress (off by default, tray toggle) |
| Start with Windows | Starts minimized to the tray (tray toggle) |
| Single instance | Launching it again brings the window back |
| Command line | `--play-pause`, `--next`, `--previous`, `--quit` control the running instance (handy for hotkey tools or a Stream Deck). `--phone-remote` shows a pairing PIN. `--minimized` starts in the tray. A `https://music.youtube.com/...` argument opens that page if Pear Lite isn't already running |
| External links | Open in your default browser. Only YouTube and Google pages (needed for sign-in) load inside the app |
| "Are you still there?" | Answered automatically so music in the tray isn't paused |
| YouTube videos | **Go to YouTube** in the tray menu, or a video sent from a phone. Media keys, the mini player and ad blocking work there too |
| Phone remote | Control playback and volume from an Android phone on the same Wi-Fi, and move songs between the two. See [Phone app](#phone-app-android) |
| Custom CSS / JS | Drop `custom.css` and/or `custom.js` into `%APPDATA%\PearLite` (applied at startup) |

### Not ported (yet)

pear-desktop has ~40 plugins. These are **not** in Pear Lite: downloader, synced lyrics, equalizer,
visualizer, crossfade, Last.fm scrobbler, API server, SponsorBlock, picture-in-picture, precise volume,
playback speed, taskbar thumbnail buttons, song-change notifications, in-app menu bar and the theme picker
(use `custom.css` instead).

## Phone app (Android)

Pear Lite Remote (Android 8.0 or later) does two things:

- **Controls the PC:** shows what's playing, with play/pause, next, previous, seek and volume.
- **Plays on the phone:** opens YouTube Music on the phone itself, with lock-screen controls. Playback
  continues with the screen locked.

To move the current song between phone and PC at the same position, tap **Listen on this phone** (on the start
screen or in the ⋮ menu), then use the **This phone / Computer** switch in the player. If the YouTube Music app
(or a ReVanced build of it) is installed and Pear Lite Remote has notification access, the song continues there.
YouTube Music doesn't tell other apps which song it plays, so moving a song from that app back to the PC needs
Pear Lite Remote's own player.

To set it up:

1. Download `PearLiteRemote.apk` from the [latest release](https://github.com/larquiergael-lab/PearLite/releases/latest)
   and install it on the phone. If you built the app yourself before, uninstall that copy first: the release is
   signed with a different key. To build it, see [android/README.md](android/README.md).
2. On the PC, right-click the Pear Lite tray icon and choose **Phone remote…** to see the address and a new 6-digit PIN. It works once.
3. Connect both devices to the same Wi-Fi, open the app, pick your PC and enter the PIN.

If the phone can't find the PC, allow Pear Lite through Windows Firewall on private networks.
`tools\allow-firewall.ps1`, run as administrator, adds the rules for the default ports. You can also type the PC's address by hand.

**Security:** the remote is on by default and listens on TCP 8765 and UDP 8766. Any device on the network can see the
PC's name and Pear Lite version. Reading what's playing and sending commands both require pairing. The PIN is never sent over the network, works for one phone and allows five tries.
Everything after that is encrypted. **Unpair all phones** in the tray menu cuts off every phone. To turn the remote off, set `remote_enabled` to `false`.
The protocol is described in [docs/phone-remote.md](docs/phone-remote.md).

## Resource usage

These figures were measured before the phone remote was added.

Measured on one PC (Windows 11, WebView2 155) while playing a music video, muted, summed over every
process the app owns. "Private working set" matches Task Manager's *Memory* column.

| | Private working set | Committed memory | CPU (of one core) |
|---|---|---|---|
| Pear Lite, window visible (default: GPU off) | 170–210 MB | ~255 MB | 4–11% |
| Pear Lite, hidden in tray (default) | 40–120 MB | ~250 MB | ~2% |
| Pear Lite, window visible, GPU on | ~420 MB | ~580 MB | ~10% |
| Pear Lite, hidden in tray, GPU on | 50–95 MB | ~560 MB | 3–4% |
| pear-desktop 3.11 (Electron), for reference | ~437 MB | ~1280 MB | — |
| **Download / disk** | **~1.4 MB** exe | | vs ~90 MB installer for Electron |

Ranges are from 2–4 runs each. Notes:
- Most of the memory is the YouTube Music web page itself, in any app that shows it. Pear Lite's own
  process uses about 6 MB.
- GPU acceleration is **off** by default because it halves memory at similar CPU use. Turn it back on
  from the tray menu (**GPU acceleration**, applies on restart) if animations feel choppy on your machine.
- The Electron row is a single snapshot of a separately running instance (paused, not muted), so treat it
  as a ballpark figure, not a controlled comparison.

## Settings

Most settings are in the tray menu. The full list is in `%APPDATA%\PearLite\config.json` (open it with
**Open settings folder** in the tray menu). Edit it while the app is closed:

| Key | Default | Meaning |
|---|---|---|
| `close_to_tray` | `true` | Closing the window hides it to the tray |
| `ad_block` | `true` | Ad blocking (applies on restart) |
| `discord_rpc` | `false` | Discord Rich Presence |
| `discord_client_id` | pear-desktop's app | Use your own Discord application to change the name shown |
| `resume_last_url` | `true` | Reopen the last page (not a `/watch` page, so nothing autoplays at login) |
| `low_memory_when_hidden` | `true` | Trim memory while minimized or hidden |
| `hardware_acceleration` | `false` | GPU rendering and video decoding (applies on restart) |
| `extra_browser_args` | `""` | Extra Chromium switches, appended as-is |
| `devtools` | `false` | Allow F12 developer tools |
| `remote_enabled` | `true` | Phone remote server (applies on restart) |
| `remote_port` | `8765` | Port the phone connects to (applies on restart) |
| `remote_id` | generated | Lets paired phones recognise this PC |
| `remote_phones` | `[]` | Paired phones and their keys. Don't share it |

Run with `--log` to write a diagnostic log to `%APPDATA%\PearLite\pear-lite.log`.

## Build from source

Requires [Rust](https://rustup.rs) 1.90 or later on Windows. Then, from this folder:

```powershell
.\build.ps1          # -> dist\PearLite.exe
.\build.ps1 -Test    # unit tests
.\build.ps1 -Run     # build and start
```

`build.ps1` copies the release exe to `dist\` and embeds the icon, version info and an app manifest
(no `rc.exe` or `windres` needed). It works with either Rust toolchain:

- **MSVC** (needs Visual Studio Build Tools): builds directly.
- **GNU** (`x86_64-pc-windows-gnu`, no Visual Studio needed): rustup's MinGW toolchain can't link the
  modern `windows` crates on its own. Its `dlltool` lacks an assembler, and GNU `ld` mislinks the import
  libraries LLVM writes (the result crashes at startup). The script works around both: it uses LLVM's
  dlltool from rustup's `llvm-tools` component, and it links with `rust-lld` through `tools\ld-shim.rs`,
  which also fixes response-file quoting for paths that contain spaces.

On the GNU toolchain, webview2-com would normally need `WebView2Loader.dll` beside the exe.
`src/loader.rs` embeds Microsoft's signed loader instead and unpacks it to `%LOCALAPPDATA%\PearLite`
on first run, so the app stays a single file.

## Project layout

```
src/main.rs      window, tray, event loop, wiring
src/inject.js    runs inside YouTube Music: ad pruning, media-session tap, commands
src/mini.rs      tray mini player window (UI in src/mini.html)
src/media.rs     Windows media controls (SMTC)
src/discord.rs   Discord Rich Presence (background thread)
src/win.rs       Win32 helpers: single instance, autostart, URL rules, network ad filter
src/remote.rs    phone remote: LAN server, discovery
src/secure.rs    phone remote: pairing and encryption
src/loader.rs    single-file WebView2 loader shim (GNU toolchain only)
src/config.rs    settings
src/lyrics.js    synced lyrics panel (unfinished, not loaded by the app)
build.ps1        build + resource embedding
android/         Pear Lite Remote, the Android app
docs/            phone remote protocol
reports/         QA plan for the phone remote
tools/           build helpers, firewall script, QA scripts
assets/          icons, manifest, WebView2Loader.dll
```

## Contributing

Bug reports and pull requests are welcome.

- **Bugs:** [open an issue](https://github.com/larquiergael-lab/PearLite/issues) with your Windows version, the steps
  to reproduce it, and the log from running with `--log`. The log doesn't contain your pairing PIN or keys,
  but it does list local IP addresses, the songs you played and links you opened, so read it before posting.
- **Code:** run `.\build.ps1 -Test` before opening a pull request, and keep each one to a single change.
- **Ideas for a first contribution:** anything under [Not ported (yet)](#not-ported-yet).

## Credits and licenses

- Pear Lite: MIT ([LICENSE](LICENSE)).
- Icons from pear-desktop, MIT © th-ch ([assets/src/LICENSE-pear-desktop](assets/src/LICENSE-pear-desktop)).
- `assets/WebView2Loader.dll`: © Microsoft, redistributable as part of the WebView2 SDK.
- Built on [wry](https://github.com/tauri-apps/wry), [tao](https://github.com/tauri-apps/tao),
  [tray-icon](https://github.com/tauri-apps/tray-icon), [souvlaki](https://github.com/Sinono3/souvlaki) and
  [discord-rich-presence](https://github.com/vionya/discord-rich-presence).
