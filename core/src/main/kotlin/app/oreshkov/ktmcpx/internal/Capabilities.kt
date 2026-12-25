package app.oreshkov.ktmcpx.internal

import app.oreshkov.ktmcpx.ModernErrorCodes
import app.oreshkov.ktmcpx.ModernMetaKeys
import app.oreshkov.ktmcpx.ModernProtocol
import io.modelcontextprotocol.kotlin.sdk.server.ServerSession
import io.modelcontextprotocol.kotlin.sdk.shared.RequestHandlerExtra
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCRequest
import io.modelcontextprotocol.kotlin.sdk.types.Method
import io.modelcontextprotocol.kotlin.sdk.types.Request
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A client capability a request needed, as the `requiredCapabilities` object of a -32021 error:
 * `{"sampling": {}}`, `{"elicitation": {"url": {}}}`, ….
 */
internal class RequiredCapability(val required: JsonObject, private val label: String) {
    fun error(): JsonObject = errorObject(
        ModernErrorCodes.MISSING_REQUIRED_CLIENT_CAPABILITY,
        "Missing required client capability: $label",
        buildJsonObject { put("requiredCapabilities", required) },
    )

    /** Whether the client's declared capabilities lack this one. */
    fun isMissingFrom(clientCapabilities: JsonObject): Boolean = !covers(clientCapabilities, required)

    /**
     * The capability to report when a request that needs this one goes to a client with
     * [clientCapabilities], or `null` when the client declared it. A missing form-mode [ELICITATION] is
     * reported as [ELICITATION_FORM], as the SDK does; a client that declared only URL mode
     * (`{"elicitation": {"url": {}}}`) lacks it too. `elicitation: {}` with no mode keys means form mode.
     */
    fun missingFrom(clientCapabilities: JsonObject): RequiredCapability? = when {
        this === ELICITATION && (isMissingFrom(clientCapabilities) || declaresOnlyUrlElicitation(clientCapabilities)) -> ELICITATION_FORM
        isMissingFrom(clientCapabilities) -> this
        else -> null
    }

    companion object {
        val SAMPLING = of("sampling")
        val SAMPLING_TOOLS = of("sampling", "tools")
        val ROOTS = of("roots")
        val ELICITATION = of("elicitation")

        /** Only reported, by [missingFrom]: `{"elicitation": {}}` declares form mode too. */
        val ELICITATION_FORM = of("elicitation", "form")
        val ELICITATION_URL = of("elicitation", "url")

        private fun declaresOnlyUrlElicitation(clientCapabilities: JsonObject): Boolean {
            val elicitation = clientCapabilities["elicitation"] as? JsonObject ?: return false
            return "url" in elicitation && "form" !in elicitation
        }

        private fun of(capability: String, sub: String? = null): RequiredCapability {
            val inner = if (sub == null) EMPTY_OBJECT else buildJsonObject { put(sub, EMPTY_OBJECT) }
            return RequiredCapability(buildJsonObject { put(capability, inner) }, if (sub == null) capability else "$capability.$sub")
        }

        /** [required] as the SDK reports it, labelled with its paths: `sampling.tools`. */
        fun of(required: JsonObject): RequiredCapability = RequiredCapability(
            required,
            required.entries.joinToString { (capability, value) ->
                val subs = (value as? JsonObject)?.keys.orEmpty()
                if (subs.isEmpty()) capability else subs.joinToString { "$capability.$it" }
            },
        )

        /** Whether [declared] has every key of [required], recursively. */
        private fun covers(declared: JsonObject, required: JsonObject): Boolean = required.all { (key, value) ->
            val have = declared[key] as? JsonObject ?: return@all false
            value !is JsonObject || covers(have, value)
        }
    }
}

/**
 * The client capability a server-to-client request needs. `elicitation: {}` with no mode keys means
 * form mode, for compatibility with clients older than 2025-11-25.
 */
internal fun capabilityFor(serverRequest: JsonObject): RequiredCapability? {
    val params = serverRequest.obj("params") ?: EMPTY_OBJECT
    return when (serverRequest.string("method")) {
        "sampling/createMessage" ->
            if (params["tools"] != null || params["toolChoice"] != null) RequiredCapability.SAMPLING_TOOLS else RequiredCapability.SAMPLING
        "roots/list" -> RequiredCapability.ROOTS
        "elicitation/create" -> if (params.string("mode") == "url") RequiredCapability.ELICITATION_URL else RequiredCapability.ELICITATION
        else -> null
    }
}

/**
 * The capability an SDK answer says was missing, or `null` when it says nothing of the kind or the client
 * did declare it. The SDK raises -32021 with `data.requiredCapabilities` before anything reaches the
 * transport, and sends it to a handshake session as -32603 with the same data. For a `tools/call` that
 * needs [keepCapabilityErrors]. `CapabilityErrorsTest` pins this.
 */
internal fun missingCapabilityIn(answer: JsonObject, clientCapabilities: JsonObject): RequiredCapability? =
    answer.obj("error")?.obj("data")?.obj("requiredCapabilities")
        ?.takeIf { it.isNotEmpty() }
        ?.let(RequiredCapability::of)
        ?.takeIf { it.isMissingFrom(clientCapabilities) }

/**
 * Makes [session] answer the `tools/call` [request] with a JSON-RPC error when its handler needs a
 * capability the client did not declare.
 *
 * On a handshake request the SDK's `tools/call` handler turns that failure into an `isError` result whose
 * text doesn't name the capability; on a 2026-07-28 request it lets the error through. It tells the two
 * apart by the [RequestHandlerExtra] it is passed, while everything the tool handler does (asking the
 * client, logging) goes by the one in the coroutine context. So the session's own handler, the SDK's or
 * one an adopter installed, is passed the extra of a 2026-07-28 request with the same id, `_meta` and
 * client state, and runs in the context of the handshake request.
 *
 * The extra comes from a `server/discover` on this session, which nothing else asks it: the bridge
 * answers discovery from `initialize`.
 */
internal suspend fun InMemoryServerTransport.keepCapabilityErrors(
    session: ServerSession,
    request: JSONRPCRequest,
    clientCapabilities: JsonObject,
) {
    val toolsCall = Method.Defined.ToolsCall
    if (request.method != toolsCall.value) return
    val handler = session.requestHandlers[toolsCall.value] ?: return
    var modernExtra: RequestHandlerExtra? = null
    session.setRequestHandler<Request>(Method.Defined.ServerDiscover) { _, extra ->
        modernExtra = extra
        null
    }
    val meta = ((request.params as? JsonObject)?.obj("_meta") ?: EMPTY_OBJECT)
        .with(ModernMetaKeys.PROTOCOL_VERSION, JsonPrimitive(ModernProtocol.VERSION))
        .with(ModernMetaKeys.CLIENT_CAPABILITIES, clientCapabilities)
    exchange(JSONRPCRequest(request.id, Method.Defined.ServerDiscover.value, buildJsonObject { put("_meta", meta) }))
    val extra = modernExtra ?: return
    session.setRequestHandler<CallToolRequest>(toolsCall) { _, _ -> handler(request, extra) }
}
