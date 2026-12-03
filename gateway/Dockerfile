FROM node:22-slim
WORKDIR /app
COPY shared ./shared
COPY gateway/package.json ./gateway/
WORKDIR /app/gateway
RUN npm install --omit=dev
COPY gateway/src ./src
COPY gateway/tsconfig.json ./
EXPOSE 8787
CMD ["npx", "tsx", "src/server.ts"]
