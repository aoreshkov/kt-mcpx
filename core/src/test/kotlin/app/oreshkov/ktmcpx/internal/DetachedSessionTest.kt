package app.oreshkov.ktmcpx.internal

import app.oreshkov.ktmcpx.extension.DetachedState
import app.oreshkov.ktmcpx.testServer
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ElicitRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.StringSchema
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class DetachedSessionTest {
    @Test
    fun `a call that fails as its window passes ends failed, not running`() = runTest {
        val window = 100.milliseconds
        // On the test scheduler, the failure lands after the window's timeout fired and before the
        // session decides to detach: the gap a failure used to fall into.
        val session = DetachedSession(
            server = testServer(),
            scope = backgroundScope,
            clientCapabilities = JsonObject(emptyMap()),
            clientInfo = null,
            inputWindow = 50.milliseconds,
            decide = { error("The call asks nothing") },
            relay = {},
            ended = { outcome -> DetachedState.Failed(assertIs<SyntheticOutcome.Aborted>(outcome).error) },
            openSession = {
                delay(window)
                throw IllegalStateException("The session broke")
            },
        )

        assertIs<DetachedOutcome.Running>(session.start(TOOL_CALL, window))
        val failed = assertIs<DetachedState.Failed>(session.state.value)
        assertEquals("Internal error: The session broke", failed.error["message"]?.jsonPrimitive?.content)
    }

    @Test
    fun `a cancelled call has no question waiting, even one it held`() = runBlocking {
        val ask = CompletableDeferred<Unit>()
        val server = testServer {
            addTool(Tool(name = "ask", inputSchema = ToolSchema())) {
                ask.await()
                createElicitation("Name?", ElicitRequestParams.RequestedSchema(properties = mapOf("name" to StringSchema())))
                CallToolResult(content = listOf(TextContent("answered")))
            }
        }
        val scope = CoroutineScope(SupervisorJob())
        try {
            val session = DetachedSession(
                server = server,
                scope = scope,
                clientCapabilities = buildJsonObject { put("elicitation", JsonObject(emptyMap())) },
                clientInfo = null,
                inputWindow = 50.milliseconds,
                decide = { ServerRequestDecision.Ask("name", it) },
                relay = {},
                ended = { DetachedState.Failed(JsonObject(emptyMap())) },
            )
            val askCall = buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", 1)
                put("method", "tools/call")
                put("params", buildJsonObject { put("name", "ask") })
            }
            assertIs<DetachedOutcome.Running>(session.start(askCall, 50.milliseconds))
            ask.complete(Unit)
            withTimeout(5.seconds) {
                session.state.first { it is DetachedState.Running && "name" in it.inputRequests }
            }

            session.cancel()

            assertIs<DetachedState.Cancelled>(session.state.value)
            assertFalse(session.answer("name", buildJsonObject { put("action", "decline") }))
        } finally {
            scope.cancel()
        }
    }

    private companion object {
        val TOOL_CALL = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", 1)
            put("method", "tools/call")
            put("params", buildJsonObject { put("name", "echo") })
        }
    }
}
