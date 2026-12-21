# TodayLink

**TodayLink** is a two-person / family safety and shared-life app.  This
repository is its AGPL-3.0-only source release and contains the Android
client, the Node.js backend, the admin web console and the package-publishing
console.

> **About the name:** some scripts, bundles and identifiers still use the
> historical codename **FinalTask** (for example `Deploy-FinalTask.cmd`,
> `FinalTask-Setup.cmd`, `tools/Setup-FinalTask.ps1` and
> `FinalTask-Deploy-<ver>-<stamp>.tar.gz`).  Those file names are kept for
> compatibility; the project name is TodayLink.

> This is a clean source snapshot. Production credentials, signing keys,
> private PKI material, runtime databases, uploaded files, build artifacts,
> screenshots, deployment records and real-device location traces are
> intentionally not included.

## Getting the source

GitHub is the primary repository; a Tencent CNB mirror is kept in sync for
faster pulls from mainland China:

```bash
# GitHub (primary)
git clone https://github.com/forzahorizen/Todaylink.git

# Tencent CNB mirror (mainland China, faster pull)
git clone https://cnb.cool/FZDFWCE/TodayLink.git

# Shallow clone of the CNB mirror (smallest download, e.g. for CI)
git clone --depth 1 https://cnb.cool/FZDFWCE/TodayLink.git
```

To pull from CNB in an existing GitHub checkout:

```bash
git remote add cnb https://cnb.cool/FZDFWCE/TodayLink.git
git fetch cnb main
git merge cnb/main        # or: git pull cnb main
```

The `main` branch on both remotes carries the same commits; use whichever
remote is faster for you.

## Components

| Directory | What it is |
|---|---|
| `android-app/` | Kotlin + Jetpack Compose Android client (minSdk 26, targetSdk 34) |
| `harmony-app/` | ArkTS / ArkUI HarmonyOS native client (API 26) |
| `server/` | Node.js + Express + WebSocket + SQLite backend |
| `admin/` | Static admin console that talks to `/api/admin` |
| `push/` | mTLS-protected APK/HAP upload and publishing console |
| `deploy/` | Visual one-click deploy platform (server + Android + packaging) and Linux server scripts |
| `tools/` | One-package SDK/bootstrap wizard, setup and start/stop scripts |
| `docs/` | Architecture, build, configuration, privacy and AGPL notes |

## License

Copyright (C) 2026 TodayLink Contributors.

This project is free software: you can redistribute it and/or modify it under
the terms of the **GNU Affero General Public License, version 3 only
(AGPL-3.0-only)**, as published by the Free Software Foundation.  See
[`LICENSE`](LICENSE) for the complete license text.

Commercial use is permitted under the AGPL-3.0. If you modify the software and
make it available to users over a network, section 13 requires you to offer
those users the Corresponding Source of your modified version.  See
[`docs/AGPL-COMPLIANCE.md`](docs/AGPL-COMPLIANCE.md).

There is **no warranty**. See the license for details.

## Third-party and map-provider notice

The Android client uses the **AMap (高德) 3D Map SDK** through the Gradle
coordinate `com.amap.api:3dmap:10.0.600`.  AMap is a separate proprietary
third-party SDK; it is **not** included in this source archive and is **not**
licensed under the AGPL.  You must obtain your own AMap license/key and accept
AMap's terms before building a map-enabled APK.  No AMap keys are present in
this archive.

**Map build mode:** the complete map/location source is always present.  With
the **高德地图（AMap）Android SDK Key** (`AMAP_KEY`) configured in
`local.properties` or `-PAMAP_KEY`, the default `auto` mode builds the full map
APK (same `assembleDebug` / `assembleRelease` tasks).  `-PMAP_MODE=lite`
explicitly builds the lite APK even when a key is present, while
`-PMAP_MODE=full` requires a key and fails instead of silently downgrading.
The deploy platform validates the keys against AMap before building and offers
「自动 / 全量展示 / 轻量化」.  The lite APK contains **no location permissions**
(foreground/coarse/background all absent), **no map display UI, map screen,
trail timeline or location card/tab**, **no location tracker**, and **no AMap
SDK dependency**; it keeps chat, album, report, device status, settings and
notifications, the first tab becomes 「首页」 and the background service uses
`dataSync` instead of `location`.  Movement distance and steps are still
computed locally from the step-counter sensor (no coordinates are recorded) and
uploaded as a daily summary.  See [`docs/BUILDING.md`](docs/BUILDING.md) for
details and verification commands.

Other third-party libraries are listed in
[`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md).  Names and trademarks remain
the property of their respective owners; the AGPL does not grant trademark
rights.

## Visual one-click deploy platform (server + Android + packaging)

> **Deployment recommendation:** run the backend on a **Linux server** (publicly
> reachable, Docker or systemd via the deployment bundle below).  Keep the local
> one-click deploy platform / local server mode for evaluation, development and
> LAN testing only — a personal computer should not be your long-term server.

For a browser-based workflow use `Deploy-FinalTask.cmd` (Windows) or
`bash deploy/platform/start.sh` (Linux/macOS).  It serves a local console at
`http://127.0.0.1:8977` (bound to loopback only, no extra dependencies) that:

- checks Node / npm / Docker / JDK / Android SDK / adb;
- configures `server/.env`, then builds and starts the server either as a
  **Docker container** (`docker compose up -d --build`, preferred) or
  **directly with Node.js** (`npm ci && npm run build && node dist/index.js`);
- builds Debug / Release APKs, writes `local.properties`, auto-generates and
  backs up a Release signing key on first use, and downloads or adb-installs
  the result;
- packages a Linux server bundle `dist-deploy/FinalTask-Deploy-<ver>-<stamp>.tar.gz`
  containing `install.sh` / `manage.sh`, `docker-compose.yml`, server, admin,
  docs, optional `push/` (the mTLS upload/publish console), optional offline
  Docker image (`server-image.tar.gz`), optional push-console image
  (`push-image.tar.gz`), optional APK, full Corresponding Source archive and
  `checksums.sha256`;
- generates copy-paste `scp` / `ssh` / SSH-tunnel commands for the target server.

On the Linux server the bundle is installed with `sudo bash install.sh`
(Docker first, Node.js 20/22 fallback, `--docker` / `--direct` to force).
Add `--push` to also deploy the optional push console (`push/`): install.sh
generates a self-signed CA, server and client certificates (`push-tls/`,
including `client.p12` for the browser) and starts the console together with
an nginx mTLS reverse proxy (`https://127.0.0.1:19443`, client certificate
required; the console itself stays on `127.0.0.1:18900`; Node.js ≥ 22.5 in
direct mode). The same certificate can drive a one-command CLI
(`node push/cli.mjs release --build -m "…"` → build, upload, verify, publish;
see [`push/README.md`](push/README.md)).
See [`deploy/README.md`](deploy/README.md) for the console API, runtime paths
and security notes, and `deploy/linux/DEPLOY.md` (also copied into the bundle)
for server operations, backups and admin access.

## One-package setup (server + Android client)

The package includes both sides plus the SDK/bootstrap tool:

```text
FinalTask-Setup.cmd        double-click this (Windows)
tools/Setup-FinalTask.ps1  check/install SDKs, configure, build, start
```

`FinalTask-Setup.cmd` installs missing portable Node 22, JDK 17 and Android SDK
34 into `.runtime/sdk`, creates the server `.env` with random secrets, builds
the server and Android APK, and starts the server.  It prints the LAN URL,
admin URL, admin credentials and APK location.  It asks for optional AMap keys
(pressing Enter builds a map-less client).

On a fresh tree, `Start-FinalTask.cmd` detects that `server/dist/index.js` is
missing and automatically runs the full setup instead of failing.  For a
normal first run use `FinalTask-Setup.cmd` (or `FinalTask-Setup.exe`).

See [`tools/README.md`](tools/README.md) for modes and options.  The one-package
installer is intended for local/LAN evaluation, development and debugging; for
long-term or public deployments use the Linux server bundle
(`install.sh` + Docker/systemd).  HTTPS (reverse proxy or TLS configuration) is
recommended for any public exposure.  Both debug and release APKs accept
`http://` and `https://` server addresses (bare host/IP defaults to `https://`;
use an explicit `http://` for HTTP/LAN servers);
the debug APK is built by default for local HTTP/LAN setup.

## Quick start

### Server

```bash
cd server
cp .env.example .env
# Edit JWT_SECRET, DATA_KEY and other values for your deployment.
npm ci
npm run build
npm start
```

Requires Node.js 20 or 22 LTS (native `better-sqlite3`).  The backend listens on
port 8787 by default and exposes `GET /api/health`.

Docker (recommended for servers):

```bash
cd server
cp .env.example .env   # edit JWT_SECRET / DATA_KEY or let the deploy console generate them
docker compose up -d --build
```

The compose file builds the multi-stage `Dockerfile`, mounts `../admin` read-only
as `/app/admin` and persists SQLite/uploads in `./data`.  For a turnkey Linux
install including generated secrets and a systemd/nohup fallback, use the
visual deploy platform's bundle and `sudo bash install.sh`.

**Timezone standard (must be preserved in distributions):** Docker and server
deployments are pinned to Beijing time (`Asia/Shanghai`, UTC+8) — `Dockerfile`
installs `tzdata` and sets `TZ=Asia/Shanghai`, both compose files pass `TZ`,
`install.sh` sets the host timezone with `timedatectl` (with `/etc/localtime`
fallback) and writes `TZ=Asia/Shanghai` to `.env`, and the server entry imports
`server/src/tz.ts` first so the Node process always runs in UTC+8 regardless of
host timezone.  `/api/health` reports `timezone: "Asia/Shanghai"`; admin UI
times use UTC+8; `npm run test:timezone` in `server/` verifies the deployment
chain and runtime.  When redistributing or open-sourcing deployments, keep
these overrides intact — do not remove them or replace them with host-local time.

### Android

```bash
cd android-app
# Optional: put sdk.dir, AMAP_KEY and AMAP_WEB_KEY in local.properties.
./gradlew assembleDebug
./gradlew testDebugUnitTest
```

Requires JDK 17 and Android SDK 34.  A release keystore is not included; copy
`keystore.properties.example` to `keystore.properties` and provide your own key.
Without an AMap key the project still compiles; map/geocoding features require
your own AMap key.

### Admin console

`admin/` is static HTML/CSS/JS and is normally served by the backend or a
reverse proxy.  It calls the same-origin `/api/admin` endpoints.  Its demo data
is fictional and sanitized.

### Push console

`push/` is an optional mTLS upload/publish service used to distribute signed
APKs/HAPs.  It requires client certificates and a dedicated nginx
configuration in production; neither certificates nor deployment-specific
configuration are included.  See `push/README.md`.

## Documentation

- [`docs/PREREQUISITES.md`](docs/PREREQUISITES.md) — 前置软件安装操作文档（Windows / Linux / 推送台，含自检脚本与报错速查）
- [`docs/prerequisite-guide.html`](docs/prerequisite-guide.html) — interactive prerequisite software setup guide (Windows / Linux / push console)
- [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md)
- [`docs/RUNTIME-HEALTH.md`](docs/RUNTIME-HEALTH.md) — 后台运行稳定性（手机端采集、服务端小时桶、管理后台「后台稳定性」页）
- [`deploy/README.md`](deploy/README.md) — visual deploy console & packaging
- [`docs/BUILDING.md`](docs/BUILDING.md)
- [`docs/CONFIGURATION.md`](docs/CONFIGURATION.md)
- [`docs/PRIVACY.md`](docs/PRIVACY.md)
- [`docs/AGPL-COMPLIANCE.md`](docs/AGPL-COMPLIANCE.md)
- [`CONTRIBUTING.md`](CONTRIBUTING.md)
- [`SECURITY.md`](SECURITY.md)

## Source availability

This repository itself is the Corresponding Source for the snapshot.  For a
network deployment, publish the source (or a prominent source link) as required
by AGPL-3.0 section 13 and keep it available to users of that deployment.
