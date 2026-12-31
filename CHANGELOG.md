# Changelog

All notable changes to kt-mcpx are documented in this file. The format is based on
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to
[Semantic Versioning](https://semver.org/spec/v2.0.0.html). Until 1.0, a minor version can change the
API incompatibly, and each minor version is built against exactly one Kotlin SDK minor version (see
[Compatibility](README.md#compatibility)).

## [Unreleased]

### Changed

- kt-mcpx is now built against Kotlin SDK 0.17.1, which fixes resuming legacy Streamable HTTP streams when
  several sessions share one `eventStore`. If you pass an `eventStore`, check the
  [SDK's release notes](https://github.com/modelcontextprotocol/kotlin-sdk/releases/tag/0.17.1): stream
  ids get longer, and `getStreamIdForEventId` must work.

## [0.4.0] - 2026-12-25

Built against Kotlin SDK 0.17.

### Changed

- kt-mcpx is now built against Kotlin SDK 0.17 (0.17.0), and with the versions that SDK brings: Ktor
  3.6.1, kotlinx-serialization 1.12.0 and kotlinx-io 0.9.2. Upgrade the SDK and kt-mcpx together, and
  see the [SDK's release notes](https://github.com/modelcontextprotocol/kotlin-sdk/releases/tag/0.17.0)
  for its breaking changes. SDK 0.17 serves plain 2026-07-28 requests itself; the README says when you
  still need kt-mcpx.
- A `tools/call` for a tool that is not registered now gets -32602, as SDK 0.17 answers it, instead of a
  result with `isError: true`.
- `kt-mcpx-core`: -32021 for a missing form-mode elicitation now always says
  `requiredCapabilities: {"elicitation": {"form": {}}}`, as the SDK does. It was `{"elicitation": {}}` for
  a client that declared no elicitation at all.
- `kt-mcpx-core`: a tool that catches the SDK's missing-capability exception and returns its text as an
  `isError` result keeps that result. The bridge now goes by the error itself, not its text.
- `kt-mcpx-core`: `server/discover` leaves out the SDK's experimental Skills extension
  (`io.modelcontextprotocol/skills`), whose methods the bridge does not serve.
- `kt-mcpx-core` and `kt-mcpx-testing` now declare kotlinx-coroutines at compile scope in their POMs,
  since their public API uses its types (`DetachedCall.state` is a `StateFlow`, and
  `ModernStdioTestTransport` takes a `CoroutineScope`). `kt-mcpx-ktor`, `kt-mcpx-stdio` and
  `kt-mcpx-tasks` no longer list it themselves at runtime scope: they get it through `kt-mcpx-core`.
  Consumers already had it at compile scope through the SDK, so nothing changes for them, and the
  version is unchanged.
- `kt-mcpx-core`: a `subscriptions/listen` stream held every notification its client had not read yet,
  so a client that stopped reading grew the server's memory without limit. A stream now holds 1024; a
  notification that finds it full ends the stream with its usual result, after what it holds, rather
  than being dropped. The client listens again and re-reads its lists, so it never quietly misses a
  change. `ListenStream.send` returns `false` from then on, as for any ended stream.
- `kt-mcpx-ktor`: a response also held every notification it had not written to the socket yet. It now
  holds 64. A listen stream then waits for its client, so the 1024 above apply and the stream ends; any
  other request drops its oldest progress or log notification, and its result still comes.
- `kt-mcpx-ktor`: a `subscriptions/listen` stream now gets a keep-alive at least every 30 seconds, even
  when `dualEra`'s `keepAlive` is longer or `Duration.INFINITE`. Without a write, a stream whose client
  had gone was never noticed and kept its `maxListenStreams` place. Other requests keep `keepAlive` as
  given.

### Fixed

- `kt-mcpx-core`: a `subscriptions/listen` whose extension `listen` threw, or whose listener session
  failed to start, let the exception out of `ModernBridge.handle`. That ended the whole connection on
  stdio. It now answers -32603 with the request's id, as other requests do.
- `kt-mcpx-core`: a `subscriptions/listen` cancelled while its listener session subscribed to its
  resources left those resources counted, and the session open when no other stream was. A later
  stream on the same resource then got no `resources/updated`. A listener session that failed to start
  stayed among `server.sessions` too. Both are now cleaned up.
- `kt-mcpx-stdio`: cancelling `serveDualEraStdio` waited for the client's next line or for stdin to
  close, since a read blocked on `System.in` ignores interrupts. Detached calls and tasks kept running
  until then. Stdin is now read on a thread of its own, so cancelling, or a failed write, closes the
  session and the bridge at once. A read still blocked there ends with the next line or EOF and handles
  nothing.
- `kt-mcpx-stdio`: a failure while the bridge served a modern request ended the whole stdio session. That
  request now gets -32603, and the stream goes on. A failed write still ends the function.
- `kt-mcpx-stdio`: `maxLineLength = Long.MAX_VALUE` was accepted, then failed on the first line read. It
  now means no limit.
- `kt-mcpx-tasks`: calls that started together could make more than `maxTasks` tasks, since each one
  checked for room before its creation window and took it after. A call now holds its place from the
  start of its window until it ends or becomes a task.
- `kt-mcpx-core` and `kt-mcpx-tasks`: `ModernBridge.close()` answered -32603 to a call still within its
  creation window. Such a call now no longer detaches and ends within its request, and answers as
  without tasks, a `Required` tool's too: it has run, and no task can hold its outcome. A call whose
  window passes just as closing begins is still cancelled, and gets -32603 that says so. `close()` does
  not wait for the calls that end within their requests.
- `kt-mcpx-core`: a detached call whose session failed just as its creation window passed stayed
  `working` until it expired. It now fails with -32603.
- `kt-mcpx-core`: calling `ModernBridge.close()` again closed the installed extensions again. It now
  does nothing, as documented.
- `kt-mcpx-core`: `ModernBridge.close()` stopped at the first extension whose `close()` threw, so the
  ones installed after it were never closed, and closing again did nothing. Every step now runs, and
  `close()` then throws the first failure, with the others added as suppressed.
- `kt-mcpx-core`: `DetachedCall.answer` returned `true` for a question held by a call that had since
  ended (cancelled, or stopped by `close()`), and sent the answer into a closed session. It now returns
  `false`.
- `kt-mcpx-core`: a form-mode `elicitation/create` reached a client that declared only URL mode
  (`{"elicitation": {"url": {}}}`). It now gets -32021 with
  `requiredCapabilities: {"elicitation": {"form": {}}}`. `elicitation: {}` with no mode keys still
  counts as form mode, as for clients older than 2025-11-25.
- `kt-mcpx-core`: a `subscriptions/listen` let the exception out of `ModernBridge.handle` when an
  installed extension's `listenFilters` threw. It now answers -32603, as when its `listen` throws.
- `kt-mcpx-ktor`: `dualEra(maxRequestBodySize = Long.MAX_VALUE)` read every body as empty, so each
  modern request got a parse error. A larger limit than a body can have in memory (`Int.MAX_VALUE - 8`
  bytes) now counts as that, so a body over it gets 413 rather than being cut off. A limit that isn't
  positive throws `IllegalArgumentException` when the route is set up.
- `kt-mcpx-core`: a detached call (a task) whose handler threw `UrlElicitationRequiredException`
  failed with a message saying URL elicitations work only on `tools/call`, which it was. The message
  now says that no request is left to carry the elicitation, and to ask with `createElicitation`.
- `kt-mcpx-core`: the default key of an input request was a digest of its params with their `_meta`.
  A handler that put something new there on every run, such as a trace id, got a new key each round,
  so the client's answer never matched and the question was asked again forever. The digest now leaves
  `_meta` out; the client still gets it with the request.
- `kt-mcpx-testing`: under `runTest`, `ModernStdioTestTransport` (and so `withModernStdioClient` and
  the `ModernContract` checks on it) gave up on every request at once with "No response … within 10s",
  since its timeout ran on the test's virtual clock while the server answered in real time. It now
  waits in real time.
- `kt-mcpx-testing`: the `ModernContract` check of the `ToolProbe` call passed when the tool answered
  `isError: true`. It now fails, with the tool's content.

### Documentation

- The README said kt-mcpx needs Kotlin 2.2 or newer. It needs Kotlin 2.3 or newer, as 0.1 through 0.3
  always did: kt-mcpx brings kotlin-stdlib 2.4, which a Kotlin 2.2 compiler can't read.
- `SECURITY.md` listed 0.2.x as the supported version. It is 0.3.x.
- The `installTasks` and `Detach.start` KDoc now say what the README already did: the SDK gives up on a
  question held for `tasks/update` after its request timeout (60 s by default), so pass
  `RequestOptions(timeout = …)` to questions a person may take longer to answer. The README says how to
  ask for a URL elicitation within a task.
- 0.3.0 added `caller` to `ModernBridge.handle` before `onNotification`, and `keepAlive` and `caller` to
  `dualEra` before its `bridge` lambda, without saying so. A 0.2 call that passed that lambda inside the
  parentheses by position no longer compiles; pass it by name or as a trailing lambda, as the README
  does. 0.2 binaries still link. The order stays as it is.
- The README is shorter and opens its Usage section with a complete server. How the bridge answers,
  MRTR, Tasks and the notes on adopting kt-mcpx moved unchanged to
  [`docs/`](https://github.com/aoreshkov/kt-mcpx/tree/main/docs).

## [0.3.0] - 2026-12-03

Built against Kotlin SDK 0.16, like 0.2.

### Added

- `kt-mcpx-tasks`, a new module: the 2026-07-28 Tasks extension (`io.modelcontextprotocol/tasks`,
  SEP-2663), installed with `ModernBridge(server) { installTasks { … } }`. A tool registered with the
  SDK's `ToolExecution(taskSupport = Optional | Required)` runs as a task for a client that declares the
  extension: it answers as usual if it ends within `creationWindow` (default 250 ms), asks within that
  window through MRTR, and otherwise answers `resultType: "task"` and runs on. `tasks/get` inlines the
  open questions, the result or the error; a question asked during the task waits for `tasks/update`;
  `tasks/cancel` cancels the handler. A `Required` tool gets -32021 from a client without the extension.
  Tasks live in memory for `ttl` (default 1 hour), at most `maxTasks` (default 1000) at once, so behind
  a load balancer each client must be routed to one instance (the README explains why `Mcp-Name` isn't
  enough). A
  `subscriptions/listen` stream that names tasks in `notifications.taskIds` gets `notifications/tasks`
  with each one's state when it opens, then on every change until the task ends. `bridge.close()`
  cancels running tasks and forgets the rest; after it no task starts, so an `Optional` tool answers as
  usual and a `Required` one gets -32603.
- `kt-mcpx-core`: `ModernBridge.Config.install(extension)` and the `app.oreshkov.ktmcpx.extension` SPI
  (`BridgeExtension`, implementing it needs `@OptIn(KtMcpxExtensionApi::class)`), which
  `kt-mcpx-tasks` is built on: an extension adds methods, is advertised in `server/discover`, can
  take over a `tools/call`, running it in a session that outlives the request, and can add fields to
  the `subscriptions/listen` filter and send notifications on the streams that ask for them.
- `kt-mcpx-testing`: `ModernTestClient.getTask`, `updateTask`, `cancelTask` and `awaitTask`, `Mcp-Name`
  for task requests, and contract checks of the Tasks negotiation when `server/discover` advertises it.
- `kt-mcpx-testing`: `CapturedTraffic.CLAUDE_CODE_2_1_333_MODERN`, Claude Code 2.1.333 against the
  fixture server with Tasks installed. It opens a `subscriptions/listen` stream after `server/discover`,
  and declares the Tasks extension on every request except `tools/call`, so it never gets a task.
- `kt-mcpx-testing`: `CapturedTraffic.CLAUDE_CODE_2_1_335_MODERN`, Claude Code 2.1.335 (headless) against
  the fixture server, with an MRTR round: it retries an `input_required` `tools/call` with
  `inputResponses` and the `requestState` it was given.
- `kt-mcpx-ktor`: `dualEra(keepAlive = …)` (default 30 s). An SSE answer that has sent nothing for that
  long gets a `: keep-alive` comment line, so an idle `subscriptions/listen` stream or a long call is not
  cut by a client or proxy idle timeout. `Duration.INFINITE` turns it off.
- `kt-mcpx-ktor`: `dualEra(caller = { … })`, which names who sent each request (for example the
  authenticated principal), and `kt-mcpx-core`: `ModernBridge.handle(caller = …)` and
  `ExtensionRequest.caller`, which carry it to installed extensions. Stdio passes no caller.
- `kt-mcpx-tasks`: a task belongs to the caller that created it. `tasks/get`, `tasks/update`,
  `tasks/cancel` and `notifications.taskIds` answer another caller's task exactly like an unknown one.
  Without a caller, the task id is still the only credential.
- `kt-mcpx-tasks`: a task's `statusMessage` carries its handler's latest progress (the notification's
  `message`, or "`progress` of `total`"); the bridge gives the handler a progress token when the client
  sent none. A listen stream gets a change of `statusMessage` alone at most once per `pollInterval`.
  A failed task's `statusMessage` is its error message. In `kt-mcpx-core`'s extension SPI:
  `DetachedState.Running.statusMessage`.
- Every published module has a CycloneDX SBOM of its runtime dependencies, on Maven Central as the
  `-cyclonedx.json` artifact (signed and provenance-attested like the jar) and attached to the GitHub
  release.

### Changed

- `kt-mcpx-core`: the legacy `task` hint is removed from a modern `tools/call` before the SDK sees it,
  so an adopter's legacy task handler can't answer a 2026-07-28 client with a legacy task.
- `kt-mcpx-core`: `ModernBridge.close()` also closes installed extensions and stops the calls they keep
  running.
- `kt-mcpx-stdio`: `serveDualEraStdio` closes the bridge when stdin ends.
- `kt-mcpx-ktor`: when the client accepts SSE, a result that takes longer than `keepAlive` switches the
  answer to an SSE stream that carries keep-alives until the result. Before, it stayed JSON with no
  bytes sent until the end.
- `kt-mcpx-core`: `ModernBridge.handle` takes `caller` before `onNotification`. A call that passes
  `onNotification` as a trailing lambda or by name is unchanged; one that passes it as the third
  positional argument must name it. Compiled 0.2 code still links.
- `kt-mcpx-core` and `kt-mcpx-ktor` now depend on the versions the SDK brings, kotlinx-serialization
  1.11.0 and Ktor 3.5.2, instead of 1.13.0 and 3.6.1, so they no longer raise an adopter's versions above
  the SDK's.

## [0.2.0] - 2026-11-27

Built against Kotlin SDK 0.16, like 0.1.

### Added

- `kt-mcpx-core`: MRTR (SEP-2322). On `tools/call`, `prompts/get` and `resources/read`, a handler that
  asks the client for something (`createElicitation`, `createMessage`, `listRoots`) now gets a
  `resultType: "input_required"` answer instead of an error. On the retry the bridge runs the handler
  again and answers each question from `inputResponses`; answers from earlier rounds come back in an
  HMAC-signed `requestState`, bound to the request and valid for `requestStateTtl` (default 30
  minutes). Questions asked concurrently within `inputRequestWindow` (default 50 ms) share one result.
  Input request keys stay stable across rounds, and a handler can name one with
  `_meta[ModernInputRequests.KEY_META]`. A URL elicitation loses its `elicitationId`, and the SDK's
  `UrlElicitationRequiredException` (-32042) becomes an `input_required` result too. Handlers must be
  idempotent up to the point where they ask. Set `requestStateSecret` on every instance behind a load
  balancer.
- `kt-mcpx-core`: `subscriptions/listen` (SEP-2575). The SDK's `list_changed` and `resources/updated`
  notifications reach every listen stream whose filter asks for them, tagged with the subscription
  id, after a `notifications/subscriptions/acknowledged` that names what the server can honour. One
  long-lived SDK session per bridge, open only while a stream is, receives them. `server/discover`
  advertises `listChanged` and `subscribe` again. `ModernBridge.close()` ends open streams with their
  final result.
- `kt-mcpx-ktor`: `subscriptions/listen` is served as an SSE stream; a request for it without
  `text/event-stream` in `Accept` gets 406.
- `kt-mcpx-core`: `ServerSession.isKtMcpxSession`, so code that broadcasts to every entry of
  `server.sessions` can skip the bridge's sessions.
- `kt-mcpx-core`: `ModernBridge.Config.maxConcurrentRequests` (default 1000) and `maxListenStreams`
  (default 100). A request over its limit gets -32603 at once: HTTP 503 with `Retry-After: 1` on Ktor,
  the same error line on stdio.
- `kt-mcpx-stdio`: `serveDualEraStdio(maxLineLength = …)` (default 4 MiB). A longer line gets -32600
  with a `null` id and is skipped without being held in memory.
- `kt-mcpx-testing`: the contract kit runs on stdio. `withModernStdioClient(server) { client -> }` runs
  `serveDualEraStdio` over in-memory pipes; `ModernStdioTestTransport` reaches any stdio server,
  including a real process. `ModernTestClient` now sits on a `ModernTestTransport`
  (`ModernHttpTestTransport` or the stdio one); its HTTP constructor is unchanged. On stdio,
  `ModernContract` skips its header and status checks.
- `kt-mcpx-testing`: two contract checks: no answer carries a log message its request did not ask for,
  and no answer carries a `list_changed` or `resources/updated` notification.

### Changed

- `kt-mcpx-stdio`: `serveDualEraStdio` takes `maxLineLength` before `configureLegacySession`. A call
  that passes `configureLegacySession` as a trailing lambda or by name is unchanged; one that passes it
  as the fifth positional argument must name it.

### Fixed

- `kt-mcpx-core`: a log message that an adopter broadcast to every session in `server.sessions` reached
  every modern request's stream that asked for logs. A request's stream now carries only the log
  messages its own handler sent, as 2026-07-28 requires, and `subscriptions/listen` streams carry none.
- `kt-mcpx-stdio`: the legacy SDK session no longer writes `list_changed` broadcasts to stdout before a
  legacy client has sent `initialize`, so a modern-only client never sees notifications it did not
  subscribe to.
- `kt-mcpx-core`: a modern call that changes the tool, prompt or resource list no longer leaves a
  "Not connected" uncaught exception in the log. SDK 0.16.0 can fail to deliver a `list_changed` to a
  session that closes while it is delivering one, so the call's session now waits for its own
  `list_changed` (up to 500 ms, usually far less) before closing. Calls that change no list are not
  delayed.

## [0.1.0] - 2026-11-26

First release, built against Kotlin SDK 0.16.

### Added

- `kt-mcpx-core`: `ModernBridge` serves MCP 2026-07-28 requests with an existing SDK `Server`.
  `server/discover` is built from the server's own `initialize` answer; every other request runs
  through a short-lived SDK session, so per-session handlers work. Tools, resources, resource
  templates, prompts and completions are served, with the 2026-07-28 envelope (`resultType`, server
  info in `_meta`, `ttlMs`/`cacheScope` on cacheable methods) and its request errors.
- `kt-mcpx-core`: progress for the request's token and log messages at or above the request's log
  level are relayed on the response stream. A handler that asks the client for a capability it did
  not declare gets -32021 with `requiredCapabilities`.
- `kt-mcpx-core`: SEP-2243 custom headers. `x-mcp-header` annotations on SDK tool schemas are checked
  against `Mcp-Param-*` headers on `tools/call` (-32020), and `ModernParamHeaders` reports invalid
  annotations and builds a client's headers.
- `kt-mcpx-ktor`: `Route.dualEra(path) { bridge }` takes modern POSTs, selected from headers alone,
  next to the SDK's own Streamable HTTP route on the same path, with lazy SSE.
- `kt-mcpx-stdio`: `serveDualEraStdio(server, bridge)` serves both eras on one stdin/stdout pair in
  place of `StdioServerTransport`; `notifications/cancelled` stops a modern request in flight.
- `kt-mcpx-testing`: `ModernTestClient`, the `ModernContract` kit to run against your own endpoints,
  and `CapturedTraffic`, scrubbed Claude Code 2.1.331 requests for compatibility tests.

[Unreleased]: https://github.com/aoreshkov/kt-mcpx/compare/v0.4.0...HEAD
[0.4.0]: https://github.com/aoreshkov/kt-mcpx/compare/v0.3.0...v0.4.0
[0.3.0]: https://github.com/aoreshkov/kt-mcpx/compare/v0.2.0...v0.3.0
[0.2.0]: https://github.com/aoreshkov/kt-mcpx/compare/v0.1.0...v0.2.0
[0.1.0]: https://github.com/aoreshkov/kt-mcpx/releases/tag/v0.1.0
