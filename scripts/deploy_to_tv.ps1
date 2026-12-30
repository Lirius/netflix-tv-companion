param(
    [Parameter(Mandatory = $true)]
    [string]$Device,
    [string]$AdbPath = "",
    [string]$GradlePath = "",
    [string]$ProfilePath = "",
    [string]$ApkPath = "",
    [switch]$SkipBuild,
    [switch]$SkipNodeSync
)

$ErrorActionPreference = "Stop"
$repoRoot = Split-Path -Parent $PSScriptRoot

function Resolve-Adb([string]$Explicit) {
    if (![string]::IsNullOrWhiteSpace($Explicit)) { return $Explicit }
    $cmd = Get-Command adb -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    foreach ($envVar in @("ANDROID_HOME", "ANDROID_SDK_ROOT")) {
        $sdk = [Environment]::GetEnvironmentVariable($envVar)
        if ($sdk) {
            $cand = Join-Path $sdk "platform-tools\adb.exe"
            if (Test-Path $cand) { return $cand }
        }
    }
    throw "adb not found. Add Android platform-tools to PATH, set ANDROID_HOME, or pass -AdbPath."
}

function Resolve-Gradle([string]$Explicit) {
    if (![string]::IsNullOrWhiteSpace($Explicit)) { return $Explicit }
    $wrapper = Join-Path $repoRoot "gradlew.bat"
    if (Test-Path $wrapper) { return $wrapper }
    $cmd = Get-Command gradle -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    throw "gradle not found. Install Gradle 9+ on PATH or pass -GradlePath."
}

$adb = Resolve-Adb $AdbPath

if ($Device -match ":") {
    & $adb connect $Device
    Start-Sleep -Seconds 1
}

# Detect target TV/projector primary CPU ABI
$abilist = (& $adb -s $Device shell "getprop ro.product.cpu.abilist").Trim()
$targetAbi = if ($abilist -match "arm64-v8a") { "arm64-v8a" } else { "armeabi-v7a" }
Write-Output "Detected target device ABI list: $abilist -> selecting $targetAbi"

if ([string]::IsNullOrWhiteSpace($ApkPath)) {
    $splitApk = Join-Path $repoRoot "app\build\outputs\apk\debug\app-$targetAbi-debug.apk"
    $uniApk = Join-Path $repoRoot "app\build\outputs\apk\debug\app-universal-debug.apk"

    if ((-not $SkipBuild) -or (!(Test-Path $splitApk) -and !(Test-Path $uniApk))) {
        Write-Output "Fetching native binaries ($targetAbi) and building APK..."
        powershell -ExecutionPolicy Bypass -File (Join-Path $PSScriptRoot "fetch_native_deps.ps1") -Abi $targetAbi
        $gradle = Resolve-Gradle $GradlePath
        Push-Location $repoRoot
        try {
            & $gradle assembleDebug --no-daemon
            if ($LASTEXITCODE -ne 0) {
                throw "Gradle build failed with exit code $LASTEXITCODE"
            }
        } finally {
            Pop-Location
        }
    }

    $ApkPath = if (Test-Path $splitApk) { $splitApk } else { $uniApk }
}

if (!(Test-Path $ApkPath)) {
    throw "APK not found at $ApkPath"
}

# Optional XGIMI-only safeguard: prevent background 1080p HEVC ambient wall from hijacking MStar hardware decoder
$xgimiAtm = (& $adb -s $Device shell "pm path com.xgimi.atmosphere").Trim()
if ($xgimiAtm -match "package:") {
    Write-Output "Detected XGIMI ambient wall (com.xgimi.atmosphere); disabling to prevent mid-movie decoder hijack..."
    & $adb -s $Device shell "am force-stop com.xgimi.atmosphere; pm disable-user --user 0 com.xgimi.atmosphere"
}

Write-Output "Installing $ApkPath to $Device..."
& $adb -s $Device install -r $ApkPath
# Wait for Android PackageManager/AccessibilityManagerService async PACKAGE_REPLACED handler to settle
Start-Sleep -Seconds 3

# Grant Doze whitelist, background execution, and VPN activation appops
& $adb -s $Device shell "dumpsys deviceidle whitelist +com.z7x.netflixcompanion"
& $adb -s $Device shell "cmd appops set com.z7x.netflixcompanion RUN_IN_BACKGROUND allow"
& $adb -s $Device shell "cmd appops set com.z7x.netflixcompanion ACTIVATE_VPN allow"

# Preserve any existing enabled accessibility services and force a clean unbind -> sleep 1 -> rebind
$curAcc = (& $adb -s $Device shell "settings get secure enabled_accessibility_services").Trim()
$ourAcc = "com.z7x.netflixcompanion/com.z7x.netflixcompanion.NetflixRemoteService:com.z7x.netflixcompanion/com.z7x.netflixcompanion.NetflixKeepAliveService"
if ([string]::IsNullOrWhiteSpace($curAcc) -or $curAcc -eq "null") {
    $baseAcc = ""
    $newAcc = $ourAcc
} else {
    $others = ($curAcc -split ":" | Where-Object { $_ -and ($_ -notmatch "com\.z7x\.netflixcompanion") }) -join ":"
    $baseAcc = $others
    $newAcc = if ($others) { "${others}:${ourAcc}" } else { $ourAcc }
}

& $adb -s $Device shell "pm grant com.z7x.netflixcompanion android.permission.WRITE_SECURE_SETTINGS"

if ($baseAcc) {
    & $adb -s $Device shell "settings put secure enabled_accessibility_services $baseAcc; settings put secure accessibility_enabled 0; sleep 1; settings put secure enabled_accessibility_services $newAcc; settings put secure accessibility_enabled 1"
} else {
    & $adb -s $Device shell "settings delete secure enabled_accessibility_services; settings put secure accessibility_enabled 0; sleep 1; settings put secure enabled_accessibility_services $newAcc; settings put secure accessibility_enabled 1"
}

if (-not $SkipNodeSync) {
    $pyArgs = @((Join-Path $PSScriptRoot "push_clash_nodes.py"), "--device", $Device, "--adb", $adb)
    if (![string]::IsNullOrWhiteSpace($ProfilePath)) {
        $pyArgs += @("--profile", $ProfilePath)
    }
    python @pyArgs
    if ($LASTEXITCODE -ne 0) {
        throw "Node sync script failed with exit code $LASTEXITCODE"
    }
}

& $adb -s $Device shell "settings delete secure always_on_vpn_app; settings put secure always_on_vpn_app com.z7x.netflixcompanion; settings put secure always_on_vpn_lockdown 0"
& $adb -s $Device shell "am start -n com.z7x.netflixcompanion/.MainActivity --ez reload_vpn true"

Write-Output "Deployment to $Device ($targetAbi) complete!"
