## What and why

<!-- What changes, and the problem it solves. Link the issue: "Fixes #123". -->

## Checklist

- [ ] `./gradlew build` passes (tests, warnings as errors, public API check).
- [ ] If the public API changed on purpose: `./gradlew updateKotlinAbi`, with the `api/` dumps committed.
- [ ] If adopters will notice the change: an entry under `## [Unreleased]` in `CHANGELOG.md`.
- [ ] If a conformance scenario's outcome changed: the matching `.github/conformance/` baseline updated.
- [ ] No new runtime dependency beyond the Kotlin SDK, Ktor and kotlinx.
- [ ] Tool, resource and prompt code still needs no kt-mcpx type.
