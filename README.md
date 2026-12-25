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

**Status:** 0.3.0, built against Kotlin SDK 0.16.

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

The Kotlin SDK is adding 2026-07-28 support over several releases. As of 2026-12-24, 0.17.0 is out, and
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

kt-mcpx is a library that kt-mcp uses; it is not kt-mcp, and it is not a port of any other project
named "mcpx".

## Installation

From Maven Central, with the same Kotlin SDK minor version (see [Compatibility](#compatibility)):

```kotlin
dependencies {
    implementation("app.oreshkov.ktmcpx:kt-mcpx-ktor:0.3.0")  // Streamable HTTP (brings kt-mcpx-core)
    implementation("app.oreshkov.ktmcpx:kt-mcpx-stdio:0.3.0") // stdio (brings kt-mcpx-core)
    implementation("app.oreshkov.ktmcpx:kt-mcpx-tasks:0.3.0") // the Tasks extension (optional)
    testImplementation("app.oreshkov.ktmcpx:kt-mcpx-testing:0.3.0")
}
```

## Usage

```kotlin
val bridge = ModernBridge(server) {
    cache(CacheableMethod.ToolsList, ttl = 24.hours, scope = CacheScope.Private)
}
mcpStreamableHttp(path = "/mcp") { server } // legacy traffic, as before
dualEra("/mcp") { bridge }                 // 2026-07-28 POSTs on the same endpoint
```

`dualEra` matches only modern POSTs (an `Mcp-Method` header, or a 2026-07-28 `MCP-Protocol-Version`).
Everything else on the path, including a legacy `initialize`, GET streams and DELETE, still reaches the
SDK route. Each modern request runs through a short-lived SDK session of your `Server`, so
per-session handlers work. Nothing outlives the request, except a [task](#tasks).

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
[Tasks](#tasks) are bound to it, so a server with several authenticated users should pass it.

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

## How it answers

- `server/discover` is built from the server's own `initialize` answer. It advertises only what kt-mcpx
  serves, so the legacy `tasks` capability is left out, and `io.modelcontextprotocol/tasks` appears
  under `extensions` only when [`kt-mcpx-tasks`](#tasks) is installed. The SDK's experimental Skills
  extension is left out too: `skills/list`, `skills/get` and `resources/directory/read` get -32601.
- Every result gets `resultType`, server info in `_meta`, and `ttlMs`/`cacheScope` on the cacheable
  methods (default: 60 s, private). The bridge's own `cache` settings decide these: the SDK drops a `ttlMs`
  or `cacheScope` a handler sets on its result. `Tool.execution` is removed from `tools/list`.
- A tool that is not registered is -32602, and so is a resource that does not exist, with the URI in
  `data`.
- Request errors follow the 2026-07-28 binding: `_meta`, header and version problems are 400 (-32602,
  -32020, -32022), and unknown or removed methods are 404 (-32601).
- Custom headers (SEP-2243): put `"x-mcp-header": "Region"` on a string, integer or boolean property
  of an SDK tool schema, and a `tools/call` over HTTP must carry a matching `Mcp-Param-Region` header,
  Base64-decoded when wrapped, or it gets -32020. A tool whose annotations are invalid is not checked,
  because clients drop it; `ModernParamHeaders.problems` and the contract kit say why.
- A handler that asks the client for something it did not declare (sampling, roots, elicitation)
  produces -32021 with `requiredCapabilities`.
- A handler that asks for something the client did declare, during `tools/call`, `prompts/get` or
  `resources/read`, produces `resultType: "input_required"` (MRTR, see below). During any other method
  the question is refused to the handler with -32601.
- Progress for the request's token, and log messages at or above the request's `_meta` log level, go
  on the response stream. On HTTP the answer switches to SSE when the first one arrives, or when the
  result takes longer than `keepAlive` (then the stream carries keep-alives until it ends). On stdio
  they are written as lines before the response. Other notifications are dropped.
- 2026-07-28 has no `logging/setLevel`: a client asks for logs per request, with
  `io.modelcontextprotocol/logLevel` in its `_meta`. A request without it gets no log messages, and
  `subscriptions/listen` streams carry none. A log sent outside any request (from a background
  coroutine, say) reaches no modern client. Claude Code (2.1.335) sets no log level, so it gets none.
- A log message reaches a request's stream only when that request's handler sent it, as 2026-07-28
  requires. Logs from child coroutines and `withContext` blocks count. Logs from work handed to
  another scope (a worker pool, a channel to a logging coroutine) are dropped. To keep those, send them
  with `relatedRequestId` set to the handler's request id, or run that work under
  `withContext(currentRequestHandlerExtra()!!)`.
- A request beyond `maxConcurrentRequests` (default 1000), or a listen stream beyond
  `maxListenStreams` (default 100), gets -32603 at once: HTTP 503 with `Retry-After: 1` on Ktor, the
  same error line on stdio.
- `subscriptions/listen` gets `notifications/subscriptions/acknowledged`, then each `list_changed` and
  `resources/updated` its filter asks for, tagged with the subscription id. One long-lived SDK session
  of your `Server`, open while any stream is, receives them, so the SDK's own broadcasts and
  notifications you send to every entry of `server.sessions` both arrive. On HTTP the stream is SSE.
  Call `bridge.close()` at shutdown to end streams with their final result. Closing is for good: a
  closed bridge ends each new listen stream at once, and cancels running [tasks](#tasks) and starts no
  new ones, so close it only when the process stops serving, and create a new one to serve again.

### Asking the client for input (MRTR)

Handlers keep calling `createElicitation`, `createMessage` and `listRoots`. A 2026-07-28 client has no
open connection to answer on, so the bridge ends the request with `input_required` and one input
request per question, and cancels the handler. When the client retries with `inputResponses`, the
handler runs again in a fresh session and each question is answered at once. Answers from earlier
rounds travel in a signed `requestState`, so a handler that asks several questions in turn gets all of
them on the round that completes it.

- **A handler must be idempotent up to the point where it asks**: everything before the question
  runs again on every round.
- Questions asked concurrently (in `async` blocks) within `inputRequestWindow` share one result.
- Keys stay the same across rounds: the method and a digest of the question, without its `_meta`. To
  choose one, put `ModernInputRequests.KEY_META` in the request's `_meta`.
- `requestState` is signed with a random key per bridge. Behind a load balancer, give every instance
  the same key with `requestStateSecret(bytes)`.
- Claude Code (2.1.335, the latest checked) retries with its answers and the `requestState`, on HTTP and
  stdio, over as many rounds as the handler needs. In an interactive session it shows each form and
  answers with what the person enters, and answers `listRoots` itself. In headless mode (`claude -p`)
  it can't show a form, so it answers `cancel`. It declares no sampling, so `createMessage` gets -32021.

```kotlin
val bridge = ModernBridge(server) {
    requestStateSecret(secretFromYourConfig) // at least 32 bytes; only needed with several instances
}
```

### Tasks

`kt-mcpx-tasks` serves the 2026-07-28 Tasks extension (`io.modelcontextprotocol/tasks`). A tool takes
part when you register it with the SDK's own `ToolExecution`:

```kotlin
server.addTool(
    Tool(name = "build", inputSchema = ToolSchema(), execution = ToolExecution(taskSupport = TaskSupport.Optional)),
) { request -> runBuild(request) }

val bridge = ModernBridge(server) {
    installTasks { ttl = 2.hours }
}
```

- For a client that declares the extension on the request, a task-supporting `tools/call` runs for up
  to `creationWindow` (default 250 ms). If it ends sooner, an `Optional` tool answers as usual, and a
  `Required` one answers with a task that has already ended. Otherwise the client gets
  `resultType: "task"`, and the handler runs on.
- A question the handler asks within the creation window goes out through MRTR, as without tasks. A
  question asked later makes the task `input_required`, and the handler waits until the client answers
  with `tasks/update`. The SDK gives up on a question after its request timeout (60 s by default), so
  pass `RequestOptions(timeout = …)` to questions a person may take longer to answer.
- Within a task, ask for a URL elicitation with `createElicitation(ElicitRequest(ElicitRequestURLParams(…)))`,
  which waits for `tasks/update` like any other question. Throwing `UrlElicitationRequiredException`
  works only within the creation window: once the call is a task, no request is left to carry the
  elicitation, so the task fails with -32603.
- `tasks/get` reports the status and inlines the open questions, the result (a tool error is still
  `completed`, with `isError`) or the JSON-RPC error (`failed`). `tasks/cancel` cancels the handler.
- The handler's progress becomes the task's `statusMessage`: the latest notification's `message`, or
  "`progress` of `total`". A client rarely sends a `progressToken` for a call that may become a task,
  so the bridge gives the handler one of its own when there is none. A failed task's `statusMessage`
  is its error message.
- A client that doesn't declare the extension gets an `Optional` tool's plain result, and -32021 for a
  `Required` one. Legacy clients are not affected: the SDK serves them as before, and a legacy `task`
  hint on a modern `tools/call` is ignored.
- Claude Code (2.1.335, the latest checked) declares the extension on `tools/call` in an interactive
  session, so it gets tasks. It polls them with `tasks/get` rather than naming them in a listen stream, and
  answers their questions with `tasks/update`. In headless mode (`claude -p`) it declares the extension
  on every request but `tools/call`, so it gets plain results from `Optional` tools and -32021 from
  `Required` ones. Mark a tool `Required` only if no headless client needs it.
- Tasks live in memory for `ttl` (default 1 h) after they are created, and are lost when the process
  restarts; a task still running at `ttl` is cancelled. At most `maxTasks` (default 1000) exist at once,
  and a call within its creation window counts too, until it ends or becomes a task. Task ids are 128
  random bits.
- Behind a load balancer, `tasks/get`, `tasks/update` and `tasks/cancel` must reach the instance that
  created the task: it holds the task and runs its handler. Over HTTP, clients put the task id in the
  `Mcp-Name` header of those requests, but the instance is picked before the id exists, so hashing on
  that header doesn't find it. Route each client to one instance (affinity on its credentials or
  address), or serve tasks from a single instance.
- A task belongs to the caller that created it (`dualEra(caller = …)`). `tasks/get`, `tasks/update`,
  `tasks/cancel` and `notifications.taskIds` treat another caller's task exactly like one that doesn't
  exist. Without `caller` (and always on stdio), every caller is `null`, so the task id is the only
  credential: anyone who has it can read the result, answer the task's questions or cancel it. A server
  with several authenticated users must pass `caller`.
- A task's SDK session stays open, and in `server.sessions`, until the task ends. `bridge.close()`
  cancels the tasks still running and forgets the rest. A call still within its creation window runs to
  its end within its request instead, and answers as without tasks, a `Required` tool's too. After it,
  no task starts: an `Optional` tool answers as usual, within its request, and a `Required` one gets
  -32603 without running. `serveDualEraStdio` closes the bridge when stdin ends.
- A `subscriptions/listen` stream with `notifications.taskIds` gets `notifications/tasks` for each of
  those tasks: the task as it is when the stream opens, then again on each change until it ends, each
  time what `tasks/get` would answer. A change of `statusMessage` alone is sent at most once per
  `pollInterval`, the latest one last. The acknowledgement lists only the ids it found for the caller,
  and the request needs the extension declared (else -32021). Clients that don't listen poll
  `tasks/get` at the task's `pollIntervalMs`.

## Adopting kt-mcpx

- **Broadcasts.** The bridge's sessions appear in `server.sessions`: one per modern request while it
  runs, and the listen listener. Skip them with `session.isKtMcpxSession`. Catch failures for each
  session on its own, since any session can close between the snapshot and the send:

  ```kotlin
  for (session in server.sessions.values) {
      if (session.isKtMcpxSession) continue
      try {
          session.sendLoggingMessage(message)
      } catch (e: CancellationException) {
          throw e
      } catch (e: Exception) {
          // closed meanwhile
      }
  }
  ```

  A modern client gets `list_changed` and `resources/updated` through `subscriptions/listen`, and log
  messages only from its own request's handler, whatever the loop does.
- **`onConnect` fires for every modern request**, because each one opens a session. Keep per-session
  setup cheap, and don't count connected clients there.
- **stdio:** nothing but `serveDualEraStdio` may write to stdout (see [Usage](#usage)).
- **Caching.** Results of `tools/list`, `prompts/list`, `resources/list` and the other cacheable
  methods carry `ttlMs` (default 60 s). If your lists change at runtime, either serve
  `subscriptions/listen` to clients that use it, or set a zero TTL on those methods, such as
  `cache(CacheableMethod.ResourcesList, ttl = Duration.ZERO)`, so clients that don't listen re-fetch.
- **HTTP:** mount `dualEra` on the same path as `mcpStreamableHttp`, so the SDK's DNS-rebinding
  protection (Host and Origin checks) covers modern requests too. Without an SDK route on that path,
  install `DnsRebindingProtection` on `route(path)` yourself.
- **Upgrades.** Each kt-mcpx minor pins one SDK minor, so bump them together, for example with a
  Renovate group:

  ```json
  {
    "packageRules": [
      {
        "groupName": "MCP Kotlin SDK and kt-mcpx",
        "matchPackageNames": ["io.modelcontextprotocol:**", "app.oreshkov.ktmcpx:**"]
      }
    ]
  }
  ```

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

## License

[Apache License 2.0](LICENSE).
