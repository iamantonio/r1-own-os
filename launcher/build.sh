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

find src build/gen -name '*.java' > build/sources.txt
javac --release 11 -nowarn -cp "$JAR" -d build/classes @build/sources.txt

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
"$BT/d8" --min-api 33 --lib "$JAR" --output build/dex @build/classes.txt

( cd build/dex && zip -q -u ../unsigned.apk classes.dex )
"$BT/zipalign" -f -p 4 build/unsigned.apk build/aligned.apk

[ -f debug.keystore ] || keytool -genkeypair -v -keystore debug.keystore \
  -storepass android -keypass android -alias r1 -keyalg RSA -keysize 2048 \
  -validity 10000 -dname "CN=R1 Home" >/dev/null 2>&1

"$BT/apksigner" sign --ks debug.keystore --ks-pass pass:android \
  --key-pass pass:android --ks-key-alias r1 --out home.apk build/aligned.apk
"$BT/apksigner" verify home.apk
echo "built: $(pwd)/home.apk"
