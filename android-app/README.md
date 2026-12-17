# FinalTask Android client

Kotlin + Jetpack Compose client for FinalTask/TodayLink.

- minSdk 26, targetSdk 34, JDK 17, Android SDK 34.
- Server URL is not baked into release builds; the user enters it on first run.
- Release signing is optional: copy `keystore.properties.example` to
  `keystore.properties` and provide your own key.
- Map features require your own **高德地图（AMap）Key** from the AMap Open Platform
  (高德开放平台, https://lbs.amap.com): `AMAP_KEY` is an Android-platform key bound
  to the package name + signing SHA-1, and `AMAP_WEB_KEY` is a Web-service key for
  reverse geocoding.  No keys are included.  If `AMAP_KEY` is empty, Gradle builds
  a **no-map / no-location lite APK** (no location permissions, no map UI, no AMap
  SDK); movement distance and steps are still computed locally from the
  step-counter sensor and uploaded as a daily summary.  AMap is a proprietary
  third-party SDK and is not covered by the AGPL; see the root
  `THIRD_PARTY_NOTICES.md`.

```bash
./gradlew assembleDebug
./gradlew testDebugUnitTest
```
