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
        override fun request() = request
        override fun queueSize() = 0L
        override fun send(text: String) = true
        override fun send(bytes: ByteString) = true
        override fun close(code: Int, reason: String?) = true
        override fun cancel() = Unit

        fun open() = listener.onOpen(
            this,
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(101).message("").build()
        )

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

    private companion object {
        const val LONGEST_RETRY_DELAY_MS = 300_000L
    }
}
