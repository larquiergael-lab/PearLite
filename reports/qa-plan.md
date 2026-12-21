# QA plan — Pear Lite phone remote (protocol v1) + Pear Lite Remote APK

> **Historical.** This plan covers protocol v1, which was replaced before release by the encrypted v2
> (see `docs/phone-remote.md`, section 7, for the current checks). `tools\qa\mock_remote.mjs` is v1 only too.

Status: **Phase A complete** (harnesses built and self-tested). Phase B runs once task-1/task-2
are complete and no Pear Lite instance is running.

Author: qa-verifier (independent; do not trust implementer reports).
Contract: [`docs/phone-remote.md`](../docs/phone-remote.md) (v1, frozen).
Deliverables under test: `dist\PearLite.exe`, `dist\PearLiteRemote.apk` (+ `src\`, `android\` sources).

## Environment facts (verified)

| Fact | Value |
|---|---|
| Case-sensitive shell | Windows PowerShell 5.1 (`pwsh` not on PATH) — scripts written for 5.1 + `Set-ExecutionPolicy -Scope Process Bypass -Force` |
| Node | v22.23.4 (builtins only; npm broken) |
| Android SDK | `%USERPROFILE%\Android\sdk` — build-tools 34.0.0 / 35.0.0, platform 35, platform-tools (adb) |
| JDK | 25.0.3 (java/javac on PATH; `keytool`/`jarsigner` only inside `C:\Program Files\Java\jdk-25.0.3\bin`) |
| Android device | none attached; **no emulator and no system image installed** |
| Computer name | `MY-PC` (protocol `device` field must equal COMPUTERNAME) |
| LAN IPv4 | `192.168.1.10` (Ethernet); no other non-loopback adapter except Tailscale `100.64.0.10` |
| PearLite data dirs | tests override `APPDATA`/`LOCALAPPDATA` to `<workspace>\.qa-data\...` |
| Single-instance mutex | global: quit any running PearLite before starting the QA instance |

## Deliverables

| # | File | Purpose |
|---|---|---|
| 1 | `tools\qa\verify_remote.mjs` | Node E2E protocol verifier against a **running** app. Prints `[PASS]/[FAIL]/[WARN]/[SKIP]/[INFO]` per check, non-zero exit on FAIL. |
| 2 | `tools\qa\verify_apk.ps1` | APK structural/signature verifier (apksigner, zipalign, aapt2 badging + xmltree, zip/dex checks, permissions). Non-zero exit on FAIL. |
| 3 | `tools\qa\mock_remote.mjs` | Mock v1 server used only to self-test the verifier (happy path + `--bad` violation injection). Not shipped. |
| 4 | `reports\qa-plan.md` | This plan + matrix. |
| 5 | `reports\qa-report.md` | Phase B verdict with severity-tagged findings (written after execution). |

## How to run (Phase B, exact commands)

```powershell
Set-ExecutionPolicy -Scope Process Bypass -Force
# 0) make sure nothing is running (global mutex)
.\dist\PearLite.exe --quit; Start-Sleep -Seconds 2; Get-Process PearLite -ErrorAction SilentlyContinue
# 1) isolated data dirs, start minimized with log
$env:APPDATA="$PWD\.qa-data\AppData"; $env:LOCALAPPDATA="$PWD\.qa-data\LocalAppData"
Start-Process .\dist\PearLite.exe -ArgumentList '--minimized','--log'
# wait for TCP 8765, then read .qa-data\AppData\PearLite\config.json (remote_pin/remote_token)
# 2) E2E over loopback
node tools\qa\verify_remote.mjs --config .qa-data\AppData\PearLite\config.json --json-out .qa-data\e2e-loopback.json
# 3) E2E over the LAN IP (server must bind 0.0.0.0, not 127.0.0.1)
node tools\qa\verify_remote.mjs --host 192.168.1.10 --udp-host 192.168.1.10 --config .qa-data\AppData\PearLite\config.json --skip-rate-limit --json-out .qa-data\e2e-lan.json
# 3b) second non-loopback interface (Tailscale, 100.64.0.10) - proves 0.0.0.0 bind scope
node tools\qa\verify_remote.mjs --host 100.64.0.10 --udp-host 100.64.0.10 --config .qa-data\AppData\PearLite\config.json --skip-rate-limit
# 4) confirm command log evidence in .qa-data\AppData\PearLite\pear-lite.log
# 4b) config behaviour: remote_enabled=false must open NO sockets; remote_port override must be
#     advertised by /api/info, /api/state and UDP discovery (quit, edit only .qa-data config, restart)
# 5) APK
.\tools\qa\verify_apk.ps1 -Apk dist\PearLiteRemote.apk -OutJson .qa-data\apk.json
# 5b) firewall helper static check (no admin needed): ports in tools\allow-firewall.ps1 must be
#     TCP remote_port + UDP 8766, private profile, and README/install docs must reference it
# 6) quit and verify no process is left
.\dist\PearLite.exe --quit; Start-Sleep -Seconds 2; Get-Process PearLite
```

Notes:
- Step 2 leaves PIN pairing rate-limited for ~30 s (test is last). Step 3 must run **after** a
  >30 s pause or with `--skip-rate-limit` (pairing tests would otherwise see 429). The plan is:
  run step 2 fully (with lockout test), wait 31 s, then run step 3 with `--skip-rate-limit`.
- UDP discovery: unicast to `127.0.0.1:8766` is the mandatory check; broadcast
  (`255.255.255.255`) is advisory because Windows may not loop broadcast back to a local
  listener. A phone on another host is unaffected.
- A fresh (overridden) WebView2 profile means YouTube Music is not signed in, so `/api/state`
  may legitimately have `hasTrack:false`. Protocol conformance is still fully testable; "commands
  reach the page" is proven from `pear-lite.log` (the app logs `remote command: ...` per command)
  and by response acceptance, not by audible playback.
- The verifier sends every command (including `seek 120`, `volume 50`, `mute`, `show`) — it
  mutates the isolated test player, never the user's profile.
- **Do not run two PearLite instances**; `--quit` must be the last thing done.

## Matrix 1 — desktop wire protocol (`verify_remote.mjs`)

Every row maps to a statement in `docs/phone-remote.md`; the check id is what the report cites.

| # | Protocol requirement (doc ref) | Check id(s) | Assertion |
|---|---|---|---|
| 1 | config keys exist (§4): `remote_pin` 6 digits, `remote_token` 64 lowercase hex | `config.remote_pin`, `config.remote_token`, `config.remote_keys` | types/format; `remote_enabled`/`remote_port` present |
| 2 | `GET /api/info` no auth, 200 JSON with ok/app/api/version/device/port/pairing (§2) | `info.status`, `info.fields`, `info.ok_true`, `info.app`, `info.api`, `info.port`, `info.pairing`, `info.device`, `info.version`, `info.content_type` | 200; `app=="Pear Lite"`, `api==1`, `port==--port`, `pairing==true`, `device==COMPUTERNAME`, semver version |
| 3 | `POST /api/pair` malformed JSON → 400 bad_request; PIN not 6 digits → 400 bad_request (§2 error table) | `pair.malformed_json`, `pair.non_digit_pin` | HTTP 400 + `{ok:false,error:"bad_request"}` |
| 4 | wrong PIN → 401 invalid_pin (§2) | `pair.wrong_pin` | 401 + `invalid_pin`; a pre-existing 429 is reported as harness-blocked, not silently passed |
| 5 | correct PIN → 200 with 64-hex token; token persistent/stored as `remote_token` (§2) | `pair.ok`, `pair.token_length`, `pair.token_matches_config`, `pair.device`, `pair.api`, `pair.repeat` | 200, `^[0-9a-f]{64}$`, equals config token, repeat returns same token |
| 6 | token required on state/ping/command; 401 unauthorized for missing/wrong/empty token (§2) | `auth.state_no_token`, `auth.state_wrong_token`, `auth.state_empty_token`, `auth.ping_no_token`, `auth.command_no_token` | 401 + `unauthorized`; lowercase header name accepted (WARN only) |
| 7 | `GET /api/state` schema/types (§2) | `state.status`, `state.core_fields`, `state.track_fields`, `state.numbers`, `state.art_scheme` | booleans/strings/numbers; `position>=0`, `duration>=0`, integer `volume 0..100`; `art` is `https://` or empty |
| 8 | state semantics: position extrapolated/consistent, no-track shape, device/version consistent (§2) | `state.position_sanity`, `state.no_track_shape`, `state.device`, `state.version_consistent`, `state.device_consistent`, `state.second_poll`, `state.stable` | position ≤ duration+5 when duration>0; hasTrack=false → empty title; info vs state agree |
| 9 | `GET /api/ping` token required → `{"ok":true}` (§2) | `ping.ok` | 200 `{ok:true}` |
| 10 | every command in the table returns 200 `{ok:true,cmd}` (§2): play, pause, toggle, next, prev, seek, back, forward, volume, mute (1/0/omitted), show | `command.all` + one `command.<name>` per command, `command.latency` | status/echo cmd; latency target <300 ms (WARN) |
| 11 | unknown/malformed command → 400 bad_command (§2) | `command.unknown_cmd`, `command.missing_cmd`, `command.malformed_json`, `command.arg_wrong_type` | 400 + `ok:false` + error string; out-of-range volume reported (WARN) |
| 12 | discovery: phone sends `PEARLITE_DISCOVER/1` (28 bytes per doc text) to UDP 8766; app answers **once** with JSON (app/api/version/device/port/pairing) (§1) | `udp.discovery`, `udp.answers_once`, `udp.reply_source_ip`, `udp.reply_source_port`, `udp.broadcast`, `udp.wrong_payload` | one well-formed datagram, fields match info, one answer only, wrong payload ignored |
| 13 | errors are machine-readable JSON; unknown paths/methods handled (implied §2) | `http.unknown_path`, `http.method_*`, `http.malformed_request_line`, `http.wrong_content_length_large`, `http.wrong_content_length_small`, `http.connection_close`, `http.json_content_type`, `http.body_utf8_json` | 4xx JSON error, no hang/crash on truncated/oversized Content-Length, Connection: close |
| 14 | concurrent responsiveness (§3: handful of concurrent requests) | `concurrency.20_state`, `concurrency.latency` | 20 parallel `/api/state` all 200, total <2 s |
| 15 | PIN lockout: 5 wrong in a row → 429 too_many_attempts retry_after 30 (§2; runs LAST) | `rate_limit.lockout`, `rate_limit.error`, `rate_limit.retry_after`, `rate_limit.threshold`, `rate_limit.correct_pin_blocked`, `rate_limit.state_unaffected` | 429 + retry_after; token endpoints unaffected (WARN if not) |
| 16 | LAN reachability (§3: bind `0.0.0.0`, IPv4) | whole suite re-run with `--host 192.168.1.10` | same results as loopback; proves bind scope |
| 17 | commands execute through `window.__pearLite.cmd` and are logged (§3) | manual `pear-lite.log` inspection | log lines `remote command: <cmd>` / `phone: executing <cmd>` for sent commands; note `evaluate_script` results are not observable without a signed-in player |
| 18 | config switches (§4) | manual config restart test | `remote_enabled:false` opens no TCP/UDP sockets; custom `remote_port` is advertised in `/api/info`, `/api/state` and discovery |

## Matrix 3 — install/ops/docs checks

| # | Requirement | Check | Assertion |
|---|---|---|---|
| 1 | Windows firewall helper exists | `tools\allow-firewall.ps1` exists | file present, reviewed statically (no admin run needed) |
| 2 | Firewall helper ports match the protocol | script contents | inbound rules: TCP `remote_port` (default 8765) + UDP discovery 8766; Private profile; documented `-Remove`; note the script hardcodes 8765, so a user who changes `remote_port` needs a matching rule (documented finding if README omits it) |
| 3 | Install docs accuracy | `README.md` + tray dialog text | how to start, phone app connection steps, PIN location, firewall instruction, remote-disabled recovery all match the actual UI/behaviour |
| 4 | `device`/version on the wire | `info.device`, `state.device`, discovery `device` | actual COMPUTERNAME (`MY-PC`), version `0.2.0` |
| 5 | No stale processes after QA | `Get-Process PearLite` | empty before and after every run (global single-instance mutex) |

## Matrix 2 — Android APK (`verify_apk.ps1`)

| # | Requirement | Check id(s) | Assertion |
|---|---|---|---|
| 1 | readable signed APK | `apk.exists`, `apk.zip`, `apk.size`, `apk.sha256` | exists, zip parses, size/sha recorded |
| 2 | manifest/resources | `apk.manifest`, `apk.resources` | `AndroidManifest.xml`, `resources.arsc` present and non-empty |
| 3 | code | `apk.dex.classes.dex` (+ `classesN`) | DEX magic/`file_size`/`header_size`/`endian_tag` valid |
| 4 | signature | `signature.verify`, `signature.v1/v2/v3`, `signature.signers`, `signature.cert_dn`, `signature.release_cert` | apksigner exit 0; v2/v3 must be true (FAIL), v1 true expected but WARN-only (minSdk 26 does not need it; apksigner reports `v1 false` for v2/v3-signed APKs because it does not evaluate the JAR signature — the JAR files are separately listed by `apk.v1_files`) |
| 5 | alignment | `zipalign.verify` | `zipalign -c -v 4` exit 0 |
| 6 | package identity | `badging.package`, `badging.label`, `badging.version`, `badging.icon` | `com.pearlite.remote`, label `Pear Lite Remote`, icon entry present |
| 7 | SDK levels | `badging.min_sdk`, `badging.target_sdk`, `manifest.min_sdk_consistent`, `manifest.target_sdk_consistent` | minSdk 26, targetSdk 35, badging == manifest |
| 8 | launcher | `badging.launcher`, `manifest.launcher_exported`, `manifest.launcher_filter` | launchable activity exists, explicit `exported=true`, has intent-filter |
| 9 | exported correctness | `manifest.exported_explicit`, `manifest.extra_exported` | every component with intent-filter has explicit `android:exported`; others WARN |
| 10 | cleartext LAN HTTP | `manifest.cleartext` | `usesCleartextTraffic=true` (or networkSecurityConfig → WARN) |
| 11 | permissions | `permissions.internet`, `permissions.scary`, `permissions.unexpected`, `permissions.list` | INTERNET present; no camera/location/SMS/contacts/storage/phone/bluetooth/package-install permissions (FAIL if present) |
| 12 | hardening | `manifest.debuggable`, `manifest.allow_backup` | debuggable/allowBackup reported as WARN |
| 13 | install on device | `device.install` | SKIP when no device attached (documented limitation) |

## Severity policy for `reports\qa-report.md`

- **Blocking / FAIL** — protocol violation, auth bypass, crash/hang on untrusted input, APK invalid
  signature/structure, app won't install/launch, command not reaching the page, data-loss risk.
- **Major** — behaviour deviating from the frozen doc that a phone would notice (e.g. state schema
  type, discovery field, rate-limit semantics, cleartext missing), memory/OOM risk, lifecycle bug.
- **Minor** — hardening, docs inaccuracies, WARN-only items, extra permissions, UX fidelity gaps.
- Every finding includes `file:line` and an exact repro command/step.

## Known issues to check in Phase B (pre-registered)

1. **Doc byte count — FIXED by Lead at 20:35**: `docs/phone-remote.md` now says the discovery
   payload is 19 bytes, matching the literal `PEARLITE_DISCOVER/1` and `src/remote.rs`'s
   `DISCOVERY_REQUEST`. Confirm the frozen doc still matches the wire during the final read.
2. **README coverage**: `README.md` currently has no phone-remote feature/firewall section.
   `tools/allow-firewall.ps1` exists but is referenced nowhere yet. Docs-accuracy finding (likely
   Lead-owned; not blocking the protocol).
3. **Rate-limit lockout** is global to pairing; a user who fumbles the PIN 5× waits 30 s. Confirm
   the desktop tells the tray/dialog user where the PIN is, and that retry_after is honored.
4. **Fresh WebView2 profile**: no YouTube Music login → `hasTrack:false`, commands still must be
   accepted and reach `window.__pearLite.cmd` (log evidence). Do not treat "no music playing" as a
   failure of command delivery.
5. **Firewall**: localhost tests unaffected; LAN access from a phone may be blocked. Review
   firewall instructions (`tools/allow-firewall.ps1`, docs) and note that private-network profile
   rules are required.
6. **Truncated-body timeout**: `src/remote.rs` uses a 5 s read timeout, so a `Content-Length`
   larger than the body is answered 400 only after ~5 s. The verifier allows 7 s for that edge
   case and WARNs if it is slow; this is bounded behaviour, not a hang.

## Provisional source-review status (pre-GO, read-only)

Both artifacts were still being edited when this plan was written (desktop `src/remote.rs` 20:32,
Android sources 20:36, dist APK 20:36). Provisional findings are recorded separately and will be
re-checked against the final bytes. The APK is verified only after the Lead's GO and a final
`android/README.md` + `dist\PearLiteRemote.apk` are in place.

## Emulator feasibility (cheap check, no download attempted)

Result: **not feasible here.** Verified: `sdk\emulator` absent, `sdk\system-images` absent, no AVD
under `%USERPROFILE%\.android\avd`, `adb devices` empty; `sdkmanager` exists but installing the
emulator (~0.4 GB) + a system image (~1–1.5 GB) writes to `%USERPROFILE%\Android\sdk` **outside**
the workspace (the DSH file sandbox is workspace-write), needs license acceptance and a working
hypervisor (WHPX/HAXM), and the task explicitly forbids long downloads. Therefore the APK is only
verified statically; runtime install/launch/screenshot is SKIP (no device, no emulator). If a
physical phone is later attached, `verify_apk.ps1` auto-detects it via `adb devices` and runs
`adb install -r`.

## Self-test evidence (harness correctness, before real artifacts)

- `verify_remote.mjs` vs `mock_remote.mjs` happy path: **66 PASS / 0 FAIL / 0 WARN**, exit 0.
- Same verifier vs mock with injected violations
  (`--bad device,noauth,badcmd200,dupudp,no429,pairtoken`): **11 FAIL**, exit 1 (device mismatch,
  auth bypass, unknown-cmd 200, duplicate discovery answer, missing rate limit, non-persistent
  token). `hangcl` mock: `http.wrong_content_length_large` FAIL detected after timeout.
- `verify_apk.ps1` vs synthetic signed APK (`minSdk 26`, target 35, v2/v3 signed): **27 PASS /
  0 FAIL / 2 WARN / 1 SKIP** (WARNs: v1 scheme false (tool semantics above), apksigner JDK-25
  native-access warnings), exit 0. Unsigned APK: `signature.verify` FAIL, exit 1. Missing file:
  `apk.exists` FAIL, exit 1.
