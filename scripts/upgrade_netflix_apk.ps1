param(
    [Parameter(Mandatory = $true)]
    [string]$PackagePath,
    [Parameter(Mandatory = $true)]
    [string]$Device,
    [string]$AdbPath = "",
    [string]$ApkSignerPath = ""
)

$ErrorActionPreference = "Stop"

if (!(Test-Path $PackagePath)) {
    throw "File not found: $PackagePath"
}

function Resolve-Tool([string]$Explicit, [string]$Name, [string]$SdkSubGlob) {
    if (![string]::IsNullOrWhiteSpace($Explicit)) { return $Explicit }
    $cmd = Get-Command $Name -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    foreach ($envVar in @("ANDROID_HOME", "ANDROID_SDK_ROOT")) {
        $sdk = [Environment]::GetEnvironmentVariable($envVar)
        if ($sdk) {
            $matches = Get-ChildItem (Join-Path $sdk $SdkSubGlob) -ErrorAction SilentlyContinue | Sort-Object FullName -Descending
            if ($matches) { return $matches[0].FullName }
        }
    }
    throw "$Name not found. Set ANDROID_HOME or add Android SDK tools to PATH."
}

$adb = Resolve-Tool $AdbPath "adb" "platform-tools\adb.exe"
$apksigner = Resolve-Tool $ApkSignerPath "apksigner" "build-tools\*\apksigner.bat"

# Official Netflix, Inc. signing certificate SHA-256 fingerprint
$expectedSha256 = "363863596ea99241eb71b1a985553aa604de3ea3c5f0c546742390e682164e6b"

if ($Device -match ":") {
    & $adb connect $Device
    Start-Sleep -Seconds 1
}

$abilist = (& $adb -s $Device shell "getprop ro.product.cpu.abilist").Trim()
$targetAbi = if ($abilist -match "arm64-v8a") { "arm64-v8a" } else { "armeabi-v7a" }
Write-Output "Target device ABI: $targetAbi ($abilist)"

$item = Get-Item $PackagePath
$workDir = Join-Path ([System.IO.Path]::GetTempPath()) ("netflix-upgrade-" + [System.Guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Force -Path $workDir | Out-Null

try {
    if ($item.Extension -match 'xapk|apkm|zip') {
        Add-Type -AssemblyName System.IO.Compression.FileSystem
        [System.IO.Compression.ZipFile]::ExtractToDirectory($item.FullName, $workDir)
        $abiNames = @("config.$targetAbi.apk", "split_config.$targetAbi.apk")
        $apksToInstall = Get-ChildItem $workDir -Filter "*.apk" | Where-Object {
            $_.Name -in (@("base.apk", "com.netflix.mediaclient.apk", "config.zh.apk", "split_config.zh.apk", "config.en.apk", "split_config.en.apk") + $abiNames) -or $_.Name -match 'dpi\.apk$'
        }
        if (!($apksToInstall | Where-Object { $_.Name -match [regex]::Escape($targetAbi) })) {
            throw "INCOMPATIBLE ARCHIVE: Package does not contain $targetAbi native split required by $Device."
        }
    } else {
        $apksToInstall = @($item)
    }

    Write-Output "=== 1. Verifying Official Netflix, Inc. Signatures ==="
    foreach ($a in $apksToInstall) {
        $certOut = & $apksigner verify --print-certs $a.FullName 2>&1 | Out-String
        if ($certOut -notmatch $expectedSha256) {
            Write-Output $certOut
            throw "SECURITY ABORT: Signature mismatch on $($a.Name)!"
        }
        Write-Output "Verified authentic signature: $($a.Name) ($($a.Length) bytes)"
    }

    Write-Output "=== 2. Upgrading Official Netflix In-Place on $Device ==="
    & $adb -s $Device shell "am force-stop com.netflix.mediaclient"
    if ($apksToInstall.Count -gt 1) {
        $paths = $apksToInstall | ForEach-Object { $_.FullName }
        & $adb -s $Device install-multiple -r @paths
    } else {
        & $adb -s $Device install -r $apksToInstall[0].FullName
    }
    Write-Output "Official Netflix upgraded cleanly!"
} finally {
    Remove-Item -Recurse -Force $workDir -ErrorAction SilentlyContinue
}
