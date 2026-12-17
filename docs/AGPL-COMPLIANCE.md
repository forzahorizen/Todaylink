# AGPL-3.0 compliance notes

This repository is licensed under **AGPL-3.0-only**.  Commercial use is allowed,
including providing a paid service, provided the license terms are followed.

## Section 13: network interaction

If users interact with a modified version over a network, you must offer them
the Corresponding Source of your modified version, free of charge, by a
standard means.  Practical checklist for an operator:

1. Keep the exact source corresponding to the deployed build available (tag,
   archive or repository) and include build/deployment scripts needed to modify
   and run it.
2. Add a prominent "Source code" link to the login/admin UI and/or public site
   that points to that source.  A suggested placeholder is:
   `<a href="https://your-source-host/...">Source code (AGPL-3.0)</a>`.
3. Do not remove license/notice files from redistributed copies.
4. If you distribute an APK, make the corresponding source available with it as
   required by the license.

## Third-party components

- AndroidX/Kotlin/Compose/OkHttp/etc. are under permissive licenses; see
  `THIRD_PARTY_NOTICES.md`.
- **AMap** is a separate proprietary SDK.  It is not part of this repository and
  is not covered by the AGPL.  Do not represent AMap binaries as AGPL-licensed.
  Obtain your own AMap license for a map-enabled commercial build, or replace it
  with an AGPL-compatible map component.
- SQLite/better-sqlite3, Node packages, etc. retain their own licenses.

## No legal advice

This file is an engineering checklist, not legal advice.  Consult qualified
counsel for your jurisdiction and for any third-party SDK terms before
commercial distribution.
