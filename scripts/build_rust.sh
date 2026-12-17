#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
RUST_DIR="$ROOT_DIR/rust"
OUT_DIR="$ROOT_DIR/app/src/main/jniLibs"

# Auto-detect Android NDK if ANDROID_NDK_HOME is not set
if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
    SDK_DIR="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
    if [[ -d "$SDK_DIR/ndk" ]]; then
        LATEST_NDK="$(ls -1 "$SDK_DIR/ndk" | sort -V | tail -n 1)"
        if [[ -n "$LATEST_NDK" ]]; then
            export ANDROID_NDK_HOME="$SDK_DIR/ndk/$LATEST_NDK"
        fi
    fi
fi

if [[ -z "${ANDROID_NDK_HOME:-}" || ! -d "$ANDROID_NDK_HOME" ]]; then
    echo "error: ANDROID_NDK_HOME is not set and no NDK was found under \$ANDROID_HOME/ndk" >&2
    exit 1
fi

PROFILE="${1:-release}"
ABI="${GLIFF_ANDROID_ABI:-arm64-v8a}"
API_LEVEL="${GLIFF_ANDROID_API:-35}"

if [[ "$ABI" == "arm64-v8a" ]]; then
    export RUSTFLAGS="${RUSTFLAGS:+$RUSTFLAGS }-C target-feature=+lse,+rcpc,+crc"
fi

CARGO_FLAGS=()
if [[ "$PROFILE" == "release" ]]; then
    CARGO_FLAGS+=(--release)
fi

echo "Building gliff_space_core ($PROFILE) for ABI=$ABI (API $API_LEVEL) with NDK=$ANDROID_NDK_HOME"
mkdir -p "$OUT_DIR"

cd "$RUST_DIR"
cargo ndk \
    --target "$ABI" \
    --platform "$API_LEVEL" \
    --output-dir "$OUT_DIR" \
    build -p gliff_space_core --lib "${CARGO_FLAGS[@]}"

echo "Built native library:"
ls -lh "$OUT_DIR/$ABI/libgliff_space_core.so"
