package app.oreshkov.ktmcpx.stdio

import app.oreshkov.ktmcpx.fixture.fixtureBridge
import app.oreshkov.ktmcpx.fixture.fixtureServer
import app.oreshkov.ktmcpx.testing.ModernContract
import app.oreshkov.ktmcpx.testing.ModernResponse
import app.oreshkov.ktmcpx.testing.ModernTestClient
import app.oreshkov.ktmcpx.testing.ModernTestTransport
import app.oreshkov.ktmcpx.testing.ToolProbe
import app.oreshkov.ktmcpx.testing.withModernStdioClient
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
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class StdioContractTest {
    @Test
    fun `the fixture server passes the contract kit over stdio`() = runBlocking {
        withTimeout(30.seconds) {
            val server = fixtureServer()
            withModernStdioClient(server, fixtureBridge(server)) { client ->
                assertFalse(client.transport.isHttp)
                val report = ModernContract.verify(client, ToolProbe("test_simple_text"))
                report.assertPassed()
                assertTrue(report.checks.none { "HTTP" in it.name || "Mcp-" in it.name }, report.toString())
                assertTrue(report.checks.any { it.name.startsWith("tasks/get of an unknown task") }, report.toString())
            }
        }
    }

    @Test
    fun `the contract kit waits in real time under runTest`() = runTest(timeout = 30.seconds) {
        val server = fixtureServer()
        withModernStdioClient(server, fixtureBridge(server)) { client ->
            ModernContract.verify(client, ToolProbe("test_simple_text")).assertPassed()
        }
    }

    @Test
    fun `the probe check fails when the tool reports isError`() = runBlocking {
        withTimeout(30.seconds) {
            withModernStdioClient(fixtureServer()) { client ->
                val failures = ModernContract.verify(client, ToolProbe("test_error_handling")).failures
                assertEquals(listOf("tools/call of test_error_handling answers in the modern envelope"), failures.map { it.name })
                assertTrue("the probe tool reported isError" in failures.single().detail, failures.single().detail)
            }
        }
    }

    @Test
    fun `a task runs over stdio`() = runBlocking {
        withTimeout(30.seconds) {
            val server = fixtureServer()
            withModernStdioClient(server, fixtureBridge(server)) { stdio ->
                val capabilities = buildJsonObject {
                    put("extensions", buildJsonObject { put(ModernTestClient.TASKS_EXTENSION_ID, buildJsonObject {}) })
                }
                val client = ModernTestClient(stdio.transport, clientCapabilities = capabilities)
                val created = client.callTool("slow_compute", buildJsonObject {
                    put("seconds", 1)
                    put("label", "stdio")
                })
                assertEquals("task", created["resultType"]?.jsonPrimitive?.content)
                val done = client.awaitTask(created["taskId"]!!.jsonPrimitive.content)
                assertEquals("completed", done["status"]?.jsonPrimitive?.content)
            }
        }
    }

    @Test
    fun `a server that broadcasts to every session passes the notification checks over stdio`() = runBlocking {
        withTimeout(30.seconds) {
            withModernStdioClient(broadcastingServer()) { client ->
                ModernContract.verify(client, ToolProbe("broadcast")).assertPassed()
            }
        }
    }

    @Test
    fun `the notification checks fail when an answer carries what its request did not ask for`() = runBlocking {
        withTimeout(30.seconds) {
            withModernStdioClient(fixtureServer()) { client ->
                val leaking = ModernTestClient(LeakingTransport(client.transport))
                val failed = ModernContract.verify(leaking).failures.map { it.name }
                assertEquals(
                    listOf(
                        "a notification gets no answer",
                        "no answer carries a log message its request did not ask for",
                        "no answer carries a list_changed or resources/updated notification",
                    ),
                    failed,
                )
            }
        }
    }

    @Test
    fun `stdio answers keep notifications before the response`() = runBlocking {
        withTimeout(30.seconds) {
            withModernStdioClient(fixtureServer()) { client ->
                val meta = JsonObject(client.defaultMeta() + ("progressToken" to kotlinx.serialization.json.JsonPrimitive("p1")))
                val response = client.send("tools/call", buildJsonObject { put("name", "test_tool_with_progress") }, meta = meta)

                assertEquals(0, response.status)
                assertEquals(List(3) { "notifications/progress" }, response.notifications.map { it["method"].toString().trim('"') })
                assertEquals("complete", response.result!!["resultType"].toString().trim('"'))
            }
        }
    }
}

/** Puts a log message and a list change in front of every answer, as a leaking bridge would. */
private class LeakingTransport(private val inner: ModernTestTransport) : ModernTestTransport {
    override val isHttp: Boolean get() = inner.isHttp

    override suspend fun send(body: String, headers: Map<String, String?>): ModernResponse {
        val leaked = listOf(
            notification("notifications/message"),
            notification("notifications/tools/list_changed"),
        )
        return ModernResponse.ofLines(leaked + inner.send(body, headers).messages)
    }

    private fun notification(method: String) = buildJsonObject {
        put("jsonrpc", "2.0")
        put("method", method)
    }
}
