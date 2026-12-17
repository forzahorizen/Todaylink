# Contributing to FinalTask

Thank you for your interest.

## License of contributions

By submitting a contribution you agree that it is licensed under the GNU AGPL
v3.0 only (AGPL-3.0-only), the same license as this repository.  Use the
Developer Certificate of Origin (DCO) sign-off:

```
git commit -s -m "your change"
```

The sign-off certifies that you have the right to submit the contribution
under the project license.  Do not submit code you cannot license this way.

## Before sending a change

1. Do not commit secrets, production server addresses, tokens, signing keys,
   private certificates, runtime databases, screenshots or build outputs.
2. Keep the existing public API compatibility unless the change documents it.
3. Add or update tests for server logic where practical.
4. Run the relevant build/test commands from `docs/BUILDING.md`.
5. Keep third-party code and assets under their own licenses and update
   `THIRD_PARTY_NOTICES.md` when adding a dependency.
6. Do not add a proprietary SDK without documenting its separate license; AMap
   is already an optional external dependency and is not covered by the AGPL.

## Code style

Follow the existing Kotlin/TypeScript/JavaScript style.  Keep user-facing text
in the project's existing language and tone.  Avoid drive-by formatting.

## Security reports

Please follow `SECURITY.md`; do not open a public issue containing an exploit or
credential.
