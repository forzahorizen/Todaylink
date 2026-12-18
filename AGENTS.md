# Project rules

## Source of truth

- This repository is the open-source edition of TodayLink. The production server and production Android client are feature-complete; this repo must stay aligned with their core server and Android behavior. Do not remove or simplify features (map, location, album, chat, reports, etc.) just to make the open-source edition look cleaner.
- Private material stays out of git: AMap keys, signing keys, push certificates, server `.env` / production data. Feature code stays in.
- When fixing production behavior, make the open-source project match the production server/Android client, not the reverse.

## AMap (高德) build

- Keep the complete map/location source in the repository. `src/mapFull` is the real implementation; `src/mapNone` is only the compile-time stub used when a lite package is intentionally built.
- Whether the APK packages AMap is decided at build time by whether a usable `AMAP_KEY` is supplied, and by the user's `MAP_MODE` choice — not by deleting map code.
- Keys come from `android-app/local.properties` or `-PAMAP_KEY=...` / `-PAMAP_WEB_KEY=...`. The deploy platform persists them in `.runtime/deploy-platform/settings.json` (0600) and validates them against the AMap REST endpoint before building.
- Build modes: `-PMAP_MODE=auto` (default: full map when a key is present and usable, lite otherwise), `full` (require a key; fail fast rather than silently downgrading), `lite` (lightweight even when a valid key exists). The deploy platform exposes 自动 / 全量展示 / 轻量化 and the user may choose lite or full whenever a key exists.
- A missing or invalid key selects the lite package; it must not erase map/location code. Fixing the key and rebuilding must restore the full map package.
- Prefer validating keys before the build: an Android-platform `AMAP_KEY` is confirmed by AMap REST returning `USERKEY_PLAT_NOMATCH` (a Web key used as `AMAP_KEY` is rejected), and `AMAP_WEB_KEY` must return a successful reverse-geocode response.
- Never publish an APK whose `versionCode` is not greater than already distributed builds; existing installs only update on a higher `versionCode`.

## Roadmap

- The blind-pipe + scenario-authorization design is `docs/design/blind-pipe-and-scenario-auth-v0.2.md`. Server-side P0 hardening is in place; P1–P3 need Android/Harmony client work before being claimed in the protocol.
- Current security wording and boundaries are in `docs/SECURITY-MODEL.md`; run `cd server && npm run check:wording` before changing encryption/security copy.
