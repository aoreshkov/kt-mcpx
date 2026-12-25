# kt-mcpx

[![CI](https://github.com/aoreshkov/kt-mcpx/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/aoreshkov/kt-mcpx/actions/workflows/ci.yml?query=branch%3Amain)
[![Maven Central](https://img.shields.io/maven-central/v/app.oreshkov.ktmcpx/kt-mcpx-core)](https://central.sonatype.com/artifact/app.oreshkov.ktmcpx/kt-mcpx-core)
[![OpenSSF Scorecard](https://api.scorecard.dev/projects/github.com/aoreshkov/kt-mcpx/badge)](https://scorecard.dev/viewer/?uri=github.com/aoreshkov/kt-mcpx)
[![License](https://img.shields.io/github/license/aoreshkov/kt-mcpx)](LICENSE)

Serve MCP 2026-07-28 clients from the Kotlin SDK server you already have: stateless requests, MRTR
(`input_required`), `subscriptions/listen` and the Tasks extension, over Streamable HTTP and stdio.
Your tools, resources and prompts keep their SDK registration code, legacy clients stay on the SDK,
and you drop the dependency once the SDK serves 2026-07-28 itself.

```kotlin
val bridge = ModernBridge(server) { installTasks() } // installTasks is optional (kt-mcpx-tasks)
mcpStreamableHttp(path = "/mcp") { server }          // legacy clients, as before
dualEra("/mcp") { bridge }                          // 2026-07-28 clients on the same endpoint
```

**Status:** 0.4.0, built against Kotlin SDK 0.17.

- Tools, resources, resource templates, prompts, completions, MRTR, `subscriptions/listen` and the
  Tasks extension (`kt-mcpx-tasks`) work over Streamable HTTP and stdio.
- Every required 2026-07-28 scenario of the official conformance suite passes in CI, and so do the
  Tasks extension scenarios (see [Conformance](#conformance)).
- Tested against requests captured from Claude Code 2.1.331 to 2.1.335, over HTTP and stdio.
- The artifacts on Maven Central are signed and provenance-attested, and each module has a CycloneDX
  SBOM.

Questions about using kt-mcpx go to [Discussions](https://github.com/aoreshkov/kt-mcpx/discussions);
bugs and feature requests to [issues](https://github.com/aoreshkov/kt-mcpx/issues).

## When to use it

The Kotlin SDK is adding 2026-07-28 support over several releases. As of 2026-12-25, 0.17.0 is out, and
its [milestones](https://github.com/modelcontextprotocol/kotlin-sdk/milestones) place the rest as
follows (milestones carry no dates and can move):

| Feature | kt-mcpx | Kotlin SDK |
|---|---|---|
| 2026-07-28 and legacy clients on one endpoint: tools, prompts, resources, completions | 0.1 | 0.17.0 (released), on stdio and `mcpStatelessStreamableHttp` |
| The same next to `mcpStreamableHttp`, which keeps legacy sessions | 0.1 | not in 0.17.0 |
| `subscriptions/listen` | 0.2 | 0.18.0 |
| MRTR (`input_required`): elicitation, sampling and roots for 2026-07-28 clients | 0.2 | 0.18.0 |
| Tasks extension | 0.3 | 0.23.0 |

If the first row is all you need, use SDK 0.17 without kt-mcpx. Use kt-mcpx when you need another row
before the SDK release that brings it, on JVM 17 or newer.

kt-mcpx is meant to be deleted: once the Kotlin SDK covers the whole table itself, servers
drop the dependency, the `dualEra` line and the stdio call, and this repository is archived. Issues
outside that scope (a dual-era bridge for SDK users) are closed with a pointer to the SDK.

kt-mcpx is not a port of any project named "kt-mcp" or "mcpx".

## Installation

From Maven Central, with the same Kotlin SDK minor version (see [Compatibility](#compatibility)):

```kotlin
dependencies {
    implementation("app.oreshkov.ktmcpx:kt-mcpx-ktor:0.4.0")  // Streamable HTTP (brings kt-mcpx-core)
    implementation("app.oreshkov.ktmcpx:kt-mcpx-stdio:0.4.0") // stdio (brings kt-mcpx-core)
    implementation("app.oreshkov.ktmcpx:kt-mcpx-tasks:0.4.0") // the Tasks extension (optional)
    testImplementation("app.oreshkov.ktmcpx:kt-mcpx-testing:0.4.0")
}
```

## Usage

A complete server on Ktor's CIO engine (`io.ktor:ktor-server-cio`), with one tool:

```kotlin
import app.oreshkov.ktmcpx.CacheScope
import app.oreshkov.ktmcpx.CacheableMethod
import app.oreshkov.ktmcpx.ModernBridge
import app.oreshkov.ktmcpx.ktor.dualEra
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.mcpStreamableHttp
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlin.time.Duration.Companion.hours

fun main() {
    val server = Server(
        serverInfo = Implementation(name = "hello", version = "1.0.0"),
        options = ServerOptions(capabilities = ServerCapabilities(tools = ServerCapabilities.Tools())),
    )
    server.addTool(name = "hello", description = "Says hello") {
        CallToolResult(content = listOf(TextContent("Hello")))
    }
    val bridge = ModernBridge(server) {
        cache(CacheableMethod.ToolsList, ttl = 24.hours, scope = CacheScope.Private)
    }
    embeddedServer(CIO, host = "127.0.0.1", port = 3000) {
        mcpStreamableHttp(path = "/mcp") { server } // legacy traffic, as before
        dualEra("/mcp") { bridge }                 // 2026-07-28 POSTs on the same endpoint
    }.start(wait = true)
}
```

[`fixture-server`](fixture-server/src/main/kotlin/app/oreshkov/ktmcpx/fixture/FixtureServer.kt), which
CI runs the conformance suite against, is a larger example: tools that ask the client for input, tasks,
prompts, resources and completions, on HTTP and stdio.

`dualEra` matches only modern POSTs (an `Mcp-Method` header, or a 2026-07-28 `MCP-Protocol-Version`).
Everything else on the path, including a legacy `initialize`, GET streams and DELETE, still reaches the
SDK route. Each modern request runs through a short-lived SDK session of your `Server`, so
per-session handlers work. Nothing outlives the request, except a [task](docs/tasks.md).

```kotlin
dualEra(
    "/mcp",
    keepAlive = 30.seconds,                                 // the default; Duration.INFINITE turns it off
    caller = { call.principal<UserIdPrincipal>()?.name },  // who sent the request, if you authenticate
) { bridge }
```

An SSE answer that has sent nothing for `keepAlive` gets a `: keep-alive` comment line, so an idle
`subscriptions/listen` stream or a long call outlives client and proxy idle timeouts (Node's fetch
gives up after 5 minutes, many proxies after 60 seconds). `caller` names who sent each request, for
installed extensions to use (`ExtensionRequest.caller`); without it, every request's caller is `null`.
[Tasks](docs/tasks.md) are bound to it, so a server with several authenticated users should pass it.

On stdio, `serveDualEraStdio` replaces `StdioServerTransport`:

```kotlin
serveDualEraStdio(server, bridge) { session ->
    // optional: handlers you install on the stdio session, as you did after createSession
}
```

A modern line (`server/discover`, or a request whose `_meta` carries the 2026-07-28 protocol version)
goes to the bridge. Every other line goes to one long-lived SDK session, as before.
`notifications/cancelled` stops a modern request in flight. A line longer than `maxLineLength` (default
4 MiB) gets -32600 and is skipped without being buffered. Nothing else may write to stdout. Set
`KotlinLoggingConfiguration.logStartupMessage = false`, or the SDK's logging prints a banner there.

## Documentation

- [Adopting kt-mcpx](docs/adopting.md): what changes for your server, from broadcasts and `onConnect`
  to caching, DNS-rebinding protection and upgrades. Read it before you deploy.
- [How kt-mcpx answers](docs/how-it-answers.md): `server/discover`, result metadata, errors, custom
  headers, progress and logs, concurrency limits and `subscriptions/listen`.
- [Asking the client for input (MRTR)](docs/mrtr.md): how `createElicitation`, `createMessage` and
  `listRoots` work for a client that has no open connection, and why handlers must be idempotent up to
  the question.
- [Tasks](docs/tasks.md): the `kt-mcpx-tasks` extension, task lifetime and limits, load balancing, and
  why a server with several authenticated users must pass `caller`.

## Testing your server

`kt-mcpx-testing` checks your endpoint against the 2026-07-28 contract as the bridge implements it, on
HTTP or stdio:

```kotlin
// HTTP, in a testApplication
ModernContract.verify(ModernTestClient(client, "/mcp", extraHeaders = mapOf("Host" to "localhost")),
    ToolProbe("echo", buildJsonObject { put("text", "hi") })).assertPassed()

// stdio, over in-memory pipes
withModernStdioClient(server) { client ->
    ModernContract.verify(client, ToolProbe("echo", buildJsonObject { put("text", "hi") })).assertPassed()
}
```

On stdio the header and status checks are skipped. When `server/discover` advertises the Tasks
extension, the contract also checks its negotiation. `getTask`, `updateTask`, `cancelTask` and
`awaitTask` drive a task from a test. `ModernStdioTestTransport` reaches a real server process through
its stdin and stdout. `CapturedTraffic` holds scrubbed requests from real clients to replay against
your server.

## Compatibility

| kt-mcpx | Kotlin SDK | MCP revisions |
|---|---|---|
| 0.4 | 0.17 | 2026-07-28 through the bridge, with the Tasks extension; legacy revisions through the SDK |
| 0.3 | 0.16 | 2026-07-28 through the bridge, with the Tasks extension; legacy revisions through the SDK |
| 0.2 | 0.16 | 2026-07-28 through the bridge; legacy revisions through the SDK |
| 0.1 | 0.16 | 2026-07-28 through the bridge; legacy revisions through the SDK |

Each kt-mcpx minor version is built against exactly one SDK minor version: bump both together. Several
kt-mcpx minors can share one SDK minor. A patch release may add API, but never removes or changes it.
The artifacts are JVM 17 bytecode and need Kotlin 2.3 or newer, since they bring kotlin-stdlib 2.4.
Ktor, kotlinx-coroutines and kotlinx-serialization are built against the versions
the SDK brings, so kt-mcpx never raises them above what the SDK already needs.

## Conformance

CI runs the official MCP conformance suite against `fixture-server`, which serves both eras on one
endpoint. It runs 2026-07-28 against the bridge and 2025-11-25 against the SDK route. Every required
2026-07-28 scenario passes, and so do the unscored Tasks extension scenarios. The one unscored scenario
that fails (a pending one the SDK's tool schema cannot express) is listed in `.github/conformance/`
with the reason.

## Contributing

See [`CONTRIBUTING.md`](CONTRIBUTING.md) for building, the conformance run and the rules a change
follows, and [`CHANGELOG.md`](CHANGELOG.md) for what each release changed. Report security problems as
[`SECURITY.md`](SECURITY.md) says, never in a public issue.

## License

[Apache License 2.0](LICENSE).
