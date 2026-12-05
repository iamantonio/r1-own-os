#!/usr/bin/env bash
# Desktop check of the on-device wake word (macOS): speaks "hey edison" in several
# voices, speeds, quiet and noisy, plus speech and noise that must not trigger, and
# runs them through the same OwwDetector the APK ships. Needs:
#   ./fetch-wakeword.sh --test-runtime
set -euo pipefail
cd "$(dirname "$0")/.."
OWW=third_party/wakeword
JAR=$OWW/test/onnxruntime-1.20.0.jar
[ -f "$JAR" ] || { echo "run ./fetch-wakeword.sh --test-runtime first" >&2; exit 1; }
export JAVA_HOME=${JAVA_HOME:-$HOME/tools/jdk-21.0.13+9/Contents/Home}
W=$(mktemp -d); trap 'rm -rf "$W"' EXIT
say_wav() { say -v "$1" -r "$2" -o "$W/t.aiff" "$3" && afconvert -f WAVE -d LEI16@16000 -c 1 "$W/t.aiff" "$W/$4.wav"; }
for v in Samantha Daniel Karen Moira Tessa; do
  say_wav $v 170 "hey edison" pos_$v
  say_wav $v 230 "hey edison" pos_${v}_fast
  say_wav $v 170 "hey edison, what's the weather today" pos_${v}_cmd
done
say_wav Samantha 175 "hey addison" neg_hey_addison
say_wav Daniel 175 "hey siri" neg_hey_siri
say_wav Samantha 175 "what's the weather like in Chicago today" neg_weather
say_wav Karen 175 "hello there, how are you doing this evening" neg_hello
say_wav Tessa 175 "harvest jars and jams for the market" neg_harvest
say_wav Daniel 175 "edison" neg_edison_alone
say_wav Samantha 175 "hey, are we still on for dinner" neg_hey_dinner
python3 - "$W" <<'PY'
import random, struct, sys, wave
d = sys.argv[1]; r = random.Random(5)
def load(n):
    w = wave.open(f"{d}/{n}.wav"); b = w.readframes(w.getnframes()); w.close()
    return struct.unpack("<%dh" % (len(b) // 2), b)
def save(n, s):
    w = wave.open(f"{d}/{n}.wav", "wb"); w.setnchannels(1); w.setsampwidth(2); w.setframerate(16000)
    w.writeframes(struct.pack("<%dh" % len(s), *[max(-32768, min(32767, int(x))) for x in s])); w.close()
for v in ("Samantha", "Daniel", "Tessa"):
    s = load(f"pos_{v}")
    save(f"pos_{v}_quiet", [x * 0.1 for x in s])
    save(f"pos_{v}_noisy", [x + r.gauss(0, 1500) for x in s])
save("neg_noise_low", [r.gauss(0, 300) for _ in range(48000)])
save("neg_noise_loud", [r.gauss(0, 4000) for _ in range(48000)])
PY
mkdir -p "$W/classes"
"$JAVA_HOME/bin/javac" -nowarn -cp "$JAR" -d "$W/classes" src-oww/com/av/r1/home/OwwDetector.java tests/OwwHarness.java
out=$("$JAVA_HOME/bin/java" -cp "$JAR:$W/classes" com.av.r1.home.OwwHarness "$OWW/models" "$W"/pos_*.wav "$W"/neg_*.wav 2>/dev/null)
echo "$out"
npos=$(echo "$out" | grep -c '^pos_' || true); nneg=$(echo "$out" | grep -c '^neg_' || true)
[ "$npos" = 21 ] && [ "$nneg" = 9 ] || { echo "expected 21 positive and 9 negative results, got $npos and $nneg" >&2; exit 1; }
missed=$(echo "$out" | grep '^pos_' | grep -vc TRIGGER || true)
false_hits=$(echo "$out" | grep '^neg_' | grep -c TRIGGER || true)
echo "missed positives: $missed, false triggers: $false_hits"
echo "$out" | grep -q "^reset-after-detection: .* OK$" || { echo "a reset detector fired again on silence" >&2; exit 1; }
[ "$missed" = 0 ] && [ "$false_hits" = 0 ] && echo "WAKE WORD TEST PASSED"
