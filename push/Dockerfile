# syntax=docker/dockerfile:1
# TodayLink 推送台（可选组件）镜像：仅监听容器内 18900，由宿主机映射到 127.0.0.1。
# 前置条件：需要 nginx 做客户端证书校验（mTLS）并注入 X-Client-* 头后反向代理到本服务。
FROM node:22-bookworm-slim

WORKDIR /app
ENV NODE_ENV=production

COPY package.json package-lock.json ./
RUN npm ci --omit=dev --no-audit --no-fund \
  || npm ci --omit=dev --no-audit --no-fund --registry=https://registry.npmmirror.com

COPY server.mjs apkverify.mjs ./
COPY public ./public

# 数据目录：compose 里把 ./push-data 挂到 /data
ENV HOST=0.0.0.0 \
    PORT=18900 \
    DL_DIR=/data/dl/android \
    HARMONY_DIR=/data/dl/harmony \
    ALLOWED_FILE=/data/allowed.json \
    DB_FILE=/data/data/upload.db \
    LOG_FILE=/data/logs/upload.jsonl \
    TMP_DIR=/data/tmp \
    PUBLIC_DIR=/app/public

RUN mkdir -p /data/dl/android /data/dl/harmony /data/data /data/logs /data/tmp
EXPOSE 18900

HEALTHCHECK --interval=30s --timeout=5s --start-period=10s --retries=3 \
  CMD node -e "fetch('http://127.0.0.1:18900/health').then(r=>process.exit(r.ok?0:1)).catch(()=>process.exit(1))"

CMD ["node", "server.mjs"]
