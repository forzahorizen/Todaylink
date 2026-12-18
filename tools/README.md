# FinalTask setup tool

`Setup-FinalTask.ps1` is the pre-use SDK/bootstrap wizard.  It keeps the
server and Android client in one package:

> **Scope:** this one-package installer is the local/LAN one-click bundle for
> evaluation, development and debugging.  For long-term or public deployments
> run the backend on a Linux server with the deployment bundle
> (`FinalTask-Deploy-*.tar.gz` + `install.sh`, Docker or systemd).

- installs portable **Node.js 22**, **JDK 17** and **Android SDK 34** if absent;
- configures the server with random JWT/data keys and admin credentials;
- installs server dependencies and builds the TypeScript backend;
- builds the Android APK (debug for local HTTP/LAN; `-Release` optional);
- starts the server and prints LAN/admin URLs, credentials and the APK path.

## Double-click

Run `FinalTask-Setup.cmd` from the package root (or `FinalTask-Setup.exe` if
you received the self-extracting installer).  The default mode is `all`.

`FinalTask-Setup.exe` extracts the whole package to
`%LOCALAPPDATA%\FinalTask` and then runs the same setup script; its stub source
is in `tools/installer/`.

`Start-FinalTask.cmd` is safe on a fresh tree: if `server/dist/index.js` is
absent it runs the full `all` setup, and the start operation also builds a
missing server itself.  The earlier "server/dist/index.js not found" error only
happened when this start script was used before the setup/build step.

## Modes

```powershell
powershell -ExecutionPolicy Bypass -File tools\Setup-FinalTask.ps1 -Mode check
powershell -ExecutionPolicy Bypass -File tools\Setup-FinalTask.ps1 -Mode sdk
powershell -ExecutionPolicy Bypass -File tools\Setup-FinalTask.ps1 -Mode configure
powershell -ExecutionPolicy Bypass -File tools\Setup-FinalTask.ps1 -Mode build-server
powershell -ExecutionPolicy Bypass -File tools\Setup-FinalTask.ps1 -Mode build-android
powershell -ExecutionPolicy Bypass -File tools\Setup-FinalTask.ps1 -Mode all
powershell -ExecutionPolicy Bypass -File tools\Setup-FinalTask.ps1 -Mode start
powershell -ExecutionPolicy Bypass -File tools\Setup-FinalTask.ps1 -Mode stop
powershell -ExecutionPolicy Bypass -File tools\Setup-FinalTask.ps1 -Mode status
```

Useful options:

- `-JdkDir`, `-AndroidSdkDir`, `-NodeDir` to reuse installed SDKs;
- `-AmapKey`, `-AmapWebKey` for **高德地图（AMap）** Keys obtained from
  https://lbs.amap.com (`AMAP_KEY`: Android SDK key bound to package + SHA-1;
  `AMAP_WEB_KEY`: Web service key for reverse geocoding).  Existing keys in
  `android-app/local.properties` are preserved.  Optional — leaving `AMAP_KEY`
  empty builds the no-map lite APK (no location permissions; movement
  distance/steps still computed locally via step counter and uploaded);
- `-MapMode auto|full|lite` (default `auto`): `auto` builds full map when
  `AMAP_KEY` is present and lite otherwise; `full` requires a key; `lite` builds
  lightweight even when a key is configured;
- `-Release` to build a release APK and generate a local keystore;
- `-InstallApk` to install to a USB-connected device with adb;
- `-NoStart` to stop before starting the server;
- `-ServerPort 8787` to choose the HTTP port;
- `-NonInteractive` for automation (no AMap prompt; map-less if no keys).

The SDK cache, generated `.env`, keystores, `node_modules`, build output, APK
and runtime data live under `.runtime/` or generated directories and are never
part of the AGPL source package.

## Security notes

- Allow TCP port `8787` for **private networks** in Windows Firewall if you want
  phones on the LAN to reach the server.  Do not expose 8787 to the public
  internet without HTTPS and a proper reverse proxy.
- The generated server config uses loopback-only admin access
  (`LOOPBACK_ADMIN=1`, `ADMIN_PORT=off`).  For public hosting put the server
  behind HTTPS (reverse proxy or server TLS) and configure the admin port and
  credentials appropriately.
- Debug and release APKs both allow cleartext HTTP so self-hosted/LAN servers
  (default `http://<LAN-IP>:8787`) can be used directly; HTTPS is still
  recommended when exposing the server to the public internet. Do not expose
  plain HTTP to the public internet.
- AMap is a separate proprietary SDK.  No AMap keys are included; supplying a
  key requires accepting AMap's own terms.
