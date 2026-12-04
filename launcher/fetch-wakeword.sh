#!/usr/bin/env bash
# Fetches the on-device wake word ("Hey Jarvis") into launcher/third_party/wakeword
# (gitignored), checking each file against a pinned sha256. build.sh packages them
# when present; without them the launcher builds with the energy-based fallback.
#
#   ONNX Runtime 1.20.0 for Android (MIT)         Maven Central
#   openWakeWord v0.5.1 models                    github.com/dscripka/openWakeWord
#     The openWakeWord code is Apache-2.0; its pretrained models, including
#     hey_jarvis, are CC BY-NC-SA 4.0 (non-commercial, share-alike).
#
# --test-runtime also fetches desktop ONNX Runtime (88 MB) for tests/wakeword-test.sh.
set -euo pipefail
cd "$(dirname "$0")"
OUT=third_party/wakeword
mkdir -p "$OUT/onnxruntime/jni/arm64-v8a" "$OUT/models"
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT

fetch() { # url sha256 dest
  if [ -f "$3" ] && [ "$(shasum -a 256 "$3" | cut -d' ' -f1)" = "$2" ]; then return; fi
  curl -sSL --fail --max-time 600 -o "$TMP/dl" "$1"
  got=$(shasum -a 256 "$TMP/dl" | cut -d' ' -f1)
  [ "$got" = "$2" ] || { echo "checksum mismatch for $1 ($got)" >&2; exit 1; }
  mv "$TMP/dl" "$3"
  echo "fetched $(basename "$3")"
}

OWW=https://github.com/dscripka/openWakeWord/releases/download/v0.5.1
fetch $OWW/melspectrogram.onnx ba2b0e0f8b7b875369a2c89cb13360ff53bac436f2895cced9f479fa65eb176f "$OUT/models/melspectrogram.onnx"
fetch $OWW/embedding_model.onnx 70d164290c1d095d1d4ee149bc5e00543250a7316b59f31d056cff7bd3075c1f "$OUT/models/embedding_model.onnx"
fetch $OWW/hey_jarvis_v0.1.onnx 94a13cfe60075b132f6a472e7e462e8123ee70861bc3fb58434a73712ee0d2cb "$OUT/models/hey_jarvis_v0.1.onnx"

MVN=https://repo1.maven.org/maven2/com/microsoft/onnxruntime
AAR="$OUT/onnxruntime/onnxruntime-android-1.20.0.aar"
fetch $MVN/onnxruntime-android/1.20.0/onnxruntime-android-1.20.0.aar 07a8f71ef890afed8c6087a56220e6d558a492804276ee2dd7cb7f6262242027 "$AAR"
# Only what the R1 (arm64) needs from the AAR.
unzip -q -o -j "$AAR" classes.jar -d "$OUT/onnxruntime"
unzip -q -o -j "$AAR" jni/arm64-v8a/libonnxruntime.so jni/arm64-v8a/libonnxruntime4j_jni.so -d "$OUT/onnxruntime/jni/arm64-v8a"

if [ "${1:-}" = "--test-runtime" ]; then
  mkdir -p "$OUT/test"
  fetch $MVN/onnxruntime/1.20.0/onnxruntime-1.20.0.jar c46608681692b3693914defb42fa3119ad7cb6146870581ece247e0ed5793fe8 "$OUT/test/onnxruntime-1.20.0.jar"
fi
echo "wake word files ready in launcher/$OUT"
