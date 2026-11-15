# Pear Lite Remote (Android)

The phone companion for [Pear Lite](../README.md): it discovers the PC on your
Wi-Fi, pairs with the 6-digit PIN shown by Pear Lite, mirrors what is playing
and controls playback and volume over the LAN. Speaks the frozen v1 wire
protocol in [docs/phone-remote.md](../docs/phone-remote.md).

- Package: `com.pearlite.remote` · label: **Pear Lite Remote** · minSdk 26 · targetSdk 35
- Pure Android framework Java (no AndroidX, no Kotlin, no external libraries) so
  the build is fully offline and deterministic.
- Permissions: `INTERNET` only, plus the normal `CHANGE_WIFI_MULTICAST_STATE`
  (helps UDP discovery on some Wi-Fi chips). No runtime permissions.
- Plain HTTP is allowed for the LAN API (`usesCleartextTraffic="true"`); pairing
  tokens live in the app-private SharedPreferences and backups are disabled.

## Build

Requires the Android SDK (`platforms/android-35`, `build-tools/35.0.0`) and a
JDK 17+. No Gradle. From this folder:

```powershell
pwsh -NoProfile -ExecutionPolicy Bypass -File .\android\build.ps1
# Windows PowerShell 5.1 that blocks script files:
powershell -NoProfile -ExecutionPolicy Bypass -File .\android\build.ps1
```

The script locates the SDK through `ANDROID_HOME` / `ANDROID_SDK_ROOT`, then
`%LOCALAPPDATA%\Android\Sdk`, then `%USERPROFILE%\Android\sdk`. It:

1. regenerates `mipmap-*/ic_launcher*.png`, adaptive-icon foregrounds and the
   in-app logo from `../assets/src/icon.png` (System.Drawing, no checked-in PNGs),
2. `aapt2 compile` + `aapt2 link`,
3. `javac --release 17` against `android.jar`, then `d8 --min-api 26`,
4. adds `classes.dex` to the APK, `zipalign -f 4`, `apksigner sign`,
5. verifies `aapt2 dump badging`, manifest cleartext flag, `apksigner verify`
   (v1+v2+v3), `zipalign -c`, APK entries, and prints the SHA-256 and size.

Output: `..\dist\PearLiteRemote.apk`. Pass `-Install` to `adb install -r` it
when a phone is attached.

Signing uses `keystore/pearlite.jks` (created on first build, alias `pearlite`,
store/key password `pearlite`). It is a development key only; replace it for
distribution.

## Install on a phone

1. Enable USB debugging, connect the phone and run
   `adb install -r dist\PearLiteRemote.apk` (or `build.ps1 -Install`), or copy
   the APK to the phone and open it (allow "install unknown apps").
2. Start Pear Lite on the PC, right-click its tray icon and choose
   **Phone remote…** to see `http://<lan-ip>:<port>` and the PIN. The Windows
   firewall must allow the app on private networks.
3. Open Pear Lite Remote. The PC should appear under "Nearby PCs"; tap it and
   enter the PIN. If discovery is blocked (e.g. router AP isolation), type the
   address from the tray dialog into "Connect manually". The last PC is
   remembered and reconnected on launch.

## What it does

- **Connect**: auto UDP discovery, animated device list, manual `IP[:port]`,
  PIN pairing dialog with wrong-PIN / rate-limit / unreachable states,
  remembered address + per-PC token, auto-reconnect, forget PC.
- **Player** (echoes the mini player): large rounded artwork with placeholder,
  title / artist / album, thin accent seek bar with tabular time labels,
  previous / back 10 s / play-pause (white 44 dp circle) / forward 10 s / next,
  volume slider + mute, "Show on PC", connection chip, disconnect.
- Polls `/api/state` every second while visible, extrapolates the position
  locally between polls, refreshes immediately after every command, and stops
  on `onPause`. Hardware volume keys drive the remote volume while the player
  is shown. Network/JSON failures only produce a retry banner; a 401 clears the
  token and re-opens the PIN prompt.

## Not tested without a phone

No device or emulator was available when this was built, so the APK is built,
signed and statically verified but was not launched. In particular these rely
on a real phone and a real Pear Lite instance: UDP discovery on the actual
Wi-Fi, pairing against the desktop PIN, artwork loading from Google's CDN, and
UI rendering on the emulator/phone. `adb install -r dist\PearLiteRemote.apk`
then `adb shell am start -n com.pearlite.remote/.MainActivity` is the first
smoke test to run on a device.
