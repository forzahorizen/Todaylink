#!/usr/bin/env bash
# FinalTask / TodayLink 服务端一键部署脚本（Linux）
#
# 用法：
#   sudo bash install.sh                 # 自动：Docker 可用则用 Docker，否则直接运行 Node
#   sudo bash install.sh --docker        # 强制 Docker 容器
#   sudo bash install.sh --direct        # 强制直接运行（Node.js 20/22）
#   sudo bash install.sh --port 9000     # 指定对外端口（默认 8787）
#   sudo bash install.sh --sms-enable --sms-template <模板编码>   # 开启手机号短信验证码登录
#   sudo bash install.sh --push          # 同时部署可选组件「推送台」（自动生成 mTLS 证书 + nginx 反代，https://127.0.0.1:19443）
#   bash install.sh --no-systemd         # 直接运行时不安装 systemd 服务（用 nohup）
#
# 环境变量（可选）：
#   FINALTASK_FORCE_MODE=docker|direct
#   SMS_ENABLED=1 SMS_TEMPLATE_CODE=<模板编码> SMS_API_BASE=https://push.spug.cc SMS_VALID_MINUTES=10
set -euo pipefail

BASE_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
MODE="auto"
PORT_OVERRIDE=""
USE_SYSTEMD=1
COMPOSE_CMD=()
SMS_ENABLE_OVERRIDE="${SMS_ENABLED:-}"
SMS_TEMPLATE_OVERRIDE="${SMS_TEMPLATE_CODE:-}"
SMS_BASE_OVERRIDE="${SMS_API_BASE:-}"
SMS_VALID_OVERRIDE="${SMS_VALID_MINUTES:-}"
PUSH_ENABLE=0

log()  { printf '\033[1;36m[部署]\033[0m %s\n' "$*"; }
ok()   { printf '\033[1;32m[完成]\033[0m %s\n' "$*"; }
warn() { printf '\033[1;33m[注意]\033[0m %s\n' "$*" >&2; }
die()  { printf '\033[1;31m[失败]\033[0m %s\n' "$*" >&2; exit 1; }

usage() {
  sed -n '2,15p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
  exit 0
}

while [ $# -gt 0 ]; do
  case "$1" in
    --docker) MODE="docker" ;;
    --direct) MODE="direct" ;;
    --port)
      shift
      [ $# -gt 0 ] || die "--port 缺少参数"
      PORT_OVERRIDE="$1"
      ;;
    --no-systemd) USE_SYSTEMD=0 ;;
    --systemd) USE_SYSTEMD=1 ;;
    --push) PUSH_ENABLE=1 ;;
    --no-push) PUSH_ENABLE=0 ;;
    --sms-enable) SMS_ENABLE_OVERRIDE="1" ;;
    --sms-disable) SMS_ENABLE_OVERRIDE="0" ;;
    --sms-template)
      shift
      [ $# -gt 0 ] || die "--sms-template 缺少模板编码"
      SMS_TEMPLATE_OVERRIDE="$1"
      ;;
    --sms-api-base)
      shift
      [ $# -gt 0 ] || die "--sms-api-base 缺少接口地址"
      SMS_BASE_OVERRIDE="$1"
      ;;
    --sms-valid-minutes)
      shift
      [ $# -gt 0 ] || die "--sms-valid-minutes 缺少分钟数"
      SMS_VALID_OVERRIDE="$1"
      ;;
    -h|--help) usage ;;
    *) die "未知参数：$1（用 --help 查看用法）" ;;
  esac
  shift
done

if [ -n "$SMS_TEMPLATE_OVERRIDE" ] && ! printf '%s' "$SMS_TEMPLATE_OVERRIDE" | grep -qE '^[A-Za-z0-9_-]{1,128}$'; then
  die "短信模板编码不合法：只能包含字母、数字、- 和 _，最长 128 位"
fi
if [ -n "$SMS_BASE_OVERRIDE" ] && ! printf '%s' "$SMS_BASE_OVERRIDE" | grep -qE '^https?://[^[:space:]]+$'; then
  die "短信接口地址需以 http:// 或 https:// 开头"
fi
if [ -n "$SMS_VALID_OVERRIDE" ] && ! [[ "$SMS_VALID_OVERRIDE" =~ ^[0-9]+$ && "$SMS_VALID_OVERRIDE" -ge 1 && "$SMS_VALID_OVERRIDE" -le 60 ]]; then
  die "验证码有效期需为 1–60 的整数（分钟）"
fi

if [ -n "${FINALTASK_FORCE_MODE:-}" ]; then
  MODE="$FINALTASK_FORCE_MODE"
fi

if [ -n "$PORT_OVERRIDE" ] && ! [[ "$PORT_OVERRIDE" =~ ^[0-9]+$ && "$PORT_OVERRIDE" -ge 1 && "$PORT_OVERRIDE" -le 65535 ]]; then
  die "端口不合法：$PORT_OVERRIDE"
fi

# ---------- 基础工具 ----------
rand_url() {
  local n="${1:-24}"
  if command -v openssl >/dev/null 2>&1; then
    openssl rand -base64 "$n" | tr -d '\n=' | tr '+/' '-_'
  else
    head -c "$n" /dev/urandom | base64 | tr -d '\n=' | tr '+/' '-_'
  fi
}

rand_totp() {
  if command -v openssl >/dev/null 2>&1 && command -v base32 >/dev/null 2>&1; then
    openssl rand 20 | base32 | tr -d '=\n' | tr 'a-z' 'A-Z'
  elif command -v python3 >/dev/null 2>&1; then
    python3 -c "import base64,os;print(base64.b32encode(os.urandom(20)).decode().rstrip('='))"
  elif command -v node >/dev/null 2>&1; then
    node -e "const c=require('crypto');const a='ABCDEFGHIJKLMNOPQRSTUVWXYZ234567';const b=c.randomBytes(20);let bits=0,v=0,o='';for(const x of b){v=(v<<8)|x;bits+=8;while(bits>=5){bits-=5;o+=a[(v>>bits)&31]}}if(bits>0)o+=a[(v<<(5-bits))&31];console.log(o)"
  else
    die "无法生成 TOTP 密钥：需要 openssl/base32、python3 或 node 之一"
  fi
}

read_env() {
  local key="$1"
  [ -f "$BASE_DIR/.env" ] || return 0
  grep -E "^${key}=" "$BASE_DIR/.env" | head -n 1 | cut -d= -f2- || true
}

set_env() {
  local key="$1" val="$2"
  if grep -qE "^${key}=" "$BASE_DIR/.env" 2>/dev/null; then
    sed -i "s|^${key}=.*|${key}=${val}|" "$BASE_DIR/.env"
  else
    printf '%s=%s\n' "$key" "$val" >> "$BASE_DIR/.env"
  fi
}

detect_compose() {
  command -v docker >/dev/null 2>&1 || return 1
  if docker compose version >/dev/null 2>&1; then
    COMPOSE_CMD=(docker compose)
    return 0
  fi
  if command -v docker-compose >/dev/null 2>&1; then
    COMPOSE_CMD=(docker-compose)
    return 0
  fi
  return 1
}

docker_ready() {
  command -v docker >/dev/null 2>&1 || return 1
  docker info >/dev/null 2>&1 || return 1
  detect_compose
}

node_major() {
  command -v node >/dev/null 2>&1 || return 1
  node -p "process.versions.node.split('.')[0]" 2>/dev/null
}

node_ready() {
  local major
  major="$(node_major)" || return 1
  [ "${major:-0}" -ge 20 ] || return 1
  command -v npm >/dev/null 2>&1 || return 1
}

lan_ip() {
  local ip=""
  if command -v hostname >/dev/null 2>&1; then
    ip="$(hostname -I 2>/dev/null | awk '{for(i=1;i<=NF;i++){if($i ~ /^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$/ && $i !~ /^127\./){print $i; exit}}}' || true)"
  fi
  [ -n "$ip" ] || ip="$(ip -4 route get 1.1.1.1 2>/dev/null | awk '{for(i=1;i<=NF;i++) if($i=="src"){print $(i+1); exit}}' || true)"
  printf '%s' "${ip:-<服务器IP>}"
}

# ---------- 管理后台 HTTPS 证书 ----------
ensure_certs() {
  local cert_dir="$BASE_DIR/certs"
  mkdir -p "$cert_dir"
  if [ -f "$cert_dir/admin.crt" ] && [ -f "$cert_dir/admin.key" ]; then
    return 0
  fi
  if command -v openssl >/dev/null 2>&1; then
    log "生成管理后台自签名 HTTPS 证书（certs/）"
    openssl req -x509 -newkey rsa:2048 -nodes \
      -keyout "$cert_dir/admin.key" -out "$cert_dir/admin.crt" \
      -days 3650 -subj "/CN=TodayLink Admin" >/dev/null 2>&1 || true
    chmod 600 "$cert_dir/admin.key" 2>/dev/null || true
  fi
  [ -f "$cert_dir/admin.crt" ] && [ -f "$cert_dir/admin.key" ]
}

apply_tls_env() {
  local cert_ok=0
  [ -f "$BASE_DIR/certs/admin.crt" ] && [ -f "$BASE_DIR/certs/admin.key" ] && cert_ok=1
  set_env HTTPS_PORT 8443
  set_env HTTPS_BIND_HOST 127.0.0.1
  set_env ADMIN_BIND_HOST 127.0.0.1
  set_env LOOPBACK_ADMIN 1
  if [ "$cert_ok" = "1" ]; then
    set_env ADMIN_PORT 18443
    set_env TLS_CERT "$BASE_DIR/certs/admin.crt"
    set_env TLS_KEY "$BASE_DIR/certs/admin.key"
  else
    set_env ADMIN_PORT off
    sed -i '/^TLS_CERT=/d;/^TLS_KEY=/d' "$BASE_DIR/.env" 2>/dev/null || true
  fi
}

# ---------- .env ----------
ensure_env() {
  local env_file="$BASE_DIR/.env"
  if [ ! -f "$env_file" ]; then
    log "生成服务端配置 .env（随机密钥与管理员凭据）"
    local port="${PORT_OVERRIDE:-8787}"
    cat > "$env_file" <<EOF
# FinalTask 部署配置。请妥善保管；不要提交到版本库。
# 统一北京时间（UTC+8）：日志、后台展示、按天统计与清理
TZ=Asia/Shanghai
PORT=$port
HTTP_BIND_HOST=0.0.0.0
HTTPS_BIND_HOST=127.0.0.1
ADMIN_PORT=off
ADMIN_BIND_HOST=127.0.0.1
LOOPBACK_ADMIN=1
TRUST_PROXY=0
JWT_SECRET=$(rand_url 32)
DATA_KEY=$(openssl rand -base64 32 2>/dev/null | tr -d '\n' || head -c 32 /dev/urandom | base64 | tr -d '\n')
REQUIRE_DATA_KEY=1
DB_PATH=$BASE_DIR/data/todaylink.db
RETENTION_DAYS=30
ALLOW_REGISTRATION=true
CORS_ORIGIN=
# ---- 手机号短信验证码登录（App 登录页「用短信验证码登录」） ----
# SMS_ENABLED=1 且 SMS_TEMPLATE_CODE 非空时生效；也可登录管理后台 → 配置中心修改（立即生效）
SMS_ENABLED=${SMS_ENABLE_OVERRIDE:-0}
SMS_TEMPLATE_CODE=${SMS_TEMPLATE_OVERRIDE:-}
SMS_API_BASE=${SMS_BASE_OVERRIDE:-https://push.spug.cc}
SMS_TIMEOUT_MS=8000
SMS_VALID_MINUTES=${SMS_VALID_OVERRIDE:-10}
ADMIN_PASSWORD=$(rand_url 24)
ADMIN_TOTP_SECRET=$(rand_totp)
ADMIN_MAIL_ENABLED=0
INITIAL_USER_PHONE=13800138000
INITIAL_USER_PASSWORD=$(rand_url 18)
EOF
    chmod 600 "$env_file" 2>/dev/null || true
  else
    log "保留已有 .env（不覆盖密钥与管理员凭据）"
    if [ -n "$PORT_OVERRIDE" ]; then
      set_env PORT "$PORT_OVERRIDE"
    fi
    # 统一使用北京时间（UTC+8）
    set_env TZ Asia/Shanghai
    # 补齐新版本可能需要的默认项
    grep -qE '^HTTP_BIND_HOST=' "$env_file" || echo 'HTTP_BIND_HOST=0.0.0.0' >> "$env_file"
    grep -qE '^HTTPS_BIND_HOST=' "$env_file" || echo 'HTTPS_BIND_HOST=127.0.0.1' >> "$env_file"
    grep -qE '^ADMIN_BIND_HOST=' "$env_file" || echo 'ADMIN_BIND_HOST=127.0.0.1' >> "$env_file"
    grep -qE '^TRUST_PROXY=' "$env_file" || echo 'TRUST_PROXY=0' >> "$env_file"
    grep -qE '^REQUIRE_DATA_KEY=' "$env_file" || echo 'REQUIRE_DATA_KEY=1' >> "$env_file"
    grep -qE '^RETENTION_DAYS=' "$env_file" || echo 'RETENTION_DAYS=30' >> "$env_file"
    grep -qE '^ALLOW_REGISTRATION=' "$env_file" || echo 'ALLOW_REGISTRATION=true' >> "$env_file"
    grep -qE '^SMS_ENABLED=' "$env_file" || echo 'SMS_ENABLED=0' >> "$env_file"
    grep -qE '^SMS_TEMPLATE_CODE=' "$env_file" || echo 'SMS_TEMPLATE_CODE=' >> "$env_file"
    grep -qE '^SMS_API_BASE=' "$env_file" || echo 'SMS_API_BASE=https://push.spug.cc' >> "$env_file"
    grep -qE '^SMS_TIMEOUT_MS=' "$env_file" || echo 'SMS_TIMEOUT_MS=8000' >> "$env_file"
    grep -qE '^SMS_VALID_MINUTES=' "$env_file" || echo 'SMS_VALID_MINUTES=10' >> "$env_file"
    if [ -n "$SMS_ENABLE_OVERRIDE" ]; then set_env SMS_ENABLED "$SMS_ENABLE_OVERRIDE"; fi
    if [ -n "$SMS_TEMPLATE_OVERRIDE" ]; then set_env SMS_TEMPLATE_CODE "$SMS_TEMPLATE_OVERRIDE"; fi
    if [ -n "$SMS_BASE_OVERRIDE" ]; then set_env SMS_API_BASE "$SMS_BASE_OVERRIDE"; fi
    if [ -n "$SMS_VALID_OVERRIDE" ]; then set_env SMS_VALID_MINUTES "$SMS_VALID_OVERRIDE"; fi
    grep -qE '^ADMIN_MAIL_ENABLED=' "$env_file" || echo 'ADMIN_MAIL_ENABLED=0' >> "$env_file"
    if ! grep -qE '^INITIAL_USER_PHONE=' "$env_file"; then
      echo 'INITIAL_USER_PHONE=13800138000' >> "$env_file"
    fi
    if ! grep -qE '^INITIAL_USER_PASSWORD=' "$env_file"; then
      echo "INITIAL_USER_PASSWORD=$(rand_url 18)" >> "$env_file"
    fi
    if ! grep -qE '^DB_PATH=' "$env_file"; then
      echo "DB_PATH=$BASE_DIR/data/todaylink.db" >> "$env_file"
    fi
  fi
  mkdir -p "$BASE_DIR/data"
  apply_tls_env
  # Docker 与直接运行共用同一份数据目录
  if [ "$(read_env DB_PATH)" = "./data/todaylink.db" ] || [ -z "$(read_env DB_PATH)" ]; then
    set_env DB_PATH "$BASE_DIR/data/todaylink.db"
  fi
  local sms_on sms_tpl
  sms_on="$(read_env SMS_ENABLED)"; sms_on="${sms_on:-0}"
  sms_tpl="$(read_env SMS_TEMPLATE_CODE)"
  if [ "$sms_on" = "1" ] && [ -z "$sms_tpl" ]; then
    warn "SMS_ENABLED=1 但 SMS_TEMPLATE_CODE 为空：短信验证码登录不会生效（App 不显示验证码入口）"
  fi
}

# ---------- 健康检查 ----------
health_ok() {
  local url="http://127.0.0.1:$1/api/health"
  if command -v curl >/dev/null 2>&1; then
    curl -fsS --max-time 2 "$url" >/dev/null 2>&1
  elif command -v wget >/dev/null 2>&1; then
    wget -q -T 2 -O /dev/null "$url" 2>/dev/null
  elif command -v node >/dev/null 2>&1; then
    node -e "fetch('$url').then(r=>process.exit(r.ok?0:1)).catch(()=>process.exit(1))" >/dev/null 2>&1
  else
    return 1
  fi
}

wait_health() {
  local port="$1" i
  for i in $(seq 1 45); do
    if health_ok "$port"; then
      return 0
    fi
    sleep 1
  done
  return 1
}

# ---------- Docker 模式 ----------
install_docker() {
  docker_ready || die "Docker 不可用（未安装、服务未启动或无权限）。请改用 --direct，或启动 Docker 后重试。"
  cd "$BASE_DIR"
  if [ -f server-image.tar.gz ]; then
    log "加载离线镜像 server-image.tar.gz"
    if command -v gzip >/dev/null 2>&1; then
      gzip -dc server-image.tar.gz | docker load >/dev/null
    else
      docker load -i server-image.tar.gz >/dev/null
    fi
    log "启动容器（使用离线镜像）"
    "${COMPOSE_CMD[@]}" up -d --no-build
  else
    log "构建并启动容器（首次构建需要联网拉取 node:22 基础镜像与 npm 依赖）"
    "${COMPOSE_CMD[@]}" up -d --build
  fi
  echo "docker" > "$BASE_DIR/.deploy-mode"
}

# ---------- 直接运行模式（Node.js） ----------
direct_stop_old() {
  # systemd
  if command -v systemctl >/dev/null 2>&1 && [ -f /etc/systemd/system/finaltask.service ]; then
    systemctl stop finaltask.service >/dev/null 2>&1 || true
    return 0
  fi
  # nohup pid
  local pid_file="$BASE_DIR/data/server.pid"
  if [ -f "$pid_file" ]; then
    local pid
    pid="$(cat "$pid_file" 2>/dev/null || true)"
    if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then
      kill "$pid" 2>/dev/null || true
      sleep 1
    fi
    rm -f "$pid_file"
  fi
}

install_direct() {
  node_ready || die "未找到 Node.js 20/22 或 npm。请先安装 Node.js 22（例如：curl -fsSL https://deb.nodesource.com/setup_22.x | sudo -E bash - && sudo apt-get install -y nodejs），或改用 Docker 模式。"
  local major
  major="$(node_major)"
  if [ "$major" != "20" ] && [ "$major" != "22" ]; then
    warn "检测到 Node.js $major；官方验证版本为 20/22 LTS，如启动异常请改用 Node 22。"
  fi
  local node_bin
  node_bin="$(command -v node)"
  cd "$BASE_DIR/server"

  if [ ! -d node_modules ] || ! node -e "require.resolve('better-sqlite3')" >/dev/null 2>&1; then
    log "安装服务端依赖（首次需要联网）"
    npm ci --no-audit --no-fund || npm ci --no-audit --no-fund --registry=https://registry.npmmirror.com || \
      die "npm ci 失败。Debian/Ubuntu 可先执行：sudo apt-get install -y python3 make g++ 后重试。"
  fi

  log "编译服务端 TypeScript"
  npm run build

  mkdir -p "$BASE_DIR/data" "$BASE_DIR/logs"
  cd "$BASE_DIR"

  if [ "$USE_SYSTEMD" = "1" ] && [ "$(id -u)" = "0" ] && [ -d /run/systemd/system ] && command -v systemctl >/dev/null 2>&1; then
    log "写入并启动 systemd 服务 finaltask.service"
    cat > /etc/systemd/system/finaltask.service <<EOF
[Unit]
Description=FinalTask (TodayLink) Server
After=network.target

[Service]
Type=simple
WorkingDirectory=$BASE_DIR/server
EnvironmentFile=$BASE_DIR/.env
Environment=ADMIN_WEB_DIR=$BASE_DIR/admin
Environment=NODE_ENV=production
ExecStart=$node_bin dist/index.js
Restart=always
RestartSec=3
LimitNOFILE=65535

[Install]
WantedBy=multi-user.target
EOF
    systemctl daemon-reload
    systemctl enable finaltask.service >/dev/null 2>&1 || true
    systemctl restart finaltask.service
  else
    log "后台启动服务（nohup，日志 logs/server.log）"
    direct_stop_old
    (
      set -a
      # shellcheck disable=SC1091
      . "$BASE_DIR/.env"
      set +a
      export ADMIN_WEB_DIR="$BASE_DIR/admin"
      export NODE_ENV=production
      cd "$BASE_DIR/server"
      nohup "$node_bin" dist/index.js >> "$BASE_DIR/logs/server.log" 2>&1 &
      echo $! > "$BASE_DIR/data/server.pid"
    )
  fi
  echo "direct" > "$BASE_DIR/.deploy-mode"
}

# ---------- 可选组件：推送台（--push） ----------
# 推送台是 mTLS 保护的安装包上传/发布台（push/），只监听 127.0.0.1:18900；
# 公网访问必须由 nginx 做客户端证书校验并注入 X-Client-* 头后反代。
PUSH_PORT_DEFAULT=18900
PUSH_PROXY_PORT_DEFAULT=19443

push_read_env() {
  local key="$1"
  [ -f "$BASE_DIR/push/.env" ] || return 0
  grep -E "^${key}=" "$BASE_DIR/push/.env" | head -n 1 | cut -d= -f2- || true
}

push_health_ok() {
  local url="http://127.0.0.1:$1/health"
  if command -v curl >/dev/null 2>&1; then
    curl -fsS --max-time 2 "$url" >/dev/null 2>&1
  elif command -v wget >/dev/null 2>&1; then
    wget -q -T 2 -O /dev/null "$url" 2>/dev/null
  elif command -v node >/dev/null 2>&1; then
    node -e "fetch('$url').then(r=>process.exit(r.ok?0:1)).catch(()=>process.exit(1))" >/dev/null 2>&1
  else
    return 1
  fi
}

wait_push_health() {
  local port="$1" i
  for i in $(seq 1 30); do
    if push_health_ok "$port"; then
      return 0
    fi
    sleep 1
  done
  return 1
}

ensure_push_env() {
  mkdir -p "$BASE_DIR/push-data/dl/android" "$BASE_DIR/push-data/dl/harmony" \
    "$BASE_DIR/push-data/data" "$BASE_DIR/push-data/logs" "$BASE_DIR/push-data/tmp"
  if [ ! -f "$BASE_DIR/push/allowed.json" ]; then
    printf '{}\n' > "$BASE_DIR/push/allowed.json"
    chmod 600 "$BASE_DIR/push/allowed.json" 2>/dev/null || true
  fi
  if [ ! -f "$BASE_DIR/push/.env" ]; then
    cat > "$BASE_DIR/push/.env" <<EOF
# 推送台配置（install.sh --push 生成；修改后重启 todaylink-push 生效）
# 证书白名单（SHA-256 指纹 → 名称）在 push/allowed.json；公网域名与下载地址按实际填写。
PORT=$PUSH_PORT_DEFAULT
HOST=127.0.0.1
PUBLIC_BASE=https://downloads.example.com/dl/android
PUBLIC_BASE_HARMONY=https://downloads.example.com/dl/harmony
PUBLIC_HOST=push.example.com
DL_DIR=$BASE_DIR/push-data/dl/android
HARMONY_DIR=$BASE_DIR/push-data/dl/harmony
ALLOWED_FILE=$BASE_DIR/push/allowed.json
DB_FILE=$BASE_DIR/push-data/data/upload.db
LOG_FILE=$BASE_DIR/push-data/logs/upload.jsonl
TMP_DIR=$BASE_DIR/push-data/tmp
PUBLIC_DIR=$BASE_DIR/push/public
ALLOWED_ORIGINS=https://127.0.0.1:$PUSH_PROXY_PORT_DEFAULT,https://localhost:$PUSH_PROXY_PORT_DEFAULT,https://push.example.com
APK_SIGNER_SHA256=
APK_SIGNER_SHA256_DEBUG=
ALERT_MAIL_HOST=
ALERT_MAIL_USER=
ALERT_MAIL_PASS=
ALERT_MAIL_TO=
EOF
    chmod 600 "$BASE_DIR/push/.env" 2>/dev/null || true
  else
    grep -qE '^ALLOWED_ORIGINS=' "$BASE_DIR/push/.env" || \
      echo "ALLOWED_ORIGINS=https://127.0.0.1:$PUSH_PROXY_PORT_DEFAULT,https://localhost:$PUSH_PROXY_PORT_DEFAULT,https://push.example.com" >> "$BASE_DIR/push/.env"
  fi
}

# 推送台 mTLS 证书：自签 CA + 服务端证书 + 客户端证书（.crt/.key/.p12）。
# Docker 模式由 todaylink-push-proxy（nginx）容器加载 push-tls/；
# 直接运行模式生成 push-tls/nginx.conf 供系统 nginx include。
ensure_push_tls() {
  local tls_dir="$BASE_DIR/push-tls"
  mkdir -p "$tls_dir"
  chmod 700 "$tls_dir" 2>/dev/null || true
  if [ ! -f "$tls_dir/ca.crt" ] || [ ! -f "$tls_dir/server.crt" ] || [ ! -f "$tls_dir/client.crt" ] || [ ! -f "$tls_dir/client.key" ]; then
    if ! command -v openssl >/dev/null 2>&1; then
      warn "未找到 openssl，无法生成推送台 mTLS 证书（push-tls/）；可安装 openssl 后重跑 install.sh --push，或用系统 nginx 自行配置"
      return 1
    fi
    log "生成推送台 mTLS 证书（自签 CA / 服务端 / 客户端，目录 push-tls/）"
    openssl genrsa -out "$tls_dir/ca.key" 2048 >/dev/null 2>&1
    openssl req -x509 -new -key "$tls_dir/ca.key" -sha256 -days 3650 -out "$tls_dir/ca.crt" -subj "/CN=TodayLink Push CA" >/dev/null 2>&1
    openssl genrsa -out "$tls_dir/server.key" 2048 >/dev/null 2>&1
    openssl req -new -key "$tls_dir/server.key" -out "$tls_dir/server.csr" -subj "/CN=localhost" >/dev/null 2>&1
    cat > "$tls_dir/server.ext" <<'EOF'
subjectAltName=DNS:localhost,IP:127.0.0.1,DNS:push.example.com
extendedKeyUsage=serverAuth
EOF
    openssl x509 -req -in "$tls_dir/server.csr" -CA "$tls_dir/ca.crt" -CAkey "$tls_dir/ca.key" -CAcreateserial -out "$tls_dir/server.crt" -days 3650 -sha256 -extfile "$tls_dir/server.ext" >/dev/null 2>&1
    openssl genrsa -out "$tls_dir/client.key" 2048 >/dev/null 2>&1
    openssl req -new -key "$tls_dir/client.key" -out "$tls_dir/client.csr" -subj "/CN=TodayLink Push Admin" >/dev/null 2>&1
    cat > "$tls_dir/client.ext" <<'EOF'
extendedKeyUsage=clientAuth
EOF
    openssl x509 -req -in "$tls_dir/client.csr" -CA "$tls_dir/ca.crt" -CAkey "$tls_dir/ca.key" -CAcreateserial -out "$tls_dir/client.crt" -days 3650 -sha256 -extfile "$tls_dir/client.ext" >/dev/null 2>&1
    local p12pass
    p12pass="$(rand_url 12)"
    if ! openssl pkcs12 -export -out "$tls_dir/client.p12" -inkey "$tls_dir/client.key" -in "$tls_dir/client.crt" -certfile "$tls_dir/ca.crt" -name "TodayLink Push" -passout "pass:${p12pass}" >/dev/null 2>&1; then
      # OpenSSL 3.x 默认可能拒绝旧算法；退回 -legacy 再试一次
      openssl pkcs12 -export -legacy -out "$tls_dir/client.p12" -inkey "$tls_dir/client.key" -in "$tls_dir/client.crt" -certfile "$tls_dir/ca.crt" -name "TodayLink Push" -passout "pass:${p12pass}" >/dev/null 2>&1 \
        || warn "client.p12 导出失败（可用 client.crt + client.key + ca.crt 以 curl 访问）"
    fi
    printf '%s\n' "$p12pass" > "$tls_dir/client-password.txt"
    rm -f "$tls_dir/server.csr" "$tls_dir/server.ext" "$tls_dir/client.csr" "$tls_dir/client.ext" "$tls_dir/ca.srl" 2>/dev/null || true
    chmod 600 "$tls_dir"/*.key "$tls_dir/client.p12" "$tls_dir/client-password.txt" "$tls_dir/ca.crt" 2>/dev/null || true
  fi
  # 把客户端证书的 SHA-256 指纹写进 push/allowed.json（文件为空/{} 时自动写入；已有其他条目只提示）
  local fp
  fp="$(openssl x509 -in "$tls_dir/client.crt" -noout -fingerprint -sha256 2>/dev/null | sed 's/.*=//' | tr -d ':' | tr 'A-F' 'a-f')"
  if [ -n "$fp" ]; then
    if [ ! -f "$BASE_DIR/push/allowed.json" ] || ! grep -q '"' "$BASE_DIR/push/allowed.json" 2>/dev/null; then
      printf '{\n  "%s": "TodayLink Push Admin"\n}\n' "$fp" > "$BASE_DIR/push/allowed.json"
      chmod 600 "$BASE_DIR/push/allowed.json" 2>/dev/null || true
    elif ! grep -qi "$fp" "$BASE_DIR/push/allowed.json" 2>/dev/null; then
      warn "push/allowed.json 已有其它证书条目，请手动加入本次客户端证书指纹：$fp"
    fi
  fi
  # 系统 nginx（直接运行模式）参考配置；Docker 模式由 todaylink-push-proxy 容器内置同款配置
  local push_port
  push_port="$(push_read_env PORT)"; push_port="${push_port:-$PUSH_PORT_DEFAULT}"
  cat > "$tls_dir/nginx.conf" <<EOF
# 系统 nginx 参考配置（直接运行模式）：将本文件 include 到 nginx 的 http{} 中。
# 证书目录：$BASE_DIR/push-tls；上游：http://127.0.0.1:${push_port}
server {
    listen ${PUSH_PROXY_PORT_DEFAULT} ssl;
    server_name _;
    ssl_certificate     $BASE_DIR/push-tls/server.crt;
    ssl_certificate_key $BASE_DIR/push-tls/server.key;
    ssl_client_certificate $BASE_DIR/push-tls/ca.crt;
    ssl_verify_client on;
    ssl_verify_depth 2;
    ssl_protocols TLSv1.2 TLSv1.3;
    client_max_body_size 220m;
    location / {
        proxy_pass http://127.0.0.1:${push_port};
        proxy_http_version 1.1;
        proxy_set_header Host \$host;
        proxy_set_header X-Real-IP \$remote_addr;
        proxy_set_header X-Forwarded-For \$proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto https;
        proxy_set_header X-Client-Verify \$ssl_client_verify;
        proxy_set_header X-Client-Fingerprint \$ssl_client_fingerprint;
        proxy_set_header X-Client-DN \$ssl_client_s_dn;
        proxy_set_header X-Client-Cert \$ssl_client_escaped_cert;
        proxy_request_buffering off;
        proxy_buffering off;
        proxy_send_timeout 300s;
        proxy_read_timeout 300s;
    }
}
EOF
  return 0
}

load_image_tar() {
  local file="$1"
  if command -v gzip >/dev/null 2>&1; then
    gzip -dc "$file" | docker load >/dev/null
  else
    docker load -i "$file" >/dev/null
  fi
}

install_push_docker() {
  docker_ready || return 1
  cd "$BASE_DIR"
  # compose 从根目录 .env 读取 PUSH_* 变量做插值（--profile push 服务用）
  [ -n "$(read_env PUSH_HOST_PORT)" ] || set_env PUSH_HOST_PORT "$PUSH_PORT_DEFAULT"
  [ -n "$(read_env PUSH_PROXY_PORT)" ] || set_env PUSH_PROXY_PORT "$PUSH_PROXY_PORT_DEFAULT"
  [ -n "$(read_env PUSH_PUBLIC_BASE)" ] || set_env PUSH_PUBLIC_BASE "https://downloads.example.com/dl/android"
  [ -n "$(read_env PUSH_PUBLIC_BASE_HARMONY)" ] || set_env PUSH_PUBLIC_BASE_HARMONY "https://downloads.example.com/dl/harmony"
  [ -n "$(read_env PUSH_PUBLIC_HOST)" ] || set_env PUSH_PUBLIC_HOST "push.example.com"
  local pproxy phost
  pproxy="$(read_env PUSH_PROXY_PORT)"; pproxy="${pproxy:-$PUSH_PROXY_PORT_DEFAULT}"
  phost="$(read_env PUSH_PUBLIC_HOST)"
  [ -n "$(read_env PUSH_ALLOWED_ORIGINS)" ] || set_env PUSH_ALLOWED_ORIGINS "https://127.0.0.1:${pproxy},https://localhost:${pproxy},https://${phost}"

  local loaded_push=0 loaded_proxy=0
  if [ -f push-image.tar.gz ]; then
    log "加载推送台离线镜像 push-image.tar.gz"
    load_image_tar push-image.tar.gz
    loaded_push=1
  fi
  if [ "$PUSH_TLS_OK" = "1" ] && [ -f push-proxy-image.tar.gz ]; then
    log "加载推送台 mTLS 反代离线镜像 push-proxy-image.tar.gz"
    load_image_tar push-proxy-image.tar.gz
    loaded_proxy=1
  fi

  if [ "$PUSH_TLS_OK" = "1" ]; then
    if [ "$loaded_push" = "1" ] && [ "$loaded_proxy" = "1" ]; then
      log "启动推送台与 mTLS 反代容器（--profile push，使用离线镜像）"
      "${COMPOSE_CMD[@]}" --profile push up -d --no-build
    else
      log "构建并启动推送台与 mTLS 反代容器（--profile push；首次构建需要联网）"
      "${COMPOSE_CMD[@]}" --profile push up -d --build
    fi
  else
    # 没有证书时只起推送台本体（仅回环、无 https 入口）
    if [ "$loaded_push" = "1" ]; then
      "${COMPOSE_CMD[@]}" --profile push up -d --no-build todaylink-push
    else
      "${COMPOSE_CMD[@]}" --profile push up -d --build todaylink-push
    fi
  fi
  echo "docker" > "$BASE_DIR/push-data/.mode" 2>/dev/null || true
}

install_push_direct() {
  node_ready || return 1
  local node_bin major minor
  node_bin="$(command -v node)"
  major="$(node_major)"
  minor="$("$node_bin" -p "process.versions.node.split('.')[1]" 2>/dev/null || echo 0)"
  if [ "${major:-0}" -lt 22 ] || { [ "$major" = "22" ] && [ "${minor:-0}" -lt 5 ]; }; then
    warn "推送台需要 Node.js ≥ 22.5（内置 node:sqlite），当前为 $("$node_bin" -v 2>/dev/null)。跳过推送台；升级 Node 后重跑 sudo bash install.sh --push"
    return 1
  fi
  cd "$BASE_DIR/push"
  if [ ! -d node_modules ] || ! node -e "require.resolve('adbkit-apkreader')" >/dev/null 2>&1; then
    log "安装推送台依赖（首次需要联网）"
    npm ci --omit=dev --no-audit --no-fund || npm ci --omit=dev --no-audit --no-fund --registry=https://registry.npmmirror.com || {
      warn "推送台依赖安装失败（npm ci）；跳过推送台启动"
      return 1
    }
  fi
  cd "$BASE_DIR"
  if [ "$USE_SYSTEMD" = "1" ] && [ "$(id -u)" = "0" ] && [ -d /run/systemd/system ] && command -v systemctl >/dev/null 2>&1; then
    log "写入并启动 systemd 服务 todaylink-push.service"
    cat > /etc/systemd/system/todaylink-push.service <<EOF
[Unit]
Description=TodayLink Push Console (optional)
After=network.target

[Service]
Type=simple
WorkingDirectory=$BASE_DIR/push
EnvironmentFile=$BASE_DIR/push/.env
ExecStart=$node_bin server.mjs
Restart=always
RestartSec=3
LimitNOFILE=65535

[Install]
WantedBy=multi-user.target
EOF
    systemctl daemon-reload
    systemctl enable todaylink-push.service >/dev/null 2>&1 || true
    systemctl restart todaylink-push.service
  else
    log "后台启动推送台（nohup，日志 push-data/logs/push.log）"
    local old_pid
    old_pid="$(cat "$BASE_DIR/push-data/push.pid" 2>/dev/null || true)"
    if [ -n "$old_pid" ] && kill -0 "$old_pid" 2>/dev/null; then
      kill "$old_pid" 2>/dev/null || true
      sleep 1
    fi
    rm -f "$BASE_DIR/push-data/push.pid"
    (
      set -a
      # shellcheck disable=SC1091
      . "$BASE_DIR/push/.env"
      set +a
      cd "$BASE_DIR/push"
      nohup "$node_bin" server.mjs >> "$BASE_DIR/push-data/logs/push.log" 2>&1 &
      echo $! > "$BASE_DIR/push-data/push.pid"
    )
  fi
  echo "direct" > "$BASE_DIR/push-data/.mode" 2>/dev/null || true
}

push_proxy_health_ok() {
  local port="$1"
  command -v curl >/dev/null 2>&1 || return 1
  curl -fsS --max-time 3 --cacert "$BASE_DIR/push-tls/ca.crt" \
    --cert "$BASE_DIR/push-tls/client.crt" --key "$BASE_DIR/push-tls/client.key" \
    "https://127.0.0.1:${port}/health" >/dev/null 2>&1
}

print_push_tls_hint() {
  local pport="$1"
  printf '    mTLS 入口     : https://127.0.0.1:%s（必须带客户端证书；无证书会被 nginx 拒绝）\n' "$pport"
  printf '    浏览器导入    : %s/push-tls/client.p12（密码见 push-tls/client-password.txt）\n' "$BASE_DIR"
  printf '    curl 访问示例 : curl --cacert %s/push-tls/ca.crt --cert %s/push-tls/client.crt --key %s/push-tls/client.key https://127.0.0.1:%s/\n' \
    "$BASE_DIR" "$BASE_DIR" "$BASE_DIR" "$pport"
  printf '    证书目录      : %s/push-tls（ca.crt / server.crt / client.crt / client.key）\n' "$BASE_DIR"
  printf '    指纹白名单    : %s/push/allowed.json（本次客户端证书指纹已写入）\n' "$BASE_DIR"
}

setup_push() {
  if [ ! -f "$BASE_DIR/push/server.mjs" ]; then
    warn "部署包内未找到 push/，跳过推送台部署"
    return 0
  fi
  log "部署可选组件：推送台（安装包上传/发布台 + mTLS 反代）"
  ensure_push_env
  PUSH_TLS_OK=0
  if ensure_push_tls; then PUSH_TLS_OK=1; fi
  local started=0
  if [ "$MODE" = "docker" ]; then
    if install_push_docker; then started=1; fi
  else
    if install_push_direct; then started=1; fi
  fi
  local push_port
  if [ "$MODE" = "docker" ]; then
    push_port="$(read_env PUSH_HOST_PORT)"; push_port="${push_port:-$PUSH_PORT_DEFAULT}"
  else
    push_port="$(push_read_env PORT)"; push_port="${push_port:-$PUSH_PORT_DEFAULT}"
  fi
  if [ "$started" = "1" ]; then
    if wait_push_health "$push_port"; then
      ok "推送台已启动（回环调试口）：http://127.0.0.1:${push_port}"
      printf '    推送台配置    : %s/push/.env（PUBLIC_BASE / PUBLIC_HOST / 签名指纹等按实际修改）\n' "$BASE_DIR"
      if [ "$PUSH_TLS_OK" = "1" ] && [ "$MODE" = "docker" ]; then
        local pport
        pport="$(read_env PUSH_PROXY_PORT)"; pport="${pport:-$PUSH_PROXY_PORT_DEFAULT}"
        if push_proxy_health_ok "$pport"; then
          ok "推送台 mTLS 反代已就绪（需客户端证书）"
        else
          warn "推送台 mTLS 反代健康检查未通过（https://127.0.0.1:${pport}/health）；请查看 docker compose --profile push logs todaylink-push-proxy"
        fi
        print_push_tls_hint "$pport"
      elif [ "$PUSH_TLS_OK" = "1" ]; then
        printf '    证书与 nginx 参考配置已生成：%s/push-tls/nginx.conf（直接运行模式需把该 server 块 include 进系统 nginx）\n' "$BASE_DIR"
        print_push_tls_hint "$PUSH_PROXY_PORT_DEFAULT"
      else
        printf '    [!] 未生成 mTLS 证书：仅回环 HTTP 调试口可用。安装 openssl 后重跑 sudo bash install.sh --push 可补齐。\n'
      fi
      printf '    推送台管理    : Docker: docker compose --profile push ps|logs -f；直接运行: systemctl status todaylink-push\n'
    else
      warn "推送台健康检查未通过（http://127.0.0.1:${push_port}/health），请查看推送台日志"
    fi
  else
    warn "推送台未启动；可稍后重跑 sudo bash install.sh --push 或按 DEPLOY.md 手工部署"
  fi
}

# ---------- 主流程 ----------
log "FinalTask 服务端部署 · 目录：$BASE_DIR"
# 统一北京时间：宿主机系统时区也设为 Asia/Shanghai（标准时区，随部署包/开源分发保留）
if [ "$(id -u)" = "0" ]; then
  tz_set=0
  if command -v timedatectl >/dev/null 2>&1 && timedatectl set-timezone Asia/Shanghai 2>/dev/null; then
    tz_set=1
  fi
  if [ "$tz_set" = "0" ] && [ -f /usr/share/zoneinfo/Asia/Shanghai ]; then
    if ln -snf /usr/share/zoneinfo/Asia/Shanghai /etc/localtime 2>/dev/null \
      && echo 'Asia/Shanghai' > /etc/timezone 2>/dev/null; then
      tz_set=1
    fi
  fi
  if [ "$tz_set" = "1" ]; then
    log "系统时区已设为 Asia/Shanghai（北京时间，UTC+8）"
  else
    warn "未能修改系统时区；服务端进程仍固定使用 Asia/Shanghai（UTC+8）"
  fi
fi
if ! ensure_certs; then
  warn "未找到 openssl，无法自动生成管理后台 HTTPS 证书（certs/）。"
  warn "Docker 模式下管理后台将不可用；可用以下命令生成后重新运行本脚本："
  warn "  mkdir -p certs && openssl req -x509 -newkey rsa:2048 -nodes -keyout certs/admin.key -out certs/admin.crt -days 3650 -subj '/CN=TodayLink Admin'"
fi
ensure_env
PORT="$(read_env PORT)"; PORT="${PORT:-8787}"

if [ "$MODE" = "auto" ]; then
  if docker_ready; then
    MODE="docker"
  elif node_ready; then
    MODE="direct"
  else
    die "服务器既没有可用的 Docker，也没有 Node.js 20/22。请安装 Docker（推荐）或 Node.js 22 后重试。"
  fi
  # 已部署过则沿用上次模式
  if [ -f "$BASE_DIR/.deploy-mode" ]; then
    prev="$(cat "$BASE_DIR/.deploy-mode" 2>/dev/null || true)"
    if [ "$prev" = "docker" ] && docker_ready; then MODE="docker"; fi
    if [ "$prev" = "direct" ] && node_ready; then MODE="direct"; fi
  fi
fi

if [ "$MODE" = "docker" ]; then
  log "部署模式：Docker 容器"
  install_docker
else
  log "部署模式：直接运行（Node.js）"
  install_direct
fi

log "等待服务就绪（端口 $PORT）..."
if ! wait_health "$PORT"; then
  warn "健康检查未通过（http://127.0.0.1:$PORT/api/health）。最近日志："
  if [ "$MODE" = "docker" ]; then
    (cd "$BASE_DIR" && "${COMPOSE_CMD[@]}" logs --tail=60) || true
  elif [ -f "$BASE_DIR/logs/server.log" ]; then
    tail -n 60 "$BASE_DIR/logs/server.log" || true
  elif command -v journalctl >/dev/null 2>&1; then
    journalctl -u finaltask.service -n 60 --no-pager || true
  fi
  exit 1
fi

IP="$(lan_ip)"
ADMIN_PASSWORD="$(read_env ADMIN_PASSWORD)"
ADMIN_TOTP="$(read_env ADMIN_TOTP_SECRET)"
APP_PHONE="$(read_env INITIAL_USER_PHONE)"
APP_PASS="$(read_env INITIAL_USER_PASSWORD)"
SMS_ON="$(read_env SMS_ENABLED)"; SMS_ON="${SMS_ON:-0}"
SMS_TPL="$(read_env SMS_TEMPLATE_CODE)"

printf '\n'
ok "FinalTask 服务端已启动（模式：$MODE）"
printf '  服务地址      : http://%s:%s\n' "$IP" "$PORT"
printf '  本机健康检查  : http://127.0.0.1:%s/api/health\n' "$PORT"
printf '  Android 客户端: 首次启动填写上面的服务地址\n'
printf '\n'
printf '  管理后台（Docker / 直接运行方式相同）:\n'
if [ -f "$BASE_DIR/certs/admin.crt" ]; then
  printf '    1) 在你的电脑执行 SSH 隧道：ssh -L 18443:127.0.0.1:18443 <user>@%s\n' "$IP"
  printf '    2) 浏览器打开：https://127.0.0.1:18443/admin\n'
  printf '       首次访问会提示自签名证书不受信任，选择「高级 → 继续前往」即可。\n'
else
  printf '    [!] 未生成管理后台 HTTPS 证书；Docker 模式下后台不可用。\n'
  printf '        直接运行模式可临时用 SSH 隧道访问：ssh -L %s:127.0.0.1:%s <user>@%s → http://127.0.0.1:%s/admin\n' "$PORT" "$PORT" "$IP" "$PORT"
fi
printf '  管理员账号    : admin\n'
printf '  管理员初始密码: %s\n' "$ADMIN_PASSWORD"
printf '  TOTP 密钥     : %s\n' "$ADMIN_TOTP"
printf '  （凭据同时保存在 .env，请妥善保管；登录后请尽快修改）\n'
printf '\n'
printf '  App 初始手机号: %s\n' "$APP_PHONE"
printf '  App 初始密码  : %s\n' "$APP_PASS"
printf '  （Android 端可直接用「手机号 + 初始密码」登录；该手机号账号已存在时不会覆盖密码）\n'
printf '\n'
if [ "$SMS_ON" = "1" ] && [ -n "$SMS_TPL" ]; then
  printf '  手机验证码登录: 已启用（模板编码 %s）\n' "$SMS_TPL"
  printf '    App 登录页会显示「用短信验证码登录」；也可在管理后台「配置中心」随时开关或修改\n'
else
  printf '  手机验证码登录: 未启用\n'
  printf '    开启方式一：管理后台 → 配置中心 → 短信验证码登录（即时生效）\n'
  printf '    开启方式二：在 .env 设置 SMS_ENABLED=1 与 SMS_TEMPLATE_CODE=<模板编码> 后重启\n'
fi
printf '\n'
printf '  数据目录      : %s/data\n' "$BASE_DIR"
printf '  时区          : Asia/Shanghai（北京时间，UTC+8）\n'
printf '  日常管理      : bash manage.sh status | start | stop | restart | logs\n'
printf '  放行端口示例  : ufw allow %s/tcp   （云服务器还需在安全组放行）\n' "$PORT"
printf '\n'
if [ "$PUSH_ENABLE" = "1" ]; then
  setup_push
  printf '\n'
fi
