#!/usr/bin/env bash
# Deploy R1 Gateway + latest OTA APK to the VPS without touching any other service.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
VPS="${R1_VPS:-tony@216.250.112.80}"

"$ROOT/tools/publish-ota.sh" "${1:-R1 AI update}"

rsync -az --exclude node_modules --exclude .env "$ROOT/shared/" "$VPS:/opt/r1-gateway/shared/"
rsync -az --exclude node_modules --exclude .env "$ROOT/gateway/" "$VPS:/opt/r1-gateway/gateway/"
rsync -az "$ROOT/ota/" "$VPS:/opt/r1-gateway/ota/"

ssh -o BatchMode=yes "$VPS" '
set -euo pipefail
export PATH="/opt/r1-gateway/node/bin:$PATH"
cd /opt/r1-gateway/gateway
npm install --no-audit --no-fund
npm run build
sudo systemctl restart r1-gateway.service
sleep 2
systemctl is-active r1-gateway.service
curl -s http://127.0.0.1:8787/health && echo ""
'
