# CineVault torrent fallback bridge.
#
# Internal-only: publishes no host port and is reached exclusively through the
# backend relay (`/api/playback/relay`) over the private Docker network.
#
# Runs in the AniWorld VPN network namespace so peer traffic never leaks the
# host's real IP.

FROM node:22-slim

ENV NODE_ENV=production \
    TORRENT_DOWNLOAD_DIR=/data

WORKDIR /app

COPY package.json ./
RUN npm install --omit=dev --omit=optional && npm cache clean --force

COPY server.mjs ./

RUN mkdir -p /data && chown -R node:node /data /app
USER node

EXPOSE 8098

HEALTHCHECK --interval=30s --timeout=10s --start-period=20s --retries=3 \
    CMD node -e "fetch('http://127.0.0.1:8098/').then(r=>process.exit(r.ok?0:1)).catch(()=>process.exit(1))"

CMD ["node", "server.mjs"]
