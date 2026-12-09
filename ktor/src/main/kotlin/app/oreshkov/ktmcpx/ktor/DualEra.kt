package app.oreshkov.ktmcpx.ktor

import app.oreshkov.ktmcpx.ModernBridge
import app.oreshkov.ktmcpx.ModernErrorCodes
import app.oreshkov.ktmcpx.ModernHeaderNames
import app.oreshkov.ktmcpx.ModernHeaders
import app.oreshkov.ktmcpx.ModernProtocol
import app.oreshkov.ktmcpx.ModernReply
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.request.contentLength
import io.ktor.server.request.header
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.RouteSelector
import io.ktor.server.routing.RouteSelectorEvaluation
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.RoutingResolveContext
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readBuffer
import io.ktor.utils.io.writeStringUtf8
import io.modelcontextprotocol.kotlin.sdk.types.Method
import io.modelcontextprotocol.kotlin.sdk.types.SUPPORTED_PROTOCOL_VERSIONS
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.io.readByteArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** The request body limit of [dualEra], the same as the SDK's routes use. */
public const val DEFAULT_MAX_REQUEST_BODY_SIZE: Long = 4L * 1024 * 1024

/**
 * Serves MCP 2026-07-28 POSTs on [path] through the [ModernBridge] that [bridge] returns.
 *
 * Only a modern POST matches (see [ModernRequestSelector]), so every other request on [path] (legacy
 * POSTs, `initialize`, GET streams, DELETE) still reaches the SDK route registered there, in either
 * registration order. The match reads headers only, never the body.
 *
 * A body over [maxRequestBodySize] bytes, which must be positive, gets 413. Bodies are read into memory,
 * so a larger limit counts as just under 2 GiB (`Int.MAX_VALUE - 8` bytes), and a body over that gets
 * 413 too.
 *
 * Host and Origin checks: an SDK route on the same [path] installs its `DnsRebindingProtection` on the
 * shared `route(path)` node, which covers this route too. For a path with no SDK route, install
 * `DnsRebindingProtection` on `route(path)` yourself.
 *
 * The answer is JSON, unless the client accepts `text/event-stream` and either a notification for the
 * request (progress, a log message) arrives before the result or the result takes longer than
 * [keepAlive]: then the response switches to an SSE stream that ends with the result.
 * `subscriptions/listen` is always an SSE stream, open until the client disconnects or
 * [ModernBridge.close] ends it; a client that does not accept SSE gets 406 for it.
 *
 * An SSE stream that has sent nothing for [keepAlive] gets a `: keep-alive` comment line, so a listen
 * stream that stays quiet, or a long call, is not cut by a client or proxy idle timeout (Node's fetch
 * gives up after 5 minutes, many proxies after 60 seconds). Clients ignore comment lines.
 * [Duration.INFINITE] turns this off, and with it the switch to SSE for a slow result. A listen stream
 * still gets one at least every 30 seconds, whatever [keepAlive] is: a quiet stream sees that its client
 * has gone only when a write fails, and until then it holds one of the bridge's
 * [ModernBridge.Config.maxListenStreams].
 *
 * A client that stops reading holds up only its own stream, and only a bounded backlog stays in memory.
 * A listen stream that falls too far behind ends with its result, and the client listens again. Other
 * requests drop their oldest progress and log notifications instead, keeping the result.
 *
 * [caller] names who sent the request, for example `{ call.principal<UserIdPrincipal>()?.name }`
 * under Ktor authentication, and reaches the bridge as [ModernBridge.handle]'s `caller`, for installed
 * extensions to use: the Tasks extension binds each task to it. Without it, every request has a `null`
 * caller.
 */
public fun Route.dualEra(
    path: String,
    maxRequestBodySize: Long = DEFAULT_MAX_REQUEST_BODY_SIZE,
    keepAlive: Duration = DEFAULT_KEEP_ALIVE,
    caller: suspend RoutingContext.() -> String? = { null },
    bridge: suspend RoutingContext.() -> ModernBridge,
): Route {
    require(maxRequestBodySize > 0) { "maxRequestBodySize must be positive, got $maxRequestBodySize" }
    require(keepAlive.isPositive()) { "keepAlive must be positive, got $keepAlive" }
    return dualEraRoute(path, maxRequestBodySize, keepAlive, listenKeepAlive(keepAlive), caller, bridge)
}

/** [Route.dualEra] with the listen streams' keep-alive period given apart, so tests can shorten it. */
internal fun Route.dualEraRoute(
    path: String,
    maxRequestBodySize: Long,
    keepAlive: Duration,
    listenKeepAlive: Duration,
    caller: suspend RoutingContext.() -> String?,
    bridge: suspend RoutingContext.() -> ModernBridge,
): Route = route(path) {
    createChild(ModernRequestSelector).post {
        serveModern(bridge(), maxRequestBodySize, keepAlive, listenKeepAlive, caller())
    }
}

/** The longest a listen stream goes without a write, so that a client that has gone is noticed. */
internal val MAX_LISTEN_KEEP_ALIVE: Duration = 30.seconds

/** The keep-alive period of a listen stream on a route whose [keepAlive] is given. */
internal fun listenKeepAlive(keepAlive: Duration): Duration = minOf(keepAlive, MAX_LISTEN_KEEP_ALIVE)

/**
 * How many notifications a response holds that the client has not read yet. A listen stream's sender
 * waits when it is full, so the bridge's own bounded buffer fills and ends the stream; any other request
 * drops its oldest notification.
 */
private const val RESPONSE_BUFFER = 64

/** [Route.dualEra] at the application's routing root. */
public fun Application.dualEra(
    path: String = "/mcp",
    maxRequestBodySize: Long = DEFAULT_MAX_REQUEST_BODY_SIZE,
    keepAlive: Duration = DEFAULT_KEEP_ALIVE,
    caller: suspend RoutingContext.() -> String? = { null },
    bridge: suspend RoutingContext.() -> ModernBridge,
) {
    routing { dualEra(path, maxRequestBodySize, keepAlive, caller, bridge) }
}

/** The 0.2 signature, kept for binary compatibility. */
@Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
public fun Route.dualEra(
    path: String,
    maxRequestBodySize: Long = DEFAULT_MAX_REQUEST_BODY_SIZE,
    bridge: suspend RoutingContext.() -> ModernBridge,
): Route = dualEra(path, maxRequestBodySize, DEFAULT_KEEP_ALIVE, { null }, bridge)

/** The 0.2 signature, kept for binary compatibility. */
@Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
public fun Application.dualEra(
    path: String = "/mcp",
    maxRequestBodySize: Long = DEFAULT_MAX_REQUEST_BODY_SIZE,
    bridge: suspend RoutingContext.() -> ModernBridge,
) {
    dualEra(path, maxRequestBodySize, DEFAULT_KEEP_ALIVE, { null }, bridge)
}

/** The keep-alive period of [dualEra]'s SSE streams, the same as Ktor's SSE heartbeat default. */
public val DEFAULT_KEEP_ALIVE: Duration = 30.seconds

/**
 * Matches a modern request from headers alone, first rule that applies:
 *
 * 1. `MCP-Protocol-Version` names a legacy revision the SDK serves: legacy.
 * 2. `MCP-Protocol-Version` names a revision kt-mcpx serves: modern, even without `Mcp-Method`, so the
 *    bridge answers -32020 instead of the SDK's "not initialized".
 * 3. `Mcp-Session-Id` is present: legacy (sessions do not exist in 2026-07-28).
 * 4. `Mcp-Method: initialize`: legacy. A legacy handshake carries no version header yet, and some
 *    clients send `Mcp-Method` on every POST.
 * 5. `Mcp-Method` is present with a version header kt-mcpx does not know: modern, so the bridge answers
 *    -32022.
 * 6. Otherwise legacy. That includes `Mcp-Method` without any version header: a 2026-07-28 client always
 *    sends the header, while the Kotlin SDK 0.16.0 client sends `Mcp-Method` on every POST but never the
 *    version, and has no session id on a stateless route.
 *
 * A constant-quality match, so the route under it outranks a sibling `post {}` (method selectors are
 * transparent). It never reads the body.
 */
internal object ModernRequestSelector : RouteSelector() {
    override suspend fun evaluate(context: RoutingResolveContext, segmentIndex: Int): RouteSelectorEvaluation =
        if (isModern(context.call.request.headers)) RouteSelectorEvaluation.Constant else RouteSelectorEvaluation.FailedParameter

    fun isModern(headers: Headers): Boolean {
        val version = headers[ModernHeaderNames.PROTOCOL_VERSION]
        val method = headers[ModernHeaderNames.METHOD]
        return when {
            version in SUPPORTED_PROTOCOL_VERSIONS -> false
            version in ModernProtocol.SUPPORTED_VERSIONS -> true
            MCP_SESSION_ID_HEADER in headers -> false
            method == Method.Defined.Initialize.value -> false
            else -> method != null && version != null
        }
    }

    override fun toString(): String = "(modern MCP request)"

    private const val MCP_SESSION_ID_HEADER = "Mcp-Session-Id"
}

private suspend fun RoutingContext.serveModern(
    bridge: ModernBridge,
    maxRequestBodySize: Long,
    keepAlive: Duration,
    listenKeepAlive: Duration,
    caller: String?,
) {
    val limit = maxRequestBodySize.coerceAtMost(MAX_BODY_SIZE)
    val body = readBody(limit) ?: run {
        call.respondText(
            tooLarge(limit).toString(),
            ContentType.Application.Json,
            HttpStatusCode.PayloadTooLarge,
        )
        return
    }
    val headers = ModernHeaders(
        method = call.request.header(ModernHeaderNames.METHOD),
        name = call.request.header(ModernHeaderNames.NAME),
        protocolVersion = call.request.header(ModernHeaderNames.PROTOCOL_VERSION),
        params = paramHeaders(call.request.headers),
    )
    // The bridge rejects a body whose method differs from the header, so the header tells a listen.
    val listening = headers.method == LISTEN_METHOD
    if (!acceptsEventStream()) {
        if (listening) {
            // A listen stream only ever answers on SSE; without it the request would never end.
            call.respondText(notAcceptable().toString(), ContentType.Application.Json, HttpStatusCode.NotAcceptable)
            return
        }
        respond(bridge.handle(body, headers, caller))
        return
    }
    val heartbeat = if (listening) listenKeepAlive else keepAlive
    coroutineScope {
        // Notifications arrive before handle() returns; closing after it ends the stream loop.
        val events = if (listening) Channel<JsonObject>(RESPONSE_BUFFER) else Channel(RESPONSE_BUFFER, BufferOverflow.DROP_OLDEST)
        val reply = async {
            try {
                // A listen's sender waits for the client here; it is this call's own coroutine, so
                // a disconnect cancels it. Another request's never waits: a call that ran on past its
                // request (a task) must not hang on a response nobody reads.
                bridge.handle(body, headers, caller) { if (listening) events.send(it) else events.trySend(it) }
            } finally {
                events.close()
            }
        }
        val first = events.next(heartbeat)
        if (first == Next.Done) {
            respond(reply.await())
            return@coroutineScope
        }
        call.response.header(HttpHeaders.CacheControl, "no-cache")
        call.response.header("X-Accel-Buffering", "no")
        call.respondBytesWriter(ContentType.Text.EventStream, HttpStatusCode.OK) {
            // This block is the stream's only writer, so keep-alives never interleave with an event.
            var next = first
            while (next != Next.Done) {
                when (next) {
                    is Next.Event -> writeEvent(next.message)
                    Next.Idle -> writeKeepAlive()
                    Next.Done -> Unit
                }
                next = events.next(heartbeat)
            }
            when (val answer = reply.await()) {
                is ModernReply.Response -> writeEvent(answer.message)
                ModernReply.Accepted -> Unit
            }
        }
    }
}

/** What a response stream does next: send an event, send a keep-alive, or end. */
private sealed interface Next {
    class Event(val message: JsonObject) : Next

    data object Idle : Next

    data object Done : Next
}

/**
 * The next event, [Next.Idle] when none arrives within [keepAlive], or [Next.Done] once the channel is
 * closed and empty. A `select` timeout, unlike `withTimeoutOrNull` around a receive, never drops an
 * event that arrives just as the timeout fires.
 */
@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun ReceiveChannel<JsonObject>.next(keepAlive: Duration): Next {
    if (keepAlive.isInfinite()) return receiveCatching().getOrNull()?.let(Next::Event) ?: Next.Done
    return select {
        onReceiveCatching { result -> result.getOrNull()?.let(Next::Event) ?: Next.Done }
        onTimeout(keepAlive) { Next.Idle }
    }
}

private suspend fun RoutingContext.respond(reply: ModernReply) {
    when (reply) {
        is ModernReply.Response -> {
            // The bridge answers 503 only when it is at its concurrency limit, which clears quickly.
            if (reply.httpStatus == HttpStatusCode.ServiceUnavailable.value) call.response.header(HttpHeaders.RetryAfter, "1")
            call.respondText(reply.message.toString(), ContentType.Application.Json, HttpStatusCode.fromValue(reply.httpStatus))
        }
        ModernReply.Accepted -> call.respond(HttpStatusCode.Accepted)
    }
}

private suspend fun ByteWriteChannel.writeEvent(message: JsonObject) {
    writeStringUtf8("event: message\ndata: $message\n\n")
    flush()
}

private suspend fun ByteWriteChannel.writeKeepAlive() {
    writeStringUtf8(": keep-alive\n\n")
    flush()
}

private fun RoutingContext.acceptsEventStream(): Boolean =
    call.request.header(HttpHeaders.Accept)?.split(',')?.any { it.substringBefore(';').trim() == "text/event-stream" } == true

/** The `Mcp-Param-*` headers by the name after the prefix, each with its field lines joined. */
private fun paramHeaders(headers: Headers): Map<String, String> = buildMap {
    for (name in headers.names()) {
        if (name.length > ModernHeaderNames.PARAM_PREFIX.length && name.startsWith(ModernHeaderNames.PARAM_PREFIX, ignoreCase = true)) {
            put(name.substring(ModernHeaderNames.PARAM_PREFIX.length), headers.getAll(name).orEmpty().joinToString(", "))
        }
    }
}

/**
 * The largest body [dualEra] reads, whatever its limit: the body is read into one `ByteArray`, and a JVM
 * array can't be much longer (the JDK's own soft maximum, `ArraysSupport.SOFT_MAX_ARRAY_LENGTH`).
 */
private const val MAX_BODY_SIZE: Long = Int.MAX_VALUE - 8L

/** The body as UTF-8 text, or `null` when it is larger than [limit], which is at most [MAX_BODY_SIZE]. */
private suspend fun RoutingContext.readBody(limit: Long): String? {
    val declared = call.request.contentLength()
    if (declared != null && declared > limit) return null
    // One byte past the limit tells a body over it; with the limit capped, that still fits an Int, which
    // is all Ktor 3.5 (what the SDK brings) reads at once.
    val bytes = call.receiveChannel().readBuffer((limit + 1).toInt()).readByteArray()
    return if (bytes.size > limit) null else bytes.decodeToString()
}

private const val LISTEN_METHOD = "subscriptions/listen"

private fun tooLarge(limit: Long): JsonObject = invalidRequest("Invalid request: the body exceeds $limit bytes")

private fun notAcceptable(): JsonObject =
    invalidRequest("Invalid request: $LISTEN_METHOD streams over SSE, so the Accept header must include text/event-stream")

private fun invalidRequest(message: String): JsonObject = buildJsonObject {
    put("jsonrpc", "2.0")
    put("id", JsonNull)
    put(
        "error",
        buildJsonObject {
            put("code", ModernErrorCodes.INVALID_REQUEST)
            put("message", message)
        },
    )
}
