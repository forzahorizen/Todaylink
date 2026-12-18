# Third-party notices

This file summarizes third-party components used by FinalTask.  It is not a
substitute for the complete license text shipped with each dependency.  When
you redistribute binaries, include the relevant third-party license texts as
required by those projects.

## Android client (Gradle)

| Component | License / status |
|---|---|
| Kotlin / kotlinx.coroutines / kotlinx.serialization | Apache-2.0 |
| AndroidX / Jetpack Compose / Material 3 / Navigation / Room / DataStore / Lifecycle / Activity | Apache-2.0 |
| OkHttp | Apache-2.0 |
| Haze (`dev.chrisbanes.haze`) | Apache-2.0 (verify upstream version) |
| AndroidX Health Connect client | Apache-2.0 |
| JUnit 4 | Eclipse Public License 1.0 |
| Hamcrest | BSD-3-Clause |
| **AMap 3D Map SDK** (`com.amap.api:3dmap:10.0.600`) | **Proprietary, separate third-party license; not included and not covered by AGPL-3.0** |

**AMap notice.** The Android source contains an optional AMap adapter and a
Gradle dependency reference.  The SDK binaries, API keys and map data are not
part of this repository.  A commercial map-enabled build requires your own
agreement with AMap and your own key.  For a strictly AGPL-only build, remove or
replace the AMap integration.  The AGPL-3.0 license of this repository does not
grant any rights to AMap.

## HarmonyOS client (ohpm)

| Component | License / status |
|---|---|
| ArkTS / ArkUI (HarmonyOS SDK, API 26) | System SDK; first-party sources live in `entry/src/main/ets/` |
| `@ohos/hypium` 1.0.25 | Apache-2.0 (devDependency, test framework) |
| `@ohos/hamock` 1.0.0 | Apache-2.0 (devDependency, mock framework) |
| **AMap HarmonyOS SDK** (`@amap/amap_lbs_common`, `@amap/amap_lbs_map3d`, `@amap/amap_lbs_search` 11.2.1) | **Proprietary, separate third-party license; not included and not covered by AGPL-3.0** |

**AMap notice (HarmonyOS).** The `@amap/amap_lbs_*` packages are fetched by ohpm
at build time; their binaries, API keys and map data are not part of this
repository.  A map-enabled or reverse-geocoding build requires your own agreement
with AMap and your own keys (`LocalSecrets.ets`, git-ignored; the template is
`LocalSecrets.example.ets`).  The AGPL-3.0 license of this repository does not
grant any rights to AMap.

## Server (npm dependencies in `server/package.json`)

- Express, body-parser, cors, better-sqlite3, ws, jsonwebtoken, bcryptjs: MIT
- dotenv: BSD-2-Clause
- TypeScript: Apache-2.0
- tsx: MIT
- `@types/*` packages: their respective upstream licenses (MIT/Apache-2.0)

## Push console (npm dependencies)

- `adbkit-apkreader` and its transitive dependencies (`bluebird`, `debug`,
  `fd-slicer`, `buffer-crc32`, `ms`, `pend`, `yauzl`, and their transitive
  dependencies): MIT and other permissive licenses as declared by each
  package; see `push/package-lock.json` and `node_modules/*/package.json`.
- Node.js built-in modules (including `node:sqlite` on Node 22.5+) are covered
  by the Node.js license (MIT for the runtime distribution).
- The push console includes a minimal SMTP client written for this project; no
  external SMTP library is bundled.

## Admin console

The files in `admin/` are first-party static HTML/CSS/JavaScript.  The demo
records are fictional and sanitized.

## SDK/bootstrap downloads

The optional setup tool downloads third-party toolchains from their official
sites (Node.js, Eclipse Temurin JDK, Android command-line tools/SDK packages,
and Gradle through the wrapper).  The setup tool does not redistribute those
binaries; they remain under their own licenses.  AMap SDK remains a separate
proprietary dependency as described above.

## Icons and launcher assets

Launcher icons and UI vectors in the Android source are part of the project's
assets.  Third-party brand names and logos remain the property of their
owners.  No trademark rights are granted by the AGPL.
