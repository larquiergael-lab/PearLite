# Pear Lite Phone Remote — protocol v2

How the Windows app and phone apps talk over the local network. **Change both sides and this document together.**
Additions must be optional, so that either side ignores fields it doesn't know.

The desktop side is `src/remote.rs` (server) and `src/secure.rs` (pairing and encryption). The phone side is
`android/src/com/pearlite/remote/SecureLink.java`.

| Thing | Value |
|---|---|
| HTTP port | `8765` (config `remote_port`, applies on restart) |
| UDP discovery port | `8766` (fixed) |
| Transport | HTTP/1.1, `Connection: close`, JSON bodies up to 64 KiB, IPv4 |
| Binary values | lowercase hex |

Version 1 sent the PIN and an access token unencrypted. It was never released and is no longer supported.

## 1. What is protected

- The PIN never crosses the network. Someone listening or relaying traffic can't test guesses against what they see.
- Everything a paired phone sends and receives is encrypted. Changed or repeated requests are refused.
- A phone notices when something other than the paired PC answers.
- Not hidden: anyone on the network can see that Pear Lite runs, and the PC's name, ID and version. They can also use up
  the tries of a PIN that is being shown; opening a new one fixes that.

## 2. Finding the PC

The phone sends `PEARLITE_DISCOVER/2` (19 bytes of ASCII, no newline) to UDP port 8766, as a broadcast or to single
addresses. Single addresses also work while a VPN on the phone blocks broadcasts. Pear Lite answers once with the same
JSON as `GET /api/info`:

```json
{"ok":true,"app":"Pear Lite","api":2,"version":"0.2.0","device":"MY-PC","id":"<32 hex>","boot":"<32 hex>","port":8765}
```

`id` stays the same for a PC, so a paired PC can be found at a new address. `boot` is new each time Pear Lite starts and
is part of the encryption keys. None of this is verified, but a fake answer is useless without the shared key.

## 3. Pairing

**Phone remote…** in the tray menu, or `PearLite.exe --phone-remote`, shows a new 6-digit PIN. It works for one phone, for
10 minutes and 5 tries. Without a PIN on screen, pairing is closed.

Pairing is [SPAKE2 (RFC 9382)](https://www.rfc-editor.org/rfc/rfc9382) with P-256, SHA-256, HKDF and HMAC. The phone is A
with identity `phone`; the PC is B with its `id` as identity. The password is
`w = HKDF-SHA256(salt "PearLite pairing v2", secret PIN, info id, 32 bytes) mod n`.

1. `POST /api/pair/start` with `{"name":"Pixel 9 (My app)","pa":"<uncompressed point>"}` returns
   `{"ok":true,"session":"…","pb":"…"}`. This uses up a try.
2. `POST /api/pair/finish` with `{"session":"…","proof":"<A's confirmation>"}` returns
   `{"ok":true,"proof":"<B's confirmation>","phone":"<32 hex>"}`.

The phone **must** check the PC's proof. Both sides then keep
`key = HKDF-SHA256(no salt, secret Ke, info "PearLite device key", 32 bytes)`. Pairing again with the same name replaces
the earlier pairing, so include the app's name.

| Status | `error` | Meaning |
|---|---|---|
| 401 | `invalid_pin` | wrong PIN |
| 403 | `pairing_closed` | no PIN is shown, or it ran out of tries or time |
| 400 | `bad_request` | malformed request or point, or an unknown session |

## 4. Encrypted requests

`POST /api/secure` with `{"phone":"<phone ID>","n":1766327000000,"data":"<nonce, ciphertext, tag>"}`

- `n` must be higher than in every earlier request since Pear Lite started. Milliseconds since 1970 work well. Send one
  request at a time.
- `data` is a random 12-byte nonce followed by the AES-256-GCM ciphertext and 16-byte tag. The additional data is
  `<phone ID>|<n>`.
- The key is `HKDF-SHA256(salt boot as text, secret key, info "phone to pc", 32 bytes)`.

The reply is `{"ok":true,"data":"…"}`, encrypted the same way with info `pc to phone`. Inside is
`{"status":200,"body":{…}}`, where `status` works like an HTTP status.

A request that can't be opened gets `401 {"ok":false,"error":"unauthorized","boot":"…"}`. If `boot` changed, Pear Lite was
restarted: try once more with the new value. Otherwise the phone isn't paired. Anyone can send this answer, so don't
delete the pairing because of it.

### Reading: `{"get":"ping"}` and `{"get":"state"}`

`ping` returns `{"ok":true}`. `state` returns:

```json
{"ok":true, "hasTrack":true,
 "track":{"title":"Song","artist":"Artist","album":"Album","art":"https://lh3.googleusercontent.com/...",
          "videoId":"dQw4w9WgXcQ","site":"music"},
 "playing":true, "position":42.5, "duration":210.0, "volume":80, "muted":false,
 "device":"MY-PC", "version":"0.2.0", "api":2}
```

- `hasTrack` is `false` when nothing is loaded; the track then has empty strings.
- `position` is in seconds at the moment of the request. `duration` is `0` when unknown.
- `volume` (`0..100`) and `muted` are the player's, not the Windows mixer's.
- `videoId` is `""` when the page address has none. `site` is `music` (YouTube Music) or `youtube`.

### Commands: `{"cmd":"…","arg":…}`

`seek` and `volume` need `arg`; the others ignore it or have a default. The reply is `{"ok":true,"cmd":"…"}`, or status 400
with `bad_command`.

| `cmd` | `arg` | Effect |
|---|---|---|
| `play`, `pause`, `toggle` | — | play, pause, or switch between them |
| `next`, `prev` | — | next or previous track |
| `seek` | seconds | jump to a position |
| `back`, `forward` | seconds (default 10) | seek relative to the current position |
| `volume` | `0..100` | set the player volume and unmute |
| `mute` | `1`, `0` or omitted | mute, unmute, or toggle |
| `show` | — | bring the Pear Lite window to the front |
| `play_video` | seconds (default 0) | open a song or video and start at `arg` |

`play_video` also takes `videoId` (required: 1 to 32 letters, digits, `-` or `_`), `site` (default `music`) and `play`
(default `true`; `false` leaves it paused). Success means the command was accepted, not that the page loaded: compare
`videoId` in the state. To move a song the other way, read the state, send `pause`, and open the song on the phone.

## 5. Other errors

`400 bad_request` (malformed HTTP or JSON), `404 not_found`, `405 method_not_allowed`, `413 too_large`.

## 6. Settings in `%APPDATA%\PearLite\config.json`

| Key | Default | Meaning |
|---|---|---|
| `remote_enabled` | `true` | start the server at launch; when `false`, no ports are opened |
| `remote_port` | `8765` | HTTP port |
| `remote_id` | generated | this PC's ID |
| `remote_phones` | `[]` | paired phones **and their keys**. Don't share it |

**Unpair all phones** in the tray menu empties the list.

## 7. Checking an implementation

- `.\build.ps1 -Test` includes the RFC 9382 test vector and attacks on the server.
- `cargo test -- --ignored interop_server --nocapture` runs a server on port 18765 for a minute and prints PINs.
- `node tools/qa/verify_remote.mjs --pin <PIN>` checks a running Pear Lite.
