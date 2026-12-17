#!/usr/bin/env bash
# FinalTask / TodayLink 服务端一键部署脚本（Linux）
#
# 用法：
#   sudo bash install.sh                 # 自动：Docker 可用则用 Docker，否则直接运行 Node
#   sudo bash install.sh --docker        # 强制 Docker 容器
#   sudo bash install.sh --direct        # 强制直接运行（Node.js 20/22）
#   sudo bash install.sh --port 9000     # 指定对外端口（默认 8787）
#   sudo bash install.sh --sms-enable --sms-template <模板编码>   # 开启手机号短信验证码登录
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

log()  { printf '\033[1;36m[部署]\033[0m %s\n' "$*"; }
ok()   { printf '\033[1;32m[完成]\033[0m %s\n' "$*"; }
warn() { printf '\033[1;33m[注意]\033[0m %s\n' "$*" >&2; }
die()  { printf '\033[1;31m[失败]\033[0m %s\n' "$*" >&2; exit 1; }

usage() {
  sed -n '2,14p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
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
