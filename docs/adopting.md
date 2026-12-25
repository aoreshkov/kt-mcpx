# Adopting kt-mcpx

What changes for a server once the bridge serves 2026-07-28 next to its SDK routes. Setup is in the
[README](../README.md#usage).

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
- **stdio:** nothing but `serveDualEraStdio` may write to stdout (see the [README](../README.md#usage)).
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
