# core (`:kt-mcpx-core`)

`ModernBridge` validates a modern message, answers `server/discover` from a synthetic `initialize`, and
runs every other request through a short-lived SDK session (`internal/SyntheticSession.kt`).

## Where things are

- SEP-2243 custom headers: `ModernParamHeaders` (public: annotation problems, client-side headers and
  encoding) and `internal/ParamHeaders.kt` (the `tools/call` check against `server.tools[name]`'s schema).
- MRTR: `internal/InputRequests.kt` (stable input keys, the HMAC-signed `requestState`) and the `Ask`
  decision in `SyntheticSession`, which collects questions until `inputRequestWindow` passes quietly.
- `subscriptions/listen`: `internal/Subscriptions.kt`, one long-lived listener session per bridge.
- Extension SPI: `extension/BridgeExtension.kt` (`@SubclassOptInRequired(KtMcpxExtensionApi)`), installed
  with `Config.install`. An extension adds methods (validation lets them through, with their `Mcp-Name`
  field), is advertised in discover, and is offered every `tools/call`.
  - Its `Detach` runs the call in `internal/DetachedSession.kt`, which behaves like a `SyntheticSession`
    until the window passes, then runs on in the bridge's `detachedScope` and holds later questions for
    `DetachedCall.answer`.
  - Its `listenFilters` (Tasks: `taskIds`) send a listen request to its `listen`, which adds to the
    acknowledgement and feeds the stream through `ListenStream` (the hub's `Stream`).

## Invariants

- Every bridge session uses `internal/InMemoryServerTransport`. It lets a `notifications/message`
  through only from its own forwarded request's handler, so each `SyntheticSession` needs a unique
  forwarded id. `SdkContextContractTest` pins the SDK behaviour this relies on.
- `BridgeSessions.kt`'s public `isKtMcpxSession` relies on that transport being the bridge's alone.
- -32021 from `tools/call` (`internal/Capabilities.kt`): the SDK rethrows a missing-capability error
  only for a request-scoped (2026-07-28) call. `keepCapabilityErrors` captures a modern
  `RequestHandlerExtra` with a `server/discover` probe and passes it to the session's `tools/call`
  handler; the tool body still runs in the handshake request's context. `CapabilityErrorsTest` pins
  this, so an SDK bump that breaks it fails there.
- The concurrency caps (`Config.maxConcurrentRequests`, `maxListenStreams`) are taken in
  `ModernBridge.handle` after validation.
