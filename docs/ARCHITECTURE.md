# Architecture

FinalTask (TodayLink) is a small two-person shared-life system:

```
Android client A ─┐
                  ├─ HTTPS REST + WebSocket ─ Node.js server ─ SQLite + uploads
Android client B ─┘                                  │
                                                     └─ /api/admin ← admin console
Android/HAP packages ─ push console (mTLS) ─ signed package downloads
```

## Android client

- Kotlin, Jetpack Compose, Room, DataStore, OkHttp.
- Foreground location service + periodic heartbeat/JobScheduler keep-alive.
- Features: location sharing, trip history, device state, usage reports, shared
  chat (text/voice/images/stickers), shared album, permissions and pairing.
- The server URL is configured by the user at first launch; release builds do
  not embed a production endpoint.
- AMap is an optional proprietary map provider; see `THIRD_PARTY_NOTICES.md`.

## Backend

- Node.js/Express, WebSocket (`ws`), SQLite (`better-sqlite3`).
- Auth/pairing, location, device status/usage/calls, messages, album photos and
  encrypted album notes, admin API.
- Data is pair-scoped and authorized on the server; clients cannot choose an
  arbitrary pair ID.
- Runtime data lives in the configured database/uploads directories.  No data
  is included in this source release.

## Admin and push consoles

- `admin/` is a static console using same-origin `/api/admin`.
- `push/` is an optional separate service for publishing signed packages.  It
  expects a reverse proxy to terminate TLS and authenticate client certificates.
