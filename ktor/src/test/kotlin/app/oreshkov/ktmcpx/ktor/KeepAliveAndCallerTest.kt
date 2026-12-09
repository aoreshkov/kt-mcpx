package app.oreshkov.ktmcpx.ktor

import app.oreshkov.ktmcpx.ModernBridge
import app.oreshkov.ktmcpx.extension.BridgeExtension
import app.oreshkov.ktmcpx.extension.ExtensionReply
import app.oreshkov.ktmcpx.extension.ExtensionRequest
import app.oreshkov.ktmcpx.extension.KtMcpxExtensionApi
import app.oreshkov.ktmcpx.fixture.fixtureServer
import app.oreshkov.ktmcpx.testing.ModernTestClient
import io.ktor.http.HttpHeaders
import io.ktor.server.request.header
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private const val KEEP_ALIVE_LINE = ": keep-alive"

private fun slowServer(): Server = fixtureServer().apply {
    addTool("slow", "Answers after 600 ms, with no notifications.") {
        delay(600)
        CallToolResult(content = listOf(TextContent("slow done")))
    }
}

/** Answers `test/whoami` with the caller it was given. */
@OptIn(KtMcpxExtensionApi::class)
private class WhoAmI : BridgeExtension {
    override val id: String get() = "test/whoami"
    override val methods: Map<String, String?> get() = mapOf("test/whoami" to null)

    override suspend fun handle(request: ExtensionRequest): ExtensionReply = ExtensionReply.Result(
        buildJsonObject {
            put("resultType", "complete")
            put("caller", request.caller)
        },
    )
}

class KeepAliveAndCallerTest {
    private val slowCall = buildJsonObject {
        put("name", "slow")
        put("arguments", buildJsonObject {})
    }

    @Test
    fun `a slow call with no notifications switches to SSE and gets keep-alives until the result`() = testApplication {
        val bridge = ModernBridge(slowServer())
        application { routing { dualEra("/mcp", keepAlive = 100.milliseconds) { bridge } } }

        val response = modernClient().send("tools/call", slowCall)

        assertTrue(response.isEventStream, response.toString())
        assertTrue(response.text.lines().count { it == KEEP_ALIVE_LINE } >= 2, response.text)
        assertEquals(1, response.messages.size, response.text)
        val text = response.result!!["content"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content
        assertEquals("slow done", text)
    }

    @Test
    fun `with keep-alive off a slow call still answers JSON`() = testApplication {
        val bridge = ModernBridge(slowServer())
        application { routing { dualEra("/mcp", keepAlive = Duration.INFINITE) { bridge } } }

        val response = modernClient().send("tools/call", slowCall)

        assertFalse(response.isEventStream, response.toString())
        assertFalse(KEEP_ALIVE_LINE in response.text)
        assertEquals("complete", response.result!!["resultType"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a fast call stays JSON with the default keep-alive`() = testApplication {
        val bridge = ModernBridge(slowServer())
        application { routing { dualEra("/mcp") { bridge } } }

        val response = modernClient().send("tools/call", buildJsonObject {
            put("name", "test_simple_text")
            put("arguments", buildJsonObject {})
        })

        assertFalse(response.isEventStream, response.toString())
        assertEquals("application/json", response.contentType?.substringBefore(';'))
    }

    @Test
    fun `an idle listen stream gets a keep-alive every period`() = testApplication {
        val server = fixtureServer()
        val bridge = ModernBridge(server)
        application { routing { dualEra("/mcp", keepAlive = 100.milliseconds) { bridge } } }
        val filter = buildJsonObject { put("notifications", buildJsonObject { put("toolsListChanged", true) }) }

        coroutineScope {
            val listening = async { modernClient().send("subscriptions/listen", filter) }
            withTimeout(5.seconds) { while (server.sessions.isEmpty()) delay(10) }
            delay(550)
            bridge.close()
            val response = withTimeout(5.seconds) { listening.await() }

            assertTrue(response.isEventStream, response.toString())
            assertTrue(response.text.lines().count { it == KEEP_ALIVE_LINE } >= 3, response.text)
            assertEquals(listOf("notifications/subscriptions/acknowledged"), response.notifications.map { it["method"]!!.jsonPrimitive.content })
            assertEquals("complete", response.result!!["resultType"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun `an idle listen stream still gets keep-alives when they are off, and a slow call stays JSON`() = testApplication {
        val server = slowServer()
        val bridge = ModernBridge(server)
        // The listen period as dualEra would set it, only shorter than its 30 seconds.
        application {
            routing { dualEraRoute("/mcp", DEFAULT_MAX_REQUEST_BODY_SIZE, Duration.INFINITE, 100.milliseconds, { null }) { bridge } }
        }
        val filter = buildJsonObject { put("notifications", buildJsonObject { put("toolsListChanged", true) }) }

        coroutineScope {
            val listening = async { modernClient().send("subscriptions/listen", filter) }
            withTimeout(5.seconds) { while (server.sessions.isEmpty()) delay(10) }
            val slow = modernClient().send("tools/call", slowCall)
            bridge.close()
            val response = withTimeout(5.seconds) { listening.await() }

            assertTrue(response.isEventStream, response.toString())
            assertTrue(response.text.lines().count { it == KEEP_ALIVE_LINE } >= 3, response.text)
            assertFalse(slow.isEventStream, slow.toString())
        }
    }

    @Test
    fun `a listen stream's keep-alive period is at most 30 seconds`() {
        assertEquals(30.seconds, listenKeepAlive(Duration.INFINITE))
        assertEquals(30.seconds, listenKeepAlive(5.minutes))
        assertEquals(30.seconds, listenKeepAlive(DEFAULT_KEEP_ALIVE))
        assertEquals(10.seconds, listenKeepAlive(10.seconds))
    }

    @Test
    fun `the caller function's answer reaches the bridge`() = testApplication {
        val bridge = ModernBridge(fixtureServer()) { install(WhoAmI()) }
        application { routing { dualEra("/mcp", caller = { call.request.header("X-User") }) { bridge } } }
        val alice = ModernTestClient(client, "/mcp", extraHeaders = mapOf(HttpHeaders.Host to "localhost", "X-User" to "alice"))

        assertEquals(JsonPrimitive("alice"), alice.request("test/whoami")["caller"])
        assertEquals(JsonNull, modernClient().request("test/whoami")["caller"])
    }

    @Test
    fun `a keep-alive period that is not positive is refused`() {
        testApplication {
            application {
                routing {
                    assertFailsWith<IllegalArgumentException> { dualEra("/mcp", keepAlive = Duration.ZERO) { ModernBridge(fixtureServer()) } }
                }
            }
            startApplication()
        }
    }
}
