# Changelog

## 1.6.10 — 2026-12-21

### Android

- 权限中心「精确引导」：后台定位、使用情况访问、自启动 / 后台管理、权限被永久拒绝改为先弹出精确步骤说明，再一键跳转到对应设置页；跳转失败时显示兜底路径说明。
- vivo / iQOO：新增「后台高耗电（防冻结）」入口，直达系统后台高耗电页面（`com.iqoo.powersaving/.BackgroundHighUsageActivity` 等，失败回落应用详情）；自启动引导优先直达系统自启动管理；按品牌给出精确步骤文案。
- 后台耗电优化：
  - 退到后台后界面 20 秒轮询自动挂起；状态兜底与上报节流放宽（前台 30 秒 / 后台 120 秒；维护循环前台 60 秒 / 后台 180 秒；自适应采样前台 15 秒 / 后台 60 秒）。
  - 系统闹钟与服务心跳去重：`TrackingService` 4 分钟内刚心跳成功时，闹钟跳过重复的 presence / 采集 / 上传 / 快照上报，仅保留看门狗、配对在线与消息兜底。
  - `MotionGate` 不再常驻注册陀螺仪（仅保留线性加速度与计步）。
  - 实时 WebSocket 客户端 ping 间隔 20 秒 → 60 秒（服务端每 30 秒 ping 保活）。
- Bump to v1.6.10.20261221 (code 84). Server stays 1.5.10.

## 1.6.9 — 2026-12-20

### Android

- Fix background stability accounting: `TrackingService` already performs a
  3-minute `presence()` + `safeUpload()` heartbeat, but it never notified
  `RuntimeHealthRecorder`. The service could be alive and uploading while the
  stability page showed long unresponsive periods and a near-zero rate.
- The service heartbeat now calls `RuntimeHealthRecorder.onAlive` when either
  `presence()` or `safeUpload()` succeeds and reports the current hourly bucket
  to the server. AlarmManager heartbeat and foreground-service heartbeat are
  now dual channels; either success counts as responsive.
- Bump to v1.6.9.20261220 (code 83). Server stays 1.5.10.

## 1.6.8 — 2026-12-20

### Android

- 后台运行排查支持最近 7 个自然日切换（今天及过去 6 天）；日期缓存按账号 + 日期隔离。
- 灰色无数据状态改为「未上报」并提高区分度；未来小时仍为「未开始」。
- 上报请求带 `monitoringActive`，区分「失联」与「主动暂停后台守护」。
- 修复离线后恢复上报时，空白小时不再被新快照覆盖；服务端补记缺失时段。
- Bump to v1.6.8.20261220 (code 82).

### Server (1.5.10)

- Add `runtime_health_devices` state table (`monitoring_active`, `last_report_at`).
- Persist offline gaps on ingest: when an active device returns after > 6 minutes,
  synthesize missing hourly buckets (observed + unresponsive beyond grace) and
  MAX-merge with existing/real buckets. Legacy 1.5.8 data without device state
  is repaired on first report using the last bucket end.
- Read-time synthesis now honors `monitoring_active` so intentional pauses are
  not counted as unresponsive.
- Startup compatibility repair (`repairLegacyRuntimeGaps`): for devices that
  only have 1.5.8/1.5.9 buckets and no state row, fill whole missing hours
  between reported buckets and tail time after the last bucket end immediately
  at startup, then create device state. Already-repaired devices are skipped.
- History: `GET /api/admin/runtime-health?date=YYYY-MM-DD`, bootstrap
  `runtimeHealth` includes `today`, `dates` (last 7 days), `retentionDays`;
  invalid/expired dates fall back to today. Retention keeps today + 6 days.
- Admin「后台稳定性」: date chips for last 7 days, dynamic today/history stats,
  striped unreported hours, explicit 6-minute offline grace explanation.
- Tests: 17 runtime rule/storage checks (including offline recovery, paused
  guard, legacy repair, history dates) + e2e.

## 1.6.7 — 2026-12-19

### Android

- Add Settings → 权限 →「后台运行排查」: a deliberately compact page with only
  today's stability rate, 24 hourly bars for me / the other side, a compact
  legend and a tap-for-details dialog (disconnect count, upload failures,
  unresponsive time). Full rule explanations stay in the admin console.
- Add local hourly aggregation (`RuntimeHealthRecorder`): heartbeat gaps beyond
  the 6-minute grace period count as unresponsive; Uploader failures are
  counted per background request; unexpected realtime WebSocket drops count as
  explicit disconnects. Only aggregate counters are uploaded.
- Add cached fallback (cache keyed by account) and hide the entry when
  `/api/health` does not advertise `features.runtimeHealth`.
- Bump to v1.6.7.20261219 (code 81).

### Server (1.5.8)

- Add `runtimeRules` / `runtimehealth`: hourly buckets in
  `runtime_health_hourly`, `POST /api/runtime-health/report`,
  `GET /api/runtime-health`, admin `GET /api/admin/runtime-health` and
  `bootstrap.runtimeHealth`. Red if disconnect ≥ 1, upload failures ≥ 30 or
  unresponsive ≥ 50% of observed time; amber for sub-threshold failures /
  unresponsive; today's rate = green completed hours / completed hours.
- Server-side fallback counts time after a device's last valid signal beyond
  the grace period as unresponsive in real time (including across midnight);
  returning devices reconcile with MAX merge.
- Add admin「后台稳定性」page with full rules, rate/privacy definitions, all
  accounts × 24 bars, filters/search, unreported state and per-hour drawers.
- Hour buckets retain 7 days and are removed with account deletion. Add server
  rule/storage tests and isolated end-to-end + browser checks.

## 1.6.6 — 2026-12-18

### Android

- Unify location-tier display: Home's sharing status and Settings' tier list now
  read a single `LocationTiers` spec. Home no longer hardcodes `1 分钟 / 20 米`;
  it shows the selected tier's real interval/distance (or `精准寻找 · 5 秒 / 3 米`).
- Settings' balanced tier now shows `30 秒 / 15 米` (matching the tracker), and
  the saver tier's initial interval is aligned to `60 秒 / 100 米` with
  `SamplingPolicy`.
- Bump to v1.6.6.20261218 (code 80); in-app release notes added.

### Server (P0 hardening, still reports 1.5.7)

- Security wording guard (`npm run check:wording`), `docs/SECURITY-MODEL.md`,
  and `/api/health` `fieldEncryption` while keeping `encryption` for
  compatibility. Removed the DATA_KEY fingerprint from startup logs.
- Deploy platform no longer echoes saved secrets; secrets are write-only with
  configured flag + fingerprint, and newly generated secrets are shown once.
- Retention now also cleans `stay_events`, `device_display_locations`,
  per-device daily tables, expired SMS codes and orphan upload files; chat
  messages have a configurable `MESSAGE_TTL_DAYS` (default 30). `chat_retention=0`
  clears existing server messages. New self-service APIs:
  `DELETE /api/me/locations`, `DELETE /api/me/messages`,
  `POST /api/me/delete-account`. Admin `/cleanup` shares the same retention
  implementation and admin purge now removes memos, album data and files.
- Field encryption writes `enc:v2:<kid>:...` (legacy `enc:v1` readable),
  `scripts/rekey.mjs` re-encrypts the database during key rotation, and
  decrypt failures distinguish `key_missing` vs `corrupt`.
- Admin TOTP secrets are encrypted with `DATA_KEY`, TOTP replay is rejected via
  `last_totp_step`, and admin audit rows are hash-chained (verify via
  `/api/admin/audits` → `auditChain`).
- `X-Forwarded-Port` is only trusted from loopback/private proxy peers; forged
  headers on public ports can no longer reach admin paths. New pairs default to
  zero scopes (existing pairs keep their saved scopes for compatibility).

## 1.6.5 — 2026-12-18

### Android

- Restore the AMap-enabled full-map build: both AMap keys are read from the
  local build configuration again and embedded in the APK (map, location,
  trails and reverse geocoding work again).
- Bump to v1.6.5.20261218 (code 79) so devices already running the accidental
  v1.6.4 no-map build (code 78) receive the update; in-app release notes added.
- Includes the v1.6.3 local data migration and v1.6.4 HTTPS-default fixes.

## 1.6.4 — 2026-12-18

### Android

- Restore HTTPS as the default scheme when a server address has no scheme
  (matching v1.6.1 and the public HTTPS server). Explicit `http://` remains
  supported for local/LAN servers. v1.6.2/1.6.3 defaulted bare host/IP to
  `http://`, which caused connection/login failures against the HTTPS-only
  production server; placeholder/help copy and README updated.
- In-app release notes for 1.6.4.

## 1.6.3 — 2026-12-18

### Android

- Fix local data appearing wiped after updating from 1.6.1 to 1.6.2:
  `LocalDataMigration` runs first in `Application.onCreate` (before any
  DataStore / Room / SharedPreferences access) and copies legacy `linkup_*`
  storage into the `todaylink_*` names:
  - DataStore `files/datastore/linkup_settings.preferences_pb` →
    `todaylink_settings.preferences_pb`
  - Room database `databases/linkup.db` (+ `-wal` / `-shm` / `-journal`) →
    `todaylink.db*`
  - SharedPreferences `linkup_kv` → `todaylink_kv` and `linkup_events` →
    `todaylink_events`
  Existing destination files are backed up as `*.bak-v162`; the migration is
  one-shot and leaves the legacy files in place.
- Notification channel IDs renamed to `todaylink_*` (channels only).

## 1.6.2 — 2026-12-18

### Android

- Location-free lite build: when no AMap key is configured, Gradle builds a
  location-free APK (`BuildConfig.HAS_MAP=false`): `src/lite/AndroidManifest.xml`
  declares no location permissions, `src/mapNone` provides no-op map/location
  bridges, the AMap SDK is excluded, and map/location screens, cards and
  permissions are not rendered.
- Movement distance: the lite build counts steps on-device (`TYPE_STEP_COUNTER`
  + Health Connect) and uploads only daily step/distance aggregates to
  `POST /api/movement/daily`; no location points are recorded or transmitted.
- Server addresses accept both `http://` and `https://` (bare host/IP defaults
  to HTTP; REST, WebSocket and update checks follow the configured scheme).
- In-app release notes for 1.6.2.

### Server 1.5.7

- `movement_daily` table, `POST /api/movement/daily` daily aggregate endpoint,
  report overview movement summary for paired users with usage consent, and
  retention/admin cleanup coverage.
- Forced `Asia/Shanghai` timezone (`/api/health` exposes `timezone`).
- Runtime-editable SMS login configuration in admin; initial phone account
  provisioning; standard 11-digit phone validation.

## Unreleased — push console one-click deployment (mTLS/Docker) & CLI

- `install.sh --push` deploys the optional push console (`push/`) end to end:
  generates a self-signed CA plus server/client certificates in `push-tls/`
  (including browser `client.p12` and its password), registers the client
  fingerprint in `push/allowed.json`, and starts the console behind an nginx
  mTLS reverse proxy. Docker mode runs `todaylink-push` (published only on
  `127.0.0.1:18900`) and `todaylink-push-proxy` (`127.0.0.1:19443`,
  `ssl_verify_client on`) through the `push` compose profile; direct mode
  installs the `todaylink-push` systemd unit (Node.js ≥ 22.5) and writes a
  `push-tls/nginx.conf` reference. `manage.sh status|uninstall` covers the push
  console, and bundle packaging includes `push/` plus optional
  `push-image.tar.gz` / `push-proxy-image.tar.gz`.
- Added `push/nginx/` (mTLS reverse proxy image) and `push/Dockerfile`.
- Added `push/cli.mjs` (Node.js 22, no extra dependencies): `state` and
  `release [--build]` use the same mTLS certificate to fetch the next version,
  optionally run Gradle, upload, verify and publish in one command; supports
  `--channel`, `--dry-run`, `--overwrite`, `--changelog-file` and a persisted
  device id (`--device-id` for sharing the browser binding). `--ca` is optional
  for publicly trusted server certificates (system CAs); explicit `--ca` remains
  for self-signed servers, and server-certificate errors are reported separately
  from client-certificate rejections.
- Deployment docs/UI now state the supported topology: run the backend on a
  Linux server (Docker or systemd via the deployment bundle); the local
  one-package setup is for evaluation, development and LAN use.
- Android no-map lite builds compute movement distance on-device from step
  counts and upload daily aggregates only (`movement_daily` +
  `/api/movement/daily`); no location points are recorded or transmitted.

## Unreleased — visual deploy platform & Docker/Linux deployment

- Added `deploy/platform/`: zero-dependency local web console (`Deploy-FinalTask.cmd`,
  `deploy/platform/start.sh`) for environment checks, server configuration and
  deployment (Docker / direct Node), Android Debug/Release APK builds with
  automatic signing-key generation, one-click bundling, and generated Linux
  deploy commands.
- Added `deploy/linux/install.sh` / `manage.sh` / `docker-compose.bundle.yml`:
  one-command Linux server deployment with generated secrets, Docker preferred
  with Node.js fallback, systemd/nohup service management and SSH-tunnel admin
  guidance.
- Reworked `server/Dockerfile` into a self-building multi-stage image and
  updated `server/docker-compose.yml` (healthcheck, admin mount, data volume).
- Deployment bundles include offline Docker image support, optional APK, full
  Corresponding Source archive and SHA-256 checksums.
- Source hygiene: removed remaining real account/phone placeholders, default
  credentials and machine-specific build paths from scripts/push console.
- Phone-number login: initial App account can be provisioned from
  `INITIAL_USER_PHONE` / `INITIAL_USER_PASSWORD` (standard 11-digit phone,
  seeded on first start when absent, never overwrites an existing password);
  the deploy platform and `install.sh` generate a standard placeholder phone
  plus random password; numeric accounts created in admin/register must be
  standard 11-digit phone numbers. Fixed the admin sidebar bottom account
  avatar styling (the avatar glyph was overridden by the generic
  `.admin-card span` rule).
- Android client now accepts cleartext HTTP as well as HTTPS server addresses
  (manifest + network security config allow cleartext; `ServerEndpoint` accepts
  `http://`/`https://` and defaults bare host/IP to `http://`; REST/WebSocket and
  in-app update checks follow the configured scheme; UI copy updated).
- Android no-map lite build: when `AMAP_KEY` is empty, Gradle builds a
  location-free APK automatically via `BuildConfig.HAS_MAP=false`:
  `src/lite/AndroidManifest.xml` removes all location permissions / GPS feature /
  AMap metadata (background service becomes `dataSync`), `src/mapNone`
  provides no-op map/location bridges and a no-op `LocationTracker`, and the
  `com.amap.api:3dmap` dependency is excluded. Map card, full map screen,
  trail timeline, location cards/tab, location settings, location permission
  rows and location consent are not compiled/rendered; first tab becomes
  「首页」. Providing `AMAP_KEY` builds the full map APK through the same tasks.
- Timezone unified to Beijing time (`Asia/Shanghai`, UTC+8):
  - Server imports `server/src/tz.ts` first (forces `process.env.TZ`);
    `Dockerfile` installs `tzdata` and sets `TZ=Asia/Shanghai`; both compose
    files pass `TZ`; `install.sh` sets the host timezone via `timedatectl`
    when possible and writes/pins `TZ=Asia/Shanghai` in `.env`.
  - Deploy platform pins its own process timezone; admin console clock and
    last-login display use `Asia/Shanghai` regardless of browser timezone.
  - Daily-stat / retention date cutoffs now use local Beijing date keys
    instead of UTC `toISOString().slice(0, 10)`.
  - `/api/health` now exposes `timezone: "Asia/Shanghai"`; added
    `server/scripts/timezone-check.mjs` (`npm run test:timezone`) to verify the
    Dockerfile/compose/install.sh admin/platform/Android chain and runtime
    offset; Windows one-package setup pins `TZ=Asia/Shanghai` as well. This is
    a distribution requirement documented in README and docs/CONFIGURATION.md.
- SMS verification-code login configuration:
  - Server `readSmsSettings()` reads runtime overrides from `app_config` (`sms.enabled`,
    `sms.templateCode`, `sms.apiBase`, `sms.validMinutes`, `sms.timeoutMs`) with
    `.env` fallback; default provider restored to `https://push.spug.cc`.
  - Admin console「配置中心」gains a 短信验证码登录 card + `/api/admin/sms-config`
    (reason-audited, validated) so login-by-SMS can be toggled/edited live without
    restarting; `/api/health` `features.smsLogin` reflects it immediately.
  - Deploy platform「服务端配置」adds `SMS_ENABLED` / `SMS_TEMPLATE_CODE` /
    `SMS_API_BASE` / `SMS_VALID_MINUTES`; `install.sh` adds `--sms-enable`,
    `--sms-disable`, `--sms-template`, `--sms-api-base`, `--sms-valid-minutes`
    (or env vars) and writes/updates the corresponding `.env` keys.
- Deploy platform fixes: run npm via `node_modules/npm/bin/npm-cli.js` so Node
  paths containing spaces work; stop the other server mode before switching
  Docker ⇄ direct and verify the spawned process is alive before health checks;
  detect APK signature mismatch on adb install and offer "uninstall old version
  and install" (`uninstallFirst`).

## Unreleased — one-package installer

- Added `tools/Setup-FinalTask.ps1` and `FinalTask-Setup.cmd`:
  - checks/fills portable Node 22, JDK 17 and Android SDK 34;
  - generates a local server configuration with random secrets;
  - builds the server and Android client in the same package;
  - starts the server and prints LAN/admin URLs, credentials and APK path.
- Added start/stop scripts and installer documentation.
- Server and Android client remain in the same FinalTask source/installer tree.

## 1.6.1 — 2026-11-28

### Android

- Account row in Settings now shows the current account's avatar and opens the
  personal profile from the whole row (including the chevron).
- Avatar opens a circular large preview first; the "Change avatar" action is
  below it.  Avatar selection uses a circular crop viewport with drag/pinch
  zoom; the result is uploaded as a 256×256 JPEG.
- Removed the duplicated "About TodayLink" block from the profile screen.
- Alias input is now visibly styled with a light fill and border; removed the
  sample alias examples.
- Home location card shows an "Updated" time.
- Keep-alive self-healing: a pending heartbeat alarm can be re-armed at its
  original trigger time without pushing the 3-minute schedule; charging changes
  and task removal also re-arm the keep-alive chain.
- In-app release notes for 1.6.1.

### Server 1.5.7

- Shared album library with server-side storage, pair authorization, SHA-256
  deduplication, two-person delete approval, encrypted album notes, view
  counters, and real-time events.
- Chat `album_ref` messages for album references.
- Existing location/device/usage/chat features remain.

## 1.6.0 — 2026-11-26

- Initial public release of the album library feature and related agent
  status/reporting fixes.
