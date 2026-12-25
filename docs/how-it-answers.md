# How kt-mcpx answers

How the bridge turns a 2026-07-28 request into an answer from your SDK `Server`. Setup is in the
[README](../README.md#usage).

- `server/discover` is built from the server's own `initialize` answer. It advertises only what kt-mcpx
  serves, so the legacy `tasks` capability is left out, and `io.modelcontextprotocol/tasks` appears
  under `extensions` only when [`kt-mcpx-tasks`](tasks.md) is installed. The SDK's experimental Skills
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
  `resources/read`, produces `resultType: "input_required"` ([MRTR](mrtr.md)). During any other method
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
  closed bridge ends each new listen stream at once, and cancels running [tasks](tasks.md) and starts no
  new ones, so close it only when the process stops serving, and create a new one to serve again.
