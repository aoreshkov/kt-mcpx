# Asking the client for input (MRTR)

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
