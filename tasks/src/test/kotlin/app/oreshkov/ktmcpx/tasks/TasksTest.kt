package app.oreshkov.ktmcpx.tasks

import app.oreshkov.ktmcpx.ModernBridge
import app.oreshkov.ktmcpx.ModernErrorCodes
import app.oreshkov.ktmcpx.ModernHeaders
import app.oreshkov.ktmcpx.ModernMetaKeys
import app.oreshkov.ktmcpx.ModernProtocol
import app.oreshkov.ktmcpx.ModernReply
import app.oreshkov.ktmcpx.extension.BridgeExtension
import app.oreshkov.ktmcpx.extension.Detach
import app.oreshkov.ktmcpx.extension.DetachedCall
import app.oreshkov.ktmcpx.extension.DetachedStart
import app.oreshkov.ktmcpx.extension.ExtensionReply
import app.oreshkov.ktmcpx.extension.ExtensionRequest
import app.oreshkov.ktmcpx.extension.KtMcpxExtensionApi
import app.oreshkov.ktmcpx.tasks.internal.TaskExtension
import io.modelcontextprotocol.kotlin.sdk.server.ClientConnection
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ElicitRequest
import io.modelcontextprotocol.kotlin.sdk.types.ElicitRequestFormParams
import io.modelcontextprotocol.kotlin.sdk.types.ElicitRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.ElicitRequestURLParams
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ProgressNotification
import io.modelcontextprotocol.kotlin.sdk.types.ProgressNotificationParams
import io.modelcontextprotocol.kotlin.sdk.types.RequestMeta
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.StringSchema
import io.modelcontextprotocol.kotlin.sdk.types.TaskSupport
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import io.modelcontextprotocol.kotlin.sdk.types.ToolExecution
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import io.modelcontextprotocol.kotlin.sdk.types.UrlElicitationRequiredException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class TasksTest {
    private fun bridge(configure: TasksConfig.() -> Unit = {}) = ModernBridge(server()) {
        installTasks {
            creationWindow = 100.milliseconds
            configure()
        }
    }

    @Test
    fun `discover advertises the extension`() = runBlocking {
        val capabilities = bridge().call("server/discover").result["capabilities"]!!.jsonObject
        assertEquals(JsonObject(emptyMap()), capabilities["extensions"]!!.jsonObject[ModernTasks.EXTENSION_ID])
        assertFalse("tasks" in capabilities, capabilities.toString())
    }

    @Test
    fun `a slow Optional tool becomes a task, and tasks-get inlines its result`() = runBlocking {
        val bridge = bridge()
        val created = bridge.tool("slow", seconds = 0.5).result

        assertEquals("task", created.string("resultType"))
        assertEquals("working", created.string("status"))
        for (field in listOf("taskId", "createdAt", "lastUpdatedAt")) assertNotNull(created.string(field), field)
        assertEquals(1.hours.inWholeMilliseconds, created["ttlMs"]!!.jsonPrimitive.long)
        assertEquals(1.seconds.inWholeMilliseconds, created["pollIntervalMs"]!!.jsonPrimitive.long)
        for (absent in listOf("task", "requestState", "ttl", "pollInterval", "content")) assertFalse(absent in created, absent)

        val taskId = created.string("taskId")!!
        // Readable at once, before it ends.
        assertEquals("complete", bridge.call("tasks/get", task(taskId)).result.string("resultType"))
        val done = bridge.awaitStatus(taskId, "completed")
        val result = done["result"]!!.jsonObject
        assertEquals("slept 0.5", result.text)
        assertFalse("resultType" in result, result.toString())
        assertFalse("error" in done)
        assertFalse("statusMessage" in created || "statusMessage" in done, "no progress, no status")
    }

    @Test
    fun `a task's progress becomes its statusMessage`() = runBlocking {
        val bridge = bridge()
        val notifications = mutableListOf<JsonObject>()
        // The client sends no progress token: the bridge's own one reaches the handler, and its progress
        // stays off the request's stream.
        val created = bridge.call(
            "tools/call",
            buildJsonObject { put("name", "progress") },
            onNotification = { notifications += it },
        ).result
        assertEquals("task", created.string("resultType"))
        assertEquals("0 of 3", created.string("statusMessage"), "progress from within the creation window")
        assertTrue(notifications.isEmpty(), notifications.toString())

        val taskId = created.string("taskId")!!
        bridge.awaitStatus(taskId, "working") { it.string("statusMessage") == "1 of 3" }
        bridge.awaitStatus(taskId, "working") { it.string("statusMessage") == "almost there" }
        val done = bridge.awaitStatus(taskId, "completed")
        assertFalse("statusMessage" in done, done.toString())
        assertEquals("done", done["result"]!!.jsonObject.text)
    }

    @Test
    fun `a listen stream gets at most one status change per poll interval, and the latest one last`(): Unit = runBlocking {
        val bridge = bridge { pollInterval = 300.milliseconds }
        val taskId = bridge.tool("chatty").result.string("taskId")!!
        val events = Channel<JsonObject>(Channel.UNLIMITED)
        val listening = async { bridge.call("subscriptions/listen", taskIds(taskId)) { events.send(it) } }
        assertEquals("notifications/subscriptions/acknowledged", events.next().string("method"))

        val tasks = mutableListOf<JsonObject>()
        while (tasks.lastOrNull()?.string("status") != "completed") tasks += events.next().params
        val statuses = tasks.dropLast(1).mapNotNull { it.string("statusMessage") }
        assertTrue(statuses.size in 1..3, "20 progress reports in 200 ms, sent as: $statuses")
        assertEquals("20 of 20", statuses.last(), "the held-back latest status is sent")

        bridge.close()
        withTimeout(5.seconds) { listening.await() }
    }

    @Test
    fun `a fast Optional tool answers without a task`() = runBlocking {
        val result = bridge().tool("slow", seconds = 0.0).result
        assertEquals("complete", result.string("resultType"))
        assertEquals("slept 0.0", result.text)
        assertFalse("taskId" in result)
    }

    @Test
    fun `without the extension, Optional tools answer as usual and Required ones get -32021`() = runBlocking {
        val bridge = bridge()
        val plain = bridge.tool("slow", seconds = 0.2, capabilities = JsonObject(emptyMap())).result
        assertEquals("complete", plain.string("resultType"))
        assertEquals("slept 0.2", plain.text)

        val refused = bridge.tool("required_fast", capabilities = JsonObject(emptyMap()))
        assertEquals(ModernErrorCodes.MISSING_REQUIRED_CLIENT_CAPABILITY, refused.code)
        assertEquals(400, refused.httpStatus)
        val required = refused.error["data"]!!.jsonObject["requiredCapabilities"]!!.jsonObject
        assertEquals(JsonObject(emptyMap()), required["extensions"]!!.jsonObject[ModernTasks.EXTENSION_ID])

        val get = bridge.call("tasks/get", task("anything"), capabilities = JsonObject(emptyMap()))
        assertEquals(ModernErrorCodes.MISSING_REQUIRED_CLIENT_CAPABILITY, get.code)
    }

    @Test
    fun `a Required tool that ends in time is a task that already ended`() = runBlocking {
        val bridge = bridge()
        val created = bridge.tool("required_fast").result
        assertEquals("task", created.string("resultType"))
        assertEquals("completed", created.string("status"))
        assertEquals("fast", bridge.call("tasks/get", task(created.string("taskId")!!)).result["result"]!!.jsonObject.text)
    }

    @Test
    fun `a tool error completes with isError, and a crash fails with a JSON-RPC error`() = runBlocking {
        val bridge = bridge()
        val toolError = bridge.awaitStatus(bridge.tool("failing").result.string("taskId")!!, "completed", "failed")
        assertEquals("completed", toolError.string("status"))
        assertEquals("true", toolError["result"]!!.jsonObject["isError"]!!.jsonPrimitive.content)

        val crash = bridge.awaitStatus(bridge.tool("crashing").result.string("taskId")!!, "completed", "failed")
        assertEquals("failed", crash.string("status"))
        assertEquals(ModernErrorCodes.INTERNAL_ERROR, crash["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
        assertEquals(crash["error"]!!.jsonObject.string("message"), crash.string("statusMessage"))
        assertFalse("result" in crash)
    }

    @Test
    fun `tasks-cancel cancels a running task and acks a finished one`() = runBlocking {
        val bridge = bridge()
        val taskId = bridge.tool("slow", seconds = 60.0).result.string("taskId")!!

        val ack = bridge.call("tasks/cancel", task(taskId)).result
        assertEquals(buildJsonObject { put("resultType", "complete") }, ack)
        assertEquals("cancelled", bridge.call("tasks/get", task(taskId)).result.string("status"))
        assertEquals("complete", bridge.call("tasks/cancel", task(taskId)).result.string("resultType"))

        for (method in listOf("tasks/get", "tasks/cancel", "tasks/update")) {
            assertEquals(ModernErrorCodes.INVALID_PARAMS, bridge.call(method, task("no-such-task")).code, method)
        }
    }

    @Test
    fun `a question during a task waits for tasks-update`() = runBlocking {
        val bridge = bridge()
        val taskId = bridge.tool("confirm").result.string("taskId")!!
        val waiting = bridge.awaitStatus(taskId, "input_required")
        val (key, inputRequest) = waiting["inputRequests"]!!.jsonObject.entries.single()
        assertEquals("elicitation/create", inputRequest.jsonObject.string("method"))

        // Keys nobody asked for are ignored.
        bridge.call("tasks/update", update(taskId, "unknown-key" to accept("ignored")))
        assertEquals("input_required", bridge.call("tasks/get", task(taskId)).result.string("status"))

        assertEquals("complete", bridge.call("tasks/update", update(taskId, key to accept("yes"))).result.string("resultType"))
        assertEquals("confirmed: yes", bridge.awaitStatus(taskId, "completed")["result"]!!.jsonObject.text)
    }

    @Test
    fun `a task asks for a URL with createElicitation, and throwing UrlElicitationRequiredException fails it`() = runBlocking {
        val bridge = bridge()
        val withUrl = buildJsonObject {
            put("extensions", buildJsonObject { put(ModernTasks.EXTENSION_ID, JsonObject(emptyMap())) })
            put("elicitation", buildJsonObject { put("url", JsonObject(emptyMap())) })
        }
        val asked = bridge.tool("url_ask", capabilities = withUrl).result.string("taskId")!!
        val (key, inputRequest) = bridge.awaitStatus(asked, "input_required")["inputRequests"]!!.jsonObject.entries.single()
        assertEquals("url", inputRequest.jsonObject["params"]!!.jsonObject.string("mode"))
        bridge.call("tasks/update", update(asked, key to buildJsonObject { put("action", "accept") }))
        assertEquals("action=Accept", bridge.awaitStatus(asked, "completed")["result"]!!.jsonObject.text)

        // The request is gone by the time the handler throws, so nothing can carry the elicitation back.
        val thrown = bridge.tool("url_throw", capabilities = withUrl).result.string("taskId")!!
        val error = bridge.awaitStatus(thrown, "failed")["error"]!!.jsonObject
        assertEquals(ModernErrorCodes.INTERNAL_ERROR, error["code"]!!.jsonPrimitive.int)
        assertTrue("createElicitation" in error.string("message")!!, error.toString())
    }

    @Test
    fun `asking for an undeclared capability is -32021, within the creation window and in a task`() = runBlocking {
        val server = server().apply {
            taskTool("roots_now", TaskSupport.Optional) { text("${listRoots().roots.size}") }
            taskTool("roots_later", TaskSupport.Optional) {
                delay(300)
                text("${listRoots().roots.size}")
            }
        }
        fun bridge(window: Duration) = ModernBridge(server) { installTasks { creationWindow = window } }
        val roots = buildJsonObject { put("roots", JsonObject(emptyMap())) }

        // A wide window: the call settles as soon as it fails, however slow the machine is.
        val now = bridge(30.seconds).tool("roots_now")
        assertEquals(ModernErrorCodes.MISSING_REQUIRED_CLIENT_CAPABILITY, now.code)
        assertEquals(roots, now.error["data"]!!.jsonObject["requiredCapabilities"])

        val bridge = bridge(100.milliseconds)
        val failed = bridge.awaitStatus(bridge.tool("roots_later").result.string("taskId")!!, "failed")["error"]!!.jsonObject
        assertEquals(ModernErrorCodes.MISSING_REQUIRED_CLIENT_CAPABILITY, failed["code"]!!.jsonPrimitive.int)
        assertEquals(roots, failed["data"]!!.jsonObject["requiredCapabilities"])
    }

    @Test
    fun `tasks-update may answer one question at a time`() = runBlocking {
        val bridge = bridge()
        val taskId = bridge.tool("two_questions").result.string("taskId")!!
        val keys = bridge.awaitStatus(taskId, "input_required") { it["inputRequests"]!!.jsonObject.size == 2 }["inputRequests"]!!.jsonObject.keys.toList()

        bridge.call("tasks/update", update(taskId, keys[0] to accept("one")))
        val partial = bridge.call("tasks/get", task(taskId)).result
        assertEquals("input_required", partial.string("status"))
        assertEquals(setOf(keys[1]), partial["inputRequests"]!!.jsonObject.keys)

        bridge.call("tasks/update", update(taskId, keys[1] to accept("two")))
        assertEquals("answers: 2", bridge.awaitStatus(taskId, "completed")["result"]!!.jsonObject.text)
    }

    @Test
    fun `a question within the creation window goes out through MRTR, then the retry becomes a task`() = runBlocking {
        val bridge = bridge()
        val round1 = bridge.tool("ask_then_work").result
        assertEquals("input_required", round1.string("resultType"))
        assertFalse("taskId" in round1)
        val key = round1["inputRequests"]!!.jsonObject.keys.single()
        assertEquals("user_name", key)

        val round2 = bridge.tool(
            "ask_then_work",
            extra = buildJsonObject {
                put("inputResponses", buildJsonObject { put(key, accept("Ada")) })
                put("requestState", round1["requestState"]!!)
            },
        ).result
        assertEquals("task", round2.string("resultType"))
        assertFalse("requestState" in round2)
        assertEquals("Hello, Ada", bridge.awaitStatus(round2.string("taskId")!!, "completed")["result"]!!.jsonObject.text)
    }

    @Test
    fun `tasks-list and tasks-result are not served`() = runBlocking {
        val bridge = bridge()
        assertEquals(ModernErrorCodes.METHOD_NOT_FOUND, bridge.call("tasks/list").code)
        assertEquals(ModernErrorCodes.METHOD_NOT_FOUND, bridge.call("tasks/result", task("x")).code)
    }

    @Test
    fun `Mcp-Name must carry the task id`() = runBlocking {
        val bridge = bridge()
        val taskId = bridge.tool("required_fast").result.string("taskId")!!
        val text = body("tasks/get", task(taskId))
        val wrong = bridge.handle(text, ModernHeaders("tasks/get", "other", ModernProtocol.VERSION)).response
        assertEquals(ModernErrorCodes.HEADER_MISMATCH, wrong.code)
        val missing = bridge.handle(text, ModernHeaders("tasks/get", null, ModernProtocol.VERSION)).response
        assertEquals(ModernErrorCodes.HEADER_MISMATCH, missing.code)
    }

    @Test
    fun `a legacy task hint never makes a task of a tool without task support`() = runBlocking {
        val result = bridge().tool("plain", extra = buildJsonObject { put("task", buildJsonObject { put("ttl", 1000) }) }).result
        assertEquals("complete", result.string("resultType"))
        assertEquals("plain", result.text)
    }

    @Test
    fun `a task is readable for its whole TTL, then expires`() = runBlocking {
        val now = AtomicReference(Instant.parse("2026-12-01T10:00:00Z"))
        val config = TasksConfig().apply {
            ttl = 10.minutes
            creationWindow = 100.milliseconds
        }
        val bridge = ModernBridge(server()) { install(TaskExtension(config) { now.get() }) }
        val created = bridge.tool("required_fast").result
        assertEquals("2026-12-01T10:00:00Z", created.string("createdAt"))
        val taskId = created.string("taskId")!!

        now.set(Instant.parse("2026-12-01T10:09:59.999Z"))
        assertEquals("completed", bridge.call("tasks/get", task(taskId)).result.string("status"))
        now.set(Instant.parse("2026-12-01T10:10:00Z"))
        assertEquals(ModernErrorCodes.INVALID_PARAMS, bridge.call("tasks/get", task(taskId)).code)
    }

    @Test
    fun `past the task limit, Optional tools answer as usual and Required ones get -32603`() = runBlocking {
        val bridge = bridge { maxTasks = 1 }
        assertEquals("task", bridge.tool("required_fast").result.string("resultType"))
        assertEquals(ModernErrorCodes.INTERNAL_ERROR, bridge.tool("required_fast").code)
        assertEquals("slept 0.2", bridge.tool("slow", seconds = 0.2).result.text)
    }

    @Test
    fun `a full table makes room at once when a task expires, and expiry cancels a running task`() = runBlocking {
        val now = AtomicReference(Instant.parse("2026-12-01T10:00:00Z"))
        val config = TasksConfig().apply {
            ttl = 10.minutes
            maxTasks = 1
            creationWindow = 100.milliseconds
        }
        val cancelled = CompletableDeferred<Unit>()
        val server = server().apply {
            taskTool("held", TaskSupport.Required) {
                try {
                    awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                }
            }
        }
        // The background sweep runs once a minute of real time, so only reserve() can free the place here.
        val bridge = ModernBridge(server) { install(TaskExtension(config) { now.get() }) }
        val held = bridge.tool("held").result
        assertEquals("working", held.string("status"))
        assertEquals(ModernErrorCodes.INTERNAL_ERROR, bridge.tool("required_fast").code)

        now.set(Instant.parse("2026-12-01T10:10:00Z"))
        assertEquals("task", bridge.tool("required_fast").result.string("resultType"))
        withTimeout(5.seconds) { cancelled.await() }
        assertEquals(ModernErrorCodes.INVALID_PARAMS, bridge.call("tasks/get", task(held.string("taskId")!!)).code)
    }

    @Test
    fun `the task limit holds for calls that start together`() = runBlocking {
        val optional = bridge { maxTasks = 1 }.let { bridge ->
            List(2) { async { bridge.tool("slow", seconds = 0.5).result } }.awaitAll()
        }
        assertEquals(listOf("complete", "task"), optional.map { it.string("resultType") }.sortedBy { it })
        assertEquals("slept 0.5", optional.single { it.string("resultType") == "complete" }.text)

        val required = bridge { maxTasks = 1 }.let { bridge ->
            List(2) { async { bridge.tool("required_slow", seconds = 0.5) } }.awaitAll()
        }
        val (tasks, refused) = required.partition { "result" in it.message }
        assertEquals("task", tasks.single().result.string("resultType"))
        assertEquals(ModernErrorCodes.INTERNAL_ERROR, refused.single().code)
    }

    @Test
    fun `a listen stream with taskIds gets the task as it is, then each change until it ends`() = runBlocking {
        val bridge = bridge()
        val taskId = bridge.tool("confirm").result.string("taskId")!!
        val events = Channel<JsonObject>(Channel.UNLIMITED)
        val listening = async { bridge.call("subscriptions/listen", taskIds(taskId, "no-such-task")) { events.send(it) } }

        val ack = events.next()
        assertEquals("notifications/subscriptions/acknowledged", ack.string("method"))
        assertEquals(taskIds(taskId)["notifications"], ack.params["notifications"], "unknown ids are left out")

        val statuses = mutableListOf<JsonObject>()
        while (statuses.lastOrNull()?.string("status") != "completed") {
            val notification = events.next()
            assertEquals("notifications/tasks", notification.string("method"))
            assertEquals(JsonPrimitive(1), notification.params["_meta"]!!.jsonObject[SUBSCRIPTION_ID])
            val task = JsonObject(notification.params - "_meta")
            assertEquals(taskId, task.string("taskId"))
            assertFalse("resultType" in task, task.toString())
            statuses += task
            if (task.string("status") == "input_required") {
                val key = task["inputRequests"]!!.jsonObject.keys.single()
                bridge.call("tasks/update", update(taskId, key to accept("yes")))
            }
        }
        assertEquals("working", statuses.first().string("status"), "the task as it was when the stream opened")
        assertTrue(statuses.any { it.string("status") == "input_required" }, statuses.toString())
        val get = bridge.call("tasks/get", task(taskId)).result
        assertEquals(JsonObject(get - "resultType"), statuses.last(), "the same task tasks-get reports")

        bridge.close()
        assertEquals("complete", withTimeout(5.seconds) { listening.await() }.result.string("resultType"))
        assertTrue(events.tryReceive().isFailure, "nothing after the task ended")
    }

    @Test
    fun `a task that already ended is sent once`() = runBlocking {
        val bridge = bridge()
        val taskId = bridge.tool("required_fast").result.string("taskId")!!
        val events = Channel<JsonObject>(Channel.UNLIMITED)
        val listening = async { bridge.call("subscriptions/listen", taskIds(taskId)) { events.send(it) } }

        assertEquals("notifications/subscriptions/acknowledged", events.next().string("method"))
        val ended = events.next()
        assertEquals("completed", ended.params.string("status"))
        assertEquals("fast", ended.params["result"]!!.jsonObject.text)
        bridge.close()
        withTimeout(5.seconds) { listening.await() }
        assertTrue(events.tryReceive().isFailure)
    }

    @Test
    fun `taskIds needs the extension declared and a list of strings`() = runBlocking {
        val bridge = bridge()
        val undeclared = bridge.call("subscriptions/listen", taskIds("x"), capabilities = JsonObject(emptyMap()))
        assertEquals(ModernErrorCodes.MISSING_REQUIRED_CLIENT_CAPABILITY, undeclared.code)
        val malformed = buildJsonObject { put("notifications", buildJsonObject { put("taskIds", "x") }) }
        assertEquals(ModernErrorCodes.INVALID_PARAMS, bridge.call("subscriptions/listen", malformed).code)
    }

    @Test
    fun `without the Tasks extension, taskIds is not acknowledged`(): Unit = runBlocking {
        val bridge = ModernBridge(server())
        val events = Channel<JsonObject>(Channel.UNLIMITED)
        val listening = async { bridge.call("subscriptions/listen", taskIds("x")) { events.send(it) } }
        assertEquals(JsonObject(emptyMap()), events.next().params["notifications"])
        bridge.close()
        withTimeout(5.seconds) { listening.await() }
    }

    @Test
    fun `another caller's task answers exactly like an unknown one`() = runBlocking {
        val bridge = bridge()
        val taskId = bridge.tool("confirm", caller = "alice").result.string("taskId")!!
        val key = bridge.awaitStatus(taskId, "input_required", caller = "alice")["inputRequests"]!!.jsonObject.keys.single()

        for (caller in listOf("bob", null)) {
            for (params in listOf(task(taskId), update(taskId, key to accept("not yours")))) {
                for (method in listOf("tasks/get", "tasks/update", "tasks/cancel")) {
                    val foreign = bridge.call(method, params, caller = caller).message.toString()
                    val unknownParams = JsonObject(params + ("taskId" to JsonPrimitive(UNKNOWN_ID)))
                    val unknown = bridge.call(method, unknownParams, caller = caller).message.toString()
                    assertEquals(unknown.replace(UNKNOWN_ID, taskId), foreign, "$method as $caller")
                }
            }
        }

        // Neither the answer nor the cancel reached it.
        val untouched = bridge.call("tasks/get", task(taskId), caller = "alice").result
        assertEquals("input_required", untouched.string("status"))
        assertEquals(setOf(key), untouched["inputRequests"]!!.jsonObject.keys)

        val foreignAck = bridge.listenAck(taskIds(taskId), caller = "bob")
        assertEquals(bridge.listenAck(taskIds(UNKNOWN_ID), caller = "bob"), foreignAck)
        assertEquals(JsonObject(emptyMap()), foreignAck)
        assertEquals(taskIds(taskId)["notifications"], bridge.listenAck(taskIds(taskId), caller = "alice"))

        bridge.call("tasks/update", update(taskId, key to accept("mine")), caller = "alice")
        assertEquals("confirmed: mine", bridge.awaitStatus(taskId, "completed", caller = "alice")["result"]!!.jsonObject.text)
        bridge.close()
    }

    @Test
    fun `a task created without a caller is visible only without one`() = runBlocking {
        val bridge = bridge()
        val taskId = bridge.tool("required_fast").result.string("taskId")!!
        assertEquals("completed", bridge.call("tasks/get", task(taskId)).result.string("status"))
        assertEquals(ModernErrorCodes.INVALID_PARAMS, bridge.call("tasks/get", task(taskId), caller = "alice").code)
        assertEquals(taskIds(taskId)["notifications"], bridge.listenAck(taskIds(taskId)))
        bridge.close()
    }

    @Test
    fun `closing the bridge cancels running tasks`() = runBlocking {
        val cancelled = kotlinx.coroutines.CompletableDeferred<Unit>()
        val server = server().apply {
            taskTool("watched", TaskSupport.Optional) {
                try {
                    delay(60.seconds)
                } finally {
                    cancelled.complete(Unit)
                }
                text("never")
            }
        }
        val bridge = ModernBridge(server) { installTasks { creationWindow = 100.milliseconds } }
        assertEquals("task", bridge.tool("watched").result.string("resultType"))
        bridge.close()
        withTimeout(5.seconds) { cancelled.await() }
    }

    @Test
    fun `a closed bridge starts no task, so an Optional tool answers as usual and a Required one gets -32603`(): Unit = runBlocking {
        val bridge = bridge()
        val before = bridge.tool("required_fast").result.string("taskId")!!
        bridge.close()

        assertEquals("plain", withTimeout(5.seconds) { bridge.tool("plain") }.result.text)
        // Past the creation window too: the call runs to its end within the request.
        for (seconds in listOf(0.0, 1.0)) {
            val result = withTimeout(5.seconds) { bridge.tool("slow", seconds) }.result
            assertEquals("complete", result.string("resultType"), result.toString())
            assertEquals("slept $seconds", result.text)
        }
        val required = withTimeout(5.seconds) { bridge.tool("required_fast") }
        assertEquals(ModernErrorCodes.INTERNAL_ERROR, required.code, "${required.message}")
        assertEquals("The server no longer starts tasks", required.error["message"]?.jsonPrimitive?.content)
        assertEquals(ModernErrorCodes.INVALID_PARAMS, bridge.call("tasks/get", task(before)).code, "its tasks are gone")
    }

    @Test
    fun `a call within its creation window when the bridge closes ends within its request`(): Unit = runBlocking {
        // A wide window, so that a slow first session still leaves the calls within it when the bridge closes.
        val bridge = bridge { creationWindow = 2.seconds }
        val calls = listOf("slow", "required_slow").map { name -> async { bridge.tool(name, seconds = 2.5) } }
        delay(100)
        bridge.close()

        // Each runs on past the window, to its end, and answers as without tasks: no task can hold its
        // outcome, and a Required tool has run too, so it gets its result rather than an error.
        for (call in calls) {
            val result = withTimeout(10.seconds) { call.await() }.result
            assertEquals("complete", result.string("resultType"), result.toString())
            assertEquals("slept 2.5", result.text)
        }
    }

    @Test
    fun `a call that detaches just as the bridge closes is cancelled, and its error says so`(): Unit = runBlocking {
        // Closing cancels the detached calls first and closes the table after: the call may meet either.
        val moments = mapOf<String, suspend (ModernBridge, DetachedCall) -> Unit>(
            "the whole close" to { bridge, _ -> bridge.close() },
            "only its first step" to { _, call -> call.cancel() },
        )
        for ((moment, action) in moments) {
            for (name in listOf("slow", "required_slow")) {
                lateinit var bridge: ModernBridge
                val tasks = TaskExtension(TasksConfig().apply { creationWindow = 100.milliseconds })
                bridge = ModernBridge(server()) { install(AsItDetaches(tasks) { call -> action(bridge, call) }) }

                val reply = withTimeout(5.seconds) { bridge.tool(name, seconds = 1.0) }
                assertEquals(ModernErrorCodes.INTERNAL_ERROR, reply.code, "$moment, $name: ${reply.message}")
                assertEquals("The server closed as the call became a task, so the call was cancelled", reply.error["message"]?.jsonPrimitive?.content)
            }
        }
    }
}

/**
 * Runs [action] as soon as a call detaches, before [inner] makes it a task: a moment a real `close()`
 * can only hit by chance.
 */
@OptIn(KtMcpxExtensionApi::class)
private class AsItDetaches(private val inner: BridgeExtension, private val action: suspend (DetachedCall) -> Unit) : BridgeExtension by inner {
    override suspend fun toolCall(request: ExtensionRequest, tool: Tool?, detach: Detach): ExtensionReply? =
        inner.toolCall(request, tool) { window -> detach.start(window).also { if (it is DetachedStart.Running) action(it.call) } }
}

// --- the server under test ---------------------------------------------------------------------

private fun server(): Server = Server(
    serverInfo = Implementation(name = "tasks-test", version = "1"),
    options = ServerOptions(capabilities = ServerCapabilities(tools = ServerCapabilities.Tools(listChanged = false))),
).apply {
    addTool(Tool(name = "plain", inputSchema = ToolSchema())) { text("plain") }
    taskTool("slow", TaskSupport.Optional) { request -> sleep(request) }
    taskTool("required_fast", TaskSupport.Required) { text("fast") }
    taskTool("required_slow", TaskSupport.Required) { request -> sleep(request) }
    taskTool("failing", TaskSupport.Required) {
        delay(300)
        CallToolResult(content = listOf(TextContent("it broke")), isError = true)
    }
    taskTool("crashing", TaskSupport.Required) {
        delay(300)
        throw Error("panic")
    }
    taskTool("confirm", TaskSupport.Optional) {
        delay(300)
        text("confirmed: ${elicit("Sure?")}")
    }
    taskTool("url_ask", TaskSupport.Optional) {
        delay(300)
        val answer = createElicitation(message = "Sign in", elicitationId = "e-1", url = "https://example.com/login")
        text("action=${answer.action}")
    }
    taskTool("url_throw", TaskSupport.Optional) {
        delay(300)
        throw UrlElicitationRequiredException(listOf(ElicitRequestURLParams("Authorize", "e-1", "https://example.com/oauth")))
    }
    taskTool("two_questions", TaskSupport.Optional) {
        delay(300)
        val answers = coroutineScope { listOf(async { elicit("First?") }, async { elicit("Second?") }).awaitAll() }
        text("answers: ${answers.size}")
    }
    taskTool("ask_then_work", TaskSupport.Required) {
        val name = elicit("Your name?", key = "user_name")
        delay(300)
        text("Hello, $name")
    }
    taskTool("progress", TaskSupport.Optional) { request ->
        report(request, 0.0, 3.0)
        delay(300)
        report(request, 1.0, 3.0)
        delay(300)
        report(request, 2.0, 3.0, "almost there")
        delay(300)
        text("done")
    }
    taskTool("chatty", TaskSupport.Optional) { request ->
        delay(200)
        for (step in 1..20) {
            report(request, step.toDouble(), 20.0)
            delay(10)
        }
        delay(1000)
        text("chatty")
    }
}

/** Reports progress the way SDK handlers do: only when the request carries a progress token. */
private suspend fun ClientConnection.report(request: CallToolRequest, progress: Double, total: Double?, message: String? = null) {
    val token = request.params.meta?.progressToken ?: return
    notification(ProgressNotification(ProgressNotificationParams(token, progress, total, message)))
}

private fun Server.taskTool(name: String, support: TaskSupport, handler: suspend ClientConnection.(CallToolRequest) -> CallToolResult) =
    addTool(Tool(name = name, inputSchema = ToolSchema(), execution = ToolExecution(taskSupport = support)), handler)

private fun text(value: String) = CallToolResult(content = listOf(TextContent(value)))

/** Sleeps for the `seconds` argument (0 when absent) and says so. */
private suspend fun sleep(request: CallToolRequest): CallToolResult {
    val seconds = request.arguments?.get("seconds")?.jsonPrimitive?.content?.toDouble() ?: 0.0
    delay((seconds * 1000).toLong())
    return text("slept $seconds")
}

/** Asks one form question and returns the `answer` field. */
private suspend fun ClientConnection.elicit(message: String, key: String? = null): String? {
    val result = createElicitation(
        ElicitRequest(
            ElicitRequestFormParams(
                message = message,
                requestedSchema = ElicitRequestParams.RequestedSchema(properties = mapOf("answer" to StringSchema())),
                meta = key?.let { RequestMeta(buildJsonObject { put("app.oreshkov.ktmcpx/inputKey", it) }) },
            ),
        ),
    )
    return (result.content?.get("answer") as? JsonPrimitive)?.content
}

// --- requests and replies -----------------------------------------------------------------------

private val DECLARING: JsonObject = buildJsonObject {
    put("extensions", buildJsonObject { put(ModernTasks.EXTENSION_ID, JsonObject(emptyMap())) })
    put("elicitation", buildJsonObject { put("form", JsonObject(emptyMap())) })
}

private fun body(method: String, params: JsonObject = JsonObject(emptyMap()), capabilities: JsonObject = DECLARING): String =
    buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", 1)
        put("method", method)
        put("params", JsonObject(params + ("_meta" to buildJsonObject {
            put(ModernMetaKeys.PROTOCOL_VERSION, ModernProtocol.VERSION)
            put(ModernMetaKeys.CLIENT_CAPABILITIES, capabilities)
        })))
    }.toString()

/** The headers a correct HTTP client sends for [text]. */
private fun headersFor(text: String): ModernHeaders {
    val json = Json.parseToJsonElement(text).jsonObject
    val method = json["method"]!!.jsonPrimitive.content
    val params = json["params"]!!.jsonObject
    val name = when (method) {
        "tools/call" -> params.string("name")
        "tasks/get", "tasks/update", "tasks/cancel" -> params.string("taskId")
        else -> null
    }
    return ModernHeaders(method, name, ModernProtocol.VERSION)
}

private suspend fun ModernBridge.call(
    method: String,
    params: JsonObject = JsonObject(emptyMap()),
    capabilities: JsonObject = DECLARING,
    caller: String? = null,
    onNotification: suspend (JsonObject) -> Unit = {},
) = body(method, params, capabilities).let { handle(it, headersFor(it), caller, onNotification).response }

private suspend fun ModernBridge.tool(
    name: String,
    seconds: Double? = null,
    capabilities: JsonObject = DECLARING,
    extra: JsonObject = JsonObject(emptyMap()),
    caller: String? = null,
) = call(
    "tools/call",
    JsonObject(
        buildJsonObject {
            put("name", name)
            put("arguments", buildJsonObject { if (seconds != null) put("seconds", seconds) })
        } + extra,
    ),
    capabilities,
    caller,
)

/** Polls `tasks/get` until the task reaches one of [statuses] and passes [check]. */
private suspend fun ModernBridge.awaitStatus(
    taskId: String,
    vararg statuses: String,
    timeout: Duration = 5.seconds,
    caller: String? = null,
    check: (JsonObject) -> Boolean = { true },
): JsonObject = withTimeout(timeout) {
    var result = call("tasks/get", task(taskId), caller = caller).result
    while (result.string("status") !in statuses || !check(result)) {
        delay(20)
        result = call("tasks/get", task(taskId), caller = caller).result
    }
    result
}

private fun task(taskId: String) = buildJsonObject { put("taskId", taskId) }

private const val SUBSCRIPTION_ID = "io.modelcontextprotocol/subscriptionId"

/** `subscriptions/listen` params asking for the tasks [ids]. */
private fun taskIds(vararg ids: String) = buildJsonObject {
    put("notifications", buildJsonObject { put("taskIds", JsonArray(ids.map(::JsonPrimitive))) })
}

private suspend fun Channel<JsonObject>.next(): JsonObject = withTimeout(5.seconds) { receive() }

private const val UNKNOWN_ID = "no-such-task"

/** Opens a `subscriptions/listen` stream as [caller] and returns what its acknowledgement names, then closes it. */
private suspend fun ModernBridge.listenAck(params: JsonObject, caller: String? = null): JsonElement? = coroutineScope {
    val events = Channel<JsonObject>(Channel.UNLIMITED)
    val listening = launch { call("subscriptions/listen", params, caller = caller) { events.send(it) } }
    val ack = events.next()
    listening.cancel()
    assertEquals("notifications/subscriptions/acknowledged", ack.string("method"))
    ack.params["notifications"]
}

private val JsonObject.params: JsonObject get() = this["params"]!!.jsonObject

private fun update(taskId: String, vararg answers: Pair<String, JsonObject>) = buildJsonObject {
    put("taskId", taskId)
    put("inputResponses", JsonObject(answers.toMap()))
}

private fun accept(answer: String) = buildJsonObject {
    put("action", "accept")
    put("content", buildJsonObject { put("answer", answer) })
}

private val ModernReply.response: ModernReply.Response get() = this as ModernReply.Response
private val ModernReply.Response.result: JsonObject get() = message["result"]!!.jsonObject
private val ModernReply.Response.error: JsonObject get() = message["error"]!!.jsonObject
private val ModernReply.Response.code: Int get() = error["code"]!!.jsonPrimitive.int
private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
private val JsonObject.text: String? get() = (this["content"]?.jsonArray?.firstOrNull() as? JsonObject)?.string("text")
