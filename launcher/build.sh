#!/usr/bin/env bash
# Build + sign the R1 home app with raw SDK tools (no Gradle).
set -euo pipefail

SDK=${ANDROID_SDK_ROOT:-${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}}
BT=$SDK/build-tools/${BUILD_TOOLS:-35.0.0}
JAR=$SDK/platforms/android-${PLATFORM:-35}/android.jar
export JAVA_HOME=${JAVA_HOME:-$HOME/tools/jdk-21.0.13+9/Contents/Home}
PATH=$JAVA_HOME/bin:$PATH

cd "$(dirname "$0")"
rm -rf build
mkdir -p build/classes build/gen build/dex

"$BT/aapt2" compile --dir res -o build/res.zip
"$BT/aapt2" link -o build/unsigned.apk \
  --manifest AndroidManifest.xml \
  -I "$JAR" \
  --java build/gen \
  --min-sdk-version 33 --target-sdk-version 33 \
  build/res.zip

# Generate BuildConfig.java from AndroidManifest.xml so APP_VERSION_CODE/NAME can never drift.
APP_VC=$(grep -o 'android:versionCode="[0-9]*"' AndroidManifest.xml | head -1 | grep -o '[0-9]*')
APP_VN=$(grep -o 'android:versionName="[^"]*"' AndroidManifest.xml | head -1 | cut -d'"' -f2)
if [ -z "$APP_VC" ] || [ -z "$APP_VN" ]; then
  echo "error: could not parse versionCode/versionName from AndroidManifest.xml" >&2
  exit 1
fi
mkdir -p build/gen/com/av/r1/home
cat > build/gen/com/av/r1/home/BuildConfig.java <<EOF
package com.av.r1.home;

public final class BuildConfig {
    public static final int VERSION_CODE = ${APP_VC};
    public static final String VERSION_NAME = "${APP_VN}";
}
EOF

# On-device wake word (openWakeWord + ONNX Runtime), when fetch-wakeword.sh has run.
OWW=third_party/wakeword
CP="$JAR"
SRC_DIRS="src build/gen"
OWW_FILES="onnxruntime/classes.jar onnxruntime/jni/arm64-v8a/libonnxruntime.so onnxruntime/jni/arm64-v8a/libonnxruntime4j_jni.so models/melspectrogram.onnx models/embedding_model.onnx models/hey_edison.onnx"
have_oww=1
for f in $OWW_FILES; do [ -f "$OWW/$f" ] || have_oww=0; done
if [ "$have_oww" = 1 ]; then
  echo "packaging on-device wake word (openWakeWord, ONNX Runtime)"
  CP="$JAR:$OWW/onnxruntime/classes.jar"
  SRC_DIRS="$SRC_DIRS src-oww"
  WITH_OWW=1
else
  echo "no on-device wake word (run ./fetch-wakeword.sh); using the energy fallback"
  WITH_OWW=0
fi

find $SRC_DIRS -name '*.java' > build/sources.txt
javac --release 11 -nowarn -cp "$CP" -d build/classes @build/sources.txt

# Page 4 (AGENTS) model unit tests (sorting, filtering, pagination, date grouping).
mkdir -p build/test-agent
javac --release 11 -nowarn -d build/test-agent \
  tests/stubs/org/json/JSONObject.java tests/stubs/org/json/JSONArray.java \
  src/com/av/r1/home/AgentJobModel.java tests/AgentJobModelTest.java
java -cp build/test-agent com.av.r1.home.AgentJobModelTest

# Living HUD state model unit tests (JSON parsing, null/missing safety, active timer/focus helpers).
mkdir -p build/test-hud
javac --release 11 -nowarn -d build/test-hud \
  tests/stubs/org/json/JSONObject.java tests/stubs/org/json/JSONArray.java \
  src/com/av/r1/home/HudStateModel.java tests/HudStateModelTest.java
java -cp build/test-hud com.av.r1.home.HudStateModelTest

# STREAM / LIFE rich-text Markdown parser tests (no raw ** / ` on screen, TTS cursor offset map).
mkdir -p build/test-md
javac --release 11 -nowarn -d build/test-md \
  src/com/av/r1/home/MarkdownText.java tests/MarkdownTextTest.java
java -cp build/test-md com.av.r1.home.MarkdownTextTest

# Closed-caption model tests (sentence filing, audio-clock cursor, reply-text fallback, linger).
mkdir -p build/test-captions
javac --release 11 -nowarn -d build/test-captions \
  src/com/av/r1/home/CaptionTrack.java tests/CaptionTrackTest.java
java -cp build/test-captions com.av.r1.home.CaptionTrackTest

# Micro-speaker EQ, broadcast compressor/limiter, anti-click fade, and mic HPF tests.
mkdir -p build/test-dsp
javac --release 11 -nowarn -d build/test-dsp \
  src/com/av/r1/home/SpeechDsp.java tests/AudioDspTest.java
java -cp build/test-dsp AudioDspTest

# Muse gadget protocol conformance (test vectors + command IDs from mgcommands.h).
# muse-sdk/ is a gitignored vendored clone, so skip when it isn't there.
VEC="../muse-sdk/protocols/test-vectors"
if [ -d "$VEC" ]; then
  mkdir -p build/test
  javac --release 11 -nowarn -d build/test src/com/av/r1/home/MgProtocolCodec.java tests/MgProtocolConformanceTest.java
  java -cp build/test MgProtocolConformanceTest "$VEC"
else
  echo "skipping MG protocol conformance test (muse-sdk/ not present)"
fi

find build/classes -name '*.class' > build/classes.txt
if [ "$WITH_OWW" = 1 ]; then echo "$OWW/onnxruntime/classes.jar" >> build/classes.txt; fi
"$BT/d8" --min-api 33 --lib "$JAR" --output build/dex @build/classes.txt

( cd build/dex && zip -q -u ../unsigned.apk classes*.dex )
if [ "$WITH_OWW" = 1 ]; then
  mkdir -p build/extra/lib/arm64-v8a build/extra/assets/oww
  cp "$OWW"/onnxruntime/jni/arm64-v8a/*.so build/extra/lib/arm64-v8a/
  cp "$OWW"/models/*.onnx build/extra/assets/oww/
  ( cd build/extra && zip -q -r ../../build/unsigned.apk lib assets )
fi
"$BT/zipalign" -f -p 4 build/unsigned.apk build/aligned.apk

[ -f debug.keystore ] || keytool -genkeypair -v -keystore debug.keystore \
  -storepass android -keypass android -alias r1 -keyalg RSA -keysize 2048 \
  -validity 10000 -dname "CN=R1 Home" >/dev/null 2>&1

"$BT/apksigner" sign --ks debug.keystore --ks-pass pass:android \
  --key-pass pass:android --ks-key-alias r1 --out home.apk build/aligned.apk
"$BT/apksigner" verify home.apk
echo "built: $(pwd)/home.apk"
