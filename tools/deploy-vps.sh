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

# Preflight: the gateway refuses to start on a network address with default
# secrets (change-me tokens, a trivial APPROVAL_PIN). Check the VPS .env first so a
# deploy never restarts the service into a refusal. Prints names only, never values.
if ! ssh -o BatchMode=yes "$VPS" 'bash -s' <<'PREFLIGHT'
f=/opt/r1-gateway/gateway/.env
val() { [ -f "$f" ] && grep -E "^$1=" "$f" | tail -1 | cut -d= -f2- ; }
bad=""
for k in DEVICE_TOKEN BRIDGE_TOKEN ADMIN_TOKEN; do
  v=$(val "$k"); if [ -z "$v" ] || printf '%s' "$v" | grep -q change-me; then bad="$bad $k"; fi
done
pin=$(val APPROVAL_PIN)
d=${pin:0:1}
if ! printf '%s' "$pin" | grep -Eq '^[0-9]{4}$' || [ "$pin" = "$d$d$d$d" ] \
   || [ "$pin" = "1234" ] || [ "$pin" = "4321" ]; then bad="$bad APPROVAL_PIN"; fi
host=$(val HOST)
case "$host" in 127.0.0.1|::1|localhost) bad="" ;; esac
if [ -n "$bad" ]; then
  echo "Preflight failed: set$bad in $f on the VPS (APPROVAL_PIN: 4 digits, not 1234, 4321 or one digit repeated)." >&2
  exit 1
fi
PREFLIGHT
then
  echo "ERROR: VPS gateway .env would be refused at startup; nothing was deployed." >&2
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
