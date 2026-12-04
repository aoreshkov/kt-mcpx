package app.oreshkov.ktmcpx.internal

import app.oreshkov.ktmcpx.extension.DetachedState
import app.oreshkov.ktmcpx.testServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds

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

    private companion object {
        val TOOL_CALL = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", 1)
            put("method", "tools/call")
            put("params", buildJsonObject { put("name", "echo") })
        }
    }
}
