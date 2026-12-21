# Pear Lite Phone Remote — protocol v1

The Windows app and the Android app talk over the local network. This document is the
contract between them. **Change both sides and this document together.** Additions must be
optional, so that either side ignores fields it doesn't know.

Defaults:

| Thing | Value |
|---|---|
| HTTP port | `8765` (config `remote_port`, applies on restart) |
| UDP discovery port | `8766` (fixed) |
| Transport | HTTP/1.1, `Connection: close`, JSON UTF-8 bodies |
| Auth header | `X-Pear-Token: <token>` |
| API version | `1` |

Discovery and pairing are open to the LAN. Everything else requires the token that pairing
returns. The token is stored by the desktop app in `%APPDATA%\PearLite\config.json`
(`remote_token`) and by the phone in its private SharedPreferences.

## 1. Discovery (UDP broadcast)

Phone broadcasts this exact ASCII payload (19 bytes, no newline) to
`255.255.255.255:8766` and to each Wi-Fi interface's broadcast address:

```
PEARLITE_DISCOVER/1
```

Every Pear Lite instance with the remote enabled answers **once** to the packet's source
address/port with one JSON datagram:

```json
{"app":"Pear Lite","api":1,"version":"0.2.0","device":"MY-PC","port":8765,"pairing":true}
```

- `device`: Windows computer name (`COMPUTERNAME`), UTF-8, may contain spaces.
- `port`: the HTTP port to use.
- `pairing`: always `true` in v1 (a PIN is always required the first time).

The phone derives the PC's IPv4 address from the UDP packet source (not from any field).
Discovery is best-effort: the app must also offer a manual `IP[:port]` entry and remember the
last successful address.

## 2. HTTP API

Base URL: `http://<ip>:<port>`. All responses are JSON with the appropriate status code.
Errors keep a machine-readable `error` string.

### `GET /api/info` — no auth

`200 OK`

```json
{"ok":true,"app":"Pear Lite","api":1,"version":"0.2.0","device":"MY-PC","port":8765,"pairing":true}
```

Used to validate a manually entered address before asking for the PIN.

### `POST /api/pair` — no auth

Request:

```json
{"pin":"123456","name":"Pixel 9"}
```

Success `200`:

```json
{"ok":true,"token":"<64 lowercase hex chars>","device":"MY-PC","api":1}
```

The token is persistent for that PC (it survives restarts). The phone stores it and sends it
on every later request. `name` is the phone name and may be ignored by the desktop.

Errors:

| Status | Body | Meaning |
|---|---|---|
| 401 | `{"ok":false,"error":"invalid_pin"}` | wrong PIN |
| 429 | `{"ok":false,"error":"too_many_attempts","retry_after":30}` | 5 wrong PINs in a row; wait `retry_after` seconds |
| 400 | `{"ok":false,"error":"bad_request"}` | malformed JSON / PIN not 6 digits |

### `GET /api/state` — token required

`200 OK`

```json
{
  "ok": true,
  "hasTrack": true,
  "track": {"title":"Song", "artist":"Artist", "album":"Album", "art":"https://lh3.googleusercontent.com/...", "videoId":"dQw4w9WgXcQ"},
  "playing": true,
  "position": 42.5,
  "duration": 210.0,
  "volume": 80,
  "muted": false,
  "device": "MY-PC",
  "version": "0.2.0",
  "api": 1
}
```

- `hasTrack` is `false` when YouTube Music has no metadata; `track` then has empty strings and
  `title` is `""`. The phone shows its "Nothing playing" state.
- `position` is the **current** playback position in seconds, already extrapolated by the
  desktop to the moment of the request. The phone may keep ticking locally between polls by
  adding elapsed real time while `playing` is true (clamp to `duration` when non-zero).
- `duration` is seconds, `0` when unknown.
- `volume` is an integer `0..100`, `muted` a boolean. This is the YouTube Music player volume
  (not the Windows system mixer).
- `art` is always `https://` or empty. It may be a Google image CDN URL; the phone may load it
  directly (INTERNET permission, redirects allowed) or render its placeholder if empty.

- `videoId` is the YouTube video ID of the current song, or `""` when the page address has none.
  The phone uses it to open the same song when moving playback from the PC to the phone. Treat a
  missing field as `""`.

Errors: `401 {"ok":false,"error":"unauthorized"}`.

### `POST /api/command` — token required

Request:

```json
{"cmd":"toggle","arg":0}
```

`arg` is a number. `seek` and `volume` require it; the other commands ignore it or have a default.
`play_video` takes two more fields, described below. Success `200`:

```json
{"ok":true,"cmd":"toggle"}
```

Unknown/malformed command: `400 {"ok":false,"error":"bad_command"}`.

| `cmd` | `arg` | Effect |
|---|---|---|
| `play` | — | play |
| `pause` | — | pause |
| `toggle` | — | play/pause toggle |
| `next` | — | next track |
| `prev` | — | previous track |
| `seek` | seconds | jump to absolute position (clamped `>= 0`) |
| `back` | seconds (default 10) | seek backwards relative to current position |
| `forward` | seconds (default 10) | seek forwards relative to current position |
| `volume` | `0..100` | set player volume, unmute |
| `mute` | `0`/`1` optional | toggle mute (arg `1` = mute, `0` = unmute, omitted = toggle) |
| `show` | — | bring the Pear Lite window to the front |
| `play_video` | seconds (default 0) | open the song in `videoId` and start at `arg` |

#### `play_video`

Moves a song from the phone to the PC:

```json
{"cmd":"play_video","videoId":"dQw4w9WgXcQ","arg":83.5,"play":true}
```

| Field | Required | Meaning |
|---|---|---|
| `videoId` | yes | 1 to 32 characters: ASCII letters, digits, `-` and `_`. Anything else is `bad_command` |
| `arg` | no | start position in seconds, clamped to `0..86400`; default `0` |
| `play` | no | `true` (default) plays the song, `false` leaves it paused at that position |

The desktop loads `https://music.youtube.com/watch?v=<videoId>` in its window, then seeks and plays
or pauses once the video is ready. `200` means the command was accepted, not that the song loaded.
Poll `/api/state` and compare `videoId` to see when it has changed.

To move a song the other way, the phone reads `videoId`, `position` and `playing` from
`/api/state`, sends `pause` if it was playing, and opens the song itself.

### `GET /api/ping` — token required

`200 {"ok":true}`. Cheap liveness check used by the phone's reconnect logic.

### Other errors

| Status | `error` | Meaning |
|---|---|---|
| 400 | `bad_request` | malformed HTTP request |
| 404 | `not_found` | unknown path |
| 405 | `method_not_allowed` | wrong HTTP method for the path |
| 413 | `too_large` | body over 64 KiB |

## 3. Behaviour requirements (both sides)

- Phone polls `/api/state` about once per second while its player screen is visible, and
  immediately after every command and when it regains focus. It also polls `/api/ping` while
  connecting.
- Phone command latency target < 300 ms on a normal Wi-Fi LAN; the desktop executes commands
  through the existing injected page API (`window.__pearLite.cmd`), except `show` (native window)
  and `play_video` (page navigation).
- Desktop keeps the API responsive while the window is hidden in the tray. The server runs on
  its own threads and does not block the UI event loop; commands are marshalled to the UI
  thread via the tao event loop proxy.
- Network errors must be non-fatal: the phone shows "Can't reach <device>" with a retry and a
  way back to the connect screen. Nothing crashes on malformed JSON or an unreachable PC.
- The desktop must respond to at most a handful of concurrent requests (phone poll + command
  overlap); a simple thread-per-connection accept loop is fine.
- IPv4 only (Windows LAN). Bind `0.0.0.0`.

## 4. Desktop config keys (added to `%APPDATA%\PearLite\config.json`)

| Key | Default | Meaning |
|---|---|---|
| `remote_enabled` | `true` | start the phone remote server at launch |
| `remote_port` | `8765` | HTTP port; discovery answers advertise it |
| `remote_pin` | generated 6 digits on first run | PIN shown by **Phone remote…** in the tray menu |
| `remote_token` | generated 64 hex chars on first run | token handed out by `/api/pair` |

If `remote_enabled` is `false`, no HTTP/UDP sockets are opened. Missing keys fall back
to the defaults. An invalid PIN or token is replaced with a new one at the next start.
