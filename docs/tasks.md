# Tasks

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
