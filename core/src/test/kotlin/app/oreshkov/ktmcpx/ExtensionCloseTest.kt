package app.oreshkov.ktmcpx

import app.oreshkov.ktmcpx.extension.BridgeExtension
import app.oreshkov.ktmcpx.extension.ExtensionReply
import app.oreshkov.ktmcpx.extension.ExtensionRequest
import app.oreshkov.ktmcpx.extension.KtMcpxExtensionApi
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Counts its [close] calls, and throws [failure] from each when it is set. */
@OptIn(KtMcpxExtensionApi::class)
private class CloseCounter(override val id: String = "test/close", private val failure: String? = null) : BridgeExtension {
    val closes = AtomicInteger()

    override val methods: Map<String, String?> get() = emptyMap()

    override suspend fun handle(request: ExtensionRequest): ExtensionReply = error("No methods")

    override suspend fun close() {
        closes.incrementAndGet()
        failure?.let { throw IllegalStateException(it) }
    }
}

class ExtensionCloseTest {
    @Test
    fun `closing the bridge again does not close its extensions again`() = runBlocking {
        val counter = CloseCounter()
        val bridge = ModernBridge(testServer()) { install(counter) }

        bridge.close()
        bridge.close()

        assertEquals(1, counter.closes.get())
    }

    @Test
    fun `an extension whose close throws does not keep the others open`() = runBlocking {
        val first = CloseCounter("test/first", failure = "first broke")
        val second = CloseCounter("test/second")
        val third = CloseCounter("test/third", failure = "third broke")
        val bridge = ModernBridge(testServer()) {
            install(first)
            install(second)
            install(third)
        }

        val thrown = assertFailsWith<IllegalStateException> { bridge.close() }

        assertEquals(listOf(1, 1, 1), listOf(first, second, third).map { it.closes.get() })
        assertEquals("first broke", thrown.message)
        assertEquals(listOf("third broke"), thrown.suppressed.map { it.message })
    }
}
