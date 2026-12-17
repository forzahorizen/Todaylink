# FinalTask push console

Optional Node.js service for uploading and publishing signed APK/HAP packages.
It is normally bound to `127.0.0.1` and reverse-proxied by a TLS server that
verifies a client certificate and supplies the certificate headers.  Client
certificates, private keys, deployment nginx configuration and production data
are not part of this source release.

Node.js 22.5+ is required for the built-in `node:sqlite` module used by this
component.  Start from `.env.example`, configure your own directories, allowed
certificate fingerprints (`allowed.json`), and optional mail credentials.

The upload/publish checks include APK Signature Scheme v2 verification; see
`apkverify.mjs` and `apkverify.test.mjs`.
