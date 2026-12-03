#!/usr/bin/env bash
# Deploy R1 Gateway + latest OTA APK to your VPS without touching any other service.
# Configure R1_VPS=user@host in environment or in a local gitignored .env.deploy file.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
if [ -f "$ROOT/.env.deploy" ]; then
  # shellcheck disable=SC1091
  source "$ROOT/.env.deploy"
fi

VPS="${R1_VPS:-}"
if [ -z "$VPS" ]; then
  echo "ERROR: Set R1_VPS=user@your-vps-host (or create a local .env.deploy file)." >&2
  exit 1
fi

"$ROOT/tools/publish-ota.sh" "${1:-R1 AI update}"

rsync -az --exclude node_modules --exclude .env "$ROOT/shared/" "$VPS:/opt/r1-gateway/shared/"
rsync -az --exclude node_modules --exclude .env --exclude mcp.json "$ROOT/gateway/" "$VPS:/opt/r1-gateway/gateway/"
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
