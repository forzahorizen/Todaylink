# Configuration

All secrets are supplied by the deployer.  Nothing below contains a real key.

## Server (`.env`)

| Variable | Purpose |
|---|---|
| `TZ` | Timezone, fixed to `Asia/Shanghai` (Beijing time, UTC+8) for logs, admin display, daily stats and retention cutoffs |
| `PORT` | HTTP port, default 8787 |
| `HTTP_BIND_HOST`, `HTTPS_BIND_HOST` | Bind addresses |
| `JWT_SECRET` | Session/JWT signing secret; use a long random value |
| `DATA_KEY` | AES-256-GCM **server-side field-encryption** key for messages/memos/album notes (server can decrypt; not end-to-end); changing it without migration makes old data unreadable. Rotate with `DATA_KEY_OLD` + `npm run rekey -- --apply` |
| `REQUIRE_DATA_KEY` | Whether a data key is mandatory |
| `DB_PATH` | SQLite file path |
| `RETENTION_DAYS` | Data retention window |
| `MESSAGE_TTL_DAYS` | Chat message retention in days (default 30; `0` disables message TTL) |
| `CORS_ORIGIN` | Allowed browser origins |
| `ALLOW_REGISTRATION` | Whether public registration is enabled |
| `SMS_ENABLED`, `SMS_TEMPLATE_CODE`, `SMS_API_BASE`, `SMS_TIMEOUT_MS`, `SMS_VALID_MINUTES` | Optional phone + SMS-code login (`push.spug.cc` by default). Enabled when `SMS_ENABLED=1` and `SMS_TEMPLATE_CODE` is set; admin console → 配置中心 can override these at runtime (`app_config` keys `sms.*`) and takes effect immediately |
| `ADMIN_PASSWORD`, `ADMIN_TOTP_SECRET` | Initial admin credentials; change/rotate |
| `INITIAL_USER_PHONE` | Optional initial App account phone (11 digits, `1[3-9]` prefix; created on first start if absent) |
| `INITIAL_USER_PASSWORD`, `INITIAL_USER_NAME` | Password / optional nickname for that initial phone account |
| `ADMIN_MAIL_*` | Optional SMTP alert settings |

See `server/.env.example` for the full, sanitized template.

## Timezone standard (mandatory for all deployments and distributions)

All official Docker and server deployments run in **Beijing time
(`Asia/Shanghai`, UTC+8)** regardless of the host timezone:

- `server/src/tz.ts` is imported first in `server/src/index.ts` and sets
  `process.env.TZ = 'Asia/Shanghai'`; `/api/health` reports
  `timezone: "Asia/Shanghai"`.
- `server/Dockerfile` installs `tzdata`, sets `ENV TZ=Asia/Shanghai` and links
  `/etc/localtime`; `server/docker-compose.yml` and
  `deploy/linux/docker-compose.bundle.yml` both set `TZ: "Asia/Shanghai"`.
- `deploy/linux/install.sh` runs `timedatectl set-timezone Asia/Shanghai` (or
  symlinks `/etc/localtime`) and pins `TZ=Asia/Shanghai` in `.env`.
- Deploy platform, admin console timestamps and the Android client all use
  UTC+8; daily-stat/retention cutoffs use Beijing local dates.
- Open-source redistribution and forks must keep these settings;
  `cd server && npm run build && npm run test:timezone` checks the whole chain.

## Android

- `local.properties` (never commit): `sdk.dir`, optional `AMAP_KEY`,
  `AMAP_WEB_KEY`, optional `SERVER_URL`.
- `keystore.properties` (never commit): your release signing key.
- Release builds do not contain a production server URL; the first-launch UI
  asks for one.

## Push console

See `push/.env.example`.  It uses directory/database paths, public download
bases, an allowed-certificate list and optional SMTP settings.  Put client
certificates and private keys outside the repository.
