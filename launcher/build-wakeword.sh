#!/usr/bin/env bash
# Optional helper: cross-compile libmuse_wakeword_jni.so for Rabbit R1 (arm64-v8a)
# Requires ANDROID_NDK_HOME and Meta's muse_wakeword sources in muse-sdk.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
NDK="${ANDROID_NDK_HOME:-}"
OUT_DIR="$ROOT/launcher/libs/arm64-v8a"
mkdir -p "$OUT_DIR"

if [[ -z "$NDK" ]]; then
  echo "ANDROID_NDK_HOME not set; skipping native wakeword build (pure-Java fallback will be used)."
  exit 0
fi

CC="$(find "$NDK/toolchains/llvm/prebuilt" -name 'aarch64-linux-android33-clang' 2>/dev/null | head -n 1)"
if [[ -z "$CC" ]]; then
  echo "aarch64-linux-android33-clang not found under $NDK"
  exit 1
fi

"$CC" -shared -fPIC -O2 \
  -o "$OUT_DIR/libmuse_wakeword_jni.so" \
  "$ROOT/launcher/jni/muse_wakeword_jni.c"

echo "built: $OUT_DIR/libmuse_wakeword_jni.so"
