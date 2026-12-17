# FinalTask server

Node.js backend for FinalTask/TodayLink:

- REST API for auth, pairing, location, device state, usage, album, chat;
- WebSocket real-time events;
- SQLite persistence via `better-sqlite3`;
- admin authentication/TOTP and admin API.

## Requirements

Node.js 20 or 22 LTS (the native `better-sqlite3` module is not compatible with
arbitrary newer Node versions).  Start from `.env.example`; replace
`JWT_SECRET` and `DATA_KEY` with fresh random values.  Do not commit `.env`.

```bash
npm ci
npm run build
npm start
```

Default port is 8787.  Check `GET /api/health`.

Tests:

```bash
npm run test:album
npm run smoke
npm run version:check
```

Tests that need a running server use local defaults or environment variables.
The production deployment scripts, credentials and data directories are not
included in this clean source release.

The admin console source is in `../admin/`; the optional package-publishing
console source is in `../push/`.
