package com.radixrelay.android.nostr

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.UnknownHostException

@OptIn(ExperimentalCoroutinesApi::class)
class RelayReconnectionTest {
    private class FakeSocket(private val request: Request, private val listener: WebSocketListener) : WebSocket {
        val sentText = mutableListOf<String>()

        override fun request() = request
        override fun queueSize() = 0L
        override fun send(text: String) = sentText.add(text)
        override fun send(bytes: ByteString) = true
        override fun close(code: Int, reason: String?) = true
        override fun cancel() = Unit

        fun open() = listener.onOpen(
            this,
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(101).message("").build()
        )

        fun accept(event: NostrEvent) = listener.onMessage(this, """["OK","${event.id}",true,""]""")
        fun timesSent(event: NostrEvent) = sentText.count { event.id in it }
        fun finishClosing() = listener.onClosed(this, 1000, "")
        fun fail(error: Throwable) = listener.onFailure(this, error, null)
    }

    /** All attempts to reach the first default relay */
    private val sockets = mutableListOf<FakeSocket>()

    private fun TestScope.relayManager() = NostrRelayManager(
        webSocketFactory = {
            WebSocket.Factory { request, listener ->
                FakeSocket(request, listener).also {
                    if (request.url.host == "relay.damus.io") sockets += it
                }
            }
        },
        scope = backgroundScope
    )

    private fun TestScope.connectedRelayManager() = relayManager().also {
        it.connect()
        runCurrent()
        sockets.single().open()
    }

    private fun TestScope.waitForRetry() {
        advanceTimeBy(LONGEST_RETRY_DELAY_MS)
        runCurrent()
    }

    @Test
    fun `failed name lookup is retried`() = runTest {
        relayManager().connect()
        runCurrent()

        sockets.single().fail(UnknownHostException("Unable to resolve host \"relay.damus.io\""))
        waitForRetry()

        assertEquals(2, sockets.size)
    }

    @Test
    fun `retries never stop`() = runTest {
        relayManager().connect()
        runCurrent()

        repeat(20) {
            sockets.last().fail(IOException("refused"))
            waitForRetry()
        }

        assertEquals(21, sockets.size)
    }

    @Test
    fun `new network replaces the connection at once`() = runTest {
        val relays = connectedRelayManager()

        relays.onNetworkChanged()
        assertFalse(relays.isConnected.value)
        runCurrent()
        sockets.last().open()

        assertEquals(2, sockets.size)
        assertTrue(relays.isConnected.value)
    }

    @Test
    fun `replaced connection does not disturb the new one when it closes`() = runTest {
        val relays = connectedRelayManager()
        relays.onNetworkChanged()
        runCurrent()
        sockets.last().open()

        sockets.first().finishClosing()
        waitForRetry()

        assertEquals(2, sockets.size)
        assertTrue(relays.isConnected.value)
    }

    @Test
    fun `new network does not add a second series of retries`() = runTest {
        val relays = relayManager()
        relays.connect()
        runCurrent()
        sockets.last().fail(IOException("refused"))
        relays.onNetworkChanged()
        runCurrent()
        sockets.last().fail(IOException("refused"))

        waitForRetry()

        assertEquals(3, sockets.size)
    }

    @Test
    fun `new network does not connect relays that should be disconnected`() = runTest {
        val relays = relayManager()
        relays.onNetworkChanged()
        runCurrent()
        assertTrue(sockets.isEmpty())

        relays.connect()
        runCurrent()
        relays.disconnect()
        relays.onNetworkChanged()
        runCurrent()

        assertEquals(1, sockets.size)
    }

    @Test
    fun `event sent on a dead connection is sent again on the next one`() = runTest {
        val relays = connectedRelayManager()
        relays.sendEvent(event)
        runCurrent()
        assertEquals(1, sockets.last().timesSent(event))

        relays.onNetworkChanged()
        runCurrent()
        sockets.last().open()

        assertEquals(2, sockets.size)
        assertEquals(1, sockets.last().timesSent(event))
    }

    @Test
    fun `accepted event is not sent to the same relay again`() = runTest {
        val relays = connectedRelayManager()
        relays.sendEvent(event)
        runCurrent()
        sockets.last().accept(event)

        relays.onNetworkChanged()
        runCurrent()
        sockets.last().open()

        assertEquals(2, sockets.size)
        assertEquals(0, sockets.last().timesSent(event))
    }

    @Test
    fun `farewell goes only to open connections and is not kept`() = runTest {
        val relays = relayManager()
        relays.sendOnceIfConnected(event, NostrRelayManager.defaultRelays())
        relays.connect()
        runCurrent()
        relays.sendOnceIfConnected(event, NostrRelayManager.defaultRelays())
        sockets.last().open()
        assertEquals(0, sockets.last().timesSent(event))

        relays.sendOnceIfConnected(event, NostrRelayManager.defaultRelays())
        assertEquals(1, sockets.last().timesSent(event))

        relays.onNetworkChanged()
        runCurrent()
        sockets.last().open()
        assertEquals(0, sockets.last().timesSent(event))
    }

    private companion object {
        val event = NostrEvent(
            id = "e".repeat(64), pubkey = "a".repeat(64), createdAt = 1, kind = NostrKind.GIFT_WRAP,
            tags = emptyList(), content = "", sig = "b".repeat(128)
        )

        const val LONGEST_RETRY_DELAY_MS = 300_000L
    }
}
