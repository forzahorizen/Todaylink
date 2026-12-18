# FinalTask Android client

Kotlin + Jetpack Compose client for FinalTask/TodayLink.

- minSdk 26, targetSdk 34, JDK 17, Android SDK 34.
- Server URL is not baked into release builds; the user enters it on first run.
- Release signing is optional: copy `keystore.properties.example` to
  `keystore.properties` and provide your own key.
- Map features require your own **高德地图（AMap）Key** from the AMap Open Platform
  (高德开放平台, https://lbs.amap.com): `AMAP_KEY` is an Android-platform key bound
  to the package name + signing SHA-1, and `AMAP_WEB_KEY` is a Web-service key for
  reverse geocoding.  No keys are included.  The complete map/location source is
  always present; whether it is packaged is controlled by `-PMAP_MODE=auto|full|lite`:
  `auto` (default) builds the full map APK when `AMAP_KEY` is present and the
  no-map lite APK when it is empty; `full` requires a key and fails instead of
  silently downgrading; `lite` explicitly builds lightweight even when a key is
  configured.  The lite APK has no location permissions, no map UI and no AMap
  SDK; movement distance and steps are still computed locally from the
  step-counter sensor and uploaded as a daily summary.  The deploy platform
  validates the keys against AMap and offers 自动 / 全量展示 / 轻量化.  AMap is a
  proprietary third-party SDK and is not covered by the AGPL; see the root
  `THIRD_PARTY_NOTICES.md`.

```bash
./gradlew assembleDebug
./gradlew testDebugUnitTest
```
