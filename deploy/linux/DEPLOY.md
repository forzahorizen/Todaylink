# FinalTask 服务端部署包 · 使用说明

这个目录是把 TodayLink 服务端部署到 Linux 服务器的最小交付包：包含服务端源码/构建产物、管理后台、可选安卓 APK、Docker 镜像（可选）以及一键部署脚本。

## 一键部署（推荐）

```bash
# 上传并解压部署包后，进入目录
cd FinalTask-Deploy

# 自动选择模式：Docker 可用 → Docker 容器；否则 → Node.js 直接运行
sudo bash install.sh

# 可选参数
sudo bash install.sh --docker          # 强制 Docker 容器
sudo bash install.sh --direct          # 强制直接运行（Node.js 20/22）
sudo bash install.sh --port 9000       # 指定对外端口（默认 8787）
sudo bash install.sh --sms-enable --sms-template <模板编码>   # 开启手机号短信验证码登录
sudo bash install.sh --push            # 同时部署可选组件「推送台」（仅本机 127.0.0.1:18900）
sudo bash install.sh --no-systemd      # 直接运行时用 nohup，不写 systemd 服务
```

也可用环境变量传入短信配置：`SMS_ENABLED=1 SMS_TEMPLATE_CODE=<模板编码> SMS_API_BASE=https://push.spug.cc SMS_VALID_MINUTES=10 sudo -E bash install.sh`（已部署过会更新 `.env` 中的对应项）。

脚本会自动完成：

1. 首次运行生成 `.env`：随机 `JWT_SECRET`、`DATA_KEY`、管理员密码和 TOTP 密钥；重复运行会保留已有 `.env`。
2. 准备 `certs/admin.crt` 与 `certs/admin.key`（部署包已自带；缺失时用 `openssl` 生成）：管理后台使用独立 HTTPS 端口 `18443`，宿主机只发布到 `127.0.0.1`。
3. Docker 模式：有 `server-image.tar.gz` 时直接 `gzip -dc | docker load` 离线镜像；没有时从 `server/` 源码构建镜像（首次需要联网拉基础镜像与 npm 依赖）。
4. 直接运行模式：`npm ci` + `npm run build`，优先注册 systemd 服务 `finaltask`；没有 systemd 时退化到 `nohup`。
5. 等待 `/api/health` 通过，打印服务地址、管理员凭据和管理命令。
6. 时区统一为北京时间（`Asia/Shanghai`，UTC+8）：`install.sh` 会尝试 `timedatectl set-timezone Asia/Shanghai`，并在 `.env` / 容器里固定 `TZ=Asia/Shanghai`；服务端按天统计、后台时间与留存清理都按北京时间零点分界。

## 环境要求

| 模式 | 要求 |
|---|---|
| Docker（推荐） | Docker 20.10+ 与 Compose v2（`docker compose` 或 `docker-compose`） |
| 直接运行 | Node.js 20 或 22 LTS + npm（以及编译 `better-sqlite3` 需要的 `python3 make g++`；有预编译包时不需要） |

服务器只需要对外放行 App 业务端口（默认 TCP 8787）。管理后台端口 18443 只绑定在服务器 `127.0.0.1`，**不要**在安全组/防火墙里对外放行 18443。云服务器还要在安全组里放行业务端口。

## 访问管理后台

管理后台走独立 HTTPS 端口 `18443`，宿主机只监听 `127.0.0.1`（Docker 与直接运行两种模式一致）。推荐用 SSH 隧道：

```bash
# 在你的电脑上执行（user/server-ip 换成你的）
ssh -L 18443:127.0.0.1:18443 user@server-ip

# 然后浏览器打开
https://127.0.0.1:18443/admin
```

首次访问浏览器会提示自签名证书不受信任（证书为 `CN=TodayLink Admin`，仅用于加密本机回环管理流量），选择「高级 → 继续前往 127.0.0.1」即可。管理员账号固定为 `admin`，初始密码和 TOTP 密钥在 `install.sh` 输出里，也保存在 `.env` 的 `ADMIN_PASSWORD` / `ADMIN_TOTP_SECRET`。第一次登录后台后请按提示绑定 TOTP 并妥善保存凭据。

> 直接运行模式仍保留 `LOOPBACK_ADMIN=1`：在服务器上也可临时 `ssh -L 8787:127.0.0.1:8787 user@server-ip` 后打开 `http://127.0.0.1:8787/admin`。若要对公网提供后台，请在前面加 HTTPS 反向代理并设置 `TRUST_PROXY=1`，不要直接暴露明文端口。
>
> 如果 `certs/` 缺失且系统没有 `openssl`：直接运行模式仍可通过 8787 回环访问后台；Docker 模式下后台端口会被禁用（App API 正常）。手动生成证书：
>
> ```bash
> mkdir -p certs && openssl req -x509 -newkey rsa:2048 -nodes \
>   -keyout certs/admin.key -out certs/admin.crt -days 3650 -subj "/CN=TodayLink Admin"
> sudo bash install.sh   # 重新执行以生效
> ```

## 可选组件：推送台（`--push`，内置 mTLS 证书门禁）

`push/` 是 mTLS 保护的安装包上传/发布台（把已签名 APK / HAP 上传并发布为下载页 + 版本清单）。它默认只监听 `127.0.0.1:18900`；对外入口由同组件的 nginx 反代提供（客户端证书校验通过后才转发）。

```bash
sudo bash install.sh --push      # 首次或已部署后均可单独执行；会自动生成 mTLS 证书并启动推送台 + 反代
```

执行后：

- **Docker 模式**：compose 启动两个容器（`profiles: ["push"]`）——`todaylink-push`（18900，仅回环）和 `todaylink-push-proxy`（nginx，`127.0.0.1:19443 -> 8443`，`ssl_verify_client on`）；有 `push-image.tar.gz` / `push-proxy-image.tar.gz` 时离线加载，否则在线构建。日常：`docker compose --profile push ps` / `logs -f`。
- **直接运行模式**：需要 Node.js **≥ 22.5**；安装 `push/` 依赖，注册 systemd 服务 `todaylink-push`（无 systemd 时 nohup）。同时生成 `push-tls/nginx.conf`，把里面的 server 块 include 进系统 nginx 即可得到同样的 https 入口（脚本不自动改系统 nginx）。
- **自动生成的证书（`push-tls/`，保持 700/600 权限）**：
  - `ca.crt` / `ca.key`：自签 CA（CN=TodayLink Push CA）
  - `server.crt` / `server.key`：服务端证书（SAN 含 `localhost`、`127.0.0.1`、`push.example.com`；换真实域名请重签）
  - `client.crt` / `client.key` / `client.p12`：客户端证书；浏览器用 `client.p12`（导入 Windows「当前用户 → 个人」），密码在 `push-tls/client-password.txt`
  - 客户端证书的 SHA-256 指纹会自动写入 `push/allowed.json`（初始为空时）
- **访问**：
  - 浏览器：导入 `client.p12` 后打开 `https://127.0.0.1:19443/`（自签 CA，首次需信任/继续访问）→ 弹出证书选择框。
  - curl：`curl --cacert push-tls/ca.crt --cert push-tls/client.crt --key push-tls/client.key https://127.0.0.1:19443/`
  - 不带客户端证书 → nginx 直接返回 400（`No required SSL certificate was sent`）；直连 18900 且无 nginx 注入头 → 401 `需要客户端证书`。
- **命令行一键发布（mTLS）**：部署包内的 `push/cli.mjs` 使用同一套证书直接操作推送台：
  `node push/cli.mjs state --tls-dir push-tls`（看线上/建议版本），
  `node push/cli.mjs release --build -m "更新说明" --tls-dir push-tls`（在带 `android-app/` 的源码目录里：按建议版本构建 → 上传校验 → 发布；也可 `--file` 上传已构建的 APK/HAP）。
  注意 APK 上传需要在推送台配置签名证书指纹（`push/.env` 的 `APK_SIGNER_SHA256`，Docker 模式对应根 `.env` 的 `PUSH_APK_SIGNER_SHA256`），否则服务端按策略拒收；详见 `push/README.md`。
- **配置**：`push/.env`（`PUBLIC_BASE` / `PUBLIC_BASE_HARMONY` / `PUBLIC_HOST` 发布域名、`ALLOWED_ORIGINS`、`APK_SIGNER_SHA256` 签名指纹、可选 SMTP 告警；Docker 模式对应改根目录 `.env` 的 `PUSH_*` 项后 `docker compose --profile push up -d`）；白名单 `push/allowed.json`（`{"<sha256指纹>": "<证书名>"}`）；数据目录 `push-data/`。
- 健康检查：`curl http://127.0.0.1:18900/health`（本机回环，不带证书也可，仅返回服务名/版本/时间）。
- 公网部署：把 `push-tls/nginx.conf`（或 compose 反代）的证书换成受信证书/域名并让 nginx 对公网监听 443；不要把 18900/19443 加进云服务器安全组。客户端证书签发说明见 `push/public/cert-help.html`。

## 手机号短信验证码登录

App 登录页支持「手机号 + 短信验证码」登录（服务端 `/api/auth/sms-code` 发码、`/api/auth/login-sms` 登录）。默认关闭，两种开启方式任选：

1. **管理后台（推荐，即时生效，无需重启）**：登录后台 →「配置中心」→「短信验证码登录」→ 填写短信模板编码并打开开关 → 保存。后台设置保存在数据库 `app_config`，优先于 `.env`；关闭后 App 登录页自动隐藏验证码入口。
2. **部署 / `.env`**：`install.sh --sms-enable --sms-template <模板编码>`，或编辑 `.env`：
   ```dotenv
   SMS_ENABLED=1
   SMS_TEMPLATE_CODE=<push.spug.cc 后台的模板编码>
   SMS_API_BASE=https://push.spug.cc
   SMS_TIMEOUT_MS=8000
   SMS_VALID_MINUTES=10
   ```
   改完执行 `bash manage.sh restart`（Docker 模式重新 `install.sh` 或重启容器）生效。

说明：模板编码在短信服务商（默认 push.spug.cc）后台「验证码 → 短信」选官方模板后，从调用 URL `https://push.spug.cc/sms/<模板编码>` 取最后一段；`SMS_TEMPLATE_CODE` 为空或 `SMS_ENABLED=0` 时通道不生效，`/api/health` 的 `features.smsLogin` 为 `false`，App 不会显示验证码登录入口。部署平台「服务端 → 服务端配置」也提供同样的设置项。

## 日常管理

```bash
bash manage.sh status        # 查看状态与健康检查
bash manage.sh start         # 启动
bash manage.sh stop          # 停止
bash manage.sh restart       # 重启
bash manage.sh logs 100      # 最近 100 行日志
bash manage.sh logs -f       # 持续跟踪日志
bash manage.sh uninstall     # 卸载服务（保留数据与 .env）
bash manage.sh uninstall --purge  # 卸载并删除 data/、logs/、.env
```

## 目录说明

| 路径 | 说明 |
|---|---|
| `install.sh` / `manage.sh` | 一键部署与日常管理脚本 |
| `docker-compose.yml` | 部署包根目录的 Docker Compose 配置 |
| `.env` | 首次部署生成，包含密钥与管理员凭据（**不要提交/外传**） |
| `data/` | SQLite 数据库、上传的图片/语音（**备份就是备份整个目录**） |
| `logs/` | 直接运行模式的日志（systemd 模式看 `journalctl -u finaltask`） |
| `certs/` | 管理后台 HTTPS 自签名证书（`admin.crt` / `admin.key`，随包生成，可自行替换） |
| `server/` | 服务端源码与已编译的 `dist/`、Dockerfile |
| `admin/` | 管理后台静态页面 |
| `push/` | 可选：推送台源码与 `Dockerfile`、`nginx/` 反代定义（`install.sh --push` 时启用） |
| `push-data/` | 可选：推送台数据目录（上传包、版本清单、`upload.db`、日志；启用推送台后生成） |
| `push-tls/` | 可选：推送台 mTLS 证书（CA / 服务端 / 客户端 `.p12` / 密码 / 系统 nginx 参考配置；`--push` 生成，**勿外传**） |
| `android/` | 可选：安卓 APK |
| `source/` | 可选：完整对应源码压缩包（AGPL-3.0 合规） |
| `server-image.tar.gz` | 可选：离线 Docker 镜像 |
| `push-image.tar.gz` | 可选：推送台离线 Docker 镜像 |
| `push-proxy-image.tar.gz` | 可选：推送台 mTLS 反代（nginx）离线 Docker 镜像 |

## 升级

保留 `.env` 与 `data/`，把新部署包解压覆盖到同目录后重新执行 `sudo bash install.sh` 即可：

```bash
# 假设新包解压在 /tmp/FinalTask-Deploy
sudo cp /tmp/FinalTask-Deploy/server -r /opt/finaltask/   # 或用 tar 覆盖
sudo cp /tmp/FinalTask-Deploy/install.sh /tmp/FinalTask-Deploy/manage.sh /opt/finaltask/
sudo bash /opt/finaltask/install.sh
```

## 备份

所有业务数据都在 `data/`（数据库 + 上传文件）。停止服务或低峰期直接打包整个 `data/`；`.env` 里的 `DATA_KEY` 必须一起备份，丢失后加密消息与备忘录将无法解密。

```bash
sudo tar -czf finaltask-data-$(date +%Y%m%d).tar.gz data .env certs
```

## 安全建议

- 默认是明文 HTTP，适合内网/自用；公网长期使用建议前面加 Nginx/Caddy 做 HTTPS 反向代理（设置 `TRUST_PROXY=1` 并正确传 `X-Forwarded-*`），或配置 `TLS_CERT`/`TLS_KEY` 启用服务端 TLS。
- 不要提交 `.env`、`data/`、`keystore.properties` 与签名密钥。
- 本项目以 AGPL-3.0-only 发布；通过网络向用户提供服务时，需按 AGPL 第 13 条向用户提供对应源码（部署包中的 `source/` 即为完整对应源码）。
