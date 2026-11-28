FROM node:26-slim

WORKDIR /usr/src/app
COPY package*.json ./
RUN npm install --omit=dev && chown -R node:node /usr/src/app
COPY --chown=node:node . .

USER node

ENV NODE_ENV=production
ENV HOST=0.0.0.0
ENV PORT=8080
EXPOSE 8080

HEALTHCHECK --interval=30s --timeout=5s --start-period=10s --retries=3 \
  CMD node -e "fetch('http://127.0.0.1:8080/health').then(r=>process.exit(r.ok?0:1)).catch(()=>process.exit(1))"

CMD ["node", "server.mjs"]
