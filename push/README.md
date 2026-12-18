# FinalTask push console

Optional Node.js service for uploading and publishing signed APK/HAP packages.
It is normally bound to `127.0.0.1` and reverse-proxied by a TLS server that
verifies a client certificate and supplies the certificate headers.  Client
certificates, private keys and production data are not part of this source
release; `install.sh --push` generates them (`push-tls/`) together with an
nginx mTLS reverse proxy container.

Node.js 22.5+ is required for the built-in `node:sqlite` module used by this
component.  Start from `.env.example`, configure your own directories, allowed
certificate fingerprints (`allowed.json`), and optional mail credentials.

The upload/publish checks include APK Signature Scheme v2 verification; see
`apkverify.mjs` and `apkverify.test.mjs`.

## 命令行：一条命令 构建 → 上传 → 校验 → 发布

`cli.mjs` 用与网页端相同的 API，通过 mTLS 客户端证书鉴权（`push-tls/` 下的
`ca.crt` / `client.crt` / `client.key`）。在源码根目录执行：

```bash
# 查看身份 / 线上版本 / 下一个建议版本
node push/cli.mjs state --tls-dir push-tls

# Android 一键：取推送台建议的版本号 → gradlew 构建 → 上传校验 → 发布
node push/cli.mjs release --build -m "修复消息同步" -m "优化耗电" --tls-dir push-tls

# 上传已经打好的包（不构建）
node push/cli.mjs release android-app/app/build/outputs/apk/release/app-release.apk \
  -m "更新说明" --tls-dir push-tls

# 发布调试包到 debug 通道（服务端需配置 APK_SIGNER_SHA256_DEBUG）
node push/cli.mjs release app-debug.apk --channel debug -m "内部测试" --tls-dir push-tls

# 只打印计划（含将执行的 gradle 命令），不构建/不上传
node push/cli.mjs release --build --dry-run --tls-dir push-tls
```

常用选项：

| 选项 | 说明 |
|---|---|
| `-s, --server <url>` | 推送台地址（默认 env `PUSH_SERVER` 或 `https://127.0.0.1:19443`） |
| `--tls-dir <dir>` | 证书目录（默认 env `PUSH_TLS_DIR` 或 `<仓库根>/push-tls`）；也可单独 `--ca/--cert/--key` |
| `-p, --platform android\|harmony` | 默认 `android`；鸿蒙 `.hap` 用 `--file` 指定 |
| `--channel release\|debug` | 默认 `release` |
| `--build` / `--build-dir` / `--build-cmd` | Android 构建：`gradlew assembleRelease -PVERSION_CODE=<next> -PVERSION_NAME=<next>`；可自定义命令（`{versionCode}` `{versionName}` 占位符） |
| `-f, --file <path>` | 安装包路径（`--build` 时可省略，默认取 Gradle 输出） |
| `-m, --message <text>` / `--changelog-file <file>` | 更新说明可多次/多行；不填默认「更新至 &lt;versionName&gt;」 |
| `--overwrite` | 同名安装包内容不同时允许覆盖 |
| `--device-id <id>` | 设备标识（16–128 位）；默认保存在 `~/.todaylink-push/device-id`，首次自动生成 |
| `--insecure` / `--origin` / `--timeout` | 调试用；覆盖 Origin（须在服务端 ALLOWED_ORIGINS 内）；上传超时秒数（默认 300） |

说明：

- 设备标识与客户端证书绑定：**首次使用该证书的请求会把证书绑定到当时的设备标识**（与网页端同一套安全策略）。
  同一台机器上 CLI 与浏览器共用同一张证书时，把浏览器 `localStorage` 的 `tl_push_device` 值传给 `--device-id` 即可；
  若已在别的设备绑定过，需要清理 `push-data/data/upload.db` 中的 `cert_devices` 行后重试。
- 发布由服务端再次校验：包名、版本号必须大于线上、版本名格式、APK v2 签名证书必须匹配服务端 `APK_SIGNER_SHA256`（未配置会拒收）。
- 证书：自签服务器用 `--ca`（或 `--tls-dir` 里的 `ca.crt`）校验服务端证书；Let's Encrypt 等公网受信证书可省略 `--ca`（用系统 CA），客户端证书/私钥仍需 `--cert` / `--key` 指定。
- 服务端（部署包）里只带 `push/`，没有 `android-app/`；`--build` 请在带 Android 工程的源码目录使用，或直接用 `--file` 上传服务器上的已构建包。
