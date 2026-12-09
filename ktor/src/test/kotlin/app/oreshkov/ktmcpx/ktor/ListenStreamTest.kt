package app.oreshkov.ktmcpx.ktor

import app.oreshkov.ktmcpx.ModernBridge
import app.oreshkov.ktmcpx.ModernHeaderNames
import app.oreshkov.ktmcpx.ModernProtocol
import app.oreshkov.ktmcpx.fixture.fixtureBridge
import app.oreshkov.ktmcpx.fixture.fixtureServer
import app.oreshkov.ktmcpx.testing.ModernTestClient
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.utils.io.readLine
import io.modelcontextprotocol.kotlin.sdk.types.ResourceUpdatedNotification
import io.modelcontextprotocol.kotlin.sdk.types.ResourceUpdatedNotificationParams
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.server.cio.CIO as ServerCIO

/**
 * `subscriptions/listen` over a real socket. The test host hands a response to its client only once the
 * route's handler ends, so a test there can't read a stream while it is open.
 */
class ListenStreamTest {
    @Test
    fun `subscriptions listen streams over SSE until the bridge closes it`() = runBlocking {
        val server = fixtureServer()
        val bridge = ModernBridge(server)
        serving(bridge) { http, url ->
            val messages = mutableListOf<JsonObject>()
            val changed = CompletableDeferred<Unit>()

            coroutineScope {
                val listening = async {
                    http.streamListen(url, buildJsonObject { put("toolsListChanged", true) }) { message ->
                        messages += message
                        if (message.method == "notifications/tools/list_changed") changed.complete(Unit)
                    }
                }
                // The listener session exists once the stream is subscribed.
                withTimeout(5.seconds) { while (server.sessions.isEmpty()) delay(10) }
                ModernTestClient(http, url).callTool("test_trigger_tool_change")
                withTimeout(5.seconds) { changed.await() }
                bridge.close()
                withTimeout(5.seconds) { listening.await() }
            }

            assertEquals(
                listOf("notifications/subscriptions/acknowledged", "notifications/tools/list_changed", null),
                messages.map { it.method },
            )
            assertEquals("complete", messages.last().resultType)
        }
    }

    @Test
    fun `a listen stream with taskIds carries the task's notifications over SSE`() = runBlocking {
        val bridge = fixtureBridge(fixtureServer())
        serving(bridge) { http, url ->
            val capabilities = buildJsonObject {
                put("extensions", buildJsonObject { put(ModernTestClient.TASKS_EXTENSION_ID, buildJsonObject {}) })
            }
            val client = ModernTestClient(http, url, clientCapabilities = capabilities)
            val taskId = client.callTool("slow_compute", buildJsonObject { put("seconds", 1) })["taskId"]!!.jsonPrimitive.content
            val notifications = buildJsonObject { put("taskIds", buildJsonArray { add(taskId) }) }
            val messages = mutableListOf<JsonObject>()
            val completed = CompletableDeferred<Unit>()

            coroutineScope {
                val listening = async {
                    http.streamListen(url, notifications, client) { message ->
                        messages += message
                        if (message.method == "notifications/tasks" && message.status == "completed") completed.complete(Unit)
                    }
                }
                withTimeout(10.seconds) { completed.await() }
                bridge.close()
                withTimeout(5.seconds) { listening.await() }
            }

            val ack = messages.first()
            val tasks = messages.drop(1).dropLast(1)
            assertEquals(notifications, ack["params"]!!.jsonObject["notifications"])
            assertEquals(setOf("notifications/tasks"), tasks.map { it.method }.toSet())
            assertEquals(listOf("working", "completed"), tasks.map { it.status })
            assertEquals("complete", messages.last().resultType)
        }
    }

    @Test
    fun `a listen client that stops reading gets a stream that ends by itself`() = runBlocking {
        val server = fixtureServer()
        serving(ModernBridge(server)) { http, url ->
            // Large updates, so that the socket's own buffers hold only a few hundred of them.
            val uri = "test://" + "x".repeat(16_000)
            val sent = 3_000
            var updates = 0
            var last: JsonObject? = null

            withTimeout(60.seconds) {
                http.streamListen(url, buildJsonObject { put("resourceSubscriptions", buildJsonArray { add(uri) }) }) { message ->
                    last = message
                    when (message.method) {
                        // The client reads nothing more until every update is sent.
                        "notifications/subscriptions/acknowledged" -> repeat(sent / 100) {
                            repeat(100) {
                                val update = ResourceUpdatedNotification(ResourceUpdatedNotificationParams(uri))
                                server.sessions.keys.forEach { server.sendResourceUpdated(it, update) }
                            }
                            // Time for the route to move what it can toward the socket, as on a busy server.
                            delay(10)
                        }
                        "notifications/resources/updated" -> updates++
                    }
                }
            }

            assertEquals("complete", last?.resultType, last.toString())
            assertTrue(updates in 1..<sent, "$updates of $sent updates arrived")
            // The stream gave up its listener session, so nothing of it is left on the server.
            withTimeout(5.seconds) { while (server.sessions.isNotEmpty()) delay(10) }
        }
    }
}

/** Runs [block] with a client and the URL of [bridge] served by `dualEra("/mcp")` on a free local port. */
private suspend fun serving(bridge: ModernBridge, block: suspend (HttpClient, String) -> Unit) {
    val server = embeddedServer(ServerCIO, host = "127.0.0.1", port = 0) { routing { dualEra("/mcp") { bridge } } }
    server.startSuspend()
    try {
        val port = server.engine.resolvedConnectors().first().port
        // No request timeout: a listen stream stays open for as long as the test needs it.
        HttpClient(ClientCIO) { engine { requestTimeout = 0 } }.use { block(it, "http://127.0.0.1:$port/mcp") }
    } finally {
        server.stopSuspend(gracePeriodMillis = 0, timeoutMillis = 1_000)
    }
}

/**
 * Posts a `subscriptions/listen` for [notifications] from [modern] to [url], and hands each SSE message to
 * [onMessage] as it is read, until the stream ends. The client reads nothing more while [onMessage] runs.
 */
private suspend fun HttpClient.streamListen(
    url: String,
    notifications: JsonObject,
    modern: ModernTestClient = ModernTestClient(this, url),
    onMessage: suspend (JsonObject) -> Unit,
) {
    val body = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", 1)
        put("method", LISTEN)
        put("params", buildJsonObject {
            put("notifications", notifications)
            put("_meta", modern.defaultMeta())
        })
    }
    preparePost(url) {
        header(ModernHeaderNames.METHOD, LISTEN)
        header(ModernHeaderNames.PROTOCOL_VERSION, ModernProtocol.VERSION)
        header(HttpHeaders.Accept, "application/json, text/event-stream")
        contentType(ContentType.Application.Json)
        setBody(body.toString())
    }.execute { response ->
        assertEquals(ContentType.Text.EventStream, response.contentType()?.withoutParameters(), response.status.toString())
        val channel = response.bodyAsChannel()
        while (true) {
            val line = channel.readLine() ?: break
            if (line.startsWith(DATA_PREFIX)) onMessage(Json.parseToJsonElement(line.removePrefix(DATA_PREFIX)).jsonObject)
        }
    }
}

private const val LISTEN = "subscriptions/listen"

private const val DATA_PREFIX = "data: "

private val JsonObject.method: String? get() = (this["method"] as? JsonPrimitive)?.content

private val JsonObject.status: String? get() = (this["params"] as? JsonObject)?.get("status")?.jsonPrimitive?.content

private val JsonObject.resultType: String? get() = (this["result"] as? JsonObject)?.get("resultType")?.jsonPrimitive?.content
