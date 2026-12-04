FROM node:22-slim
WORKDIR /app
COPY shared ./shared
COPY gateway/package.json gateway/package-lock.json ./gateway/
WORKDIR /app/gateway
# The gateway runs its TypeScript through tsx at startup, so dev dependencies
# are needed at runtime (--omit=dev left the container unable to start).
RUN npm ci --no-audit --no-fund
COPY gateway/src ./src
COPY gateway/public ./public
COPY gateway/tsconfig.json ./
# Default data folders (VAULT_DIR, OTA_DIR, MUSE_STATE_DIR resolve to ../*).
# Muse features also need a Python venv (MUSE_PYTHON) and ffmpeg, not included.
# Settings the gateway writes back (engine, persona, voice, a revoked device
# token) go to a writable file outside the root-owned app folder.
ENV R1_ENV_FILE=/app/config/.env
RUN mkdir -p /app/vault /app/ota /app/muse-state /app/config \
 && chown -R node:node /app/vault /app/ota /app/muse-state /app/config
USER node
EXPOSE 8787
# Set DEVICE_TOKEN, BRIDGE_TOKEN, ADMIN_TOKEN and APPROVAL_PIN: the gateway
# refuses to listen on 0.0.0.0 with the defaults.
CMD ["npx", "tsx", "src/server.ts"]
