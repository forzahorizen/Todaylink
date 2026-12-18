# TodayLink HarmonyOS client

ArkTS / ArkUI native client for TodayLink (HarmonyOS Stage model, API 26).

- Package name `com.todaylink.app`; version is defined in `AppScope/app.json5`.
- Server URL is not baked into the build; the user enters it on first run.
- Signing is not included: copy `build-profile.example.json5` to `build-profile.json5`
  and fill in your own certificate, profile and passwords (the template's comments
  explain each field).  The current debug profile only installs on registered devices.
- Map features require your own AMap keys.  Copy
  `entry/src/main/ets/core/LocalSecrets.example.ets` to
  `entry/src/main/ets/core/LocalSecrets.ets` and fill in `AMAP_WEB_KEY` (Web-service key
  for reverse geocoding) and `AMAP_HARMONY_KEY` (HarmonyOS platform SDK key bound to
  the bundle name and signing certificate).  No keys are included; with empty keys
  the project still builds and map/reverse geocoding are unavailable.  AMap is a
  proprietary third-party SDK and is not covered by the AGPL; see the root
  `THIRD_PARTY_NOTICES.md`.
- Requires DevEco Studio with HarmonyOS SDK API 26 (bundled hvigor / node / jbr).

```powershell
$env:DEVECO_SDK_HOME = '<DevEco Studio>\sdk'
$env:PATH = '<DevEco Studio>\tools\node;' + $env:PATH
$env:JAVA_HOME = '<DevEco Studio>\jbr'
# from this directory (harmony-app/)
& '<DevEco Studio>\tools\hvigor\bin\hvigorw.bat' `
    --mode module -p product=default -p module=entry@default assembleHap --no-daemon
```

Output: `entry/build/default/outputs/default/entry-default-signed.hap`.

```powershell
hdc install -r entry/build/default/outputs/default/entry-default-signed.hap
hdc shell aa start -a EntryAbility -b com.todaylink.app
```

After `install -r` the runtime permissions are reset; grant LOCATION,
APPROXIMATELY_LOCATION, LOCATION_IN_BACKGROUND, ACTIVITY_MOTION,
APP_TRACKING_CONSENT and MICROPHONE again (e.g. `atm perm -g`).

This directory is part of the TodayLink repository and is licensed under the
GNU Affero General Public License, version 3 only (AGPL-3.0-only) — see the root
`LICENSE` and `NOTICE`.
