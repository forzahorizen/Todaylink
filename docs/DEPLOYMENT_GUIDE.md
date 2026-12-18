# TodayLink（FinalTask）完整部署与使用教程

本文档介绍如何从源码或交付包部署 **TodayLink（FinalTask）** 服务端、访问管理后台、构建/安装 Android 客户端，以及日常运维、备份与升级。

---

## 一、环境准备

| 使用场景 | 最低要求 |
|---|---|
| **本机部署台 / 直接运行** | Node.js 20 或 22 LTS（含 npm） |
| **Docker 部署（推荐）** | Docker 20.10+ 与 Compose v2（`docker compose`） |
| **构建 Android APK（可选）** | JDK 17、Android SDK（含 `platforms/android-34`）、adb（如需直连安装） |
| **Linux 服务器直接运行** | Node.js 20/22 + `python3 make g++`（用于编译 `better-sqlite3`） |

> 整个服务端、Docker 容器与管理后台统一锁定北京时间（`Asia/Shanghai`，UTC+8）。

---

## 二、方式 A：本机可视化部署台（Windows / macOS / Linux）

部署台是零第三方依赖的本地 Web 控制台，默认仅监听 `127.0.0.1:8977`。

### 1. 启动部署台

- **Windows**：双击根目录 `Deploy-FinalTask.cmd`，会自动打开 `http://127.0.0.1:8977`。
- **Linux / macOS**：
  ```bash
  bash deploy/platform/start.sh
  # 不自动打开浏览器：bash deploy/platform/start.sh --no-open
  ```

### 2. 部署本机服务端

进入部署台 **「服务端」** 页面：

1. 查看或编辑配置（保存后需重启服务端生效）：
   - `PORT`：App 业务端口，默认 `8787`。
   - `ALLOW_REGISTRATION`：是否开放 App 端自助注册，默认 `false`（由后台统一开通账号更安全）。
   - `INITIAL_USER_PHONE` / `INITIAL_USER_PASSWORD`：首次启动自动创建的初始手机号 App 账号（默认示例号 `13800138000` + 随机密码）。
   - `ADMIN_PASSWORD` / `ADMIN_TOTP_SECRET`：管理后台超管密码与动态验证码密钥。
   - `JWT_SECRET` / `DATA_KEY`：登录签名密钥与消息/备忘录的 **服务端字段级静态加密**密钥（AES-256-GCM，服务端可解密，**不是端到端加密**；`DATA_KEY` 丢失会导致历史加密消息无法解密）。
2. 选择运行模式并点击启动：
   - **Docker 容器（推荐）**：App API 走 `8787`，管理后台走独立 HTTPS 回环端口 `https://127.0.0.1:18443/admin`。
   - **直接运行（Node.js）**：自动执行 `npm ci` + `npm run build` 并后台拉起 `node dist/index.js`，管理后台走 `http://127.0.0.1:8787/admin`。

### 3. 构建 Android APK（可选，也可直接使用部署包自带 APK）

进入 **「安卓端」** 页面：

- **地图构建方式**：部署台提供「自动 / 全量展示 / 轻量化」。自动模式会先校验 `AMAP_KEY` 是否已填写且可调用：有效时构建完整地图包，未填写或无效时构建无地图轻量包；填写了有效 Key 也可以手动选轻量化。
- **完整地图包**：到高德开放平台申请 Android SDK Key（绑定包名与签名 SHA-1）与 Web 服务 Key（用于逆地理编码），分别填入 `AMAP_KEY` / `AMAP_WEB_KEY`。部署台会在构建前调用高德接口校验平台与可调用性；地图功能代码始终保留，修正 Key 后可随时重新构建完整包。
- **无地图轻量包**：不声明定位权限、不包含地图与定位采集、不打包高德 SDK，仍支持本机计步器本地计算步数与移动距离并按日上报。
- **安装到手机**：连接手机或模拟器并开启 USB 调试，点击「通过 adb 安装」（若签名变更导致覆盖失败，使用「卸载旧版并安装」）。

> Release 首次构建会自动在 `.runtime/keystore/` 生成签名密钥，请务必离线备份，丢失后无法覆盖升级已安装的正式包。

### 4. 一键生成 Linux 部署包

进入 **「一键打包」** 页面，勾选离线 Docker 镜像、APK 与对应源码，点击生成，会在 `dist-deploy/` 输出 `FinalTask-Deploy-<版本>-<时间>-<指纹>.tar.gz` 及 `.sha256` 校验文件。

---

## 三、方式 B：Linux 服务器部署（生产 / 云服务器 / 虚拟机）

### 1. 上传与校验

将 `FinalTask-Deploy-*.tar.gz` 与 `.sha256` 上传到服务器（如 `/tmp`）：

```bash
sha256sum -c FinalTask-Deploy-*.tar.gz.sha256
tar -xzf FinalTask-Deploy-*.tar.gz
cd FinalTask-Deploy
```

### 2. 一键安装

```bash
# 自动选择（Docker 可用则走容器，否则走 Node.js 直接运行）
sudo bash install.sh

# 常用可选参数：
sudo bash install.sh --docker                    # 强制 Docker 容器
sudo bash install.sh --direct                    # 强制 Node.js 直接运行
sudo bash install.sh --port 9000                 # 自定义业务端口（默认 8787）
sudo bash install.sh --sms-enable --sms-template <模板编码>  # 安装时开启短信登录
```

脚本会自动完成：

1. 首次运行生成 `.env`（含随机 `JWT_SECRET`、`DATA_KEY`、管理员密码、TOTP 密钥）和初始 App 手机号账号。
2. 部署后台 HTTPS 自签名证书到 `certs/`，将管理后台隔离到 `127.0.0.1:18443`。
3. 若包内含 `server-image.tar.gz`，自动 `docker load` 离线加载镜像，无需服务器联网拉取。
4. 设置系统与容器时区为 `Asia/Shanghai`，等待 `/api/health` 返回正常后打印访问地址与初始凭据。

### 3. 防火墙与安全组

- **放行**：App 业务端口（默认 TCP `8787`，若前面挂了 Nginx/Caddy 反代则放行 `80/443`）。
- **禁止放行**：`18443` 管理端口仅绑定服务器本机回环 `127.0.0.1`，**不要**在防火墙或云安全组对外开放。

---

## 四、访问管理后台

在**你自己的电脑**上通过 SSH 隧道映射服务器 `18443` 端口：

```bash
ssh -L 18443:127.0.0.1:18443 用户名@服务器IP
```

然后在浏览器打开：

```text
https://127.0.0.1:18443/admin
```

- 首次打开会提示自签名证书风险（`CN=TodayLink Admin`），选择「高级 → 继续前往 127.0.0.1」即可。
- 管理员账号固定为 `admin`，初始密码与 TOTP 密钥见 `install.sh` 输出或服务端 `.env`（`ADMIN_PASSWORD` / `ADMIN_TOTP_SECRET`）。
- 建议首次登录后立即在手机验证器（如 Google Authenticator / Microsoft Authenticator / FreeOTP）绑定 TOTP 密钥。
- 在后台可完成：新增/禁用 App 账号、查看配对关系、查看审计日志、开关短信验证码登录等。

---

## 五、开启手机号短信验证码登录（可选）

默认关闭（`/api/health` 中 `features.smsLogin=false`），开启后 App 登录页会自动出现「用短信验证码登录」入口。两种方式任选其一：

1. **管理后台开启（推荐，即时生效，无需重启）**：
   登录后台 →「配置中心」→「短信验证码登录」→ 填入短信服务商（默认 `https://push.spug.cc`）的模板编码 → 打开开关并保存。
2. **命令行 / `.env` 开启**：
   ```dotenv
   SMS_ENABLED=1
   SMS_TEMPLATE_CODE=<模板编码>
   SMS_API_BASE=https://push.spug.cc
   SMS_TIMEOUT_MS=8000
   SMS_VALID_MINUTES=10
   ```
   修改后执行 `bash manage.sh restart` 生效。

---

## 六、Android 客户端使用流程

1. **安装 APK**：从部署包的 `android/` 目录或部署台下载安装 `TodayLink-*-release.apk`。
2. **配置服务器地址**：首次打开 App 进入服务器配置页，填入：
   - 内网/直连测试：`http://服务器IP:8787`
   - 公网反代 HTTPS：`https://你的域名`
3. **登录账号**：
   - 使用初始手机号账号（`INITIAL_USER_PHONE` / `INITIAL_USER_PASSWORD`）或管理员在后台新增的账号密码登录；若已开启 SMS，也可直接用手机号验证码登录。
4. **双人配对与权限**：
   - 一方在 App 内生成 **6 位配对码**，另一方输入配对码完成绑定。
   - 双方可独立开关共享权限（设备状态、屏幕使用/步数移动距离、通话统计等；lite 无地图包不含定位权限）。

---

## 七、日常运维、备份与升级

### 日常管理命令（在服务器安装目录执行）

```bash
bash manage.sh status             # 查看运行状态与 /api/health
bash manage.sh start              # 启动服务
bash manage.sh stop               # 停止服务
bash manage.sh restart            # 重启服务
bash manage.sh logs 100           # 查看最近 100 行日志
bash manage.sh logs -f            # 实时跟踪日志
bash manage.sh uninstall          # 卸载服务（保留 data/ 与 .env）
bash manage.sh uninstall --purge  # 彻底卸载并清除数据与配置
```

### 数据备份（务必连同 `.env` 一起备份）

所有数据库（SQLite）和上传文件都在 `data/` 中；`.env` 中的 `DATA_KEY` 用于解密消息与备忘录，**必须同步备份**：

```bash
sudo tar -czf finaltask-backup-$(date +%Y%m%d).tar.gz data .env certs
```

### 平滑升级

保留服务器上的 `.env`、`data/`、`certs/`，用新部署包覆盖 `server/`、`admin/`、`install.sh`、`manage.sh` 后重新执行 `install.sh`：

```bash
tar -xzf FinalTask-Deploy-新版本.tar.gz -C /tmp
sudo cp -r /tmp/FinalTask-Deploy/server /opt/finaltask/
sudo cp -r /tmp/FinalTask-Deploy/admin /opt/finaltask/
sudo cp /tmp/FinalTask-Deploy/install.sh /tmp/FinalTask-Deploy/manage.sh /opt/finaltask/
# 若有离线镜像也一并覆盖后执行：
sudo bash /opt/finaltask/install.sh
```

### 公网部署 HTTPS 建议

默认内置端口 `8787` 为 HTTP，适合内网或测试；长期公网使用建议前置 Nginx / Caddy 配置 HTTPS 反向代理（开启 WebSocket 转发并在 `.env` 中设置 `TRUST_PROXY=1`），由反代统一终结 TLS 证书。
