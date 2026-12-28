param(
    [ValidateSet("all", "armeabi-v7a", "arm64-v8a")]
    [string]$Abi = "all",
    [string]$CacheDir = ""
)

$ErrorActionPreference = "Stop"

$repoRoot = Split-Path -Parent $PSScriptRoot
if ([string]::IsNullOrWhiteSpace($CacheDir)) {
    $CacheDir = Join-Path $repoRoot ".cache\native-deps"
}
New-Item -ItemType Directory -Force -Path $CacheDir | Out-Null

$hevVersion = "2.18.0"
$mihomoVersion = "v1.19.36"

$abis = if ($Abi -eq "all") { @("armeabi-v7a", "arm64-v8a") } else { @($Abi) }

# 1. Fetch hev-socks5-tunnel 2.18.0 AAR (contains both armeabi-v7a & arm64-v8a .so):
#    - Zero Android 10+ ELF TLS reloc type 17 (100% Android 9 API-28 Bionic compatible)
#    - Pre-2.19.0 (no 65KB jumbo GSO/TSO writes that trigger Linux 4.9 /dev/net/tun ENOBUFS spins)
$aarExtractDir = Join-Path $CacheDir "hev-aar-$hevVersion"
$aarPath = Join-Path $CacheDir "hev-socks5-tunnel-$hevVersion.aar"
if (!(Test-Path (Join-Path $aarExtractDir "jni\armeabi-v7a\libhev-socks5-tunnel.so"))) {
    if (!(Test-Path $aarPath)) {
        Write-Output "Downloading hev-socks5-tunnel $hevVersion AAR..."
        Invoke-WebRequest -Uri "https://github.com/heiher/hev-socks5-tunnel/releases/download/$hevVersion/hev-socks5-tunnel.aar" -OutFile $aarPath
    }
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    Remove-Item -Recurse -Force $aarExtractDir -ErrorAction SilentlyContinue
    [System.IO.Compression.ZipFile]::ExtractToDirectory($aarPath, $aarExtractDir)
}

$mihomoAssetMap = @{
    "armeabi-v7a" = "mihomo-android-armv7-$mihomoVersion.gz"
    "arm64-v8a"   = "mihomo-android-arm64-v8-$mihomoVersion.gz"
}

foreach ($arch in $abis) {
    $jniDir = Join-Path $repoRoot "app\src\main\jniLibs\$arch"
    New-Item -ItemType Directory -Force -Path $jniDir | Out-Null

    # Stage libhev-socks5-tunnel.so
    $hevSrc = Join-Path $aarExtractDir "jni\$arch\libhev-socks5-tunnel.so"
    if (!(Test-Path $hevSrc)) {
        throw "Missing $hevSrc inside hev-socks5-tunnel $hevVersion AAR"
    }
    Copy-Item $hevSrc (Join-Path $jniDir "libhev-socks5-tunnel.so") -Force

    # Fetch & decompress libmihomo.so
    $assetName = $mihomoAssetMap[$arch]
    $gzPath = Join-Path $CacheDir $assetName
    $mihomoCacheBin = Join-Path $CacheDir "libmihomo-$arch-$mihomoVersion.so"
    if (!(Test-Path $mihomoCacheBin)) {
        if (!(Test-Path $gzPath)) {
            Write-Output "Downloading $assetName..."
            Invoke-WebRequest -Uri "https://github.com/MetaCubeX/mihomo/releases/download/$mihomoVersion/$assetName" -OutFile $gzPath
        }
        $inStream = New-Object System.IO.FileStream($gzPath, [System.IO.FileMode]::Open)
        $gzipStream = New-Object System.IO.Compression.GZipStream($inStream, [System.IO.Compression.CompressionMode]::Decompress)
        $outStream = New-Object System.IO.FileStream($mihomoCacheBin, [System.IO.FileMode]::Create)
        try {
            $gzipStream.CopyTo($outStream)
        } finally {
            $outStream.Close()
            $gzipStream.Close()
            $inStream.Close()
        }
    }
    Copy-Item $mihomoCacheBin (Join-Path $jniDir "libmihomo.so") -Force
    Write-Output "Staged $arch native binaries in $jniDir"
}

Get-ChildItem (Join-Path $repoRoot "app\src\main\jniLibs") -Recurse -Filter "*.so" | Select-Object FullName, Length
