# kt-mcpx

A dual-era bridge for MCP servers built on the Kotlin SDK: it serves MCP 2026-07-28 requests by
translating them in-process into the SDK `Server` an adopter already has, while legacy traffic stays on
the SDK. Designed to be deleted once the SDK serves both eras itself.

The contributor guide holds the build and conformance commands and the rules every change follows:

@CONTRIBUTING.md

## Commands

- Gradle project names are the artifact ids, not the directories: `core/` is `:kt-mcpx-core`, and so on
  for `ktor`, `stdio`, `tasks` and `testing`. `fixture-server` keeps its name.
  Example: `./gradlew :kt-mcpx-core:test --tests "*CapabilityErrorsTest*"`.
- Fixture server on stdio: `fixture-server/build/install/fixture-server/bin/fixture-server --stdio
  [trace-file]` serves both eras (the trace gets every stdin line).
- `./gradlew stage` collects every published module in `build/staging-repository/`, signed when
  `signingInMemoryKey` is set.

## Workflow

- `main` takes changes only through a pull request. Its ruleset requires signed commits, linear history
  and the `ci-ok` check. Local commits are signed by the git config; a commit made where it can't sign
  (a cloud session, say) blocks the merge until it is re-signed.
- Releases follow `RELEASING.md`, which also updates the README's Status line, installation snippet and
  Compatibility table, and for a new minor version `SECURITY.md`.

## Modules

- `build-logic/`: convention plugins. `kt-mcpx-jvm` (toolchain from the catalog, JVM 17 bytecode,
  Kotlin 2.2, warnings as errors, JUnit Platform) and `kt-mcpx-library` (adds `explicitApi`, the ABI
  dumps in `<module>/api/` and the signed Maven publication), which published modules use.
- `core/`: `ModernBridge` and its internals; `core/CLAUDE.md` has the details.
- `ktor/`: `Route.dualEra`. Its header-only `ModernRequestSelector` takes only modern POSTs; everything
  else on the path reaches the SDK route.
- `stdio/`: `serveDualEraStdio`. `BoundedLines.kt` skips a line over `maxLineLength` without buffering
  it. Tests replay scrubbed Claude Code stdio captures from `src/test/resources/`.
- `tasks/`: the Tasks extension on core's extension SPI. Its public API is only `installTasks`,
  `TasksConfig` and `ModernTasks.EXTENSION_ID`. Tools opt in with the SDK's `ToolExecution(taskSupport)`.
- `testing/`: `ModernTestClient` (HTTP, or stdio through `withModernStdioClient`), the `ModernContract`
  kit and `CapturedTraffic`, whose scrubbed client captures are under
  `src/main/resources/.../testing/fixtures/`. `stdio`'s `StdioContractTest` runs the contract over stdio.
- `fixture-server/`: the conformance fixture server, never published. It registers everything with SDK
  APIs and serves both eras on `/mcp`. Tests that need tasks use `fixtureBridge(server)`.

## Rules

- `docs/private/` is private and git-ignored: never commit, reference or link it. Analysis, plans and
  generated reports (code-review output files included) go there. The rest of `docs/` is tracked and public.
- Client captures are committed only scrubbed: no private paths, emails or tokens.
- Versions live only in `gradle/libs.versions.toml` and `gradle.properties`.
