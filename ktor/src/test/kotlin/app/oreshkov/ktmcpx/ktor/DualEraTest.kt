package app.oreshkov.ktmcpx.ktor

import app.oreshkov.ktmcpx.ModernBridge
import app.oreshkov.ktmcpx.ModernErrorCodes
import app.oreshkov.ktmcpx.ModernHeaderNames
import app.oreshkov.ktmcpx.ModernMetaKeys
import app.oreshkov.ktmcpx.ModernProtocol
import app.oreshkov.ktmcpx.fixture.fixtureModule
import app.oreshkov.ktmcpx.fixture.fixtureServer
import app.oreshkov.ktmcpx.testing.ModernContract
import app.oreshkov.ktmcpx.testing.ModernTestClient
import app.oreshkov.ktmcpx.testing.ToolProbe
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.request
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.content.OutgoingContent
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeStringUtf8
import io.modelcontextprotocol.kotlin.sdk.server.mcpStatelessStreamableHttp
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val LOCALHOST = mapOf(HttpHeaders.Host to "localhost")

internal fun ApplicationTestBuilder.modernClient(path: String = "/mcp", http: HttpClient = client): ModernTestClient =
    ModernTestClient(http, path, extraHeaders = LOCALHOST)

class DualEraTest {
    @Test
    fun `the fixture endpoint passes the contract kit`() = testApplication {
        application { fixtureModule() }

        val report = ModernContract.verify(modernClient(), ToolProbe("test_simple_text"))
        report.assertPassed()
        assertTrue(report.checks.any { it.name.startsWith("tasks/get without Mcp-Name") }, report.toString())
    }

    @Test
    fun `a task runs past its request, and a question waits for tasks-update`() = testApplication {
        application { fixtureModule() }
        val capabilities = buildJsonObject {
            put("extensions", buildJsonObject { put(ModernTestClient.TASKS_EXTENSION_ID, buildJsonObject {}) })
            put("elicitation", buildJsonObject { put("form", buildJsonObject {}) })
        }
        val client = ModernTestClient(client, "/mcp", clientCapabilities = capabilities, extraHeaders = LOCALHOST)

        val created = client.callTool("confirm_delete", buildJsonObject { put("filename", "a.txt") })
        assertEquals("task", created["resultType"]!!.jsonPrimitive.content)
        val taskId = created["taskId"]!!.jsonPrimitive.content
        val waiting = withTimeout(10.seconds) { client.awaitTask(taskId) }
        assertEquals("input_required", waiting["status"]!!.jsonPrimitive.content)
        val key = waiting["inputRequests"]!!.jsonObject.keys.single()

        client.updateTask(taskId, mapOf(key to buildJsonObject {
            put("action", "accept")
            put("content", buildJsonObject { put("confirm", true) })
        }))
        val done = withTimeout(10.seconds) { client.awaitTask(taskId) }
        assertEquals("completed", done["status"]!!.jsonPrimitive.content)
        val text = done["result"]!!.jsonObject["content"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content
        assertEquals("delete: Accept, confirm=true", text)
    }

    @Test
    fun `a request over the concurrency limit is 503 with Retry-After`() = testApplication {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val server = fixtureServer().apply {
            addTool("block", "Waits for the gate.") {
                entered.complete(Unit)
                gate.await()
                CallToolResult(content = listOf(TextContent("done")))
            }
        }
        val bridge = ModernBridge(server) { maxConcurrentRequests = 1 }
        application { routing { dualEra("/mcp") { bridge } } }

        coroutineScope {
            val first = async { modernClient().send("tools/call", buildJsonObject { put("name", "block") }) }
            withTimeout(5.seconds) { entered.await() }
            val body = buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", 1)
                put("method", "tools/list")
                put("params", buildJsonObject { put("_meta", modernClient().defaultMeta()) })
            }
            val refused = client.post("/mcp") {
                header(HttpHeaders.Host, "localhost")
                header(ModernHeaderNames.METHOD, "tools/list")
                header(ModernHeaderNames.PROTOCOL_VERSION, ModernProtocol.VERSION)
                header(HttpHeaders.Accept, "application/json, text/event-stream")
                contentType(ContentType.Application.Json)
                setBody(body.toString())
            }

            assertEquals(503, refused.status.value)
            assertEquals("1", refused.headers[HttpHeaders.RetryAfter])
            val error = Json.parseToJsonElement(refused.bodyAsText()).jsonObject["error"]!!.jsonObject
            assertEquals(ModernErrorCodes.INTERNAL_ERROR, error["code"]!!.jsonPrimitive.int)
            gate.complete(Unit)
            assertEquals(200, first.await().status)
        }
    }

    @Test
    fun `a parameterized path picks its bridge per call, next to a stateless SDK route`() = testApplication {
        val bridges = mapOf("a" to ModernBridge(fixtureServer()), "b" to ModernBridge(fixtureServer()))
        application {
            mcpStatelessStreamableHttp(path = "/w/{ws}/mcp") { fixtureServer() }
            routing { dualEra("/w/{ws}/mcp") { bridges.getValue(call.parameters["ws"]!!) } }
        }

        ModernContract.verify(modernClient("/w/a/mcp"), ToolProbe("test_simple_text")).assertPassed()
        ModernContract.verify(modernClient("/w/b/mcp")).assertPassed()
    }

    @Test
    fun `progress switches the answer to an SSE stream that ends with the result`() = testApplication {
        application { fixtureModule() }
        val params = buildJsonObject {
            put("name", "test_tool_with_progress")
            put("arguments", buildJsonObject {})
        }
        val meta = JsonPrimitive("progress-1").let { token ->
            kotlinx.serialization.json.JsonObject(modernClient().defaultMeta() + ("progressToken" to token))
        }

        val response = modernClient().send("tools/call", params, meta = meta)

        assertEquals(200, response.status)
        assertTrue(response.isEventStream, response.toString())
        assertEquals(List(3) { "notifications/progress" }, response.notifications.map { it["method"]!!.jsonPrimitive.content })
        assertEquals(listOf("0.0", "50.0", "100.0"), response.notifications.map { it["params"]!!.jsonObject["progress"]!!.jsonPrimitive.content.toDouble().toString() })
        assertEquals("complete", response.result!!["resultType"]!!.jsonPrimitive.content)
        assertEquals(response.messages.last(), response.final)
    }

    @Test
    fun `without SSE in Accept the answer stays JSON and progress is dropped`() = testApplication {
        application { fixtureModule() }
        val client = modernClient()
        val params = buildJsonObject {
            put("name", "test_tool_with_progress")
            put("arguments", buildJsonObject {})
        }
        val meta = kotlinx.serialization.json.JsonObject(client.defaultMeta() + ("progressToken" to JsonPrimitive("p")))

        val response = client.send("tools/call", params, meta = meta, headers = mapOf(HttpHeaders.Accept to "application/json"))

        assertEquals(200, response.status)
        assertFalse(response.isEventStream)
        assertEquals(1, response.messages.size)
        assertEquals("Progress tool completed", response.result!!["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a call with no notifications answers JSON even when SSE is accepted`() = testApplication {
        application { fixtureModule() }

        val response = modernClient().send("tools/call", buildJsonObject {
            put("name", "test_simple_text")
            put("arguments", buildJsonObject {})
        })

        assertFalse(response.isEventStream)
        assertEquals("application/json", response.contentType?.substringBefore(';'))
    }

    @Test
    fun `an undeclared capability is -32021, HTTP 400, on the wire`() = testApplication {
        application { fixtureModule() }

        val response = modernClient().send("tools/call", buildJsonObject {
            put("name", "test_missing_capability")
            put("arguments", buildJsonObject {})
        })

        assertEquals(400, response.status)
        assertEquals(ModernErrorCodes.MISSING_REQUIRED_CLIENT_CAPABILITY, response.errorCode)
    }

    @Test
    fun `Mcp-Param headers travel over HTTP and are checked against the arguments`() = testApplication {
        application { fixtureModule() }
        val client = modernClient()
        val arguments = buildJsonObject {
            put("region", "Hello, 世界")
            put("priority", 3)
            put("verbose", true)
        }
        assertEquals(
            mapOf("Mcp-Param-Region" to "=?base64?SGVsbG8sIOS4lueVjA==?=", "Mcp-Param-Priority" to "3", "Mcp-Param-Verbose" to "true"),
            client.paramHeadersFor("test_custom_headers", arguments),
        )

        val result = client.callTool("test_custom_headers", arguments)
        assertTrue(result["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content.contains("世界"), result.toString())

        val params = buildJsonObject {
            put("name", "test_custom_headers")
            put("arguments", arguments)
        }
        val lowercase = client.paramHeadersFor("test_custom_headers", arguments).mapKeys { it.key.lowercase() }
        assertEquals(200, client.send("tools/call", params, headers = lowercase).status)
        val missing = client.send("tools/call", params, headers = lowercase - "mcp-param-verbose")
        assertEquals(400, missing.status)
        assertEquals(ModernErrorCodes.HEADER_MISMATCH, missing.errorCode)
    }

    @Test
    fun `subscriptions listen without SSE in Accept is 406`() = testApplication {
        application { fixtureModule() }
        val filter = buildJsonObject { put("notifications", buildJsonObject { put("toolsListChanged", true) }) }

        val response = modernClient().send("subscriptions/listen", filter, headers = mapOf(HttpHeaders.Accept to "application/json"))

        assertEquals(406, response.status)
        assertEquals(ModernErrorCodes.INVALID_REQUEST, response.errorCode)
    }

    @Test
    fun `a body over the limit is refused with 413`() = testApplication {
        application {
            val bridge = ModernBridge(fixtureServer())
            routing { dualEra("/mcp", maxRequestBodySize = 64) { bridge } }
        }

        val response = modernClient().send("tools/list", rawBody = "{" + " ".repeat(200) + "}")

        assertEquals(413, response.status)
        assertEquals(ModernErrorCodes.INVALID_REQUEST, response.errorCode)
    }

    @Test
    fun `a body with no Content-Length is refused with 413 one byte past the limit, and read at it`() {
        val body = modernBody(DEFAULT_META, "tools/list", buildJsonObject {})
        val size = body.encodeToByteArray().size.toLong()
        for ((limit, status) in listOf(size - 1 to 413, size to 200)) {
            testApplication {
                application {
                    val bridge = ModernBridge(fixtureServer())
                    routing { dualEra("/mcp", maxRequestBodySize = limit) { bridge } }
                }

                val response = client.post("/mcp") {
                    modernHeaders("tools/list")
                    setBody(UnsizedJson(body))
                }

                assertEquals(null, response.request.content.contentLength, "the body declares no length")
                assertEquals(status, response.status.value, "limit $limit: ${response.bodyAsText()}")
            }
        }
    }

    @Test
    fun `the largest body limit still reads the body`() = testApplication {
        application {
            val bridge = ModernBridge(fixtureServer())
            routing { dualEra("/mcp", maxRequestBodySize = Long.MAX_VALUE) { bridge } }
        }

        val response = modernClient().send("tools/list")

        assertEquals(200, response.status)
        assertTrue(response.result!!.containsKey("tools"), response.toString())
    }

    @Test
    fun `a body limit that is not positive is refused`() {
        for (limit in listOf(0L, -1L)) {
            val failure = assertFailsWith<IllegalArgumentException> {
                testApplication {
                    routing { dualEra("/mcp", maxRequestBodySize = limit) { ModernBridge(fixtureServer()) } }
                    startApplication()
                }
            }
            assertEquals("maxRequestBodySize must be positive, got $limit", failure.message)
        }
    }
}

/** The `_meta` of a [ModernTestClient] with no capabilities, for bodies built by hand. */
private val DEFAULT_META: JsonObject = buildJsonObject {
    put(ModernMetaKeys.PROTOCOL_VERSION, ModernProtocol.VERSION)
    put(ModernMetaKeys.CLIENT_CAPABILITIES, buildJsonObject {})
    put(ModernMetaKeys.CLIENT_INFO, ModernTestClient.DEFAULT_CLIENT_INFO)
}

/** A modern request's body, with [meta] as its `_meta`. */
private fun modernBody(meta: JsonObject, method: String, params: JsonObject): String = buildJsonObject {
    put("jsonrpc", "2.0")
    put("id", 1)
    put("method", method)
    put("params", JsonObject(params + ("_meta" to meta)))
}.toString()

/** The headers a modern client sends with [method], accepting SSE. */
private fun HttpRequestBuilder.modernHeaders(method: String) {
    header(HttpHeaders.Host, "localhost")
    header(ModernHeaderNames.METHOD, method)
    header(ModernHeaderNames.PROTOCOL_VERSION, ModernProtocol.VERSION)
    header(HttpHeaders.Accept, "application/json, text/event-stream")
}

/** A JSON body that declares no length, as a streamed upload sends it. */
private class UnsizedJson(private val text: String) : OutgoingContent.WriteChannelContent() {
    override val contentType: ContentType get() = ContentType.Application.Json

    override suspend fun writeTo(channel: ByteWriteChannel) {
        channel.writeStringUtf8(text)
    }
}
