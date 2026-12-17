# Security Policy

## Scope

This repository is the sanitized public source release.  It does not contain
production credentials, signing keys, client-certificate private keys, runtime
databases or uploaded user data.

## Reporting

Please report a suspected vulnerability privately through the security
advisory mechanism of the hosting repository (or the maintainer contact shown
there).  Include:

- affected component and version/commit;
- reproduction steps or a minimal proof-of-concept;
- impact assessment;
- whether the issue affects a deployed service.

Do not include live passwords, tokens, private keys or personal data in a
report.  Do not test against systems you do not own or have permission to test.

## Deployment guidance

- Replace every `.example` secret with a unique random value.
- Terminate TLS at a trusted reverse proxy; do not expose the Node port directly.
- Protect the admin console with strong authentication/TOTP and network
  restrictions.
- The push console requires mTLS, a client-certificate allowlist and a private
  key that never enters the source tree.
- Follow the AGPL source-offer requirement for modified network deployments.
