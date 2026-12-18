# Security model

Last updated: 2026-12-18

## One-sentence position

**Transport:** HTTPS/TLS is recommended and used by the official deployment; an
explicit `http://` connection is still supported for local/self-hosted setups.
**Storage:** the server encrypts message bodies, memo contents, album notes and
some metadata with AES-256-GCM at the field level; the key (`DATA_KEY`) lives on
the server, so the server can decrypt them. **This is not end-to-end
encryption.** Location points, trips, stays and addresses are currently stored
as plaintext fields and are protected by account/pair access control plus
transport security, not by server-side field encryption.

## What the server can and cannot see

| Data | Transport | At rest | Server readable? |
|---|---|---|---|
| Chat message body / quoted text | HTTPS recommended (HTTP possible) | `enc:v2:<kid>:...` AES-256-GCM field encryption | **Yes** (server holds `DATA_KEY`) |
| Memo title / content | same | same | **Yes** |
| Album notes | same | same | **Yes** |
| Device public IP, SMS code | same | same | **Yes** |
| Location point, trip polyline, stay / stay-event address | same | **plaintext columns** | **Yes** |
| Upload files (chat images/voice, album photos) | static `/uploads/...` delivery | **plaintext bytes on disk** | **Yes** |
| Login password | HTTPS recommended | bcrypt hash | No (hash only) |

The roadmap to make the server a blind pipe (client-held keys, ciphertext-only
server, per-scene authorization) is tracked separately; it is **not** part of
the current protocol until the server reports the corresponding capability and
both clients ship the encryption code.

## Key management

- `DATA_KEY` is the primary field-encryption key (32 bytes). `DATA_KEY_OLD` is a
  comma-separated list of old keys used only for decryption during rotation.
- New ciphertext uses `enc:v2:<kid>:<base64>` where `kid` is the first 8 hex
  characters of `sha256(key)`. Legacy `enc:v1:<base64>` is still readable.
- Rotation procedure: stop writes (or use a low-traffic window), set the new
  `DATA_KEY`, put the old key in `DATA_KEY_OLD`, run `npm run build` then
  `node scripts/rekey.mjs --apply`, verify zero failures, then remove
  `DATA_KEY_OLD`.
- Losing `DATA_KEY` makes encrypted message/memo fields unreadable. Back up the
  database and key separately and offline.
- Single-instance only: the SQLite deployment does not support multiple writers
  with different keys.

## Access control

- App APIs require a JWT tied to an active device session; pair scopes are
  checked per request.
- New pairs created after the P0 change start with all four scopes (`location`,
  `device`, `usage`, `calls`) disabled; users opt in explicitly. Pairs created
  earlier keep their stored scopes for compatibility until both clients ship
  the re-consent flow.
- Admin console is isolated on its own port (default 18443) with its own cookie
  session, CSRF double-submit, TOTP and audit log. `TRUST_PROXY=1` should only
  be enabled behind a trusted reverse proxy that overwrites
  `X-Forwarded-Port`/`X-Forwarded-Proto`.
- `/uploads` currently relies on unguessable names and is not a confidentiality
  boundary; do not treat it as private storage.

## Wording rules

Do not claim "端到端加密" / "E2EE" in README, app store copy, release notes or
UI until the blind-pipe protocol is actually shipped. Say "服务端字段级静态加密
（服务端可解密）" instead. `cd server && npm run check:wording` guards this.

## Roadmap

The blind-pipe (client-held keys) and scenario-based authorization design is
kept at `docs/design/blind-pipe-and-scenario-auth-v0.2.md`. The server-side P0
hardening (wording, secret non-echo, retention/TTL/self-delete, key rotation,
admin hardening, proxy port isolation) is implemented; P1–P3 require client
updates and are not claimed by the current protocol.
