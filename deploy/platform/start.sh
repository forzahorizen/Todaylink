#!/usr/bin/env bash
# FinalTask 可视化一键部署平台启动脚本（Windows 用根目录 Deploy-FinalTask.cmd）
set -euo pipefail
cd "$(dirname "$0")/../.."
if ! command -v node >/dev/null 2>&1; then
  echo "未找到 Node.js，请先安装 Node.js 20/22 LTS。" >&2
  exit 1
fi
exec node deploy/platform/server.mjs "$@"
