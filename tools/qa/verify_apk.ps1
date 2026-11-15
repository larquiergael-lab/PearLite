# QA: independent APK verification for the Pear Lite Remote Android app.
#
# Usage:
#   pwsh -File tools/qa/verify_apk.ps1 -Apk dist\PearLiteRemote.apk
#   pwsh -File tools/qa/verify_apk.ps1 -Apk dist\PearLiteRemote.apk -OutJson .qa-data\apk.json
#
# Optional:
#   -Sdk <path>            Android SDK root (default: $env:ANDROID_HOME / $env:ANDROID_SDK_ROOT /
#                          %USERPROFILE%\Android\sdk)
#   -BuildTools <path>     build-tools directory (default: newest version in the SDK)
#   -ExpectedPackage       default com.pearlite.remote
#   -ExpectedLabel         default "Pear Lite Remote"
#   -ExpectedMinSdk        default 26
#   -ExpectedTargetSdk     default 35
#
# Prints PASS/FAIL/WARN per check and exits non-zero when anything FAILs.
# Static checks only: no device/emulator is required (and none may be attached).

[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)][string]$Apk,
    [string]$Sdk = '',
    [string]$BuildTools = '',
    [string]$ExpectedPackage = 'com.pearlite.remote',
    [string]$ExpectedLabel = 'Pear Lite Remote',
    [int]$ExpectedMinSdk = 26,
    [int]$ExpectedTargetSdk = 35,
    [string]$OutJson = ''
)

$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.IO.Compression.FileSystem

$script:results = New-Object System.Collections.Generic.List[object]
$script:counts = @{ PASS = 0; FAIL = 0; WARN = 0; SKIP = 0; INFO = 0 }

function Add-Result {
    param([string]$Id, [string]$Status, [string]$Detail = '')
    $line = if ($Detail) { "$Id - $Detail" } else { $Id }
    Write-Host "[$Status] $line"
    $script:counts[$Status] = $script:counts[$Status] + 1
    $script:results.Add([pscustomobject]@{ status = $Status; id = $Id; detail = $Detail })
}
function Check-Pass { param([string]$Id, [string]$Detail = '') Add-Result $Id 'PASS' $Detail }
function Check-Fail { param([string]$Id, [string]$Detail = '') Add-Result $Id 'FAIL' $Detail }
function Check-Warn { param([string]$Id, [string]$Detail = '') Add-Result $Id 'WARN' $Detail }
function Check-Skip { param([string]$Id, [string]$Detail = '') Add-Result $Id 'SKIP' $Detail }
function Check-Info { param([string]$Id, [string]$Detail = '') Add-Result $Id 'INFO' $Detail }

function Write-Summary {
    Write-Host ''
    Write-Host ("=== Summary: {0} PASS, {1} FAIL, {2} WARN, {3} SKIP ===" -f $script:counts.PASS, $script:counts.FAIL, $script:counts.WARN, $script:counts.SKIP)
    $fails = @($script:results | Where-Object { $_.status -eq 'FAIL' })
    if ($fails.Count -gt 0) {
        Write-Host ''
        Write-Host 'FAILURES:'
        foreach ($f in $fails) { Write-Host ("  - {0}: {1}" -f $f.id, $f.detail) }
    }
    if ($OutJson) {
        try {
            $outDir = Split-Path -Parent $OutJson
            if (-not $outDir) { $outDir = '.' }
            if (-not (Test-Path -LiteralPath $outDir)) { New-Item -ItemType Directory -Force -Path $outDir | Out-Null }
            $payload = [pscustomobject]@{
                apk = $ApkPath
                sha256 = $sha
                size = $file.Length
                buildTools = $BuildTools
                finishedAt = (Get-Date).ToUniversalTime().ToString('o')
                counts = $script:counts
                results = $script:results
            }
            $payload | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath $OutJson -Encoding utf8
            # PowerShell 5.1's -Encoding utf8 writes a BOM; rewrite without one for clean JSON.
            try {
                $raw = [System.IO.File]::ReadAllText($OutJson)
                $raw = $raw.TrimStart([char]0xFEFF)
                $fullOut = [System.IO.Path]::GetFullPath((Join-Path (Get-Location).Path $OutJson))
                [System.IO.File]::WriteAllText($fullOut, $raw, (New-Object System.Text.UTF8Encoding($false)))
            } catch {}
            Write-Host "results JSON: $OutJson"
        } catch {
            Write-Host "could not write -OutJson ${OutJson}: $($_.Exception.Message)"
        }
    }
}

# Run a native tool without cmd.exe quoting problems (SDK path contains a space).
# Works on Windows PowerShell 5.1 (no ProcessStartInfo.ArgumentList) and PowerShell 7+.
function Invoke-Native {
    param([string]$Exe, [string[]]$ToolArgs, [int]$TimeoutSec = 180)
    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = $Exe
    $argList = @($ToolArgs)
    if ($psi.PSObject.Properties.Name -contains 'ArgumentList') {
        foreach ($a in $argList) { [void]$psi.ArgumentList.Add([string]$a) }
    } else {
        $parts = @()
        foreach ($a in $argList) {
            $s = [string]$a
            if ($s -match '[\s"]') {
                $escaped = $s -replace '(\\*)"', '$1$1\"'
                $parts += ('"' + $escaped + '"')
            } else {
                $parts += $s
            }
        }
        $psi.Arguments = ($parts -join ' ')
    }
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    $psi.UseShellExecute = $false
    $psi.CreateNoWindow = $true
    $psi.WorkingDirectory = (Get-Location).Path
    try {
        $p = [System.Diagnostics.Process]::Start($psi)
    } catch {
        return [pscustomobject]@{ ExitCode = -2; StdOut = ''; StdErr = "failed to start ${Exe}: $($_.Exception.Message)"; TimedOut = $false }
    }
    $outTask = $p.StandardOutput.ReadToEndAsync()
    $errTask = $p.StandardError.ReadToEndAsync()
    if (-not $p.WaitForExit($TimeoutSec * 1000)) {
        try { $p.Kill() } catch {}
        return [pscustomobject]@{ ExitCode = -1; StdOut = ''; StdErr = 'timed out'; TimedOut = $true }
    }
    $out = $outTask.GetAwaiter().GetResult()
    $err = $errTask.GetAwaiter().GetResult()
    return [pscustomobject]@{ ExitCode = $p.ExitCode; StdOut = $out; StdErr = $err; TimedOut = $false }
}

function First-Match {
    param([string]$Text, [string]$Pattern, [int]$Group = 1)
    $m = [regex]::Match($Text, $Pattern)
    if ($m.Success) { return $m.Groups[$Group].Value }
    return $null
}

# Read an integer attribute from `aapt2 dump xmltree` output. Handles the formats
# `android:minSdkVersion(0x0101020c)=26` and `...=(type 0x10)0x1a`.
function Get-ManifestIntAttr {
    param([string]$Text, [string]$Attr)
    $m = [regex]::Match($Text, "android:$Attr\([^)]*\)\s*=\s*(\d+)(?:\s|$|\()")
    if ($m.Success) { return [int]$m.Groups[1].Value }
    $m = [regex]::Match($Text, "android:$Attr\([^)]*\)\s*=\s*0x([0-9a-fA-F]+)")
    if ($m.Success) { return [Convert]::ToInt32($m.Groups[1].Value, 16) }
    return $null
}

# ------------------------------------------------------------------ locate tools

Write-Host '=== Pear Lite Remote APK verifier ==='
Write-Host "APK: $Apk"
Write-Host ''

if (-not (Test-Path -LiteralPath $Apk -PathType Leaf)) {
    Check-Fail 'apk.exists' "file not found: $Apk"
    Write-Summary
    exit 1
}
$ApkPath = (Resolve-Path -LiteralPath $Apk).Path
$file = Get-Item -LiteralPath $ApkPath
Check-Pass 'apk.exists' "$ApkPath"
Check-Info 'apk.size' ("{0:N0} bytes ({1:N2} MB)" -f $file.Length, ($file.Length / 1MB))
$sha = (Get-FileHash -LiteralPath $ApkPath -Algorithm SHA256).Hash.ToLowerInvariant()
Check-Info 'apk.sha256' $sha

if (-not $Sdk) {
    foreach ($cand in @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT, "$env:USERPROFILE\Android\sdk", "$env:LOCALAPPDATA\Android\Sdk")) {
        if ($cand -and (Test-Path -LiteralPath $cand)) { $Sdk = $cand; break }
    }
}
if (-not $Sdk -or -not (Test-Path -LiteralPath $Sdk)) {
    Check-Fail 'sdk.locate' 'Android SDK not found; pass -Sdk <path>'
    Write-Summary
    exit 1
}
Check-Info 'sdk.path' $Sdk

if (-not $BuildTools) {
    $btRoot = Join-Path $Sdk 'build-tools'
    if (Test-Path -LiteralPath $btRoot) {
        $candidates = Get-ChildItem -LiteralPath $btRoot -Directory |
            Where-Object { $_.Name -match '^\d+(\.\d+)+$' } |
            Sort-Object { [version]$_.Name } -Descending
        foreach ($cand in $candidates) {
            if ((Test-Path -LiteralPath (Join-Path $cand.FullName 'aapt2.exe')) -and
                (Test-Path -LiteralPath (Join-Path $cand.FullName 'zipalign.exe'))) {
                $BuildTools = $cand.FullName
                break
            }
        }
    }
}
if (-not $BuildTools -or -not (Test-Path -LiteralPath $BuildTools)) {
    Check-Fail 'buildtools.locate' "build-tools not found under $Sdk; pass -BuildTools <path>"
    Write-Summary
    exit 1
}
$aapt2 = Join-Path $BuildTools 'aapt2.exe'
$zipalign = Join-Path $BuildTools 'zipalign.exe'
$apksignerJar = Join-Path $BuildTools 'lib\apksigner.jar'
$apksignerBat = Join-Path $BuildTools 'apksigner.bat'
Check-Info 'buildtools.path' "$BuildTools ($(Split-Path -Leaf $BuildTools))"
foreach ($tool in @($aapt2, $zipalign)) {
    if (-not (Test-Path -LiteralPath $tool)) { Check-Fail 'tool.missing' "missing $tool"; Write-Summary; exit 1 }
}
$hasJar = Test-Path -LiteralPath $apksignerJar
if (-not $hasJar -and -not (Test-Path -LiteralPath $apksignerBat)) {
    Check-Fail 'tool.missing' 'apksigner (jar or .bat) not found in build-tools'
    Write-Summary
    exit 1
}

# --------------------------------------------------------------- APK zip structure

Write-Host ''
Write-Host '--- APK container ---'
$zip = $null
try {
    $zip = [System.IO.Compression.ZipFile]::OpenRead($ApkPath)
} catch {
    Check-Fail 'apk.zip' "APK is not a readable zip: $($_.Exception.Message)"
    Write-Summary
    exit 1
}
try {
    $entries = @{}
    foreach ($e in $zip.Entries) { $entries[$e.FullName] = $e }
    Check-Pass 'apk.zip' "$($zip.Entries.Count) zip entries"

    # AndroidManifest.xml
    if (-not $entries.ContainsKey('AndroidManifest.xml')) {
        Check-Fail 'apk.manifest' 'AndroidManifest.xml missing'
    } elseif ($entries['AndroidManifest.xml'].Length -le 0) {
        Check-Fail 'apk.manifest' 'AndroidManifest.xml is empty'
    } else {
        Check-Pass 'apk.manifest' "AndroidManifest.xml $($entries['AndroidManifest.xml'].Length) bytes"
    }

    # resources.arsc
    if (-not $entries.ContainsKey('resources.arsc')) {
        Check-Fail 'apk.resources' 'resources.arsc missing (app resources would not resolve)'
    } elseif ($entries['resources.arsc'].Length -le 0) {
        Check-Fail 'apk.resources' 'resources.arsc is empty'
    } else {
        Check-Pass 'apk.resources' "resources.arsc $($entries['resources.arsc'].Length) bytes"
    }

    # classes.dex (+ multidex) validation
    $dexNames = @($entries.Keys | Where-Object { $_ -match '^classes\d*\.dex$' } | Sort-Object)
    if ($dexNames.Count -eq 0) {
        Check-Fail 'apk.dex' 'no classes.dex in APK (app has no code)'
    } else {
        foreach ($dexName in $dexNames) {
            $entry = $entries[$dexName]
            $dexOk = $true
            $why = ''
            if ($entry.Length -lt 112) {
                $dexOk = $false; $why = "too small ($($entry.Length) bytes)"
            } else {
                $buf = New-Object byte[] 112
                $stream = $entry.Open()
                try {
                    $read = 0
                    while ($read -lt 112) {
                        $n = $stream.Read($buf, $read, 112 - $read)
                        if ($n -le 0) { break }
                        $read += $n
                    }
                } finally { $stream.Dispose() }
                $magic = [System.Text.Encoding]::ASCII.GetString($buf, 0, 8)
                if ($magic.Substring(0, 4) -ne ("dex" + [char]10)) {
                    $dexOk = $false; $why = "bad magic '$magic'"
                } elseif ($magic[7] -ne [char]0 -or $magic.Substring(4, 3) -notmatch '^\d{3}$') {
                    $dexOk = $false; $why = "bad DEX version '$magic'"
                } else {
                    $fileSize = [BitConverter]::ToUInt32($buf, 32)
                    $headerSize = [BitConverter]::ToUInt32($buf, 36)
                    $endian = [BitConverter]::ToUInt32($buf, 40)
                    if ($fileSize -ne [uint32]$entry.Length) { $dexOk = $false; $why = "header file_size=$fileSize but zip entry is $($entry.Length) bytes" }
                    elseif ($headerSize -lt 0x70 -or $headerSize -gt 0x80) { $dexOk = $false; $why = "implausible header_size=0x$('{0:x}' -f $headerSize)" }
                    elseif ($endian -ne 0x12345678) { $dexOk = $false; $why = "bad endian_tag=0x$('{0:x}' -f $endian)" }
                }
            }
            if ($dexOk) {
                $dexVersion = $magic.Substring(4, 3)
                Check-Pass "apk.dex.$dexName" "$dexName $($entry.Length) bytes, valid DEX header (version $dexVersion)"
            }
            else { Check-Fail "apk.dex.$dexName" "$dexName invalid: $why" }
        }
        if ($dexNames.Count -gt 1) { Check-Info 'apk.multidex' "$($dexNames.Count) dex files: $($dexNames -join ', ')" }
    }

    # v1 signature files (informational; apksigner verifies properly below)
    $v1 = @($entries.Keys | Where-Object { $_ -match '^META-INF/.*\.(RSA|DSA|EC)$' })
    $manifestMf = @($entries.Keys | Where-Object { $_ -eq 'META-INF/MANIFEST.MF' })
    if ($v1.Count -gt 0 -and $manifestMf.Count -gt 0) { Check-Info 'apk.v1_files' "JAR signature files present: $($v1 -join ', ')" }
    else { Check-Info 'apk.v1_files' 'no v1 JAR signature files (v2/v3-only signing is fine for minSdk 26)' }

    # native libs (if any): list ABIs; warn about x86-only
    $libs = @($entries.Keys | Where-Object { $_ -match '^lib/([^/]+)/' } | ForEach-Object { ($_ -split '/')[1] } | Sort-Object -Unique)
    if ($libs.Count -gt 0) {
        Check-Info 'apk.native_libs' "ABIs: $($libs -join ', ')"
        if ($libs -notcontains 'arm64-v8a' -and $libs -notcontains 'armeabi-v7a') {
            Check-Warn 'apk.native_libs_abi' 'no ARM ABI present; APK may not run on typical phones'
        }
    }
} finally {
    if ($zip) { $zip.Dispose() }
}

# ------------------------------------------------------------------- signer check

Write-Host ''
Write-Host '--- Signature (apksigner) ---'
function Invoke-ApkSignerVerify {
    param([string]$Floor = '')
    $toolArgs = @('verify', '--verbose', '--print-certs')
    if ($Floor) { $toolArgs += @('--min-sdk-version', $Floor) }
    $toolArgs += $ApkPath
    if ($hasJar) { return Invoke-Native 'java' (@('-jar', $apksignerJar) + $toolArgs) }
    return Invoke-Native $apksignerBat $toolArgs
}
# apksigner only evaluates the v1 (JAR) signature when the verification floor is < 24.
# The app's manifest says minSdk 26, so verify twice: once at the manifest floor (what an
# API>=26 device actually uses) and once at floor 21 to prove the v1 signature is valid.
$sig = Invoke-ApkSignerVerify ''
$sigText = ($sig.StdOut + "`n" + $sig.StdErr)
$sig21 = Invoke-ApkSignerVerify '21'
$sig21Text = ($sig21.StdOut + "`n" + $sig21.StdErr)

if ($sig.ExitCode -ne 0) {
    Check-Fail 'signature.verify' "apksigner verify (manifest minSdk) exited $($sig.ExitCode): $($sigText.Trim())"
} else {
    if ($sigText -match '(?m)^Verifies\s*$') { Check-Pass 'signature.verify' 'apksigner (manifest minSdk): Verifies' }
    else { Check-Pass 'signature.verify' 'apksigner exit 0' }
}

# v1 JAR signature: evaluate at floor 21 (see above).
$v1True = $sig21.ExitCode -eq 0 -and $sig21Text -match 'Verified using v1 scheme[^\r\n]*:\s*true'
if ($v1True) {
    Check-Pass 'signature.v1' 'JAR signing v1: true (verified with --min-sdk-version 21)'
} elseif ($sig21.ExitCode -ne 0) {
    Check-Fail 'signature.v1' "apksigner verify --min-sdk-version 21 exited $($sig21.ExitCode): $($sig21Text.Trim())"
} else {
    Check-Fail 'signature.v1' 'v1 (JAR) signing is false at floor 21; task/build expect v1+v2+v3. (v2/v3 still install on minSdk 26, but the documented v1 JAR signature is missing/invalid)'
}

# v2/v3: evaluated at the manifest floor.
$schemes = @{}
foreach ($n in @(2, 3)) {
    $m = [regex]::Match($sigText, "Verified using v$n scheme[^\r\n]*:\s*(true|false)", 'IgnoreCase')
    if ($m.Success) { $schemes[$n] = ($m.Groups[1].Value -eq 'true') }
}
if (-not $schemes.ContainsKey(2)) { Check-Fail 'signature.v2' 'apksigner did not report v2 result (required for minSdk 26)' }
elseif ($schemes[2]) { Check-Pass 'signature.v2' 'APK Signature Scheme v2: true' }
else { Check-Fail 'signature.v2' 'APK Signature Scheme v2 is false' }
if (-not $schemes.ContainsKey(3)) { Check-Fail 'signature.v3' 'apksigner did not report v3 result' }
elseif ($schemes[3]) { Check-Pass 'signature.v3' 'APK Signature Scheme v3: true' }
else { Check-Fail 'signature.v3' 'APK Signature Scheme v3 is false' }

$certText = if ($sig.ExitCode -eq 0) { $sigText } else { $sig21Text }
$signers = First-Match $certText 'Number of signers:\s*(\d+)'
if ($signers) {
    if ([int]$signers -ge 1) { Check-Pass 'signature.signers' "Number of signers: $signers" }
    else { Check-Fail 'signature.signers' "Number of signers: $signers" }
}
$dn = First-Match $certText 'Signer #1 certificate DN: (.+)'
if ($dn) {
    Check-Info 'signature.cert_dn' $dn.Trim()
    if ($dn -match 'Android Debug|CN=Android Debug') { Check-Warn 'signature.debug_cert' 'APK is signed with the standard Android debug certificate; fine for side-loading, not for distribution' }
    else { Check-Pass 'signature.release_cert' 'certificate is not the standard debug key' }
} else {
    Check-Warn 'signature.cert_dn' 'no certificate DN in apksigner output'
}
$certSha = First-Match $certText 'Signer #1 certificate SHA-256 digest: ([0-9a-fA-F]+)'
if ($certSha) { Check-Info 'signature.cert_sha256' $certSha }
$keyAlg = First-Match $certText 'Signer #1 key algorithm: (\S+)'
if ($keyAlg) { Check-Info 'signature.key_algorithm' $keyAlg }
$keySize = First-Match $certText 'Signer #1 key size \(bits\): (\d+)'
if ($keySize) { Check-Info 'signature.key_size' "$keySize bits" }
# JDK 25 prints native-access warnings for apksigner's conscrypt use; those are noise.
$warningLines = @(($sigText + "`n" + $sig21Text) -split "`r?`n" | Where-Object {
        $_ -match 'WARNING:' -and $_ -notmatch 'restricted method|native-access|loadLibrary|Restricted methods'
    } | Select-Object -First 5)
if ($warningLines.Count -gt 0) {
    Check-Warn 'signature.warnings' ($warningLines -join '; ')
}

# ------------------------------------------------------------------ zipalign check

Write-Host ''
Write-Host '--- zipalign ---'
$za = Invoke-Native $zipalign @('-c', '-v', '4', $ApkPath)
if ($za.ExitCode -eq 0) {
    Check-Pass 'zipalign.verify' 'zipalign -c -v 4: aligned'
} else {
    $tail = (($za.StdOut + "`n" + $za.StdErr) -split "`r?`n" | Where-Object { $_.Trim() } | Select-Object -Last 5) -join '; '
    Check-Fail 'zipalign.verify' "zipalign -c -v 4 exited $($za.ExitCode): $tail"
}

# ------------------------------------------------------------------- badging

Write-Host ''
Write-Host '--- aapt2 badging ---'
$badging = Invoke-Native $aapt2 @('dump', 'badging', $ApkPath)
$badgingText = ($badging.StdOut + "`n" + $badging.StdErr)
if ($badging.ExitCode -ne 0) {
    Check-Fail 'badging.dump' "aapt2 dump badging exited $($badging.ExitCode): $($badgingText.Trim())"
} else {
    Check-Pass 'badging.dump' 'aapt2 dump badging succeeded'

    $packageName = First-Match $badgingText "package: name='([^']*)'"
    if (-not $packageName) { Check-Fail 'badging.package' 'no package name in badging output' }
    elseif ($packageName -eq $ExpectedPackage) { Check-Pass 'badging.package' "package=$packageName" }
    else { Check-Fail 'badging.package' "expected $ExpectedPackage, got $packageName" }

    $versionCode = First-Match $badgingText "versionCode='([^']*)'"
    $versionName = First-Match $badgingText "versionName='([^']*)'"
    if ($versionCode) { Check-Info 'badging.version' "versionCode=$versionCode versionName=$versionName" }

    $label = First-Match $badgingText "application-label:'((?:[^'\\]|\\.)*)'"
    if (-not $label) { Check-Fail 'badging.label' 'no application-label in badging output' }
    elseif ($label -eq $ExpectedLabel) { Check-Pass 'badging.label' "label=$label" }
    else { Check-Fail 'badging.label' "expected '$ExpectedLabel', got '$label'" }

    $minSdk = First-Match $badgingText "minSdkVersion:'(\d+)'"
    if (-not $minSdk) { $minSdk = First-Match $badgingText "sdkVersion:'(\d+)'" }
    if (-not $minSdk) { Check-Fail 'badging.min_sdk' 'no minSdkVersion/sdkVersion in badging output' }
    elseif ([int]$minSdk -eq $ExpectedMinSdk) { Check-Pass 'badging.min_sdk' "minSdk=$minSdk" }
    else { Check-Fail 'badging.min_sdk' "expected $ExpectedMinSdk, got $minSdk" }

    $targetSdk = First-Match $badgingText "targetSdkVersion:'(\d+)'"
    if (-not $targetSdk) { Check-Fail 'badging.target_sdk' 'no targetSdkVersion in badging output' }
    elseif ([int]$targetSdk -eq $ExpectedTargetSdk) { Check-Pass 'badging.target_sdk' "targetSdk=$targetSdk" }
    else { Check-Fail 'badging.target_sdk' "expected $ExpectedTargetSdk, got $targetSdk" }

    $launch = First-Match $badgingText "launchable-activity: name='([^']*)'"
    if (-not $launch) { Check-Fail 'badging.launcher' 'no launchable-activity in badging output (app has no launcher)' }
    else { Check-Pass 'badging.launcher' "launchable-activity=$launch" }

    $icons = @([regex]::Matches($badgingText, "application-icon(?:-\d+)?:'([^']+)'") | ForEach-Object { $_.Groups[1].Value })
    if ($icons.Count -eq 0) {
        $appIcon = First-Match $badgingText "application: .*icon='([^']*)'"
        if ($appIcon) { $icons = @($appIcon) }
    }
    if ($icons.Count -eq 0) { Check-Fail 'badging.icon' 'no application icon in badging output' }
    else { Check-Pass 'badging.icon' "$($icons.Count) icon entr$(if ($icons.Count -eq 1) {'y'} else {'ies'}): $((($icons | Select-Object -Unique) -join ', '))" }

    # permissions
    Write-Host ''
    Write-Host '--- permissions ---'
    $perms = @([regex]::Matches($badgingText, "uses-permission: name='([^']+)'") | ForEach-Object { $_.Groups[1].Value } | Sort-Object -Unique)
    if ($perms.Count -eq 0) {
        Check-Fail 'permissions.none' 'APK declares no permissions (INTERNET missing: LAN HTTP/artwork will fail)'
    } else {
        Check-Info 'permissions.list' ($perms -join ', ')
        if ($perms -contains 'android.permission.INTERNET') { Check-Pass 'permissions.internet' 'INTERNET present' }
        else { Check-Fail 'permissions.internet' 'INTERNET missing (needed for HTTP API + artwork over HTTPS)' }
        $expectedNormal = @('android.permission.INTERNET', 'android.permission.ACCESS_NETWORK_STATE', 'android.permission.ACCESS_WIFI_STATE', 'android.permission.CHANGE_WIFI_MULTICAST_STATE', 'android.permission.VIBRATE', 'android.permission.POST_NOTIFICATIONS', 'android.permission.WAKE_LOCK', 'android.permission.FOREGROUND_SERVICE')
        $scaryRegex = 'CAMERA|RECORD_AUDIO|LOCATION|READ_SMS|SEND_SMS|RECEIVE_SMS|CONTACTS|CALL_LOG|CALL_PHONE|PHONE_STATE|EXTERNAL_STORAGE|MANAGE_EXTERNAL|READ_MEDIA|BODY_SENSORS|PACKAGE_USAGE_STATS|SYSTEM_ALERT_WINDOW|REQUEST_INSTALL_PACKAGES|QUERY_ALL_PACKAGES|BLUETOOTH|NEARBY_WIFI|ACCESS_MEDIA_LOCATION'
        foreach ($p in $perms) {
            if ($expectedNormal -contains $p) { continue }
            if ($p -match $scaryRegex) { Check-Fail 'permissions.scary' "unexpected sensitive permission $p" }
            else { Check-Warn 'permissions.unexpected' "unexpected permission $p" }
        }
        if (-not ($perms | Where-Object { $_ -match $scaryRegex })) { Check-Pass 'permissions.scary' 'no camera/location/storage/phone/SMS/contacts/bluetooth permissions' }
    }
    $features = @([regex]::Matches($badgingText, "uses-feature: name='([^']+)'") | ForEach-Object { $_.Groups[1].Value })
    if ($features.Count -gt 0) { Check-Info 'features.list' ($features -join ', ') }
}

# ------------------------------------------------------- manifest xmltree checks

Write-Host ''
Write-Host '--- manifest (aapt2 xmltree) ---'
$tree = Invoke-Native $aapt2 @('dump', 'xmltree', '--file', 'AndroidManifest.xml', $ApkPath)
$treeText = ($tree.StdOut + "`n" + $tree.StdErr)
if ($tree.ExitCode -ne 0) {
    Check-Fail 'manifest.dump' "aapt2 dump xmltree exited $($tree.ExitCode): $($treeText.Trim())"
} else {
    Check-Pass 'manifest.dump' 'AndroidManifest.xml is a valid compiled-binary XML'
    $lines = $treeText -split "`r?`n"

    function Get-AttrValue {
        param([string[]]$Block, [string]$AttrName)
        $line = $Block | Where-Object { $_ -match "android:$AttrName\(" } | Select-Object -First 1
        if (-not $line) { return $null }
        # aapt2 xmltree formats: `="value" (Raw: "value")`, `=@0x7f020000`, `=true`, `=26`,
        # and older/typed `=(type 0x12)0xffffffff`.
        if ($line -match '=\s*"([^"]*)"') { return $Matches[1] }
        if ($line -match '=\s*@(0x[0-9a-fA-F]+)') { return ('@' + $Matches[1]) }
        if ($line -match '=\s*(true|false)\b') { return $Matches[1] }
        if ($line -match '=\s*(0x[0-9a-fA-F]+|\d+)\s*$') { return $Matches[1] }
        if ($line -match '\)(0x[0-9a-fA-F]+)\s*$') { return $Matches[1] }
        if ($line -match '\)(.+)$') { return $Matches[1].Trim() }
        return $null
    }

    $appBlock = New-Object System.Collections.Generic.List[string]
    $appStart = -1
    for ($i = 0; $i -lt $lines.Count; $i++) {
        if ($lines[$i] -match '^\s*E:\s+application\b') { $appStart = $i; break }
    }
    if ($appStart -ge 0) {
        $baseIndent = ($lines[$appStart] -replace '^(\s*).*', '$1').Length
        for ($j = $appStart; $j -lt $lines.Count; $j++) {
            $line = $lines[$j]
            if ($line.Trim() -eq '') { continue }
            $indent = ($line -replace '^(\s*).*', '$1').Length
            if ($j -ne $appStart -and $indent -le $baseIndent) { break }
            $appBlock.Add($line)
        }
    }

    # cleartext HTTP for the LAN API
    $cleartextLine = $appBlock | Where-Object { $_ -match 'android:usesCleartextTraffic\(' } | Select-Object -First 1
    if ($cleartextLine) {
        if ($cleartextLine -match '0xffffffff|true') { Check-Pass 'manifest.cleartext' 'android:usesCleartextTraffic=true' }
        else { Check-Fail 'manifest.cleartext' "usesCleartextTraffic is false ($cleartextLine) - plain HTTP to the PC would be blocked" }
    } else {
        $nsc = $appBlock | Where-Object { $_ -match 'android:networkSecurityConfig\(' } | Select-Object -First 1
        if ($nsc) { Check-Warn 'manifest.cleartext' 'usesCleartextTraffic not set; networkSecurityConfig present (cleartext depends on that XML - verify it allows http to LAN)' }
        else { Check-Fail 'manifest.cleartext' 'no usesCleartextTraffic and no networkSecurityConfig: Android blocks cleartext HTTP to the LAN API' }
    }
    $debuggable = $appBlock | Where-Object { $_ -match 'android:debuggable\(' } | Select-Object -First 1
    if ($debuggable -and ($debuggable -match '0xffffffff|true')) { Check-Warn 'manifest.debuggable' 'android:debuggable=true in a release APK (should be false/absent)' }
    $allowBackup = $appBlock | Where-Object { $_ -match 'android:allowBackup\(' } | Select-Object -First 1
    if ($allowBackup -and ($allowBackup -match '0xffffffff|true')) {
        Check-Warn 'manifest.allow_backup' 'android:allowBackup=true: the pairing token in SharedPreferences can be auto-backed up to Google cloud (consider false for a credential)'
    }

    # components with intent filters: exported must be explicit (Android 12+ install requirement)
    $components = New-Object System.Collections.Generic.List[object]
    for ($i = 0; $i -lt $lines.Count; $i++) {
        if ($lines[$i] -match '^\s*E:\s+(activity|activity-alias|service|receiver|provider)\b') {
            $baseIndent = ($lines[$i] -replace '^(\s*).*', '$1').Length
            $block = New-Object System.Collections.Generic.List[string]
            $block.Add($lines[$i])
            for ($j = $i + 1; $j -lt $lines.Count; $j++) {
                $line = $lines[$j]
                if ($line.Trim() -eq '') { continue }
                $indent = ($line -replace '^(\s*).*', '$1').Length
                if ($indent -le $baseIndent) { break }
                $block.Add($line)
            }
            $type = $Matches[1]
            $name = Get-AttrValue -Block $block.ToArray() -AttrName 'name'
            $exportedRaw = Get-AttrValue -Block $block.ToArray() -AttrName 'exported'
            $exported = $null
            if ($exportedRaw -ne $null) {
                if ($exportedRaw -match '^0xffffffff$|^0x1$|^true$') { $exported = $true }
                elseif ($exportedRaw -match '^0x0+$|^false$') { $exported = $false }
            }
            $hasFilter = @($block | Where-Object { $_ -match '^\s*E:\s+intent-filter\b' }).Count -gt 0
            $components.Add([pscustomobject]@{ type = $type; name = $name; exported = $exported; hasFilter = $hasFilter })
        }
    }
    if ($components.Count -gt 0) { Check-Info 'manifest.components' "$($components.Count) component(s): $(($components | ForEach-Object { "$($_.type) $($_.name)" }) -join ', ')" }

    # launcher activity must be exported=true
    $launcherName = $launch
    if ($launcherName) {
        $launcher = $components | Where-Object { $_.name -eq $launcherName } | Select-Object -First 1
        if (-not $launcher) {
            $launcher = $components | Where-Object { $_.hasFilter -and $_.type -match 'activity' } | Select-Object -First 1
        }
        if (-not $launcher) { Check-Fail 'manifest.launcher_exported' "launcher activity '$launcherName' not found in manifest components" }
        elseif ($launcher.exported -eq $true) { Check-Pass 'manifest.launcher_exported' "launcher $($launcher.name) exported=true" }
        elseif ($launcher.exported -eq $false) { Check-Fail 'manifest.launcher_exported' "launcher $($launcher.name) exported=false (cannot be launched)" }
        else { Check-Fail 'manifest.launcher_exported' "launcher $($launcher.name) has no explicit android:exported (Android 12+ refuses to install)" }
        if ($launcher -and $launcher.hasFilter) { Check-Pass 'manifest.launcher_filter' 'launcher activity has an intent-filter' }
        elseif ($launcher) { Check-Fail 'manifest.launcher_filter' 'launcher activity has no intent-filter' }
    }
    $missingExported = @($components | Where-Object { $_.hasFilter -and $_.exported -eq $null })
    if ($missingExported.Count -gt 0) {
        Check-Fail 'manifest.exported_explicit' "components with intent-filter but no explicit android:exported: $(($missingExported | ForEach-Object { "$($_.type) $($_.name)" }) -join ', ')"
    } else {
        Check-Pass 'manifest.exported_explicit' 'every component with an intent-filter has explicit android:exported'
    }
    $extraExported = @($components | Where-Object { $_.hasFilter -and $_.exported -eq $true -and $_.name -ne $launcherName })
    if ($extraExported.Count -gt 0) {
        Check-Warn 'manifest.extra_exported' "other exported components: $(($extraExported | ForEach-Object { "$($_.type) $($_.name)" }) -join ', ')"
    }
    $exportedTrueNoFilter = @($components | Where-Object { $_.exported -eq $true -and -not $_.hasFilter })
    if ($exportedTrueNoFilter.Count -gt 0) {
        Check-Warn 'manifest.exported_unnecessary' "exported=true without intent-filter: $(($exportedTrueNoFilter | ForEach-Object { "$($_.type) $($_.name)" }) -join ', ')"
    }

    # uses-sdk cross-check against badging
    $minFromTree = Get-ManifestIntAttr -Text $treeText -Attr 'minSdkVersion'
    if ($minFromTree -ne $null) {
        if ($minSdk -and [int]$minSdk -ne $minFromTree) { Check-Fail 'manifest.min_sdk_consistent' "badging minSdk=$minSdk but manifest says $minFromTree" }
        else { Check-Pass 'manifest.min_sdk_consistent' "manifest minSdkVersion=$minFromTree" }
    } else {
        Check-Warn 'manifest.min_sdk_consistent' 'no android:minSdkVersion attribute found in manifest xmltree'
    }
    $targetFromTree = Get-ManifestIntAttr -Text $treeText -Attr 'targetSdkVersion'
    if ($targetFromTree -ne $null) {
        if ($targetSdk -and [int]$targetSdk -ne $targetFromTree) { Check-Fail 'manifest.target_sdk_consistent' "badging targetSdk=$targetSdk but manifest says $targetFromTree" }
        else { Check-Pass 'manifest.target_sdk_consistent' "manifest targetSdkVersion=$targetFromTree" }
    } else {
        Check-Warn 'manifest.target_sdk_consistent' 'no android:targetSdkVersion attribute found in manifest xmltree'
    }
}

# ----------------------------------------------------------- device availability

Write-Host ''
Write-Host '--- runtime install (best effort) ---'
$adb = Join-Path $Sdk 'platform-tools\adb.exe'
if (Test-Path -LiteralPath $adb) {
    $devices = Invoke-Native $adb @('devices')
    $deviceLines = @(($devices.StdOut -split "`r?`n") | Where-Object { $_ -match "^\S+\s+device$" })
    if ($deviceLines.Count -eq 0) {
        Check-Skip 'device.install' 'no Android device/emulator attached - static structure checks only (install/runtime not tested)'
    } else {
        $serial = ($deviceLines[0] -split '\s+')[0]
        Check-Info 'device.attached' "$serial"
        $install = Invoke-Native $adb @('-s', $serial, 'install', '-r', $ApkPath) 90000
        $installText = ($install.StdOut + ' ' + $install.StdErr).Trim()
        if ($install.ExitCode -eq 0 -and $installText -match 'Success') { Check-Pass 'device.install' 'adb install -r: Success' }
        else { Check-Fail 'device.install' "adb install failed ($($install.ExitCode)): $installText" }
    }
} else {
    Check-Skip 'device.install' "adb not found at $adb - install not tested"
}

# ------------------------------------------------------------ summary

if ($script:counts.FAIL -gt 0) { Write-Summary; exit 1 } else { Write-Summary; exit 0 }
