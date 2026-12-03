#!/usr/bin/env bash
# Build launcher/home.apk and publish it to ota/ for Tailscale OTA self-update.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
"$ROOT/launcher/build.sh"

APK="$ROOT/launcher/home.apk"
OTA_DIR="$ROOT/ota"
mkdir -p "$OTA_DIR"
cp "$APK" "$OTA_DIR/home.apk"

SHA=$(shasum -a 256 "$OTA_DIR/home.apk" | awk '{print $1}')
SIZE=$(stat -f%z "$OTA_DIR/home.apk")
VC=$(grep -o 'versionCode="[0-9]*"' "$ROOT/launcher/AndroidManifest.xml" | grep -o '[0-9]*')
VN=$(grep -o 'versionName="[^"]*"' "$ROOT/launcher/AndroidManifest.xml" | cut -d'"' -f2)
NOTES="${1:-R1 AI Thin client update}"
NOW=$(date -u +"%Y-%m-%dT%H:%M:%SZ")

cat > "$OTA_DIR/latest.json" <<EOF
{
  "versionCode": ${VC},
  "versionName": "${VN}",
  "sha256": "${SHA}",
  "size": ${SIZE},
  "url": "/api/ota/home.apk",
  "notes": "${NOTES}",
  "published_at": "${NOW}"
}
EOF

echo "Published OTA v${VN} (code ${VC}), sha256=${SHA}, size=${SIZE} bytes -> $OTA_DIR/latest.json"
