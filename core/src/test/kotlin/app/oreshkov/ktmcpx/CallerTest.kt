package app.oreshkov.ktmcpx

import app.oreshkov.ktmcpx.extension.BridgeExtension
import app.oreshkov.ktmcpx.extension.Detach
import app.oreshkov.ktmcpx.extension.ExtensionReply
import app.oreshkov.ktmcpx.extension.ExtensionRequest
import app.oreshkov.ktmcpx.extension.KtMcpxExtensionApi
import app.oreshkov.ktmcpx.extension.ListenStream
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/** Records the caller of every request it is shown. */
@OptIn(KtMcpxExtensionApi::class)
private class CallerRecorder : BridgeExtension {
    val seen = CopyOnWriteArrayList<Pair<String, String?>>()

    override val id: String get() = "test/caller"
    override val methods: Map<String, String?> get() = mapOf(METHOD to null)
    override val listenFilters: Set<String> get() = setOf(FILTER)

    override suspend fun handle(request: ExtensionRequest): ExtensionReply {
        seen += "handle" to request.caller
        return ExtensionReply.Result(buildJsonObject { put("resultType", "complete") })
    }

    override suspend fun toolCall(request: ExtensionRequest, tool: Tool?, detach: Detach): ExtensionReply? {
        seen += "toolCall" to request.caller
        return null
    }

    override suspend fun listen(request: ExtensionRequest, stream: ListenStream): ExtensionReply {
        seen += "listen" to request.caller
        return ExtensionReply.Result(JsonObject(emptyMap()))
    }

    companion object {
        const val METHOD = "test/caller"
        const val FILTER = "callerProbe"
    }
}

class CallerTest {
    @Test
    fun `the caller reaches an extension's handle, toolCall and listen`() = runBlocking {
        val recorder = CallerRecorder()
        val bridge = ModernBridge(testServer()) { install(recorder) }

        val method = body(CallerRecorder.METHOD)
        assertEquals(200, bridge.handle(method, headersFor(method), caller = "alice").response.httpStatus)
        val call = toolCall("echo")
        assertEquals(200, bridge.handle(call, headersFor(call), caller = "alice").response.httpStatus)
        val filter = buildJsonObject { put("notifications", buildJsonObject { put(CallerRecorder.FILTER, true) }) }
        val listen = body("subscriptions/listen", filter)
        val listening = async { bridge.handle(listen, headersFor(listen), caller = "bob") }
        withTimeout(5.seconds) { while (recorder.seen.none { it.first == "listen" }) delay(10) }
        bridge.close()
        withTimeout(5.seconds) { listening.await() }

        assertEquals(listOf("handle" to "alice", "toolCall" to "alice", "listen" to "bob"), recorder.seen.toList())
    }

    @Test
    fun `without a caller an extension sees null`() = runBlocking {
        val recorder = CallerRecorder()
        val bridge = ModernBridge(testServer()) { install(recorder) }

        val method = body(CallerRecorder.METHOD)
        bridge.handle(method, headersFor(method))
        bridge.handle(toolCall("echo"), null) { }

        assertEquals(listOf("handle" to null, "toolCall" to null), recorder.seen.toList())
    }
}
