package app.oreshkov.ktmcpx.stdio

import app.oreshkov.ktmcpx.ModernBridge
import app.oreshkov.ktmcpx.ModernErrorCodes
import app.oreshkov.ktmcpx.ModernMetaKeys
import app.oreshkov.ktmcpx.ModernProtocol
import app.oreshkov.ktmcpx.fixture.fixtureBridge
import app.oreshkov.ktmcpx.fixture.fixtureServer
import app.oreshkov.ktmcpx.extension.BridgeExtension
import app.oreshkov.ktmcpx.extension.ExtensionReply
import app.oreshkov.ktmcpx.extension.ExtensionRequest
import app.oreshkov.ktmcpx.extension.KtMcpxExtensionApi
import app.oreshkov.ktmcpx.isKtMcpxSession
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.StdioClientTransport
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.ServerSession
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.EmptyJsonObject
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.LoggingLevel
import io.modelcontextprotocol.kotlin.sdk.types.LoggingMessageNotification
import io.modelcontextprotocol.kotlin.sdk.types.LoggingMessageNotificationParams
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.asSink
import kotlinx.io.asSource
import kotlinx.io.buffered
import kotlinx.io.readLine
import kotlinx.io.writeString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.channels.ClosedByInterruptException
import java.nio.channels.Pipe
import java.util.concurrent.CountDownLatch
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class DualEraStdioTest {
    @Test
    fun `legacy and modern clients share one stream`() = serve(fixtureServer()) {
        // A legacy handshake, then a modern request in between legacy ones.
        send(legacy("L1", "initialize", initializeParams()))
        assertEquals("2025-11-25", responseTo("L1").result["protocolVersion"]!!.jsonPrimitive.content)
        send("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")

        send(modern("M1", "server/discover"))
        val discover = responseTo("M1").result
        assertEquals(ModernProtocol.SUPPORTED_VERSIONS, discover["supportedVersions"]!!.jsonArray.map { it.jsonPrimitive.content })

        send(legacy("L2", "tools/list"))
        send(modern("M2", "tools/list"))
        val legacyTools = responseTo("L2").result
        val modernTools = responseTo("M2").result
        assertNull(legacyTools["resultType"], "the SDK session answered the legacy request")
        assertEquals("complete", modernTools["resultType"]!!.jsonPrimitive.content)
        assertEquals(names(legacyTools), names(modernTools))

        // Both eras read the same template resource.
        val uri = buildJsonObject { put("uri", "test://template/7/data") }
        send(legacy("L3", "resources/read", uri))
        send(modern("M3", "resources/read", uri))
        assertEquals(contentText(responseTo("L3").result), contentText(responseTo("M3").result))
    }

    @Test
    fun `modern progress lines come before the response`() = serve(fixtureServer()) {
        val params = buildJsonObject { put("name", "test_tool_with_progress") }
        send(modern("P1", "tools/call", params, extraMeta = mapOf("progressToken" to JsonPrimitive("tok"))))
        val (before, response) = collectUntil(JsonPrimitive("P1"))
        val progress = before.filter { it["method"]?.jsonPrimitive?.content == "notifications/progress" }
        assertEquals(listOf(0.0, 50.0, 100.0), progress.map { it["params"]!!.jsonObject["progress"]!!.jsonPrimitive.double })
        assertEquals("Progress tool completed", contentText(response.result))
    }

    @Test
    fun `per-session completions serve both eras`() = serve(fixtureServer()) {
        val params = buildJsonObject {
            put("ref", buildJsonObject {
                put("type", "ref/prompt")
                put("name", "test_prompt_with_arguments")
            })
            put("argument", buildJsonObject {
                put("name", "arg1")
                put("value", "par")
            })
        }
        send(modern("C1", "completion/complete", params))
        assertEquals(listOf("paris", "park", "party"), completionValues(responseTo("C1").result))

        send(legacy("L1", "initialize", initializeParams()))
        responseTo("L1")
        send("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
        send(legacy("C2", "completion/complete", params))
        assertEquals(listOf("paris", "park", "party"), completionValues(responseTo("C2").result))
    }

    @Test
    fun `a cancelled modern request is stopped and never answered`() {
        val hang = HangingServer()
        serve(hang.server) {
            send(modern(1, "tools/call", HANG))
            hang.started.await()
            send(cancel(1))
            hang.cancelled.await()
            send(modern(2, "server/discover"))
            val (before, _) = collectUntil(JsonPrimitive(2))
            assertTrue(before.none { it["id"] == JsonPrimitive(1) }, "the cancelled request was answered: $before")
        }
    }

    @Test
    fun `a legacy cancel reaches the SDK session, which stops the handler`() {
        val hang = HangingServer()
        serve(hang.server) {
            send(legacy("L1", "initialize", initializeParams()))
            responseTo("L1")
            send("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
            send(legacy("L2", "tools/call", HANG))
            hang.started.await()
            send(cancel("L2", modern = false))
            hang.cancelled.await()
            send(legacy("L3", "tools/list"))
            val (before, _) = collectUntil(JsonPrimitive("L3"))
            assertTrue(before.none { it["id"] == JsonPrimitive("L2") }, "the cancelled request was answered: $before")
        }
    }

    @Test
    fun `a modern request still running when stdin closes is cancelled, and serving returns`() {
        val hang = HangingServer()
        // serve closes stdin after the block, and fails unless serveDualEraStdio then returns.
        serve(hang.server) {
            send(modern("H1", "tools/call", HANG))
            hang.started.await()
        }
        runBlocking { withTimeout(5.seconds) { hang.cancelled.await() } }
    }

    @Test
    fun `a cancelled request gives its concurrency slot back`() {
        val hang = HangingServer()
        serve(hang.server, bridgeConfig = { maxConcurrentRequests = 1 }) {
            send(modern(1, "tools/call", HANG))
            hang.started.await()
            send(cancel(1))
            hang.cancelled.await()
            // The slot comes back as the cancelled call unwinds, which may be just after its handler's finally.
            var attempt = 0
            while (true) {
                val id = "after-${attempt++}"
                send(modern(id, "tools/call", buildJsonObject { put("name", "hello") }))
                val answer = responseTo(id)
                if ("result" in answer) {
                    assertEquals("hello", contentText(answer.result))
                    break
                }
                assertTrue(attempt < 50, "the slot never came back: $answer")
                delay(20.milliseconds)
            }
        }
    }

    @Test
    fun `cancelling serveDualEraStdio returns at once while stdin stays open, and cleans up`() = runBlocking {
        val server = fixtureServer()
        val probe = ProbeExtension()
        val bridge = ModernBridge(server) { install(probe) }
        val stdin = NeverEndingInput()
        try {
            val serving = launch(Dispatchers.IO) {
                serveDualEraStdio(server, bridge, stdin.asSource().buffered(), OutputStream.nullOutputStream().asSink().buffered())
            }
            withTimeout(5.seconds) { stdin.reading.await() }
            assertTrue(server.sessions.isNotEmpty(), "the legacy session is open while serving")
            withTimeout(5.seconds) { serving.cancelAndJoin() }
            assertTrue(probe.closed.isCompleted, "the bridge was not closed")
            assertTrue(server.sessions.isEmpty(), "sessions left after the cancel: ${server.sessions.keys}")
        } finally {
            stdin.release()
        }
    }

    @Test
    fun `a bridge call that throws answers -32603, and the stream goes on`() {
        val server = fixtureServer()
        // A listen consults the extension's filters before the bridge's own error handling begins.
        serve(server, bridge = ModernBridge(server) { install(ProbeExtension(filtersThrow = true)) }) {
            send(modern("F1", "subscriptions/listen", buildJsonObject { put("notifications", buildJsonObject { put("toolsListChanged", true) }) }))
            val failed = responseTo("F1")
            assertEquals(ModernErrorCodes.INTERNAL_ERROR, failed.errorCode)
            assertEquals("Internal error: the filters broke", failed["error"]!!.jsonObject["message"]!!.jsonPrimitive.content)
            send(modern("F2", "tools/list"))
            assertTrue("test_simple_text" in names(responseTo("F2").result))
        }
    }

    @Test
    fun `a listen stream and an MRTR round trip share the stream with other requests`() = serve(fixtureServer()) {
        send(modern("S1", "subscriptions/listen", buildJsonObject { put("notifications", buildJsonObject { put("toolsListChanged", true) }) }))
        val ack = next()
        assertEquals("notifications/subscriptions/acknowledged", ack["method"]!!.jsonPrimitive.content)

        send(modern("T1", "tools/call", buildJsonObject { put("name", "test_trigger_tool_change") }))
        val (before, _) = collectUntil(JsonPrimitive("T1"))
        // The broadcast is asynchronous: it may come before or after the tool's response.
        val change = before.firstOrNull { it["method"]?.jsonPrimitive?.content == "notifications/tools/list_changed" } ?: next()
        assertEquals("notifications/tools/list_changed", change["method"]!!.jsonPrimitive.content)
        assertEquals(JsonPrimitive("S1"), change["params"]!!.jsonObject["_meta"]!!.jsonObject["io.modelcontextprotocol/subscriptionId"])

        val elicitation = mapOf(ModernMetaKeys.CLIENT_CAPABILITIES to buildJsonObject { put("elicitation", buildJsonObject {}) })
        val call = buildJsonObject { put("name", "test_input_required_result_elicitation") }
        send(modern("E1", "tools/call", call, extraMeta = elicitation))
        val first = responseTo("E1").result
        assertEquals("input_required", first["resultType"]!!.jsonPrimitive.content)
        val retry = JsonObject(
            call + mapOf(
                "inputResponses" to buildJsonObject {
                    put("user_name", buildJsonObject {
                        put("action", "accept")
                        put("content", buildJsonObject { put("name", "Ada") })
                    })
                },
                "requestState" to first["requestState"]!!,
            ),
        )
        send(modern("E2", "tools/call", retry, extraMeta = elicitation))
        assertEquals("Hello, Ada!", contentText(responseTo("E2").result))
    }

    @Test
    fun `lines that are not JSON-RPC get an error, blank lines nothing`() = serve(fixtureServer()) {
        send("")
        send("this is not json")
        assertEquals(ModernErrorCodes.PARSE_ERROR, next().errorCode)
        send("[1,2]")
        assertEquals(ModernErrorCodes.INVALID_REQUEST, next().errorCode)
        send("""{"jsonrpc":"2.0","id":5,"something":"else"}""")
        val invalid = next()
        assertEquals(ModernErrorCodes.INVALID_REQUEST, invalid.errorCode)
        assertEquals(JsonPrimitive(5), invalid["id"])
    }

    @Test
    fun `a line over the limit gets -32600 and the stream goes on`() = serve(fixtureServer(), maxLineLength = 1024) {
        send(modern("L1", "tools/call", buildJsonObject { put("name", "x".repeat(200_000)) }))
        val tooLong = next()
        assertEquals(ModernErrorCodes.INVALID_REQUEST, tooLong.errorCode)
        assertEquals(kotlinx.serialization.json.JsonNull, tooLong["id"])
        send(modern("L2", "tools/list"))
        assertTrue("test_simple_text" in names(responseTo("L2").result))
    }

    @Test
    fun `an unsupported modern version is -32022 on stdio too`() = serve(fixtureServer()) {
        send(modern("V1", "tools/list", version = "2099-01-01"))
        assertEquals(ModernErrorCodes.UNSUPPORTED_PROTOCOL_VERSION, responseTo("V1").errorCode)
    }

    @Test
    fun `the legacy session is configured first and closed at EOF, with no synthetic session left`() {
        val server = fixtureServer()
        val configured = CompletableDeferred<ServerSession>()
        serve(server, configure = { configured.complete(it) }) {
            send(modern("M1", "tools/list"))
            responseTo("M1")
            assertEquals(setOf(configured.await().sessionId), server.sessions.keys, "only the legacy session is open")
            assertFalse(configured.await().isKtMcpxSession, "the legacy session is the adopter's")
        }
        assertTrue(server.sessions.isEmpty(), "sessions left after EOF: ${server.sessions.keys}")
    }

    @Test
    fun `the Kotlin SDK client works unchanged over the dual-era stream`() = runBlocking {
        withTimeout(20.seconds) {
            val server = fixtureServer()
            val pipes = Pipes()
            coroutineScope {
                val serving = launch(Dispatchers.IO) {
                    serveDualEraStdio(server, ModernBridge(server), pipes.serverIn, pipes.serverOut)
                }
                val client = Client(Implementation("sdk-client", "1"))
                client.connect(StdioClientTransport(pipes.clientIn, pipes.clientOut))
                val tools = client.listTools().tools.map { it.name }
                assertTrue("test_simple_text" in tools, tools.toString())
                val result = client.callTool("test_simple_text", emptyMap())
                assertEquals("This is a simple text response for testing.", (result.content.single() as TextContent).text)
                client.close()
                pipes.closeClientOut()
                serving.join()
                pipes.closeServerOut()
            }
            assertTrue(server.sessions.isEmpty())
        }
    }

    @Test
    fun `Claude Code's captured stdio session is served on the modern path`() = serve(fixtureServer()) {
        // Claude Code 2.1.331, default negotiation, against fixture-server --stdio (tool-use id scrubbed).
        val lines = javaClass.getResource("/claude-code-2.1.331-stdio.jsonl")!!.readText().lines().filter { it.isNotBlank() }
        for (line in lines) {
            send(line)
            val id = Json.parseToJsonElement(line).jsonObject["id"]!!
            val response = collectUntil(id).second
            assertEquals("complete", response.result["resultType"]?.jsonPrimitive?.content, "not modern: $response")
        }
        assertEquals("This is a simple text response for testing.", contentText(log.last().result))
    }

    @Test
    fun `Claude Code 2_1_333's stdio session gets no task, because its tools call does not declare the extension`() {
        val server = fixtureServer()
        serve(server, bridge = fixtureBridge(server)) {
            // Claude Code 2.1.333, default negotiation, against fixture-server --stdio with Tasks installed
            // (tool-use id scrubbed): discover, a listen stream, discover again, the lists, slow_compute.
            val lines = javaClass.getResource("/claude-code-2.1.333-stdio.jsonl")!!.readText().lines().filter { it.isNotBlank() }
            val interleaved = mutableListOf<JsonObject>()
            for (line in lines) {
                send(line)
                val request = Json.parseToJsonElement(line).jsonObject
                if (request["method"]!!.jsonPrimitive.content == "subscriptions/listen") continue
                val (before, response) = collectUntil(request["id"]!!)
                interleaved += before
                assertEquals("complete", response.result["resultType"]?.jsonPrimitive?.content, "not answered inline: $response")
            }
            val ack = interleaved.single { it["method"]?.jsonPrimitive?.content == "notifications/subscriptions/acknowledged" }
            assertEquals(JsonPrimitive("listen:0"), ack["params"]!!.jsonObject["_meta"]!!.jsonObject["io.modelcontextprotocol/subscriptionId"])
            assertTrue(contentText(log.last().result).startsWith("Computed"), log.last().toString())
        }
    }

    @Test
    fun `Claude Code 2_1_335's stdio session retries an input_required call with its answers and the requestState`() {
        val server = fixtureServer()
        serve(server, bridge = fixtureBridge(server)) {
            // Claude Code 2.1.335, headless, against fixture-server --stdio with Tasks installed (tool-use id
            // scrubbed): as 2.1.333 up to the lists, then test_input_required_result_elicitation twice, the
            // second time with inputResponses (cancel) and the requestState of the first answer.
            val lines = javaClass.getResource("/claude-code-2.1.335-stdio.jsonl")!!.readText().lines().filter { it.isNotBlank() }
            var requestState: JsonElement? = null
            for (line in lines) {
                var request = Json.parseToJsonElement(line).jsonObject
                if (request["method"]!!.jsonPrimitive.content == "subscriptions/listen") {
                    send(line)
                    continue
                }
                val params = request["params"]!!.jsonObject
                if ("requestState" in params) {
                    // The captured state is signed with that run's key: send this server's instead.
                    val state = requestState ?: error("a retry before any input_required")
                    request = JsonObject(request + ("params" to JsonObject(params + ("requestState" to state))))
                }
                send(request.toString())
                val result = collectUntil(request["id"]!!).second.result
                if (result["resultType"]?.jsonPrimitive?.content == "input_required") {
                    assertEquals(setOf("user_name"), result["inputRequests"]!!.jsonObject.keys, result.toString())
                    requestState = result["requestState"]
                } else {
                    assertEquals("complete", result["resultType"]?.jsonPrimitive?.content, result.toString())
                }
            }
            assertTrue(requestState != null, "the first tools/call asked")
            assertEquals("Hello, null!", contentText(log.last().result))
        }
    }

    @Test
    fun `Claude Code 2_1_335 used interactively answers forms and roots, and gets tasks it polls and answers`() {
        val server = fixtureServer()
        // 57 calls, some of them waiting out task and MRTR windows: about 5 s locally.
        serve(server, bridge = fixtureBridge(server), timeout = 30.seconds) {
            // Claude Code 2.1.335, interactive, against fixture-server --stdio with Tasks installed (tool-use ids and
            // root URIs scrubbed): a person called the fixture's tools one by one and filled in every form. Unlike
            // headless mode, it declares the Tasks extension on tools/call too, so it gets tasks, polls them with
            // tasks/get and answers their questions with tasks/update. It declares no sampling.
            val lines = javaClass.getResource("/claude-code-2.1.335-stdio-interactive.jsonl")!!.readText().lines().filter { it.isNotBlank() }
            // The captured requestStates are signed with that run's key and the task ids were random: send this
            // server's instead, binding each captured task id to the task created last when it first appears.
            val requestStates = mutableMapOf<String, JsonElement>()
            val tasks = mutableListOf<String>()
            val taskIds = mutableMapOf<String, String>()
            var taskMeta: JsonElement = JsonObject(emptyMap())
            val answers = mutableMapOf<String, JsonObject>()
            for (line in lines) {
                val captured = Json.parseToJsonElement(line).jsonObject
                val method = captured["method"]!!.jsonPrimitive.content
                if (method == "subscriptions/listen") {
                    send(line)
                    continue
                }
                var params = captured["params"]!!.jsonObject
                val tool = params["name"]?.jsonPrimitive?.content
                if ("requestState" in params) params = JsonObject(params + ("requestState" to requestStates.getValue(tool!!)))
                params["taskId"]?.jsonPrimitive?.content?.let { id ->
                    taskMeta = params["_meta"]!!
                    params = JsonObject(params + ("taskId" to JsonPrimitive(taskIds.getOrPut(id) { tasks.last() })))
                }
                if (method == "tasks/update") {
                    // Claude Code answered once tasks/get showed the questions: wait for every one this update
                    // answers, as a replay is faster. An answer to a question not yet asked would be dropped.
                    val answering = params["inputResponses"]!!.jsonObject.keys
                    awaitTask(params["taskId"]!!.jsonPrimitive.content, taskMeta) { task ->
                        (task["inputRequests"] as? JsonObject)?.keys?.containsAll(answering) == true
                    }
                }
                val request = JsonObject(captured + ("params" to params))
                send(request.toString())
                val answer = collectUntil(request["id"]!!).second
                answers[request["id"]!!.jsonPrimitive.content] = answer
                val result = answer["result"] as? JsonObject ?: continue
                when (result["resultType"]?.jsonPrimitive?.content) {
                    "input_required" -> requestStates[tool!!] = result["requestState"]!!
                    "task" -> tasks += result["taskId"]!!.jsonPrimitive.content
                }
            }

            fun text(id: Int) = contentText(answers.getValue("$id").result)
            assertEquals("Hello, Something!", text(5))
            assertEquals("name=\"something else\", color=\"red\"", text(8))
            assertEquals("Roots: file:///C:/project", text(12))
            assertEquals("elicitation: Accept, roots: 1", text(18))
            assertEquals("User response: action=Accept, content={\"response\":\"dont know\"}", text(22))
            val errors = answers.filterValues { "error" in it }
            assertEquals(setOf("9", "10", "23", "24"), errors.keys, "only the sampling tools fail: $errors")
            assertTrue(errors.values.all { it.errorCode == ModernErrorCodes.MISSING_REQUIRED_CLIENT_CAPABILITY }, errors.toString())

            // multi_input, confirm_delete, failing_job, protocol_error_job and test_tool_with_task, as they end.
            val ended = tasks.map { awaitTask(it, taskMeta) { task -> task["status"]!!.jsonPrimitive.content !in setOf("working", "input_required") } }
            assertEquals(listOf("completed", "completed", "completed", "failed", "completed"), ended.map { it["status"]!!.jsonPrimitive.content })
            assertEquals("first={\"name\":\"name1\"}, second={\"confirm\":true}", contentText(ended[0]["result"]!!.jsonObject))
            assertEquals("delete: Accept, confirm=true", contentText(ended[1]["result"]!!.jsonObject))
            assertEquals("Hello, name2, from a task", contentText(ended[4]["result"]!!.jsonObject))
        }
    }

    @Test
    fun `a modern-only client sees only its responses when a handler broadcasts to every session`() = serve(
        broadcastingServer(),
    ) {
        // No legacy initialize: the legacy session must stay silent, and the request set no log level.
        // The broadcast happens before the handler returns, so anything it wrote would come first.
        send(modern("B1", "tools/call", buildJsonObject { put("name", "broadcast") }))
        val first = next()
        assertEquals(JsonPrimitive("B1"), first["id"], "nothing before the response")
        assertEquals("broadcast", contentText(first.result))
        send(modern("B2", "tools/list"))
        assertEquals(JsonPrimitive("B2"), next()["id"], "nothing between the responses")
    }

    @Test
    fun `a request over the concurrency limit gets -32603 on stdio`() {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val server = Server(Implementation("limited", "1"), ServerOptions(ServerCapabilities(tools = ServerCapabilities.Tools()))).apply {
            addTool("block", "Waits for the gate.") {
                entered.complete(Unit)
                gate.await()
                CallToolResult(listOf(TextContent("done")))
            }
        }
        serve(server, bridgeConfig = { maxConcurrentRequests = 1 }) {
            send(modern("C1", "tools/call", buildJsonObject { put("name", "block") }))
            entered.await()
            send(modern("C2", "tools/list"))
            val refused = responseTo("C2")
            assertEquals(ModernErrorCodes.INTERNAL_ERROR, refused.errorCode)
            assertEquals("Too many requests in flight", refused["error"]!!.jsonObject["message"]!!.jsonPrimitive.content)
            gate.complete(Unit)
            assertEquals("done", contentText(responseTo("C1").result))
        }
    }

    @Test
    fun `a handler's result reaches a modern client over a server it did not configure for stdio`() = serve(
        Server(Implementation("plain", "1"), ServerOptions(ServerCapabilities(tools = ServerCapabilities.Tools()))).apply {
            addTool("hello", "Says hello.") { CallToolResult(listOf(TextContent("hello"))) }
        },
    ) {
        send(modern("H1", "tools/call", buildJsonObject { put("name", "hello") }))
        val result = responseTo("H1").result
        assertEquals("hello", contentText(result))
        assertFalse((result["isError"] as? JsonPrimitive)?.content == "true")
    }
}

/**
 * A server whose `broadcast` tool does what an adopter's log forwarder does: it sends a log message and a
 * resource list change to every session, skipping none.
 */
internal fun broadcastingServer(): Server {
    val server = Server(
        Implementation("broadcasting", "1"),
        ServerOptions(
            ServerCapabilities(
                tools = ServerCapabilities.Tools(),
                resources = ServerCapabilities.Resources(listChanged = true),
                logging = EmptyJsonObject,
            ),
        ),
    )
    server.addTool("broadcast", "Broadcasts a log and a resource list change.") {
        for (session in server.sessions.values) {
            try {
                session.sendLoggingMessage(LoggingMessageNotification(LoggingMessageNotificationParams(LoggingLevel.Info, JsonPrimitive("hello"))))
                session.sendResourceListChanged()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A session that closed after the snapshot.
            }
        }
        CallToolResult(listOf(TextContent("broadcast")))
    }
    return server
}

private val HANG = buildJsonObject { put("name", "hang") }

/** A server whose `hang` tool runs until cancelled, recording when it starts and stops, and whose `hello` answers. */
private class HangingServer {
    val started = CompletableDeferred<Unit>()
    val cancelled = CompletableDeferred<Unit>()
    val server = Server(
        Implementation("hang-server", "1"),
        ServerOptions(ServerCapabilities(tools = ServerCapabilities.Tools())),
    ).apply {
        addTool("hang", "Never returns.") {
            started.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                cancelled.complete(Unit)
            }
        }
        addTool("hello", "Says hello.") { CallToolResult(listOf(TextContent("hello"))) }
    }
}

/** An extension that records [close], and whose listen filters throw when [filtersThrow]. */
@OptIn(KtMcpxExtensionApi::class)
private class ProbeExtension(private val filtersThrow: Boolean = false) : BridgeExtension {
    val closed = CompletableDeferred<Unit>()

    override val id = "test/probe"
    override val methods: Map<String, String?> = emptyMap()

    override val listenFilters: Set<String>
        get() = if (filtersThrow) throw IllegalStateException("the filters broke") else emptySet()

    override suspend fun handle(request: ExtensionRequest): ExtensionReply = error("no methods")

    override suspend fun close() {
        closed.complete(Unit)
    }
}

/**
 * Stdin that never sends a line, and whose read, like `System.in`'s, ignores interrupts. [reading]
 * completes once a read waits; [release] ends the input.
 */
private class NeverEndingInput : InputStream() {
    val reading = CompletableDeferred<Unit>()
    private val released = CountDownLatch(1)

    override fun read(): Int = awaitRelease()

    override fun read(b: ByteArray, off: Int, len: Int): Int = awaitRelease()

    private fun awaitRelease(): Int {
        reading.complete(Unit)
        while (true) {
            try {
                released.await()
                return -1
            } catch (_: InterruptedException) {
                // Ignored, as a FileInputStream read ignores it.
            }
        }
    }

    fun release() = released.countDown()
}

/** Two in-memory pipes standing in for the stdin and stdout of a server process. */
private class Pipes {
    private val toServer = Pipe.open()
    private val fromServer = Pipe.open()
    private val clientOutStream = Channels.newOutputStream(toServer.sink())
    private val serverOutStream = Channels.newOutputStream(fromServer.sink())

    val clientOut = clientOutStream.asSink().buffered()
    val serverIn = Channels.newInputStream(toServer.source()).asSource().buffered()
    val serverOut = serverOutStream.asSink().buffered()
    val clientIn = Channels.newInputStream(fromServer.source()).asSource().buffered()

    fun closeClientOut() = clientOutStream.close()

    fun closeServerOut() = serverOutStream.close()
}

private class StdioSession(private val pipes: Pipes, private val received: Channel<JsonObject>) {
    /** Everything read so far, for failure messages. */
    val log: MutableList<JsonObject> = java.util.Collections.synchronizedList(mutableListOf())

    suspend fun send(line: String) = withContext(Dispatchers.IO) {
        pipes.clientOut.writeString(line + "\n")
        pipes.clientOut.flush()
    }

    suspend fun next(): JsonObject = received.receive().also { log += it }

    /** Every message up to the response with [id], and that response. */
    suspend fun collectUntil(id: JsonElement): Pair<List<JsonObject>, JsonObject> {
        val before = mutableListOf<JsonObject>()
        while (true) {
            val message = next()
            if (message["id"] == id && "method" !in message) return before to message
            before += message
        }
    }

    suspend fun responseTo(id: String): JsonObject = collectUntil(JsonPrimitive(id)).second

    private var polls = 0

    /** Polls `tasks/get` for [taskId], sent with [meta], until [done] accepts the task; its last answer. */
    suspend fun awaitTask(taskId: String, meta: JsonElement, done: (JsonObject) -> Boolean): JsonObject {
        while (true) {
            val id = "poll-${polls++}"
            send(request(id, "tasks/get", buildJsonObject {
                put("taskId", taskId)
                put("_meta", meta)
            }))
            val task = responseTo(id).result
            if (done(task)) return task
            delay(20.milliseconds)
        }
    }
}

/** Runs [serveDualEraStdio] for [server] on pipes, runs [block] against it, then closes stdin and waits. */
private fun serve(
    server: Server,
    configure: suspend (ServerSession) -> Unit = {},
    bridgeConfig: ModernBridge.Config.() -> Unit = {},
    maxLineLength: Long = 4L * 1024 * 1024,
    bridge: ModernBridge = ModernBridge(server, bridgeConfig),
    timeout: Duration = 10.seconds,
    block: suspend StdioSession.() -> Unit,
) = runBlocking {
    val pipes = Pipes()
    val received = Channel<JsonObject>(Channel.UNLIMITED)
    val session = StdioSession(pipes, received)
    try {
        withTimeout(timeout) {
            coroutineScope {
                val serving = launch(Dispatchers.IO) {
                    serveDualEraStdio(
                        server,
                        bridge,
                        pipes.serverIn,
                        pipes.serverOut,
                        maxLineLength = maxLineLength,
                        configureLegacySession = configure,
                    )
                }
                val reader = readLines(pipes, received)
                session.block()
                pipes.closeClientOut()
                serving.join()
                pipes.closeServerOut()
                reader.join()
            }
        }
    } catch (e: Throwable) {
        pipes.closeClientOut()
        pipes.closeServerOut()
        throw AssertionError("${e.message}; read so far: ${session.log}", e)
    }
}

private fun CoroutineScope.readLines(pipes: Pipes, into: Channel<JsonObject>): Job = launch {
    while (true) {
        val line = try {
            runInterruptible(Dispatchers.IO) { pipes.clientIn.readLine() }
        } catch (e: ClosedByInterruptException) {
            // Interrupted because the test was cancelled (a timeout, say): report that, not the interrupt.
            ensureActive()
            throw e
        } ?: break
        into.send(Json.parseToJsonElement(line).jsonObject)
    }
    into.close()
}

private fun meta(version: String = ModernProtocol.VERSION, extra: Map<String, JsonElement> = emptyMap()) = buildJsonObject {
    put(ModernMetaKeys.PROTOCOL_VERSION, version)
    put(ModernMetaKeys.CLIENT_CAPABILITIES, buildJsonObject {})
    extra.forEach { (key, value) -> put(key, value) }
}

private fun modern(
    id: Any,
    method: String,
    params: JsonObject = JsonObject(emptyMap()),
    version: String = ModernProtocol.VERSION,
    extraMeta: Map<String, JsonElement> = emptyMap(),
): String = request(id, method, JsonObject(params + ("_meta" to meta(version, extraMeta))))

private fun legacy(id: String, method: String, params: JsonObject? = null): String = request(id, method, params)

/** `notifications/cancelled` for [id], with the modern `_meta` when [modern]. */
private fun cancel(id: Any, modern: Boolean = true): String = buildJsonObject {
    put("jsonrpc", "2.0")
    put("method", "notifications/cancelled")
    put("params", buildJsonObject {
        when (id) {
            is Number -> put("requestId", id)
            else -> put("requestId", id.toString())
        }
        if (modern) put("_meta", meta())
    })
}.toString()

private fun request(id: Any, method: String, params: JsonObject?): String = buildJsonObject {
    put("jsonrpc", "2.0")
    when (id) {
        is Number -> put("id", id)
        else -> put("id", id.toString())
    }
    put("method", method)
    if (params != null) put("params", params)
}.toString()

private fun initializeParams() = buildJsonObject {
    put("protocolVersion", "2025-11-25")
    put("capabilities", buildJsonObject {})
    put("clientInfo", buildJsonObject {
        put("name", "legacy-client")
        put("version", "1")
    })
}

private val JsonObject.result: JsonObject get() = this["result"]?.jsonObject ?: error("not a result: $this")

private val JsonObject.errorCode: Int? get() = (this["error"] as? JsonObject)?.get("code")?.jsonPrimitive?.int

private fun names(toolsList: JsonObject): List<String> = toolsList["tools"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }

private fun contentText(result: JsonObject): String {
    val first = (result["content"] ?: result["contents"])!!.jsonArray.first().jsonObject
    return first["text"]!!.jsonPrimitive.content
}

private fun completionValues(result: JsonObject): List<String> =
    result["completion"]!!.jsonObject["values"]!!.jsonArray.map { it.jsonPrimitive.content }
