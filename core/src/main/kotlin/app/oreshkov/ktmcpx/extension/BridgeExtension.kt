package app.oreshkov.ktmcpx.extension

import io.modelcontextprotocol.kotlin.sdk.types.Tool
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Duration

/**
 * Marks the SPI that kt-mcpx's own extension modules (such as `kt-mcpx-tasks`) implement. It may change
 * in any minor release. Installing an extension needs no opt-in; implementing one does.
 */
@RequiresOptIn(
    message = "kt-mcpx's extension SPI is for kt-mcpx modules and may change in any minor release.",
    level = RequiresOptIn.Level.ERROR,
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS)
public annotation class KtMcpxExtensionApi

/**
 * A 2026-07-28 extension the bridge serves next to the core methods, installed with
 * `ModernBridge.Config.install`.
 *
 * The bridge advertises [id] with [settings] in `server/discover` under `capabilities.extensions`, lets
 * [methods] through validation, and calls [handle] for them. Every `tools/call` is offered to [toolCall]
 * first, and every `subscriptions/listen` that asks for one of [listenFilters] goes to [listen].
 */
@SubclassOptInRequired(KtMcpxExtensionApi::class)
public interface BridgeExtension {
    /** The extension identifier, such as `io.modelcontextprotocol/tasks`. */
    public val id: String

    /** The settings advertised for [id] in `server/discover`. */
    public val settings: JsonObject get() = JsonObject(emptyMap())

    /**
     * The methods this extension adds, each with the `params` field that the `Mcp-Name` header must
     * mirror, or `null` when the method has no `Mcp-Name`.
     */
    public val methods: Map<String, String?>

    /** Answers one request for a method in [methods]. Runs after validation and the concurrency cap. */
    public suspend fun handle(request: ExtensionRequest): ExtensionReply

    /**
     * Offered every valid `tools/call` before the bridge serves it, with the registered [tool] (`null`
     * when the server has none of that name). Returns the reply, or `null` to let the bridge serve the
     * call as usual. [detach] runs the call in a session that may outlive the request.
     */
    public suspend fun toolCall(request: ExtensionRequest, tool: Tool?, detach: Detach): ExtensionReply? = null

    /** The fields this extension adds to the `subscriptions/listen` filter (`params.notifications`). */
    public val listenFilters: Set<String> get() = emptySet()

    /**
     * Called for a `subscriptions/listen` request whose filter names any of [listenFilters], before the
     * stream is acknowledged. A [ExtensionReply.Result] holds what the stream gets of those fields, added
     * to the acknowledgement's `notifications` (other keys are dropped); an [ExtensionReply.Error] refuses
     * the request. Notifications sent on [stream] before this returns follow the acknowledgement.
     */
    public suspend fun listen(request: ExtensionRequest, stream: ListenStream): ExtensionReply =
        ExtensionReply.Result(JsonObject(emptyMap()))

    /** Called once by `ModernBridge.close()`. */
    public suspend fun close() {}
}

/** One modern request, as an extension sees it. */
public class ExtensionRequest internal constructor(
    public val method: String,
    /** The request's `params` without `_meta`. */
    public val params: JsonObject,
    /** The client capabilities the request declared in `_meta`. */
    public val clientCapabilities: JsonObject,
    /**
     * Who sent the request, as the transport identified them (`ModernBridge.handle`'s `caller`), or
     * `null` when it did not. Requests with the same non-null value come from the same caller.
     */
    public val caller: String?,
) {
    /** Whether the request declared [extensionId] under `clientCapabilities.extensions`. */
    public fun declares(extensionId: String): Boolean =
        (clientCapabilities["extensions"] as? JsonObject)?.get(extensionId) is JsonObject

    override fun toString(): String = "ExtensionRequest(method=$method, params=$params)"
}

/** An extension's answer to one request. */
public sealed interface ExtensionReply {
    /** Sent as the JSON-RPC result, unchanged: the extension sets `resultType`. */
    public class Result(public val result: JsonObject) : ExtensionReply {
        /** The result's `resultType`, or `null`. */
        public val resultType: String?
            get() = (result["resultType"] as? JsonPrimitive)?.takeIf { it.isString }?.content

        override fun toString(): String = "Result($result)"
    }

    /** Sent as a JSON-RPC error. */
    public class Error(
        public val code: Int,
        public val message: String,
        public val data: JsonElement? = null,
    ) : ExtensionReply {
        override fun toString(): String = "Error(code=$code, message=$message, data=$data)"
    }
}

/** One open `subscriptions/listen` stream, as an extension feeds it. */
public interface ListenStream {
    /**
     * Queues the notification [method] with [params] on the stream; the bridge tags it with the
     * subscription id. Never suspends. Returns `false` once the stream has ended. A stream whose client
     * has fallen too far behind ends rather than drop a notification: the client listens again and
     * re-reads what it follows.
     */
    public fun send(method: String, params: JsonObject): Boolean

    /** Runs [action] once when the stream ends, or at once if it already has. */
    public fun invokeOnClose(action: () -> Unit)
}

/** Starts a `tools/call` in a session that may outlive the request that brought it. */
public fun interface Detach {
    /**
     * Forwards the call and waits up to [window]. A call that ends within it, or whose handler asks the
     * client something within it, settles exactly as the bridge would answer it (a result, an error, or
     * an MRTR `input_required` result). Otherwise it keeps running, in a scope the bridge owns, and every
     * later question is held until [DetachedCall.answer] answers it, or until the SDK's request timeout
     * for it passes (60 s unless the handler passes `RequestOptions(timeout = ...)`) and the question is
     * dropped. A handler that throws `UrlElicitationRequiredException` after the window
     * fails the call with -32603. Once the bridge is closing, the window
     * no longer ends: the call settles within its request however long it runs.
     *
     * At most once per request.
     */
    public suspend fun start(window: Duration): DetachedStart
}

/** How [Detach.start] came back. */
public sealed interface DetachedStart {
    /** The call ended within the window, as [reply]. Nothing keeps running. */
    public class Settled(public val reply: ExtensionReply) : DetachedStart

    /** The call is still running. */
    public class Running(public val call: DetachedCall) : DetachedStart
}

/** A `tools/call` running past its request. */
public interface DetachedCall {
    /** Where the call is now. It ends in a [DetachedState.Ended] state and never leaves it. */
    public val state: StateFlow<DetachedState>

    /**
     * Answers the held question [key] with [result] (the result of the server's request). Returns
     * `false` when no such question is waiting, as once the call has ended.
     */
    public suspend fun answer(key: String, result: JsonObject): Boolean

    /** Cancels the handler. The state becomes [DetachedState.Cancelled] unless the call already ended. */
    public fun cancel()
}

/** The state of a [DetachedCall]. */
public sealed interface DetachedState {
    /**
     * The handler is running. [inputRequests] are its unanswered questions as 2026-07-28 input requests,
     * by key, in the order asked; keys stay unique for the call's lifetime. [statusMessage] is what its
     * latest progress notification said (its `message`, else "`progress` of `total`"), or `null` before
     * the first one.
     */
    public class Running(
        public val inputRequests: Map<String, JsonObject>,
        public val statusMessage: String?,
    ) : DetachedState {
        public constructor(inputRequests: Map<String, JsonObject>) : this(inputRequests, null)

        override fun toString(): String = "Running(inputRequests=${inputRequests.keys}, statusMessage=$statusMessage)"
    }

    /** A final state. */
    public sealed interface Ended : DetachedState

    /** The handler returned [result], the 2026-07-28 `tools/call` result without `resultType`. */
    public class Completed(public val result: JsonObject) : Ended {
        override fun toString(): String = "Completed($result)"
    }

    /** The call failed with the JSON-RPC [error] object (`code`, `message`, `data`). */
    public class Failed(public val error: JsonObject) : Ended {
        override fun toString(): String = "Failed($error)"
    }

    /** [DetachedCall.cancel] stopped it, or the bridge shut down. */
    public data object Cancelled : Ended
}
