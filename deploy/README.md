# FinalTask 可视化一键部署平台

放在 `deploy/` 下的本地 Web 控制台，把 **服务端部署**、**安卓端构建**、**服务器部署包打包** 三件事收进一个页面。零第三方依赖（只用 Node.js 内置模块），默认只监听 `127.0.0.1`。

> **部署建议**：正式使用请走「一键打包」生成 Linux 部署包并部署到**服务器**（公网可达、systemd/Docker 常驻）；本机部署/本地运行仅用于试用与调试，不建议长期作为服务端使用。

## 启动

**Windows**：双击根目录 `Deploy-FinalTask.cmd`（自动打开 `http://127.0.0.1:8977`）。

**Linux / macOS**：

```bash
bash deploy/platform/start.sh
# 可选环境变量：DEPLOY_PLATFORM_PORT=8977  DEPLOY_PLATFORM_HOST=127.0.0.1
# 不自动打开浏览器：加 --no-open
```

前提：本机有 Node.js 20/22（部署平台本身和「直接运行」模式使用它）。

## 页面功能

| 页面 | 能做什么 |
|---|---|
| **总览** | 环境检测（Node / npm / Docker / JDK / Android SDK / adb）、三步进度（服务端 / APK / 部署包）、一键本地部署、服务端状态与凭据入口 |
| **服务端** | 选择 Docker 容器（推荐）或直接运行（Node）；一键构建并启动 / 重启 / 停止 / 健康检查；编辑 `server/.env`（端口、注册开关、短信验证码登录、留存天数、管理员密码、TOTP、JWT、DATA_KEY）；重新生成随机密钥 |
| **安卓端** | 选择 Debug / Release 构建 APK，并选择**地图构建方式：自动 / 全量展示 / 轻量化**。**地图 Key 使用高德地图（AMap）Key**（到高德开放平台 lbs.amap.com 申请：Android SDK Key 需绑定包名与签名 SHA-1，Web 服务 Key 用于逆地理编码）。构建前部署台会调用高德接口校验 Key 的平台与可调用性：自动模式下填写了有效 `AMAP_KEY` 就构建**完整地图包**，未填写或校验不通过才构建**无地图轻量包**（不声明定位权限、不包含地图/定位页面与定位采集、不打包高德 SDK）；即使已填写有效 Key，也可以手动选择**轻量化**。地图功能代码始终保留，修正 Key 或切回全量后重新构建即可。Key 会保存到 `.runtime/deploy-platform/settings.json`（0600），刷新/重启部署台后仍保留；构建日志会明确显示校验结果与最终「完整地图包 / 无地图轻量包」。另支持指定 JDK / Android SDK / Gradle 缓存目录、下载 APK、通过 adb 安装；Release 首次构建自动生成签名密钥并提示备份；遇到旧版本签名不一致时提供「卸载旧版并安装」 |
| **一键打包** | 生成 Linux 服务器部署包 `dist-deploy/FinalTask-Deploy-<版本>-<时间>-<指纹>.tar.gz`：包含 `install.sh`、`manage.sh`、`docker-compose.yml`、`server/`、`admin/`、`docs/`、可选 `push/`（推送台）、可选 `server-image.tar.gz`（Docker 离线镜像）、可选 `push-image.tar.gz`（推送台离线镜像）、可选安卓 APK、可选完整对应源码、`checksums.sha256` |
| **服务器部署** | 填写服务器 IP / SSH 用户 / 端口 / 安装目录 / 服务端口，自动生成上传、解压安装、SSH 隧道访问后台的三段可复制命令 |

所有耗时操作以任务方式在后台执行，输出实时显示在底部控制台（SSE 推送，支持放大 / 复制 / 收起）。

## 服务端两种运行方式

- **Docker 容器（推荐）**：`docker compose up -d --build`，容器名 `todaylink-server`，镜像 `finaltask/todaylink-server:<版本>`，数据挂载 `server/data`，管理后台挂载 `admin/`，并挂载 `.runtime/certs` 为 `/app/certs`。App API 走 `8787`，管理后台走独立 HTTPS 端口 `127.0.0.1:18443`（仅宿主机回环发布）。
- **直接运行（Node.js）**：`npm ci` + `npm run build` + 后台启动 `node dist/index.js`，PID 记录在 `.runtime/deploy-platform/server.pid`，日志在 `.runtime/logs/server.log`。Docker 不可用时自动使用这一模式。

- 服务端配置新增「App 初始手机号 / 初始密码」：默认标准示例手机号 `13800138000`（不是任何真实用户号码）+ 随机密码；服务端首次启动时创建该手机号 App 账号，Android 端可用「手机号 + 密码」直接登录。账号已存在时不会覆盖密码。管理后台「新增 App 账号」也要求纯数字账号必须是 1[3-9] 开头的标准 11 位手机号。
- 时区统一北京时间（部署标准，随开源分发保持）：服务端入口最早加载 `server/src/tz.ts` 固定 `Asia/Shanghai`，`/api/health` 返回 `timezone`；`Dockerfile` 装 `tzdata` 并设 `TZ=Asia/Shanghai`，两份 `docker-compose` 也显式传 `TZ`；`install.sh` 自动 `timedatectl set-timezone Asia/Shanghai`（失败回退 `/etc/localtime` 链接）并在 `.env` 强制写入 `TZ=Asia/Shanghai`；部署平台自身也固定北京时间；管理后台浏览器时钟与登录时间强制按北京时间展示。日聚合/留存清理的日期键改为北京时间本地日期（不再用 UTC `toISOString`）。`server` 下 `npm run test:timezone` 可校验整条部署链与运行时偏移。
- 手机号短信验证码登录：部署平台「服务端配置」新增 `SMS_ENABLED` / `SMS_TEMPLATE_CODE` / `SMS_API_BASE` / `SMS_VALID_MINUTES`（保存后重启服务端生效）；管理后台「配置中心 → 短信验证码登录」可随时开关、改模板编码/接口地址/有效期/超时，存 `app_config` 并立即生效（优先于 `.env`），无需重启；`install.sh` 支持 `--sms-enable --sms-template <编码> --sms-api-base <地址> --sms-valid-minutes <分钟>` 或同名环境变量。配置齐全后 `/api/health` 的 `features.smsLogin=true`，Android 登录页自动出现「用短信验证码登录」。

生成或修改 `server/.env` 后，重启服务端才会生效。切换模式（Docker ⇄ 直接运行）时会自动停掉占用 8787 的另一种服务，避免端口冲突；直接运行模式会校验子进程是否存活，不会把别的进程健康检查误判为启动成功。

服务端依赖安装直接调用当前 Node 自带的 `npm-cli.js`，兼容 Node 安装目录带空格的路径（如 `D:\Node js`）。

## 目录

```text
deploy/
├── README.md                     # 本文件
├── linux/
│   ├── install.sh                # 服务器一键部署（Docker 优先，Node 兜底）
│   ├── manage.sh                 # 服务器日常管理（status/start/stop/restart/logs/uninstall）
│   ├── docker-compose.bundle.yml # 部署包用 compose 模板（打包时替换 __VERSION__）
│   └── DEPLOY.md                 # 随部署包分发的部署说明
└── platform/
    ├── server.mjs                # 控制台后端 + API + 任务队列 + 打包逻辑
    ├── start.sh                  # Linux/macOS 启动脚本
    └── public/                   # 前端（index.html / style.css / app.js）
```

## 控制台 API（本地）

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/overview` | 环境、配置、服务端状态、APK / 部署包列表、当前任务 |
| GET | `/api/env` | 重新检测环境 |
| POST | `/api/settings` | 保存 JDK / Android SDK / Gradle 缓存目录 |
| POST | `/api/server/config` | 保存服务端配置 |
| POST | `/api/server/config/regenerate` | 重新生成密钥（scope: all / admin / keys） |
| POST | `/api/server/action` | `{action: deploy|restart|stop, mode: docker|direct}` |
| GET | `/api/server/logs?lines=120` | 服务端日志 |
| POST | `/api/server/health` | 健康检查 |
| POST | `/api/android/build` | `{variant: debug|release, mapMode?: auto|full|lite, amapKey?, amapWebKey?, jdkDir?, androidSdkDir?}`：构建前校验 AMap Key；`auto` 无/无效 Key 时降级轻量包，`full` 缺 Key 或校验失败时报错，`lite` 始终轻量化 |
| GET | `/api/android/download?variant=debug|release` | 下载 APK |
| POST | `/api/android/install` | `{variant, uninstallFirst?}` 通过 adb 安装；`uninstallFirst: true` 先卸载旧版 `com.todaylink.app` 再安装（会清空该应用本机数据） |
| POST | `/api/package` | `{includeImage?, includeSource?, apkVariant: auto|release|debug|none}` |
| GET | `/api/packages/download?file=<name>` | 下载部署包 |
| GET | `/api/events` | SSE：`job` / `log` / `hello` |

## 运行时数据（均已被 `.gitignore` 忽略）

| 路径 | 内容 |
|---|---|
| `server/.env` | 服务端配置与密钥（`0600`） |
| `server/data/` | 直接运行模式的数据（SQLite、上传文件） |
| `.runtime/deploy-platform/` | 平台设置、PID、打包临时目录 |
| `.runtime/logs/server.log` | 直接运行模式日志 |
| `.runtime/dist/` | 最近一次构建的 APK 副本 |
| `.runtime/keystore/` | Release 签名密钥（自动生成时） |
| `.runtime/certs/` | 管理后台 HTTPS 自签名证书（Docker 模式与本机打包使用） |
| `android-app/local.properties`、`android-app/keystore.properties` | 本机构建配置，不应提交 |
| `dist-deploy/` | 生成的 Linux 部署包与 `.sha256` |

## 安全说明

- 控制台只绑定 `127.0.0.1`，并拒绝非同源 `Origin` 的请求；不要通过端口转发/代理把它暴露到公网。
- `.env` 中的 `DATA_KEY` 丢了历史加密消息与备忘录将永久不可读；备份 `server/data` 时一并备份 `.env`。
- 自动生成的 Release 签名密钥丢失后无法覆盖升级已安装的正式包，务必离线备份。
- 本机直接运行模式：管理后台 `http://127.0.0.1:8787/admin`（仅回环）；本机 Docker 模式：管理后台 `https://127.0.0.1:18443/admin`（自签名证书，浏览器需手动继续访问）。
- 服务器部署默认保持「管理后台仅本机回环可访问」：统一通过 SSH 隧道转发 `18443` 后访问 `https://127.0.0.1:18443/admin`；公网长期部署请加 HTTPS 反向代理。
- 推送台（可选，`push/`，仓库已开源）：服务器上 `sudo bash install.sh --push` 启用——自动生成 mTLS 证书（`push-tls/`，含浏览器用 `client.p12`）并把客户端证书指纹写入 `push/allowed.json`；Docker 模式同时启动 `todaylink-push`（127.0.0.1:18900）与 `todaylink-push-proxy`（nginx，`https://127.0.0.1:19443` 强制客户端证书）；直接运行模式走 systemd `todaylink-push` 并提供 `push-tls/nginx.conf` 参考配置。详见 `deploy/linux/DEPLOY.md` 与 `push/README.md`。
