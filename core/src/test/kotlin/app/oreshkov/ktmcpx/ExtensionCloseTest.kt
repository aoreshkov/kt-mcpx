package app.oreshkov.ktmcpx

import app.oreshkov.ktmcpx.extension.BridgeExtension
import app.oreshkov.ktmcpx.extension.ExtensionReply
import app.oreshkov.ktmcpx.extension.ExtensionRequest
import app.oreshkov.ktmcpx.extension.KtMcpxExtensionApi
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals

/** Counts its [close] calls. */
@OptIn(KtMcpxExtensionApi::class)
private class CloseCounter : BridgeExtension {
    val closes = AtomicInteger()

    override val id: String get() = "test/close"
    override val methods: Map<String, String?> get() = emptyMap()

    override suspend fun handle(request: ExtensionRequest): ExtensionReply = error("No methods")

    override suspend fun close() {
        closes.incrementAndGet()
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
}
