package app.oreshkov.ktmcpx

import io.modelcontextprotocol.kotlin.sdk.server.ClientConnection
import io.modelcontextprotocol.kotlin.sdk.shared.RequestHandlerExtra
import io.modelcontextprotocol.kotlin.sdk.shared.currentRequestHandlerExtra
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.CreateMessageRequest
import io.modelcontextprotocol.kotlin.sdk.types.CreateMessageRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.ElicitRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.GetPromptResult
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceResult
import io.modelcontextprotocol.kotlin.sdk.types.Method
import io.modelcontextprotocol.kotlin.sdk.types.Role
import io.modelcontextprotocol.kotlin.sdk.types.SamplingMessage
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.StringSchema
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * SDK 0.17.0 refuses a request to a client that did not declare the capability before it reaches the
 * transport, with what is missing in the error's data. On a handshake session its tool wrapper drops that
 * data, unless the bridge gets around it (`keepCapabilityErrors` in `internal/Capabilities.kt`). These
 * cases run the real SDK, so an SDK release that changes this fails here, not silently in production.
 */
class CapabilityErrorsTest {
    private val empty = JsonObject(emptyMap())

    private val server = testServer(
        capabilities = ServerCapabilities(
            tools = ServerCapabilities.Tools(),
            prompts = ServerCapabilities.Prompts(),
            resources = ServerCapabilities.Resources(),
        ),
        enforceStrictCapabilities = true,
    ) {
        tool("sample") { createMessage(sampling(withTools = false)) }
        tool("sample_with_tools") { createMessage(sampling(withTools = true)) }
        tool("roots") { listRoots() }
        tool("elicit_form") {
            createElicitation("Name?", ElicitRequestParams.RequestedSchema(properties = mapOf("name" to StringSchema())))
        }
        tool("elicit_url") { createElicitation(message = "Open it", elicitationId = "e-1", url = "https://example.com/") }
        // Prompt and resource handler failures come back as JSON-RPC errors, not as an isError result.
        addPrompt("sample_prompt") {
            createMessage(sampling(withTools = false))
            GetPromptResult(emptyList())
        }
        addResource("test://roots", "roots", "Lists the client's roots.", "text/plain") {
            listRoots()
            ReadResourceResult(emptyList())
        }
    }

    private fun required(capability: String, sub: String? = null): JsonObject = buildJsonObject {
        put(capability, if (sub == null) empty else buildJsonObject { put(sub, empty) })
    }

    private fun callWith(tool: String, capabilities: JsonObject): ModernReply.Response = send(toolCall(tool, meta = meta(capabilities)))

    private fun send(request: String): ModernReply.Response = runBlocking { ModernBridge(server).handle(request, null).response }

    private fun assertMissing(tool: String, capabilities: JsonObject, expected: JsonObject) =
        assertMissing(callWith(tool, capabilities), expected)

    private fun assertMissing(reply: ModernReply.Response, expected: JsonObject) {
        assertEquals(ModernErrorCodes.MISSING_REQUIRED_CLIENT_CAPABILITY, reply.code, reply.message.toString())
        assertEquals(400, reply.httpStatus)
        assertEquals(expected, reply.error["data"]!!.jsonObject["requiredCapabilities"])
    }

    @Test fun sampling() = assertMissing("sample", empty, required("sampling"))

    @Test fun `sampling with tools`() = assertMissing("sample_with_tools", required("sampling"), required("sampling", "tools"))

    @Test fun roots() = assertMissing("roots", empty, required("roots"))

    @Test fun `form elicitation`() = assertMissing("elicit_form", empty, required("elicitation", "form"))

    @Test fun `URL elicitation`() = assertMissing("elicit_url", required("elicitation", "form"), required("elicitation", "url"))

    @Test
    fun `form elicitation to a client that declared only URL mode`() =
        assertMissing("elicit_form", required("elicitation", "url"), required("elicitation", "form"))

    @Test
    fun `form elicitation reaches a client that declared form mode, or no mode`() {
        val both = buildJsonObject {
            put("elicitation", buildJsonObject {
                put("form", empty)
                put("url", empty)
            })
        }
        for (capabilities in listOf(required("elicitation"), required("elicitation", "form"), both)) {
            val reply = callWith("elicit_form", capabilities)
            assertEquals(200, reply.httpStatus, "$capabilities: ${reply.message}")
            assertEquals("input_required", reply.result["resultType"]!!.jsonPrimitive.content, "$capabilities")
        }
    }

    @Test
    fun `a prompt that samples`() = assertMissing(
        send(body("prompts/get", buildJsonObject { put("name", "sample_prompt") }, meta(empty))),
        required("sampling"),
    )

    @Test
    fun `a resource that lists roots`() = assertMissing(
        send(body("resources/read", buildJsonObject { put("uri", "test://roots") }, meta(empty))),
        required("roots"),
    )

    @Test
    fun `a tool's own error that quotes the SDK's text stays a tool error`() {
        val quoting = testServer {
            addTool(Tool(name = "quotes", inputSchema = ToolSchema())) {
                error("Client did not declare the capabilities required to serve this request")
            }
        }
        val reply = runBlocking { ModernBridge(quoting).handle(toolCall("quotes", meta = meta(empty)), null).response }
        assertEquals(200, reply.httpStatus, reply.message.toString())
        assertEquals("true", reply.result["isError"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a tool handler still runs in the context of the handshake request`() {
        // The bridge passes the SDK's tools/call handler another RequestHandlerExtra; the tool must not see it.
        var seen: RequestHandlerExtra? = null
        val server = testServer {
            addTool(Tool(name = "context", inputSchema = ToolSchema())) { request ->
                seen = currentRequestHandlerExtra()
                CallToolResult(content = listOf(TextContent(request.params.meta?.json.toString())))
            }
        }
        val declared = required("sampling")
        val meta = meta(declared, extra = mapOf("progressToken" to JsonPrimitive("p-1")))
        val reply = runBlocking { ModernBridge(server).handle(toolCall("context", meta = meta), null).response }

        val forwardedMeta = buildJsonObject { put("progressToken", "p-1") }
        assertEquals(forwardedMeta.toString(), reply.result["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content)
        assertEquals("2025-11-25", seen!!.protocolVersion)
        assertEquals(forwardedMeta, seen!!.meta?.json)
        assertNotNull(seen!!.clientCapabilities.sampling)
        assertNull(seen!!.clientCapabilities.roots)
    }

    @Test
    fun `a per-session tools-call handler installed on connect still answers`() {
        var ids: Pair<Any, Any?>? = null
        val server = testServer {
            onConnect {
                sessions.values.forEach { session ->
                    session.setRequestHandler<CallToolRequest>(Method.Defined.ToolsCall) { request, extra ->
                        ids = extra.requestId to currentRequestHandlerExtra()?.requestId
                        CallToolResult(content = listOf(TextContent("own ${request.params.name}")))
                    }
                }
            }
        }
        val reply = runBlocking { ModernBridge(server).handle(toolCall("echo", meta = meta(empty)), null).response }

        assertEquals("own echo", reply.result["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content)
        assertEquals(ids!!.first, ids!!.second)
    }

    @Test
    fun `with the capability declared it is not -32021`() {
        // The request reaches the bridge, which passes it to the client as an input request.
        val reply = callWith("sample", required("sampling"))
        assertEquals(200, reply.httpStatus)
        assertEquals("input_required", reply.result["resultType"]!!.jsonPrimitive.content)
    }

    private fun io.modelcontextprotocol.kotlin.sdk.server.Server.tool(name: String, block: suspend ClientConnection.() -> Any) {
        addTool(Tool(name = name, inputSchema = ToolSchema())) {
            block()
            CallToolResult(content = listOf(TextContent("unreachable")))
        }
    }

    private fun sampling(withTools: Boolean) = CreateMessageRequest(
        CreateMessageRequestParams(
            maxTokens = 10,
            messages = listOf(SamplingMessage(Role.User, listOf(TextContent("hi")))),
            tools = if (withTools) listOf(Tool(name = "t", inputSchema = ToolSchema())) else null,
        ),
    )
}
