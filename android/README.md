# Pear Lite Remote (Android)

The phone companion for [Pear Lite](../README.md): it discovers the PC on your
Wi-Fi, pairs with the 6-digit PIN shown by Pear Lite, mirrors what is playing
and controls playback and volume over the LAN. It can also play YouTube Music on
the phone and move the current song between phone and PC. Speaks the v2 wire
protocol in [docs/phone-remote.md](../docs/phone-remote.md).

- Package: `com.pearlite.remote` · label: **Pear Lite Remote** · minSdk 26 · targetSdk 35
- Pure Android framework Java (no AndroidX, no Kotlin, no external libraries) so
  the build is fully offline and deterministic.
- Requests are encrypted by `SecureLink.java` and carried over plain HTTP
  (`usesCleartextTraffic="true"`). Pairing keys live in the app-private
  SharedPreferences and backups are disabled.

## Permissions

| Permission | Why |
|---|---|
| `INTERNET` | Talk to the PC, load artwork, play YouTube Music on the phone |
| `ACCESS_WIFI_STATE`, `CHANGE_WIFI_MULTICAST_STATE` | Find PCs on the Wi-Fi (UDP discovery) |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PLAYBACK` | Keep music playing with the app in the background or the screen locked |
| `WAKE_LOCK` | Keep the CPU and Wi-Fi awake while music plays on the phone |
| `POST_NOTIFICATIONS` | Show the playback controls. Android 13 and later ask for it when you open the phone player |

**Notification access** is optional, and you turn it on yourself in Android settings. It lets the app show and
control a song playing in another app, such as YouTube Music. Android's notification access covers all
notifications; the app uses it to read media sessions and checks only which app a notification came from,
not its text. The code is in `PhoneMediaListenerService.java`.

## Build

Requires the Android SDK (`platforms/android-35`, `build-tools/35.0.0`) and a
JDK 17+. No Gradle. From the repository root:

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
store/key password `pearlite`). The file is ignored by git. It is a development
key only; replace it for distribution. Each machine creates its own key, and
Android won't update an installed app with an APK signed by a different key:
uninstall the old one first.

### Release signing

Published APKs use a private key kept outside the repository, by default
`%USERPROFILE%\.pearlite\release.jks` (set `PEARLITE_KEYSTORE` to use another path). Create it once
with the JDK's `keytool`, which asks for a password:

```powershell
New-Item -ItemType Directory -Force "$env:USERPROFILE\.pearlite"
keytool -genkeypair -keystore "$env:USERPROFILE\.pearlite\release.jks" -alias pearlite -keyalg RSA -keysize 4096 -validity 10000 -dname "CN=Pear Lite Remote,O=Pear Lite"
```

Then build with `.\android\build.ps1 -Release`, which asks for that password. Back up the key file and its
password: without them, nobody can publish an update that installs over an existing copy.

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

- **Listen on this phone**: opens YouTube Music in the app, with ad blocking,
  a notification and lock-screen controls. Playback continues with the screen
  locked. **This phone / Computer** moves the current song to the other device
  at the same position; it keeps playing only if it was already playing.
- **Connect**: auto UDP discovery, animated device list, manual `IP[:port]`,
  PIN pairing dialog with wrong-PIN / used-up-PIN / unreachable states,
  remembered address + per-PC key, auto-reconnect, forget PC.
- **PC player** (echoes the mini player): large rounded artwork with placeholder,
  title / artist / album, thin accent seek bar with tabular time labels,
  previous / back 10 s / play-pause (white 44 dp circle) / forward 10 s / next,
  volume slider + mute, "Show on PC", connection chip, disconnect.
- The PC player polls the state every second while visible, extrapolates the position
  locally between polls, refreshes immediately after every command, and stops
  on `onPause`. Hardware volume keys drive the remote volume while the player
  is shown. Network/JSON failures only produce a retry banner; a 401 clears the
  pairing and re-opens the PIN prompt.

## Testing

`build.ps1` checks the APK file itself: package, SDK levels, signatures, alignment and contents.
`tools\qa\verify_apk.ps1` repeats those checks independently. There are no automated tests of the
app's behaviour, so check it by hand on a phone before a release:

- The PC appears under "Nearby PCs", and pairing works with the PIN.
- Play/pause, next, previous, seek, volume and mute work on the PC.
- Playback on the phone continues with the screen locked, and the lock-screen controls work.
- **This phone / Computer** moves the song both ways and keeps its position.
- Unplugging headphones or losing Bluetooth pauses playback on the phone.
- With notification access off, the app still plays music and controls the PC.
