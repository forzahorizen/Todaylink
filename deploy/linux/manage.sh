#!/usr/bin/env bash
# FinalTask / TodayLink 服务端日常管理脚本
# 用法：
#   bash manage.sh status            # 状态与健康检查
#   bash manage.sh start             # 启动
#   bash manage.sh stop              # 停止
#   bash manage.sh restart           # 重启
#   bash manage.sh logs [行数]       # 查看日志（默认 100 行；加 -f 持续跟踪）
#   bash manage.sh uninstall [--purge]  # 卸载服务（--purge 同时删除 .env 与 data）
set -euo pipefail

BASE_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$BASE_DIR"

log()  { printf '\033[1;36m[管理]\033[0m %s\n' "$*"; }
warn() { printf '\033[1;33m[注意]\033[0m %s\n' "$*" >&2; }

read_env() {
  [ -f "$BASE_DIR/.env" ] || return 0
  grep -E "^${1}=" "$BASE_DIR/.env" | head -n 1 | cut -d= -f2- || true
}

PORT="$(read_env PORT)"; PORT="${PORT:-8787}"

detect_compose() {
  command -v docker >/dev/null 2>&1 || return 1
  if docker compose version >/dev/null 2>&1; then COMPOSE_CMD=(docker compose); return 0; fi
  if command -v docker-compose >/dev/null 2>&1; then COMPOSE_CMD=(docker-compose); return 0; fi
  return 1
}

docker_ready() { command -v docker >/dev/null 2>&1 && docker info >/dev/null 2>&1 && detect_compose; }
node_bin() { command -v node || true; }
have_systemd_unit() { command -v systemctl >/dev/null 2>&1 && [ -f /etc/systemd/system/finaltask.service ] && [ -d /run/systemd/system ]; }

health_ok() {
  local url="http://127.0.0.1:$PORT/api/health"
  if command -v curl >/dev/null 2>&1; then curl -fsS --max-time 2 "$url" >/dev/null 2>&1
  elif command -v wget >/dev/null 2>&1; then wget -q -T 2 -O /dev/null "$url" 2>/dev/null
  elif command -v node >/dev/null 2>&1; then node -e "fetch('$url').then(r=>process.exit(r.ok?0:1)).catch(()=>process.exit(1))" >/dev/null 2>&1
  else return 1; fi
}

push_status() {
  [ -f "$BASE_DIR/push/.env" ] || [ -d "$BASE_DIR/push-data" ] || return 0
  local pp; pp="$(read_env PUSH_HOST_PORT)"; pp="${pp:-18900}"
  local url="http://127.0.0.1:$pp/health" ok=0
  if command -v curl >/dev/null 2>&1; then curl -fsS --max-time 2 "$url" >/dev/null 2>&1 && ok=1
  elif command -v wget >/dev/null 2>&1; then wget -q -T 2 -O /dev/null "$url" 2>/dev/null && ok=1
  elif command -v node >/dev/null 2>&1; then node -e "fetch('$url').then(r=>process.exit(r.ok?0:1)).catch(()=>process.exit(1))" >/dev/null 2>&1 && ok=1
  fi
  if [ "$ok" = "1" ]; then echo "推送台   : 运行中 (http://127.0.0.1:$pp，仅本机回环)"; else echo "推送台   : 未运行或未启用（install.sh --push）"; fi
}

current_mode() {
  if [ -f "$BASE_DIR/.deploy-mode" ]; then cat "$BASE_DIR/.deploy-mode"; return; fi
  if docker_ready && docker ps -a --format '{{.Names}}' 2>/dev/null | grep -qx 'todaylink-server'; then echo docker; return; fi
  echo direct
}

direct_pid() {
  local pf="$BASE_DIR/data/server.pid"
  if [ -f "$pf" ]; then
    local pid; pid="$(cat "$pf" 2>/dev/null || true)"
    if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then echo "$pid"; return 0; fi
  fi
  return 1
}

direct_start() {
  local node; node="$(node_bin)"
  [ -n "$node" ] || { warn "未找到 node，无法直接运行。"; exit 1; }
  [ -f "$BASE_DIR/server/dist/index.js" ] || { warn "server/dist 不存在，请重新执行 install.sh。"; exit 1; }
  mkdir -p "$BASE_DIR/data" "$BASE_DIR/logs"
  if [ "$(id -u)" = "0" ] && have_systemd_unit; then
    systemctl start finaltask.service
    return
  fi
  if direct_pid >/dev/null; then log "服务已在运行"; return; fi
  (
    set -a
    # shellcheck disable=SC1091
    . "$BASE_DIR/.env"
    set +a
    export ADMIN_WEB_DIR="$BASE_DIR/admin" NODE_ENV=production
    cd "$BASE_DIR/server"
    nohup "$node" dist/index.js >> "$BASE_DIR/logs/server.log" 2>&1 &
    echo $! > "$BASE_DIR/data/server.pid"
  )
}

direct_stop() {
  if [ "$(id -u)" = "0" ] && have_systemd_unit; then
    systemctl stop finaltask.service || true
  fi
  local pid
  if pid="$(direct_pid)"; then
    kill "$pid" 2>/dev/null || true
    sleep 1
    kill -9 "$pid" 2>/dev/null || true
  fi
  rm -f "$BASE_DIR/data/server.pid"
}

docker_cmd_mode() {
  docker_ready || { warn "Docker 不可用"; exit 1; }
  "${COMPOSE_CMD[@]}" "$@"
}

cmd="${1:-status}"
shift || true

case "$cmd" in
  status)
    MODE="$(current_mode)"
    echo "部署目录: $BASE_DIR"
    echo "部署模式: $MODE"
    echo "服务端口: $PORT"
    if health_ok; then echo "健康检查: 正常 (http://127.0.0.1:$PORT/api/health)"; else echo "健康检查: 不可用"; fi
    push_status
    if [ "$MODE" = "docker" ] && docker_ready; then
      "${COMPOSE_CMD[@]}" ps || true
    elif have_systemd_unit; then
      systemctl --no-pager --lines=0 status finaltask.service || true
    else
      if pid="$(direct_pid)"; then echo "进程 PID: $pid"; else echo "进程: 未运行"; fi
    fi
    ;;
  start)
    MODE="$(current_mode)"
    if [ "$MODE" = "docker" ]; then docker_cmd_mode up -d --no-build; else direct_start; fi
    log "已启动（端口 $PORT）"
    ;;
  stop)
    MODE="$(current_mode)"
    if [ "$MODE" = "docker" ]; then docker_cmd_mode stop; else direct_stop; fi
    log "已停止"
    ;;
  restart)
    MODE="$(current_mode)"
    if [ "$MODE" = "docker" ]; then
      docker_cmd_mode up -d --no-build --force-recreate
    else
      direct_stop
      direct_start
    fi
    log "已重启"
    ;;
  logs)
    MODE="$(current_mode)"
    N="100"; FOLLOW=0
    for a in "$@"; do
      case "$a" in
        -f|--follow) FOLLOW=1 ;;
        *) [[ "$a" =~ ^[0-9]+$ ]] && N="$a" ;;
      esac
    done
    if [ "$MODE" = "docker" ]; then
      if [ "$FOLLOW" = "1" ]; then docker_cmd_mode logs -f --tail="$N"; else docker_cmd_mode logs --tail="$N"; fi
    elif have_systemd_unit; then
      if [ "$FOLLOW" = "1" ]; then journalctl -u finaltask.service -f -n "$N"; else journalctl -u finaltask.service -n "$N" --no-pager; fi
    else
      [ -f "$BASE_DIR/logs/server.log" ] || { warn "暂无日志"; exit 0; }
      if [ "$FOLLOW" = "1" ]; then tail -n "$N" -f "$BASE_DIR/logs/server.log"; else tail -n "$N" "$BASE_DIR/logs/server.log"; fi
    fi
    ;;
  uninstall)
    MODE="$(current_mode)"
    if [ "$MODE" = "docker" ]; then
      docker_ready && "${COMPOSE_CMD[@]}" --profile push down || true
    else
      direct_stop
      if [ "$(id -u)" = "0" ] && command -v systemctl >/dev/null 2>&1; then
        systemctl disable todaylink-push.service >/dev/null 2>&1 || true
        systemctl stop todaylink-push.service >/dev/null 2>&1 || true
        rm -f /etc/systemd/system/todaylink-push.service
        systemctl daemon-reload >/dev/null 2>&1 || true
      fi
      push_pid="$(cat "$BASE_DIR/push-data/push.pid" 2>/dev/null || true)"
      if [ -n "$push_pid" ] && kill -0 "$push_pid" 2>/dev/null; then kill "$push_pid" 2>/dev/null || true; fi
      rm -f "$BASE_DIR/push-data/push.pid"
    fi
    if [ "$(id -u)" = "0" ] && command -v systemctl >/dev/null 2>&1; then
      systemctl disable finaltask.service >/dev/null 2>&1 || true
      rm -f /etc/systemd/system/finaltask.service
      systemctl daemon-reload >/dev/null 2>&1 || true
    fi
    rm -f "$BASE_DIR/.deploy-mode"
    if [ "${1:-}" = "--purge" ]; then
      rm -rf "$BASE_DIR/data" "$BASE_DIR/logs" "$BASE_DIR/.env"
      log "已卸载并删除 data/、logs/、.env"
    else
      log "已卸载服务和容器（data/、.env 保留；加 --purge 可一并删除）"
    fi
    ;;
  *)
    echo "用法: bash manage.sh status|start|stop|restart|logs [行数] [-f]|uninstall [--purge]" >&2
    exit 1
    ;;
esac
