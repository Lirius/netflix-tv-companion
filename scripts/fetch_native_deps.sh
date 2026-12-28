#!/usr/bin/env bash
set -euo pipefail

ABI="${1:-all}"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
CACHE_DIR="${CACHE_DIR:-$REPO_ROOT/.cache/native-deps}"
mkdir -p "$CACHE_DIR"

HEV_VERSION="2.18.0"
MIHOMO_VERSION="v1.19.36"

if [ "$ABI" = "all" ]; then
    ABIS=("armeabi-v7a" "arm64-v8a")
else
    ABIS=("$ABI")
fi

AAR_PATH="$CACHE_DIR/hev-socks5-tunnel-$HEV_VERSION.aar"
AAR_DIR="$CACHE_DIR/hev-aar-$HEV_VERSION"
if [ ! -f "$AAR_DIR/jni/armeabi-v7a/libhev-socks5-tunnel.so" ]; then
    if [ ! -f "$AAR_PATH" ]; then
        echo "Downloading hev-socks5-tunnel $HEV_VERSION AAR..."
        curl -fL "https://github.com/heiher/hev-socks5-tunnel/releases/download/$HEV_VERSION/hev-socks5-tunnel.aar" -o "$AAR_PATH"
    fi
    rm -rf "$AAR_DIR"
    mkdir -p "$AAR_DIR"
    unzip -q "$AAR_PATH" -d "$AAR_DIR"
fi

for arch in "${ABIS[@]}"; do
    JNI_DIR="$REPO_ROOT/app/src/main/jniLibs/$arch"
    mkdir -p "$JNI_DIR"
    cp -f "$AAR_DIR/jni/$arch/libhev-socks5-tunnel.so" "$JNI_DIR/libhev-socks5-tunnel.so"

    if [ "$arch" = "armeabi-v7a" ]; then
        ASSET="mihomo-android-armv7-$MIHOMO_VERSION.gz"
    elif [ "$arch" = "arm64-v8a" ]; then
        ASSET="mihomo-android-arm64-v8-$MIHOMO_VERSION.gz"
    else
        echo "Unsupported ABI: $arch" >&2
        exit 1
    fi

    GZ_PATH="$CACHE_DIR/$ASSET"
    BIN_PATH="$CACHE_DIR/libmihomo-$arch-$MIHOMO_VERSION.so"
    if [ ! -f "$BIN_PATH" ]; then
        if [ ! -f "$GZ_PATH" ]; then
            echo "Downloading $ASSET..."
            curl -fL "https://github.com/MetaCubeX/mihomo/releases/download/$MIHOMO_VERSION/$ASSET" -o "$GZ_PATH"
        fi
        gzip -dc "$GZ_PATH" > "$BIN_PATH"
        chmod +x "$BIN_PATH"
    fi
    cp -f "$BIN_PATH" "$JNI_DIR/libmihomo.so"
    echo "Staged $arch native binaries in $JNI_DIR"
done

ls -lh "$REPO_ROOT"/app/src/main/jniLibs/*/*.so
