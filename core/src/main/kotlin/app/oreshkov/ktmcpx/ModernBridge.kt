package app.oreshkov.ktmcpx

import app.oreshkov.ktmcpx.extension.BridgeExtension
import app.oreshkov.ktmcpx.extension.Detach
import app.oreshkov.ktmcpx.extension.DetachedStart
import app.oreshkov.ktmcpx.extension.DetachedState
import app.oreshkov.ktmcpx.extension.ExtensionReply
import app.oreshkov.ktmcpx.extension.ExtensionRequest
import app.oreshkov.ktmcpx.internal.DISCOVER_METHOD
import app.oreshkov.ktmcpx.internal.DetachedOutcome
import app.oreshkov.ktmcpx.internal.DetachedSession
import app.oreshkov.ktmcpx.internal.ELICITATION_METHOD
import app.oreshkov.ktmcpx.internal.EMPTY_OBJECT
import app.oreshkov.ktmcpx.internal.FORWARDED_METHODS
import app.oreshkov.ktmcpx.internal.HTTP_SERVICE_UNAVAILABLE
import app.oreshkov.ktmcpx.internal.INPUT_REQUIRED_METHODS
import app.oreshkov.ktmcpx.internal.INPUT_RESPONSES
import app.oreshkov.ktmcpx.internal.InputKeys
import app.oreshkov.ktmcpx.internal.LISTEN_BUFFER
import app.oreshkov.ktmcpx.internal.LISTEN_METHOD
import app.oreshkov.ktmcpx.internal.LOG_LEVELS
import app.oreshkov.ktmcpx.internal.REQUEST_STATE
import app.oreshkov.ktmcpx.internal.RequestStateCodec
import app.oreshkov.ktmcpx.internal.RequiredCapability
import app.oreshkov.ktmcpx.internal.ServerRequestDecision
import app.oreshkov.ktmcpx.internal.SubscriptionFilter
import app.oreshkov.ktmcpx.internal.SubscriptionHub
import app.oreshkov.ktmcpx.internal.SyntheticOutcome
import app.oreshkov.ktmcpx.internal.acknowledgement
import app.oreshkov.ktmcpx.internal.listenResult
import app.oreshkov.ktmcpx.internal.SyntheticSession
import app.oreshkov.ktmcpx.internal.ValidRequest
import app.oreshkov.ktmcpx.internal.Validation
import app.oreshkov.ktmcpx.internal.capabilityFor
import app.oreshkov.ktmcpx.internal.discoverResult
import app.oreshkov.ktmcpx.internal.errorObject
import app.oreshkov.ktmcpx.internal.httpStatusFor
import app.oreshkov.ktmcpx.internal.inputRequestOf
import app.oreshkov.ktmcpx.internal.inputRequiredResult
import app.oreshkov.ktmcpx.internal.isUrlElicitationRequired
import app.oreshkov.ktmcpx.internal.missingCapabilityIn
import app.oreshkov.ktmcpx.internal.modernError
import app.oreshkov.ktmcpx.internal.modernResult
import app.oreshkov.ktmcpx.internal.obj
import app.oreshkov.ktmcpx.internal.rpcError
import app.oreshkov.ktmcpx.internal.rpcResult
import app.oreshkov.ktmcpx.internal.serverInfo
import app.oreshkov.ktmcpx.internal.string
import app.oreshkov.ktmcpx.internal.urlElicitationsIn
import app.oreshkov.ktmcpx.internal.validate
import app.oreshkov.ktmcpx.internal.with
import app.oreshkov.ktmcpx.internal.without
import io.modelcontextprotocol.kotlin.sdk.server.Server
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * Serves MCP 2026-07-28 requests with an SDK [Server] the adopter already has.
 *
 * `server/discover` is answered from the server's own `initialize` answer. Every other request runs
 * through a short-lived SDK session created for it and closed after it, so tools, resources, prompts and
 * per-session handlers work unchanged, and nothing outlives the request (unless an installed extension,
 * such as `kt-mcpx-tasks`, keeps a `tools/call` running). Legacy traffic never reaches the bridge.
 *
 * ```kotlin
 * val bridge = ModernBridge(server) {
 *     cache(CacheableMethod.ToolsList, ttl = 24.hours, scope = CacheScope.Private)
 * }
 * ```
 *
 * The bridge holds no per-client state and is safe to share between concurrent requests.
 */
public class ModernBridge(
    private val server: Server,
    configure: Config.() -> Unit = {},
) {
    private val config = Config().apply(configure)
    private val requestStates = RequestStateCodec(config.requestStateSecret, config.requestStateTtl.inWholeMilliseconds)
    private val subscriptions = SubscriptionHub(server)
    private val requestPermits = Semaphore(config.maxConcurrentRequests)
    private val listenPermits = Semaphore(config.maxListenStreams)
    private val extensions: List<BridgeExtension> = config.extensions.toList()
    private val extensionByMethod: Map<String, BridgeExtension> =
        extensions.flatMap { extension -> extension.methods.keys.map { it to extension } }.toMap()
    private val extensionNameFields: Map<String, String?> = extensions.fold(emptyMap()) { all, extension -> all + extension.methods }
    private val advertisedExtensions = JsonObject(extensions.associate { it.id to it.settings })

    /** Where calls that may outlive their request run (see [Detach]). */
    private val detachedScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineName("kt-mcpx-detached"))

    /** The calls running in [detachedScope], so that [close] can stop them. Guarded by itself, as is [closed]. */
    private val detachedCalls = mutableSetOf<DetachedSession>()
    private var closed = false

    /** Settings of a [ModernBridge]. */
    public class Config internal constructor() {
        internal val cachePolicies = mutableMapOf<CacheableMethod, CachePolicy>()
        internal val extensions = mutableListOf<BridgeExtension>()

        /**
         * Serves a 2026-07-28 extension, such as `ModernTasks` from `kt-mcpx-tasks`: it is advertised in
         * `server/discover`, its methods are let through, and it sees every `tools/call` first, in the
         * order installed.
         */
        public fun install(extension: BridgeExtension) {
            require(extension.id.isNotBlank()) { "An extension needs an id" }
            require(extensions.none { it.id == extension.id }) { "The extension ${extension.id} is already installed" }
            val taken = CORE_METHODS + extensions.flatMap { it.methods.keys }
            val clash = extension.methods.keys.firstOrNull { it in taken }
            require(clash == null) { "The extension ${extension.id} adds $clash, which is already served" }
            extensions += extension
        }

        /**
         * How long one request may run before the bridge gives up on it with -32603. Unlimited by
         * default: on HTTP the client ends a request by disconnecting, which cancels it.
         */
        public var requestTimeout: Duration = Duration.INFINITE

        /** The caching hint for [method]'s results. Unconfigured methods get [CachePolicy.DEFAULT]. */
        public fun cache(method: CacheableMethod, ttl: Duration, scope: CacheScope = CacheScope.Private) {
            cachePolicies[method] = CachePolicy(ttl, scope)
        }

        /**
         * How long the bridge waits for further questions after a handler asks the client something,
         * before it answers `input_required` (see [ModernInputRequests]). Questions asked concurrently
         * within this window share one result.
         */
        public var inputRequestWindow: Duration = 50.milliseconds
            set(value) {
                require(!value.isNegative() && value.isFinite()) { "The input request window must be finite and not negative: $value" }
                field = value
            }

        /** How long a client may take to retry with `inputResponses` before its `requestState` expires. */
        public var requestStateTtl: Duration = 30.minutes
            set(value) {
                require(value.isPositive() && value.isFinite()) { "The requestState TTL must be finite and positive: $value" }
                field = value
            }

        /**
         * How many modern requests may run at once, `subscriptions/listen` streams aside. One more is
         * answered at once with -32603 and HTTP 503 (with `Retry-After` on Ktor), before any SDK session
         * is opened. `server/discover` counts, since it opens one.
         */
        public var maxConcurrentRequests: Int = 1_000
            set(value) {
                require(value > 0) { "The concurrent request limit must be positive: $value" }
                field = value
            }

        /**
         * How many `subscriptions/listen` streams may be open at once. They have their own limit so that
         * long-lived streams never use up [maxConcurrentRequests]; one more is refused the same way.
         */
        public var maxListenStreams: Int = 100
            set(value) {
                require(value > 0) { "The listen stream limit must be positive: $value" }
                field = value
            }

        internal var requestStateSecret: ByteArray? = null

        /**
         * The HMAC-SHA256 key that signs `requestState`, at least 32 bytes. By default each bridge makes
         * a random one, so a retry must reach the same bridge instance. Set the same key on every
         * instance behind a load balancer.
         */
        public fun requestStateSecret(secret: ByteArray) {
            require(secret.size >= MIN_SECRET_BYTES) { "The requestState secret needs at least $MIN_SECRET_BYTES bytes, got ${secret.size}" }
            requestStateSecret = secret.copyOf()
        }

        private companion object {
            const val MIN_SECRET_BYTES = 32
            val CORE_METHODS: Set<String> = FORWARDED_METHODS + DISCOVER_METHOD + LISTEN_METHOD
        }

        internal fun cachePolicy(method: CacheableMethod): CachePolicy = cachePolicies[method] ?: CachePolicy.DEFAULT
    }

    /**
     * Handles one modern JSON-RPC message, given as the text the transport received.
     *
     * [headers] are the HTTP request's standard headers, or `null` on a transport without headers.
     * [caller] identifies who sent the request (an authenticated user, say), or is `null` when the
     * transport knows nothing about it. The bridge itself ignores it; installed extensions see it as
     * [ExtensionRequest.caller].
     * [onNotification] receives the notifications that belong on this request's response stream
     * (progress, and log messages at or above the request's `_meta` log level), in order, before this
     * function returns. It is never called after that.
     *
     * `subscriptions/listen` is long-lived: its acknowledgement and every notification it subscribed to
     * go to [onNotification], and the call returns only when [close] ends the stream. The transport ends
     * it early by cancelling the call (a client disconnect on HTTP, `notifications/cancelled` on stdio).
     */
    public suspend fun handle(
        message: String,
        headers: ModernHeaders?,
        caller: String? = null,
        onNotification: suspend (JsonObject) -> Unit = {},
    ): ModernReply = when (val validation = validate(message, headers, ::toolInputSchema, extensionNameFields)) {
        is Validation.Notification -> ModernReply.Accepted
        is Validation.Rejected -> response(validation.message)
        is Validation.Valid -> {
            val request = validation.request
            val listening = request.method == LISTEN_METHOD
            val permits = if (listening) listenPermits else requestPermits
            if (!permits.tryAcquire()) {
                overloaded(request)
            } else {
                try {
                    if (listening) listen(request, caller, onNotification) else serve(request, caller, onNotification)
                } finally {
                    permits.release()
                }
            }
        }
    }

    /** The 0.2 signature, kept for binary compatibility. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public suspend fun handle(
        message: String,
        headers: ModernHeaders?,
        onNotification: suspend (JsonObject) -> Unit = {},
    ): ModernReply = handle(message, headers, null, onNotification)

    /** -32603 with HTTP 503: the spec defines no overload code, and the SDK answers its own session limit so. */
    private fun overloaded(request: ValidRequest): ModernReply.Response = ModernReply.Response(
        rpcError(request.id, ModernErrorCodes.INTERNAL_ERROR, "Too many requests in flight"),
        HTTP_SERVICE_UNAVAILABLE,
    )

    /**
     * Ends every open `subscriptions/listen` stream with its final result, so each [handle] call serving
     * one returns, and refuses new ones the same way. Then stops the calls installed extensions kept
     * running past their requests, and closes the extensions. Call it before the server shuts down.
     * Other requests are not affected, and neither is a call still within an extension's window (see
     * [Detach]): it no longer detaches, and ends within its request, which with `kt-mcpx-tasks` answers
     * as without tasks, a `Required` tool's too. A call whose window passes just as closing begins may
     * still detach; closing cancels it, and with `kt-mcpx-tasks` its request gets -32603. `close()` does
     * not wait for the calls that end within their requests.
     *
     * Closing is for good, and closing again does nothing (it returns at once, even while the first
     * close is still running). Every step runs even if one fails, such as an extension whose `close()`
     * throws; `close()` then throws the first failure, with the others added as suppressed. A closed
     * bridge ends every new listen stream at once with its final result, and an extension that keeps
     * calls running can no longer start one:
     * with `kt-mcpx-tasks`, an `Optional` tool answers as usual, within its request, a `Required` one gets
     * -32603 without running, and the tasks the bridge held are gone. To serve tasks again, create a new
     * bridge.
     */
    public suspend fun close() {
        val running = synchronized(detachedCalls) {
            if (closed) return
            closed = true
            detachedCalls.toList()
        }
        // Each step runs even if one before it failed, since closing again does nothing. The first failure
        // is thrown (a cancel before any other), with the rest suppressed.
        val failures = buildList {
            runCatching { subscriptions.close() }.exceptionOrNull()?.let(::add)
            // First, so that no call detaches while the extensions close.
            running.forEach { call -> runCatching { call.stopDetaching() }.exceptionOrNull()?.let(::add) }
            extensions.forEach { extension -> runCatching { extension.close() }.exceptionOrNull()?.let(::add) }
        }
        val first = failures.firstOrNull { it is CancellationException } ?: failures.firstOrNull() ?: return
        failures.filter { it !== first }.forEach(first::addSuppressed)
        throw first
    }

    /**
     * `subscriptions/listen`: the acknowledgement first, then every notification the filter lets through,
     * until the client goes away (the call is cancelled) or [close] ends the stream with its result.
     * Installed extensions add the filter fields they own, and may refuse the request. A stream whose
     * client falls [LISTEN_BUFFER] notifications behind ends with its result too. Any failure but a
     * cancel answers -32603, as in [serve].
     */
    private suspend fun listen(request: ValidRequest, caller: String?, onNotification: suspend (JsonObject) -> Unit): ModernReply {
        val notifications = request.params["notifications"] as JsonObject
        val requested = checkNotNull(SubscriptionFilter.parse(notifications)) { "validated" }
        return try {
            val listeners = extensions.filter { extension -> extension.listenFilters.any { it in notifications } }
            stream(request, caller, requested, listeners, onNotification)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            response(rpcError(request.id, ModernErrorCodes.INTERNAL_ERROR, "Internal error: ${e.message ?: e::class.simpleName}"))
        }
    }

    private suspend fun stream(
        request: ValidRequest,
        caller: String?,
        requested: SubscriptionFilter,
        listeners: List<BridgeExtension>,
        onNotification: suspend (JsonObject) -> Unit,
    ): ModernReply =
        subscriptions.listen(requested, request.id) opened@{ stream ->
            var honored = stream.filter.toJson()
            for (extension in listeners) {
                when (val reply = extension.listen(extensionRequest(request, caller), stream)) {
                    is ExtensionReply.Error -> return@opened response(rpcError(request.id, reply.code, reply.message, reply.data))
                    is ExtensionReply.Result -> honored = JsonObject(honored + reply.result.filterKeys { it in extension.listenFilters })
                }
            }
            onNotification(acknowledgement(honored, request.id))
            for (event in stream.events) onNotification(event)
            response(rpcResult(request.id, listenResult(request.id, stream.serverInfo)))
        } ?: response(rpcResult(request.id, listenResult(request.id, null)))

    /** The parts of a registered tool's input schema that can carry `x-mcp-header` annotations. */
    private fun toolInputSchema(name: String): JsonObject? {
        val schema = server.tools[name]?.tool?.inputSchema ?: return null
        return buildJsonObject {
            schema.properties?.let { put("properties", it) }
            schema.defs?.let { put("\$defs", it) }
        }
    }

    private suspend fun serve(request: ValidRequest, caller: String?, onNotification: suspend (JsonObject) -> Unit): ModernReply {
        val round = when (val known = knownAnswers(request)) {
            is RequestStateCodec.Opened.Rejected -> return response(rpcError(request.id, ModernErrorCodes.INVALID_PARAMS, known.message))
            is RequestStateCodec.Opened.Ok -> InputRound(known.answers)
        }
        val open = AtomicBoolean(true)
        val relay: suspend (JsonObject) -> Unit = { notification ->
            if (open.get() && belongsOnStream(notification, request)) onNotification(notification)
        }
        return try {
            withTimeout(config.requestTimeout) {
                served(request, extensionReply(request, caller, round, relay)) ?: forward(request, round, relay)
            }
        } catch (e: TimeoutCancellationException) {
            response(rpcError(request.id, ModernErrorCodes.INTERNAL_ERROR, "The request did not finish within ${config.requestTimeout}"))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            response(rpcError(request.id, ModernErrorCodes.INTERNAL_ERROR, "Internal error: ${e.message ?: e::class.simpleName}"))
        } finally {
            open.set(false)
        }
    }

    /** Runs [request] through a short-lived SDK session; `server/discover` is answered from its `initialize`. */
    private suspend fun forward(request: ValidRequest, round: InputRound, relay: suspend (JsonObject) -> Unit): ModernReply {
        val session = SyntheticSession(server, request.meta.clientCapabilities, request.meta.clientInfo, config.inputRequestWindow)
        return session.run(relay, { serverRequest -> decide(serverRequest, request, round) }) { initializeResult, forward ->
            if (request.method == DISCOVER_METHOD) {
                val result = discoverResult(initializeResult, config.cachePolicy(CacheableMethod.ServerDiscover), advertisedExtensions)
                response(rpcResult(request.id, result))
            } else {
                response(answer(request, forward(forwardedRequest(request)), serverInfo(initializeResult), round))
            }
        }
    }

    /**
     * What an installed extension answers: a request for one of its methods, or a `tools/call` it takes
     * over. `null` when none does.
     */
    private suspend fun extensionReply(
        request: ValidRequest,
        caller: String?,
        round: InputRound,
        relay: suspend (JsonObject) -> Unit,
    ): ExtensionReply? {
        extensionByMethod[request.method]?.let { return it.handle(extensionRequest(request, caller)) }
        if (request.method != "tools/call" || extensions.isEmpty()) return null
        val tool = request.params.string("name")?.let { server.tools[it]?.tool }
        val detach = DetachOnce(request, round, relay)
        for (extension in extensions) {
            val reply = extension.toolCall(extensionRequest(request, caller), tool, detach)
            if (reply != null) return reply
            check(!detach.started) { "The extension ${extension.id} started the call but returned no reply" }
        }
        return null
    }

    private fun extensionRequest(request: ValidRequest, caller: String?) =
        ExtensionRequest(request.method, request.params.without("_meta"), request.meta.clientCapabilities, caller)

    private fun served(request: ValidRequest, reply: ExtensionReply?): ModernReply? = when (reply) {
        null -> null
        is ExtensionReply.Result -> response(rpcResult(request.id, reply.result))
        is ExtensionReply.Error -> response(rpcError(request.id, reply.code, reply.message, reply.data))
    }

    /** [Detach] for one `tools/call`: a [DetachedSession] in [detachedScope], which never detaches once the bridge is closed. */
    private inner class DetachOnce(
        private val request: ValidRequest,
        private val round: InputRound,
        private val relay: suspend (JsonObject) -> Unit,
    ) : Detach {
        private val once = AtomicBoolean(false)
        val started: Boolean get() = once.get()

        override suspend fun start(window: Duration): DetachedStart {
            check(once.compareAndSet(false, true)) { "Detach.start runs at most once per request" }
            val session = DetachedSession(
                server = server,
                scope = detachedScope,
                clientCapabilities = request.meta.clientCapabilities,
                clientInfo = request.meta.clientInfo,
                inputWindow = config.inputRequestWindow,
                decide = { serverRequest -> decide(serverRequest, request, round) },
                relay = relay,
                ended = { ended(it, request) },
                onDone = { done -> synchronized(detachedCalls) { detachedCalls -= done } },
            )
            val bridgeOpen = synchronized(detachedCalls) { !closed && detachedCalls.add(session) }
            if (!bridgeOpen) session.stopDetaching()
            return when (val outcome = session.start(forwardedRequest(request), window)) {
                is DetachedOutcome.Running -> DetachedStart.Running(outcome.call)
                is DetachedOutcome.Settled -> {
                    val message = answer(request, outcome.outcome, serverInfo(outcome.initializeResult), round)
                    DetachedStart.Settled(extensionReplyOf(message))
                }
            }
        }
    }

    /** A JSON-RPC response or error as an [ExtensionReply]. */
    private fun extensionReplyOf(message: JsonObject): ExtensionReply {
        val error = message.obj("error") ?: return ExtensionReply.Result(message.obj("result") ?: EMPTY_OBJECT)
        return ExtensionReply.Error(
            code = (error["code"] as? JsonPrimitive)?.intOrNull ?: ModernErrorCodes.INTERNAL_ERROR,
            message = error.string("message").orEmpty(),
            data = error["data"],
        )
    }

    /**
     * How a detached call ended, from the session's answer: errors as their 2026-07-28 codes, an SDK
     * missing-capability result as -32021. Questions are held after detaching, so it never ends needing input.
     * A `UrlElicitationRequiredException` can't become one: the request that could carry it has been answered.
     */
    private fun ended(outcome: SyntheticOutcome, request: ValidRequest): DetachedState.Ended = when (outcome) {
        is SyntheticOutcome.Aborted -> DetachedState.Failed(outcome.error)
        is SyntheticOutcome.InputRequired -> DetachedState.Failed(errorObject(ModernErrorCodes.INTERNAL_ERROR, "The call ended waiting for input"))
        is SyntheticOutcome.Answered -> {
            val message = outcome.message
            val missing = missingCapabilityIn(message, request.meta.clientCapabilities)
            val error = message.obj("error")
            when {
                missing != null -> DetachedState.Failed(missing.error())
                error != null && isUrlElicitationRequired(error) -> DetachedState.Failed(
                    errorObject(
                        ModernErrorCodes.INTERNAL_ERROR,
                        "The handler threw UrlElicitationRequiredException after the call outlived its request; " +
                            "it can ask for a URL elicitation with createElicitation instead",
                    ),
                )
                error != null -> DetachedState.Failed(modernError(error))
                else -> DetachedState.Completed(message.obj("result") ?: EMPTY_OBJECT)
            }
        }
    }

    /**
     * The answers an MRTR retry brings: those sealed in its `requestState` from earlier rounds, then its
     * `inputResponses`. Keys no question asks for are ignored later, as SEP-2322 recommends.
     */
    private fun knownAnswers(request: ValidRequest): RequestStateCodec.Opened {
        val sealed = when (val state = request.requestState) {
            null -> emptyMap()
            else -> when (val opened = requestStates.open(state, request.method, request.params)) {
                is RequestStateCodec.Opened.Rejected -> return opened
                is RequestStateCodec.Opened.Ok -> opened.answers
            }
        }
        return RequestStateCodec.Opened.Ok(sealed + request.inputResponses)
    }

    /**
     * The request as the SDK session sees it: `_meta` without the modern keys, no MRTR fields, and no
     * legacy `task` hint (2026-07-28 removed it; an adopter's legacy task handler would answer it with a
     * legacy task). The session forwards it under its own id; the client's id is restored in the answer.
     */
    private fun forwardedRequest(request: ValidRequest): JsonObject {
        val plain = request.params.without(INPUT_RESPONSES, REQUEST_STATE, LEGACY_TASK_PARAM)
        val params = if (request.meta.passThrough.isEmpty()) {
            plain.without("_meta")
        } else {
            plain.with("_meta", request.meta.passThrough)
        }
        return buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", request.id)
            put("method", request.method)
            put("params", params)
        }
    }

    private fun answer(request: ValidRequest, outcome: SyntheticOutcome, serverInfo: JsonObject?, round: InputRound): JsonObject =
        when (outcome) {
            is SyntheticOutcome.Aborted -> errorResponse(request, outcome.error)
            is SyntheticOutcome.InputRequired -> inputRequired(request, outcome.inputRequests, serverInfo, round)
            is SyntheticOutcome.Answered -> {
                val message = outcome.message
                val missing = missingCapabilityIn(message, request.meta.clientCapabilities)
                val error = message.obj("error")
                val urlElicitations = error?.let(::urlElicitationsIn)?.takeIf { request.method in INPUT_REQUIRED_METHODS }
                when {
                    missing != null -> errorResponse(request, missing.error())
                    urlElicitations != null -> urlElicitationRequired(request, urlElicitations, serverInfo, round)
                    error != null -> errorResponse(request, modernError(error))
                    else -> {
                        val cache = CacheableMethod.of(request.method)?.let(config::cachePolicy)
                            // SEP-2549: the result of an MRTR retry must not be cached.
                            ?.let { if (request.isRetry) CachePolicy(Duration.ZERO, it.scope) else it }
                        rpcResult(request.id, modernResult(request.method, message.obj("result") ?: EMPTY_OBJECT, serverInfo, cache))
                    }
                }
            }
        }

    /** `resultType: "input_required"`, with the answers used so far sealed in `requestState`. */
    private fun inputRequired(
        request: ValidRequest,
        inputRequests: Map<String, JsonObject>,
        serverInfo: JsonObject?,
        round: InputRound,
    ): JsonObject = rpcResult(
        request.id,
        inputRequiredResult(inputRequests, requestStates.seal(request.method, request.params, round.used()), serverInfo),
    )

    /**
     * The SDK's -32042 (a handler threw `UrlElicitationRequiredException`), which 2026-07-28 retired: its
     * URL elicitations become input requests. The handler decides on the retry whether it still needs them.
     */
    private fun urlElicitationRequired(
        request: ValidRequest,
        elicitations: List<JsonObject>,
        serverInfo: JsonObject?,
        round: InputRound,
    ): JsonObject {
        if (RequiredCapability.ELICITATION_URL.isMissingFrom(request.meta.clientCapabilities)) {
            return errorResponse(request, RequiredCapability.ELICITATION_URL.error())
        }
        val inputRequests = elicitations.associate { params ->
            round.keys.keyFor(buildJsonObject {
                put("method", ELICITATION_METHOD)
                put("params", params)
            }) to inputRequestOf(ELICITATION_METHOD, params)
        }
        return inputRequired(request, inputRequests, serverInfo, round)
    }

    private fun errorResponse(request: ValidRequest, error: JsonObject): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", request.id)
        put("error", error)
    }

    /**
     * What a request from the server gets while a modern request runs: `ping` is answered here; a
     * question for a capability the client lacks ends the call with -32021; on the MRTR methods a
     * question is answered from the retry's answers, or else becomes an input request; elsewhere it is
     * refused, since only `tools/call`, `prompts/get` and `resources/read` may answer `input_required`.
     */
    private fun decide(serverRequest: JsonObject, request: ValidRequest, round: InputRound): ServerRequestDecision {
        val method = serverRequest.string("method")
        if (method == "ping") return ServerRequestDecision.Answer(EMPTY_OBJECT)
        val capability = capabilityFor(serverRequest) ?: return ServerRequestDecision.Refuse(
            ModernErrorCodes.METHOD_NOT_FOUND,
            "$method is not available to a 2026-07-28 client",
        )
        capability.missingFrom(request.meta.clientCapabilities)?.let { return ServerRequestDecision.Abort(it.error()) }
        if (request.method !in INPUT_REQUIRED_METHODS) {
            return ServerRequestDecision.Refuse(
                ModernErrorCodes.METHOD_NOT_FOUND,
                "$method cannot reach a 2026-07-28 client during ${request.method}; only tools/call, prompts/get and resources/read may ask for input",
            )
        }
        val key = round.keys.keyFor(serverRequest)
        val answer = round.answer(key) ?: return ServerRequestDecision.Ask(
            key,
            inputRequestOf(method.orEmpty(), serverRequest.obj("params") ?: EMPTY_OBJECT),
        )
        return ServerRequestDecision.Answer(answer)
    }

    /** One MRTR round: the answers a retry brings, the keys of this run's questions, and the answers used. */
    private class InputRound(private val answers: Map<String, JsonObject>) {
        val keys = InputKeys()
        private val used = ConcurrentHashMap<String, JsonObject>()

        fun answer(key: String): JsonObject? = answers[key]?.also { used[key] = it }

        /** The answers this run consumed, in a stable order; only these travel on in `requestState`. */
        fun used(): Map<String, JsonObject> = used.toSortedMap()
    }

    /**
     * Only progress for this request's token, and log messages the request asked for, go on its stream.
     * Everything else (list_changed and resources/updated broadcasts that reach every SDK session) is
     * dropped here; `subscriptions/listen` carries those.
     */
    private fun belongsOnStream(notification: JsonObject, request: ValidRequest): Boolean {
        val params = notification.obj("params") ?: EMPTY_OBJECT
        return when (notification.string("method")) {
            "notifications/progress" -> {
                val token = request.meta.passThrough["progressToken"]
                token != null && params["progressToken"] == token
            }
            "notifications/message" -> {
                val threshold = request.meta.logLevel ?: return false
                LOG_LEVELS.indexOf(params.string("level")) >= LOG_LEVELS.indexOf(threshold)
            }
            else -> false
        }
    }

    private fun response(message: JsonObject): ModernReply.Response {
        val code = (message.obj("error")?.get("code") as? JsonPrimitive)?.intOrNull
        return ModernReply.Response(message, httpStatusFor(code))
    }
}

/** The 2025-11-25 `tools/call` hint asking for a task, which 2026-07-28 removed. */
private const val LEGACY_TASK_PARAM = "task"
