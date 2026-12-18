# Privacy and data handling

FinalTask is designed for explicit, consensual sharing between paired users.
Deployers must publish their own privacy notice and obtain any consent required
by law.

## Data the client may process

With the user's permissions, the Android client can process:

- location and movement history;
- device state (battery, charging, network, storage, basic hardware info);
- app usage/screen-time and unlock statistics;
- call counts/duration (when the optional permission is granted);
- messages, images, stickers, voice messages and shared album records;
- account/profile data.

The app asks for runtime permissions and exposes permission guidance.  Users
can revoke permissions in Android settings; some features then stop working.

## Server-side storage

The backend stores data in its configured SQLite database and uploads directory
for the configured retention window.  Message bodies, memo contents, album notes
and a few metadata fields are encrypted at the field level when `DATA_KEY` is
configured; the key lives on the server, so the server can decrypt them.  This
is not end-to-end encryption.  Location points/trips/stays and uploaded
media are currently stored as plaintext (protected by access control and
transport security).  See `docs/SECURITY-MODEL.md`.  The source release contains
no production database, uploads, credentials or user records.

## Operator responsibilities

- Publish a privacy policy covering collection, use, retention, sharing and
  deletion.
- Use TLS, restrict admin access, rotate secrets and back up data securely.
- Do not enable optional permissions/features without a lawful basis and
  appropriate notice.
- Handle data-subject requests and deletion in accordance with applicable law.
