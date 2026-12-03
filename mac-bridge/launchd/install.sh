#!/usr/bin/env bash
# Install (or reinstall) the mac-bridge LaunchAgent for this checkout, so the
# bridge starts at login and restarts if it dies. Run again after moving the
# repo or changing Node versions.
#
#   mac-bridge/launchd/install.sh              # install and (re)start
#   mac-bridge/launchd/install.sh --uninstall  # stop and remove
#
# Overrides: NODE=/path/to/node, AGENT_PATH=... (PATH the bridge and the agent
# CLIs it launches will see).
set -euo pipefail

LABEL=com.av.r1.mac-bridge
HERE="$(cd "$(dirname "$0")" && pwd)"
BRIDGE_DIR="$(cd "$HERE/.." && pwd)"
PLIST="$HOME/Library/LaunchAgents/$LABEL.plist"
DOMAIN="gui/$(id -u)"

# bootout returns before the job has stopped; bootstrapping too early fails
# with "Bootstrap failed: 5: Input/output error". Wait until it is gone.
unload_job() {
  launchctl bootout "$DOMAIN/$LABEL" 2>/dev/null || true
  for _ in $(seq 1 40); do
    launchctl print "$DOMAIN/$LABEL" >/dev/null 2>&1 || return 0
    sleep 0.25
  done
  echo "ERROR: $LABEL did not stop; check 'launchctl print $DOMAIN/$LABEL'" >&2
  return 1
}

if [ "${1:-}" = "--uninstall" ]; then
  unload_job
  rm -f "$PLIST"
  echo "Removed $LABEL."
  exit 0
fi

NODE="${NODE:-$(command -v node || true)}"
[ -x "$NODE" ] || { echo "ERROR: node not found; set NODE=/path/to/node" >&2; exit 1; }
[ -f "$BRIDGE_DIR/node_modules/tsx/dist/cli.mjs" ] || {
  echo "ERROR: run 'npm install' in $BRIDGE_DIR first" >&2; exit 1; }
[ -f "$BRIDGE_DIR/.env" ] || echo "WARNING: $BRIDGE_DIR/.env is missing; copy .env.example and fill it in." >&2

AGENT_PATH="${AGENT_PATH:-$(dirname "$NODE"):$HOME/.local/bin:/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin}"
# Drop duplicate entries (node often lives in ~/.local/bin already).
AGENT_PATH="$(printf '%s' "$AGENT_PATH" | awk -v RS=: -v ORS=: '!seen[$0]++' | sed 's/:$//')"

mkdir -p "$HOME/Library/LaunchAgents" "$HOME/Library/Logs"
tmp="$(mktemp)"
sed -e "s|__BRIDGE_DIR__|$BRIDGE_DIR|g" \
    -e "s|__NODE__|$NODE|g" \
    -e "s|__AGENT_PATH__|$AGENT_PATH|g" \
    -e "s|__HOME__|$HOME|g" \
    "$HERE/$LABEL.plist.template" > "$tmp"
plutil -lint "$tmp" >/dev/null
chmod 644 "$tmp"
mv "$tmp" "$PLIST"

# Replace any running copy so the new definition takes effect.
unload_job
launchctl bootstrap "$DOMAIN" "$PLIST"
echo "Installed $LABEL ($PLIST); logs: ~/Library/Logs/r1-mac-bridge.log"
