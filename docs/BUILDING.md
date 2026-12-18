# Building

## Visual deploy platform (recommended)

```bash
# Windows: double-click Deploy-FinalTask.cmd; otherwise:
bash deploy/platform/start.sh
```

Open `http://127.0.0.1:8977`.  The console detects Node/npm/Docker/JDK/Android
SDK, configures `server/.env`, builds and starts the server (Docker or direct
Node), builds APKs, and produces a Linux deployment bundle with `install.sh`.
See `deploy/README.md` for details and runtime paths.

## One-package setup (recommended on Windows)

`FinalTask-Setup.cmd` (or `tools/Setup-FinalTask.ps1 -Mode all`) is the
pre-use SDK bootstrap.  It finds or downloads Node 22, JDK 17 and Android SDK
34, generates `server/.env`, builds both server and Android client, and starts
the server.  Use `-Mode check` first to inspect available SDKs, or
`-Mode sdk` to fill only the SDKs.  The tool writes runtime files under
`.runtime/` and never commits keys/keystores/config into the source archive.

## Android client

Requirements:

- JDK 17
- Android SDK 34 / build-tools
- Gradle 8.7 (the wrapper is included)

```bash
cd android-app
cp local.properties.example local.properties   # edit sdk.dir; never commit
./gradlew assembleDebug
./gradlew testDebugUnitTest
```

### Map key (高德地图 / AMap)

Map features require your own **高德地图（AMap）Key** from the AMap Open
Platform (高德开放平台, https://lbs.amap.com).  Two separate keys exist and are
bound to different service platforms:

| Property | AMap platform | Purpose |
|---|---|---|
| `AMAP_KEY` | Android platform (bound to package name + signing SHA-1) | 高德地图 Android SDK map rendering and location |
| `AMAP_WEB_KEY` | Web service platform | Reverse geocoding (`AddressResolver`) |

Provide them in `local.properties` or with
`-PAMAP_KEY=... -PAMAP_WEB_KEY=...`.  No key is included in this repository;
AMap is a proprietary third-party SDK and requires accepting AMap's terms.
The Android source always contains the complete map/location implementation;
the build mode only decides whether that implementation is packaged.

**Map build mode: `-PMAP_MODE=auto|full|lite` (default `auto`)**

| Mode | Behavior |
|---|---|
| `auto` | If `AMAP_KEY` is present, build the **full map APK**; if it is empty, build the **no-map lite APK**. |
| `full` | Require `AMAP_KEY`; build `app/src/mapFull` (AMap map UI, trail timeline, real `LocationTracker`) + main manifest with location permissions + `com.amap.api:3dmap:10.0.600`. Missing key fails the build instead of silently downgrading. |
| `lite` | Explicit lightweight build: **even when `AMAP_KEY` is configured**, do not package the AMap SDK or location permissions. This is the "轻量化" choice. |

The lite variant uses `app/src/lite/AndroidManifest.xml` (no
`ACCESS_FINE_LOCATION` / `ACCESS_COARSE_LOCATION` / `ACCESS_BACKGROUND_LOCATION` /
`FOREGROUND_SERVICE_LOCATION`, no GPS `uses-feature`, no AMap `apikey` metadata),
`app/src/mapNone` (no-op map/location bridges + no-op `LocationTracker`), and
**does not depend on `com.amap.api:3dmap`**. Map card, full map screen, trail
timeline, location card, location settings and location tab/page are not
rendered or compiled; the first tab becomes 「首页」. Background service still
handles device status/usage/heartbeat/chat push using foreground type
`dataSync`, and movement distance/steps are computed locally from the
step-counter sensor (no coordinates recorded) and uploaded as a daily movement
summary.

The Gradle build emits `BuildConfig.HAS_MAP` (boolean) and
`BuildConfig.MAP_MODE` (string) so UI and runtime paths follow the same switch.
The deploy platform additionally **validates the keys before building** by
probing the AMap REST endpoint: an Android-platform `AMAP_KEY` is confirmed by
the expected `USERKEY_PLAT_NOMATCH` response (a Web key used as `AMAP_KEY` is
rejected), and `AMAP_WEB_KEY` must return a successful reverse-geocode
response. `auto` uses the validated result (falling back to lite when the key
is missing or invalid); `full` fails with a clear error instead of falling
back; `lite` builds lightweight even with a valid key. This is why the deploy
platform preserves both keys and offers the "自动 / 全量展示 / 轻量化" choice.

Switch modes with `-PMAP_MODE=...` and rebuild; no flavors are used. Verify a
lite APK with:

```bash
# should print nothing for LOCATION permissions / foregroundServiceType location
aapt2 dump permissions app/build/outputs/apk/debug/app-debug.apk | grep LOCATION
```

Release builds need your own signing key; copy `keystore.properties.example`
and fill in local paths/passwords.  Never commit that file or the keystore.

## Server

Requirements: Node.js 20 or 22 LTS.

```bash
cd server
cp .env.example .env
npm ci
npm run build
npm start
```

Run the album regression and smoke tests:

```bash
npm run test:album
npm run smoke
```

Tests that contact a server use local defaults or environment variables; do
not point them at a production service unless you own and intend to test it.

## Admin console

Serve `admin/` over the same origin as `/api/admin`.  No build step is needed.

## Push console

Node.js 22.5+:

```bash
cd push
cp .env.example .env
npm ci
node server.mjs
```

In production put it behind TLS with client-certificate verification and
provide your own `allowed.json`; keep private keys and certificates outside the
source tree.
