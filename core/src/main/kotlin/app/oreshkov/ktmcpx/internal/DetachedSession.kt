package app.oreshkov.ktmcpx.internal

import app.oreshkov.ktmcpx.ModernErrorCodes
import app.oreshkov.ktmcpx.extension.DetachedCall
import app.oreshkov.ktmcpx.extension.DetachedState
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerSession
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCNotification
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCRequest
import io.modelcontextprotocol.kotlin.sdk.types.Method
import io.modelcontextprotocol.kotlin.sdk.types.RequestId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID
import kotlin.math.abs
import kotlin.time.Duration

/** How [DetachedSession.start] came back. */
internal sealed interface DetachedOutcome {
    /** The call settled within the window; nothing keeps running. */
    class Settled(val outcome: SyntheticOutcome, val initializeResult: JsonObject) : DetachedOutcome

    class Running(val call: DetachedCall) : DetachedOutcome
}

/**
 * A `tools/call` in an SDK session that may outlive the request that brought it.
 *
 * Until the creation window passes, it behaves like a [SyntheticSession]: notifications go to the
 * request's stream, and a question becomes an MRTR input request (the call settles, and the session
 * closes). After that the session runs on in [scope], which the bridge owns: notifications are dropped,
 * and a question is held, unanswered, until [DetachedCall.answer] answers it. Once the bridge is closing
 * ([stopDetaching]), the window no longer ends: the call stays a [SyntheticSession] to its end.
 *
 * Progress for the call's own token becomes [DetachedState.Running.statusMessage], before and after
 * detaching. A request without a `progressToken` is forwarded with one the bridge makes up, so a handler
 * that reports progress only when asked still does; that progress never reaches the request's stream,
 * which carries only the client's own token.
 */
internal class DetachedSession(
    private val server: Server,
    private val scope: CoroutineScope,
    private val clientCapabilities: JsonObject,
    private val clientInfo: JsonObject?,
    /** How long to wait for further questions after one, before settling `input_required`. */
    private val inputWindow: Duration,
    /** The bridge's decision on a server-to-client request, as for any modern request. */
    private val decide: (JsonObject) -> ServerRequestDecision,
    /** The request's stream; used only until the call detaches. */
    private val relay: suspend (JsonObject) -> Unit,
    /** The final state of a call that detached, from how it ended. */
    private val ended: (SyntheticOutcome) -> DetachedState.Ended,
    /** Called once the call has stopped running, however it ended. */
    private val onDone: (DetachedSession) -> Unit = {},
    /** Opens the call's SDK session; tests replace it to make the call fail at a chosen moment. */
    private val openSession: suspend (InMemoryServerTransport) -> ServerSession = { server.createSession(it) },
) : DetachedCall {
    private val forwardedId = RequestId("kt-mcpx-request-${UUID.randomUUID()}")
    private val transport = InMemoryServerTransport(
        ownRequestId = forwardedId,
        onNotification = ::onNotification,
        onServerRequest = ::onServerRequest,
    )
    private val abort = CompletableDeferred<JsonObject>()
    private val outcome = CompletableDeferred<SyntheticOutcome>()
    private val initialized = CompletableDeferred<JsonObject>()
    private val askedSignal = Channel<Unit>(Channel.CONFLATED)
    private val listChanged = Channel<Unit>(Channel.CONFLATED)
    private val mutableState = MutableStateFlow<DetachedState>(DetachedState.Running(emptyMap()))
    private lateinit var job: Job
    private lateinit var progressToken: JsonElement

    // Guarded by lock.
    private val lock = Any()
    private var detached = false
    private var noDetach = false
    private var statusMessage: String? = null
    private var ending: SyntheticOutcome? = null
    private val asked = LinkedHashMap<String, JsonObject>()
    private val held = LinkedHashMap<String, Held>()

    private class Held(val requestId: RequestId, val inputRequest: JsonObject)

    override val state: StateFlow<DetachedState> = mutableState.asStateFlow()

    /** Forwards [request] and waits up to [window] for it to settle; see [DetachedOutcome]. */
    suspend fun start(request: JsonObject, window: Duration): DetachedOutcome {
        val forwarded = withProgressToken(request)
        job = scope.launch { run(forwarded) }
        // Also covers a job that never ran because its scope was already cancelled.
        job.invokeOnCompletion { cause ->
            if (cause != null) {
                val stopped = IllegalStateException("The call stopped before it ended", cause)
                initialized.completeExceptionally(stopped)
                outcome.completeExceptionally(stopped)
                finish(DetachedState.Cancelled)
            }
            onDone(this)
        }
        try {
            return coroutineScope { settleOrDetach(window) }
        } catch (e: Throwable) {
            // The request ended (the client went away, a timeout) before the call detached.
            job.cancel()
            throw e
        }
    }

    private suspend fun CoroutineScope.settleOrDetach(window: Duration): DetachedOutcome {
        // Settles once a question has arrived and no other one followed within the input window.
        val questionsSettled = async {
            askedSignal.receive()
            do {
                val another = withTimeoutOrNull(inputWindow) { askedSignal.receive() }
            } while (another != null)
            SyntheticOutcome.InputRequired(synchronized(lock) { LinkedHashMap(asked) })
        }
        suspend fun settled(): SyntheticOutcome = select {
            outcome.onAwait { it }
            questionsSettled.onAwait { it }
        }
        var settled = withTimeoutOrNull(window) { settled() }
        if (settled == null) {
            var endedMeanwhile: SyntheticOutcome? = null
            val detaching = synchronized(lock) {
                if (asked.isEmpty() && !noDetach) {
                    detached = true
                    endedMeanwhile = ending
                }
                detached
            }
            if (detaching) {
                endedMeanwhile?.let { finish(ended(it)) }
            } else {
                settled = settled()
            }
        }
        questionsSettled.cancel()
        if (settled == null) return DetachedOutcome.Running(this@DetachedSession)
        if (settled is SyntheticOutcome.InputRequired) job.cancel()
        return DetachedOutcome.Settled(settled, initialized.await())
    }

    /** Opens the session, forwards the request, and records how it ended; closes the session however it ends. */
    private suspend fun run(request: JsonObject) {
        val registries = Registries(server)
        var capabilities: JsonObject? = null
        try {
            val session = openSession(transport)
            try {
                val initializeResult = transport.initializeSession(clientCapabilities, clientInfo ?: DETACHED_CLIENT_INFO)
                capabilities = initializeResult.obj("capabilities")
                initialized.complete(initializeResult)
                end(forward(session, request))
            } finally {
                withContext(NonCancellable) {
                    if (registries.changedWithNotice(server, capabilities)) awaitListChanged(listChanged)
                    session.close()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            initialized.completeExceptionally(e)
            outcome.completeExceptionally(e)
            fail(SyntheticOutcome.Aborted(errorObject(ModernErrorCodes.INTERNAL_ERROR, "Internal error: ${e.message ?: e::class.simpleName}")))
        }
    }

    /**
     * Records a failure as how the call ended, unless it had already ended (closing the session can
     * fail after the answer). Like [end], under [lock], so a call detaching at the same moment sees it.
     */
    private fun fail(failure: SyntheticOutcome) {
        val isDetached = synchronized(lock) {
            if (ending != null) return
            ending = failure
            detached
        }
        if (isDetached) finish(ended(failure))
    }

    private suspend fun forward(session: ServerSession, request: JsonObject): SyntheticOutcome = coroutineScope {
        val rpcRequest = request.with("id", McpIdJson.encode(forwardedId)).toRpcMessage() as JSONRPCRequest
        transport.keepCapabilityErrors(session, rpcRequest, clientCapabilities)
        val reply = async { transport.exchange(rpcRequest) }
        select {
            reply.onAwait { SyntheticOutcome.Answered(it.toJsonObject()) }
            abort.onAwait { SyntheticOutcome.Aborted(it) }
        }.also { reply.cancel() }
    }

    /** Records how the call ended; a call that already detached moves to its final state. */
    private fun end(result: SyntheticOutcome) {
        val isDetached = synchronized(lock) {
            ending = result
            detached
        }
        outcome.complete(result)
        if (isDetached) finish(ended(result))
    }

    /** Uses the request's `progressToken`, or adds one of the bridge's own; [progressToken] is the one forwarded. */
    private fun withProgressToken(request: JsonObject): JsonObject {
        val params = request.obj("params") ?: JsonObject(emptyMap())
        val meta = params.obj("_meta") ?: JsonObject(emptyMap())
        meta["progressToken"]?.let {
            progressToken = it
            return request
        }
        progressToken = JsonPrimitive("kt-mcpx-progress-${UUID.randomUUID()}")
        return request.with("params", params.with("_meta", meta.with("progressToken", progressToken)))
    }

    private suspend fun onNotification(notification: JSONRPCNotification) {
        when {
            notification.method == Method.Defined.NotificationsCancelled.value -> dropHeld(notification)
            notification.method == Method.Defined.NotificationsProgress.value -> onProgress(notification)
            notification.method.endsWith(LIST_CHANGED_SUFFIX) -> listChanged.trySend(Unit)
        }
        if (!isDetached()) relay(notification.toJsonObject())
    }

    /** Progress for the call's own token sets the status: its `message`, else "`progress` of `total`". */
    private fun onProgress(notification: JSONRPCNotification) {
        val params = notification.toJsonObject().obj("params") ?: return
        if (params["progressToken"] != progressToken) return
        val progress = (params["progress"] as? JsonPrimitive)?.let(::number)
        val total = (params["total"] as? JsonPrimitive)?.let(::number)
        val status = params.string("message")
            ?: progress?.let { if (total != null) "$it of $total" else it }
            ?: return
        synchronized(lock) {
            statusMessage = status
            publishHeld()
        }
    }

    private fun onServerRequest(request: JSONRPCRequest): JSONRPCMessage? =
        when (val decision = decide(request.toJsonObject())) {
            is ServerRequestDecision.Answer -> rpcResult(McpIdJson.encode(request.id), decision.result).toRpcMessage()
            is ServerRequestDecision.Refuse -> rpcError(McpIdJson.encode(request.id), decision.code, decision.message).toRpcMessage()
            is ServerRequestDecision.Abort -> {
                abort.complete(decision.error)
                null
            }
            is ServerRequestDecision.Ask -> {
                synchronized(lock) {
                    if (detached) {
                        held[decision.key] = Held(request.id, decision.inputRequest)
                        publishHeld()
                    } else {
                        asked[decision.key] = decision.inputRequest
                        askedSignal.trySend(Unit)
                    }
                }
                null
            }
        }

    override suspend fun answer(key: String, result: JsonObject): Boolean {
        val question = synchronized(lock) {
            // An ended call waits for nothing, even if it ended while a question was held.
            if (mutableState.value is DetachedState.Ended) return false
            held.remove(key)?.also { publishHeld() }
        } ?: return false
        transport.deliver(rpcResult(McpIdJson.encode(question.requestId), result).toRpcMessage())
        return true
    }

    override fun cancel() {
        finish(DetachedState.Cancelled)
        job.cancel()
    }

    /**
     * The bridge is closing: a call that already detached is cancelled, and one still in its window
     * never detaches, so it settles within its request however long it runs. Also before [start].
     */
    fun stopDetaching() {
        val wasDetached = synchronized(lock) {
            noDetach = true
            detached
        }
        if (wasDetached) cancel()
    }

    /** The SDK gave up on a question (its own request timeout), so it no longer waits for an answer. */
    private fun dropHeld(notification: JSONRPCNotification) {
        val requestId = notification.toJsonObject().obj("params")?.get("requestId") ?: return
        synchronized(lock) {
            if (held.values.removeIf { McpIdJson.encode(it.requestId) == requestId }) publishHeld()
        }
    }

    private fun isDetached(): Boolean = synchronized(lock) { detached }

    /** Publishes the held questions and the status. Called under [lock]. */
    private fun publishHeld() {
        if (mutableState.value is DetachedState.Ended) return
        mutableState.value = DetachedState.Running(held.mapValuesTo(LinkedHashMap()) { it.value.inputRequest }, statusMessage)
    }

    /** Moves to [end] unless the call already ended, and drops the held questions. */
    private fun finish(end: DetachedState.Ended) {
        synchronized(lock) {
            if (mutableState.value !is DetachedState.Ended) mutableState.value = end
            held.clear()
        }
    }

    private companion object {
        /** A progress number as people write it: `3`, not `3.0`; `null` when it is not a number. */
        fun number(value: JsonPrimitive): String? {
            if (value.isString) return null
            val double = value.content.toDoubleOrNull() ?: return null
            return if (double % 1.0 == 0.0 && abs(double) < 1e15) double.toLong().toString() else value.content
        }

        val DETACHED_CLIENT_INFO: JsonObject = buildJsonObject {
            put("name", "kt-mcpx-synthetic")
            put("version", "0")
        }
    }
}
