<#
.SYNOPSIS
  Builds the signed Pear Lite Remote APK into dist\PearLiteRemote.apk.

.DESCRIPTION
  Plain, offline, deterministic Android build with no Gradle:
    aapt2 compile/link -> javac -> d8 -> add classes.dex -> zipalign -> apksigner.
  Uses only the Android SDK + the JDK. Launcher icons are generated from
  ..\assets\src\icon.png with System.Drawing, so no checked-in binaries are needed.

.EXAMPLE
  pwsh -NoProfile -ExecutionPolicy Bypass -File .\android\build.ps1
  ..\android\build.ps1 -Install     # build, then adb install -r if a phone is attached
  ..\android\build.ps1 -Release     # sign with the private release key; asks for its password
#>
param([switch]$Install, [switch]$Release)

$ErrorActionPreference = 'Continue'
$android = $PSScriptRoot
$root = Split-Path -Parent $android
$build = Join-Path $android 'build'
$dist = Join-Path $root 'dist'
$res = Join-Path $android 'res'
$src = Join-Path $android 'src'
$keystore = Join-Path $android 'keystore\pearlite.jks'
$apk = Join-Path $dist 'PearLiteRemote.apk'
if ($Release) {
    # The release key lives outside the repository and is never created here: losing or
    # replacing it means installed copies can no longer be updated.
    $keystore = if ($env:PEARLITE_KEYSTORE) { $env:PEARLITE_KEYSTORE } else { Join-Path $env:USERPROFILE '.pearlite\release.jks' }
}

function Fail([string]$Message) {
    Write-Host "FAIL: $Message" -ForegroundColor Red
    exit 1
}

function Pass([string]$Message) {
    Write-Host "PASS: $Message" -ForegroundColor Green
}

function Invoke-Native([string]$Label, [string]$Exe, [string[]]$Arguments) {
    Write-Host "==> $Label" -ForegroundColor Cyan
    & $Exe @Arguments
    $code = $LASTEXITCODE
    if ($code -ne 0) { Fail "$Label (exit code $code)" }
    Pass $Label
}

function Capture([string]$Exe, [string[]]$Arguments) {
    $out = & $Exe @Arguments 2>&1 | Out-String
    return [pscustomobject]@{ ExitCode = $LASTEXITCODE; Output = $out }
}

function Find-Sdk {
    foreach ($candidate in @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT, (Join-Path $env:LOCALAPPDATA 'Android\Sdk'), (Join-Path $env:USERPROFILE 'Android\sdk'))) {
        if ($candidate -and (Test-Path (Join-Path $candidate 'platforms'))) { return $candidate }
    }
    return $null
}

if ($Release -and -not (Test-Path $keystore)) {
    Fail "Release key not found: $keystore. See 'Release signing' in android\README.md."
}

# ---------------------------------------------------------------- toolchain ---
$sdk = Find-Sdk
if (-not $sdk) { Fail 'Android SDK not found. Set ANDROID_HOME or pass it in the environment.' }

$platform = Get-ChildItem (Join-Path $sdk 'platforms') -Directory |
    Where-Object { Test-Path (Join-Path $_.FullName 'android.jar') } |
    Sort-Object { [int]($_.Name -replace '^android-', '') } |
    Select-Object -Last 1
if (-not $platform) { Fail "No Android platform with android.jar under $sdk\platforms" }
$androidJar = Join-Path $platform.FullName 'android.jar'
if (-not (Test-Path $androidJar)) { Fail "Missing $androidJar" }

$bt = Get-ChildItem (Join-Path $sdk 'build-tools') -Directory |
    Where-Object { (Test-Path (Join-Path $_.FullName 'aapt2.exe')) -and (Test-Path (Join-Path $_.FullName 'd8.bat')) } |
    Sort-Object { try { [version]$_.Name } catch { [version]'0.0' } } |
    Select-Object -Last 1
if (-not $bt) { Fail "No usable build-tools (need aapt2.exe + d8.bat) under $sdk\build-tools" }
$aapt2 = Join-Path $bt.FullName 'aapt2.exe'
$zipalign = Join-Path $bt.FullName 'zipalign.exe'
$apksigner = Join-Path $bt.FullName 'apksigner.bat'
$d8 = Join-Path $bt.FullName 'd8.bat'
foreach ($tool in @($aapt2, $zipalign, $apksigner, $d8)) {
    if (-not (Test-Path $tool)) { Fail "Missing build tool: $tool" }
}

$javac = (Get-Command javac -ErrorAction SilentlyContinue).Source
if (-not $javac) { Fail 'javac not found in PATH (install a JDK 17+).' }
$keytool = $null
$keytoolCmd = Get-Command keytool -ErrorAction SilentlyContinue
if ($keytoolCmd) {
    $keytool = $keytoolCmd.Source
} else {
    $candidates = @()
    if ($env:JAVA_HOME) { $candidates += (Join-Path $env:JAVA_HOME 'bin\keytool.exe') }
    $candidates += @(Get-ChildItem 'C:\Program Files\Java\jdk-*\bin\keytool.exe' -ErrorAction SilentlyContinue | Sort-Object FullName -Descending | ForEach-Object FullName)
    $candidates += @(Get-ChildItem 'C:\Program Files\Eclipse Adoptium\jdk-*\bin\keytool.exe' -ErrorAction SilentlyContinue | Sort-Object FullName -Descending | ForEach-Object FullName)
    $keytool = $candidates | Where-Object { Test-Path $_ } | Select-Object -First 1
}
if (-not $keytool) { Fail 'keytool not found in PATH or under Program Files\Java (needed for signing).' }

Write-Host "SDK:          $sdk"
Write-Host "Platform:     $($platform.Name)  ($androidJar)"
Write-Host "Build-tools:  $($bt.Name)"
Write-Host "javac:        $javac"
Write-Host "keytool:      $keytool"
Write-Host ""

# ------------------------------------------------------------------- clean ---
if (Test-Path $build) { Remove-Item $build -Recurse -Force }
New-Item -ItemType Directory -Force $build, (Join-Path $build 'gen'), (Join-Path $build 'classes'), (Join-Path $build 'dex'), $dist | Out-Null

# ------------------------------------------------------------------- icons ---
# Launcher art is regenerated from assets\src\icon.png so the APK has real
# mipmap assets (and an adaptive icon) without checking in binaries.
$iconSource = Join-Path $root 'assets\src\icon.png'
if (Test-Path $iconSource) {
    Add-Type -AssemblyName System.Drawing
    $sourceImage = [System.Drawing.Image]::FromFile($iconSource)
    try {
        function Save-Png([System.Drawing.Bitmap]$Bitmap, [string]$Path) {
            $dir = Split-Path -Parent $Path
            New-Item -ItemType Directory -Force $dir | Out-Null
            $Bitmap.Save($Path, [System.Drawing.Imaging.ImageFormat]::Png)
        }
        function New-LauncherPng([string]$Path, [int]$Size) {
            $bmp = New-Object System.Drawing.Bitmap($Size, $Size, [System.Drawing.Imaging.PixelFormat]::Format32bppArgb)
            $g = [System.Drawing.Graphics]::FromImage($bmp)
            $g.CompositingMode = [System.Drawing.Drawing2D.CompositingMode]::SourceCopy
            $g.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
            $g.PixelOffsetMode = [System.Drawing.Drawing2D.PixelOffsetMode]::HighQuality
            $g.Clear([System.Drawing.Color]::Transparent)
            $g.DrawImage($sourceImage, (New-Object System.Drawing.Rectangle(0, 0, $Size, $Size)))
            $g.Dispose()
            Save-Png $bmp $Path
            $bmp.Dispose()
        }
        function New-AdaptiveForeground([string]$Path, [int]$CanvasSize) {
            $bmp = New-Object System.Drawing.Bitmap($CanvasSize, $CanvasSize, [System.Drawing.Imaging.PixelFormat]::Format32bppArgb)
            $g = [System.Drawing.Graphics]::FromImage($bmp)
            $g.CompositingMode = [System.Drawing.Drawing2D.CompositingMode]::SourceCopy
            $g.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
            $g.PixelOffsetMode = [System.Drawing.Drawing2D.PixelOffsetMode]::HighQuality
            $g.Clear([System.Drawing.Color]::Transparent)
            # Adaptive icons crop to a 72/108dp circle: keep the pear inside the safe zone.
            $inner = [int]($CanvasSize * 0.62)
            $offset = [int](($CanvasSize - $inner) / 2)
            $g.DrawImage($sourceImage, (New-Object System.Drawing.Rectangle($offset, $offset, $inner, $inner)))
            $g.Dispose()
            Save-Png $bmp $Path
            $bmp.Dispose()
        }
        $scale = @{ mdpi = 1.0; hdpi = 1.5; xhdpi = 2.0; xxhdpi = 3.0; xxxhdpi = 4.0 }
        foreach ($density in $scale.Keys) {
            $factor = $scale[$density]
            $launcher = [int](48 * $factor)
            New-LauncherPng (Join-Path $res "mipmap-$density\ic_launcher.png") $launcher
            New-LauncherPng (Join-Path $res "mipmap-$density\ic_launcher_round.png") $launcher
            New-LauncherPng (Join-Path $res "drawable-$density\pear_logo.png") ([int](56 * $factor))
            New-AdaptiveForeground (Join-Path $res "drawable-$density\ic_launcher_foreground.png") ([int](108 * $factor))
        }
        Pass 'launcher icons generated from assets\src\icon.png'
    } finally {
        $sourceImage.Dispose()
    }
} elseif (-not (Test-Path (Join-Path $res 'mipmap-xxxhdpi\ic_launcher.png'))) {
    Fail "No assets\src\icon.png and no checked-in launcher icons under $res"
} else {
    Write-Host '==> using checked-in launcher icons' -ForegroundColor Cyan
    Pass 'launcher icons present'
}

# ------------------------------------------------------------- aapt2 compile ---
Invoke-Native 'aapt2 compile res -> build\res.zip' $aapt2 @('compile', '--dir', $res, '-o', (Join-Path $build 'res.zip'))

# -------------------------------------------------------------- aapt2 link ----
Invoke-Native 'aapt2 link -> build\app-unsigned.apk' $aapt2 @(
    'link',
    '-o', (Join-Path $build 'app-unsigned.apk'),
    '-I', $androidJar,
    '--manifest', (Join-Path $android 'AndroidManifest.xml'),
    '--java', (Join-Path $build 'gen'),
    '-R', (Join-Path $build 'res.zip'),
    '--auto-add-overlay'
)

# ------------------------------------------------------------------ javac ----
$javaSources = @()
$javaSources += @(Get-ChildItem $src -Recurse -Filter *.java -ErrorAction SilentlyContinue | ForEach-Object FullName)
$javaSources += @(Get-ChildItem (Join-Path $build 'gen') -Recurse -Filter *.java -ErrorAction SilentlyContinue | ForEach-Object FullName)
if (-not $javaSources -or $javaSources.Count -eq 0) { Fail "No Java sources found under $src" }
Write-Host "==> javac ($($javaSources.Count) source files)" -ForegroundColor Cyan
& $javac '--release' '17' '-encoding' 'UTF-8' '-classpath' $androidJar '-d' (Join-Path $build 'classes') @javaSources
if ($LASTEXITCODE -ne 0) { Fail 'javac' }
Pass "javac ($($javaSources.Count) source files)"

# -------------------------------------------------------------------- d8 ----
$classFiles = @(Get-ChildItem (Join-Path $build 'classes') -Recurse -Filter *.class | ForEach-Object FullName)
if (-not $classFiles -or $classFiles.Count -eq 0) { Fail 'No .class files produced by javac' }
Write-Host "==> d8 ($($classFiles.Count) class files)" -ForegroundColor Cyan
# d8.bat goes through cmd.exe, which limits a command line to 8191 characters. Passing every
# class file directly breaks that when the repository is in a long path, so use an argument file.
$classList = Join-Path $build 'd8-classes.txt'
[System.IO.File]::WriteAllLines($classList, [string[]]$classFiles)
& $d8 '--release' '--min-api' '26' '--lib' $androidJar '--output' (Join-Path $build 'dex') "@$classList"
if ($LASTEXITCODE -ne 0) { Fail 'd8' }
if (-not (Test-Path (Join-Path $build 'dex\classes.dex'))) { Fail 'd8 did not produce build\dex\classes.dex' }
Pass "d8 -> build\dex\classes.dex ($([math]::Round((Get-Item (Join-Path $build 'dex\classes.dex')).Length / 1KB, 1)) KB)"

# ------------------------------------------------- add classes.dex to the APK ---
Write-Host '==> add classes.dex to APK' -ForegroundColor Cyan
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
$unsignedApk = Join-Path $build 'app-unsigned.apk'
$zip = [System.IO.Compression.ZipFile]::Open($unsignedApk, [System.IO.Compression.ZipArchiveMode]::Update)
try {
    $existing = $zip.GetEntry('classes.dex')
    if ($existing) { $existing.Delete() }
    $entry = $zip.CreateEntry('classes.dex', [System.IO.Compression.CompressionLevel]::Optimal)
    $stream = $entry.Open()
    try {
        $dexBytes = [System.IO.File]::ReadAllBytes((Join-Path $build 'dex\classes.dex'))
        $stream.Write($dexBytes, 0, $dexBytes.Length)
    } finally { $stream.Dispose() }
} finally { $zip.Dispose() }
Pass 'classes.dex packaged'

# --------------------------------------------------------------- zipalign ----
$alignedApk = Join-Path $build 'app-aligned.apk'
Invoke-Native 'zipalign -f 4' $zipalign @('-f', '4', $unsignedApk, $alignedApk)

# --------------------------------------------------------- keystore + sign ----
if (-not (Test-Path $keystore)) {
    New-Item -ItemType Directory -Force (Split-Path -Parent $keystore) | Out-Null
    Invoke-Native 'generate signing keystore' $keytool @(
        '-genkeypair',
        '-keystore', $keystore,
        '-alias', 'pearlite',
        '-storepass', 'pearlite',
        '-keypass', 'pearlite',
        '-keyalg', 'RSA',
        '-keysize', '2048',
        '-validity', '10000',
        '-dname', 'CN=Pear Lite Remote,O=Pear Lite,C=US',
        '-noprompt'
    )
} else {
    Pass 'signing keystore already present'
}
if (Test-Path $apk) { Remove-Item $apk -Force }
# Release: use PEARLITE_KEYSTORE_PASSWORD when set (automation), otherwise apksigner asks.
$passArgs = if (-not $Release) { @('--ks-pass', 'pass:pearlite', '--key-pass', 'pass:pearlite') }
    elseif ($env:PEARLITE_KEYSTORE_PASSWORD) { @('--ks-pass', 'env:PEARLITE_KEYSTORE_PASSWORD') }
    else { @() }
# --min-sdk-version 21: the APK manifest still declares minSdk 26, but telling
# apksigner to produce/verify the legacy JAR (v1) signature as well means the
# APK is signed with all three schemes and can be inspected with v1 enabled.
Invoke-Native 'apksigner sign -> dist\PearLiteRemote.apk' $apksigner (@(
    'sign',
    '--ks', $keystore,
    '--ks-key-alias', 'pearlite'
) + $passArgs + @(
    '--v1-signing-enabled', 'true',
    '--v2-signing-enabled', 'true',
    '--v3-signing-enabled', 'true',
    '--min-sdk-version', '21',
    '--out', $apk,
    $alignedApk
))
if (-not (Test-Path $apk)) { Fail "apksigner did not produce $apk" }

# ------------------------------------------------------------- verification ----
Write-Host ''
Write-Host '=== verification ===' -ForegroundColor White

$badging = Capture $aapt2 @('dump', 'badging', $apk)
if ($badging.ExitCode -ne 0) { Fail 'aapt2 dump badging failed' }
Write-Host $badging.Output

function Assert-Badging([string]$Needle, [string]$Label) {
    if ($badging.Output -notmatch [regex]::Escape($Needle)) { Fail "badging: $Label - expected '$Needle'" }
    Pass "badging: $Label"
}
Assert-Badging "package: name='com.pearlite.remote'" 'package id'
Assert-Badging "sdkVersion:'26'" 'minSdk 26'
Assert-Badging "targetSdkVersion:'35'" 'targetSdk 35'
Assert-Badging "application-label:'Pear Lite Remote'" 'label'
Assert-Badging "launchable-activity: name='com.pearlite.remote.MainActivity'" 'launcher activity'
Assert-Badging "uses-permission: name='android.permission.INTERNET'" 'INTERNET permission'
Assert-Badging "uses-permission: name='android.permission.CHANGE_WIFI_MULTICAST_STATE'" 'Wi-Fi multicast permission (UDP discovery)'
if ($badging.Output -notmatch "application-icon-\d+:'res/mipmap") { Fail 'badging: no mipmap launcher icon' }
Pass 'badging: mipmap launcher icon'

$manifestTree = Capture $aapt2 @('dump', 'xmltree', '--file', 'AndroidManifest.xml', $apk)
if ($manifestTree.ExitCode -ne 0) { Fail 'aapt2 dump xmltree failed' }
if ($manifestTree.Output -notmatch 'usesCleartextTraffic') { Fail 'manifest: usesCleartextTraffic missing' }
Pass 'manifest: usesCleartextTraffic present'
if ($manifestTree.Output -notmatch 'minSdkVersion') { Fail 'manifest: minSdkVersion missing' }
Pass 'manifest: minSdkVersion present'

# The APK is signed with v1+v2+v3. apksigner only verifies the v1 signature
# when the verification floor is below 24, so run it once at 21 (proves the v1
# JAR signature) and once with the manifest defaults (proves v2/v3 on API 26+).
$verify = Capture $apksigner @('verify', '--verbose', '--print-certs', '--min-sdk-version', '21', $apk)
Write-Host $verify.Output
if ($verify.ExitCode -ne 0) { Fail 'apksigner verify failed' }
foreach ($scheme in @('v1 scheme (JAR signing): true', 'v2 scheme (APK Signature Scheme v2): true', 'v3 scheme (APK Signature Scheme v3): true')) {
    if ($verify.Output -notmatch [regex]::Escape($scheme)) { Fail "apksigner verify: '$scheme' missing" }
}
Pass 'apksigner verify: v1+v2+v3 signatures valid'

$verifyDefault = Capture $apksigner @('verify', '--verbose', $apk)
if ($verifyDefault.ExitCode -ne 0) { Fail 'apksigner verify (manifest minSdk 26) failed' }
if ($verifyDefault.Output -notmatch 'v2 scheme \(APK Signature Scheme v2\): true') { Fail 'apksigner verify: v2 missing at minSdk 26' }
if ($verifyDefault.Output -notmatch 'v3 scheme \(APK Signature Scheme v3\): true') { Fail 'apksigner verify: v3 missing at minSdk 26' }
Pass 'apksigner verify at minSdk 26: v2+v3 valid (v1 correctly not required)'

$alignCheck = Capture $zipalign @('-c', '-v', '4', $apk)
if ($alignCheck.ExitCode -ne 0) { Fail 'zipalign -c -v 4 failed' }
Pass 'zipalign 4-byte alignment verified'

$zipCheck = [System.IO.Compression.ZipFile]::OpenRead($apk)
try {
    $entries = @($zipCheck.Entries | ForEach-Object FullName)
} finally { $zipCheck.Dispose() }
foreach ($required in @('AndroidManifest.xml', 'classes.dex', 'resources.arsc')) {
    if ($entries -notcontains $required) { Fail "APK is missing $required" }
}
if (-not ($entries | Where-Object { $_ -like 'res/mipmap-*' })) { Fail 'APK has no mipmap resources' }
Pass 'APK entries: manifest + classes.dex + resources.arsc + mipmap'

$hash = (Get-FileHash $apk -Algorithm SHA256).Hash
$bytes = (Get-Item $apk).Length
Write-Host ''
Write-Host "APK:     $apk"
Write-Host "Size:    $bytes bytes ($([math]::Round($bytes / 1KB, 1)) KB)"
Write-Host "SHA256:  $hash"
Write-Host "Package: com.pearlite.remote   versionName 0.2.0   minSdk 26   targetSdk 35"
Write-Host ''
Pass 'BUILD OK'

if ($Install) {
    $adb = Join-Path $sdk 'platform-tools\adb.exe'
    if (-not (Test-Path $adb)) { Write-Host "SKIP: $adb not found" -ForegroundColor Yellow; exit 0 }
    $devices = Capture $adb @('devices')
    if ($devices.Output -match '\sdevice\s*$' -or $devices.Output -match '\sdevice\r?\n') {
        Invoke-Native 'adb install -r' $adb @('install', '-r', $apk)
    } else {
        Write-Host 'SKIP: no adb device connected' -ForegroundColor Yellow
    }
}
