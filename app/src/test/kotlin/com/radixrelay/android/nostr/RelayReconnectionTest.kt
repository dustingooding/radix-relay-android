package com.radixrelay.android.nostr

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.WebSocket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.UnknownHostException
import kotlin.random.Random

@OptIn(ExperimentalCoroutinesApi::class)
class RelayReconnectionTest {
    /** All attempts to reach the first default relay */
    private val sockets = mutableListOf<FakeSocket>()

    /** All attempts to reach the second default relay */
    private val otherSockets = mutableListOf<FakeSocket>()

    private fun TestScope.relayManager(randomFraction: Double = 0.0) = NostrRelayManager(
        webSocketFactory = {
            WebSocket.Factory { request, listener ->
                FakeSocket(request, listener).also {
                    when (request.url.host) {
                        "relay.damus.io" -> sockets += it
                        "relay.primal.net" -> otherSockets += it
                    }
                }
            }
        },
        scope = backgroundScope,
        random = FixedRandom(randomFraction),
        clockMs = { currentTime },
        unixTimeMs = { START_UNIX_TIME_MS + currentTime }
    )

    private class FixedRandom(private val fraction: Double) : Random() {
        override fun nextBits(bitCount: Int) = 0
        override fun nextDouble() = fraction
    }

    private fun TestScope.connectedRelayManager() = relayManager().also {
        it.connect()
        runCurrent()
        sockets.single().open()
    }

    private fun TestScope.waitForRetry() {
        advanceTimeBy(LONGEST_RETRY_DELAY_MS)
        runCurrent()
    }

    /** The time until the next attempt to reach the relay */
    private fun TestScope.measureRetryDelay(): Long {
        val attempts = sockets.size
        val start = currentTime
        while (sockets.size == attempts) {
            advanceTimeBy(1)
            runCurrent()
        }
        return currentTime - start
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
    fun `retry delay doubles up to five minutes`() = runTest {
        relayManager().connect()
        runCurrent()

        val delays = List(10) {
            sockets.last().refuse()
            measureRetryDelay()
        }

        assertEquals(
            listOf<Long>(1_000, 2_000, 4_000, 8_000, 16_000, 32_000, 64_000, 128_000, 256_000, 300_000),
            delays
        )
    }

    @Test
    fun `retry delay is randomly up to a quarter longer`() = runTest {
        relayManager(randomFraction = 0.5).connect()
        runCurrent()

        sockets.last().refuse()

        assertEquals(1_125, measureRetryDelay())
    }

    @Test
    fun `reset does not shorten the delay for a relay that refuses us`() = runTest {
        val relays = relayManager()
        relays.connect()
        runCurrent()
        repeat(3) {
            sockets.last().refuse()
            measureRetryDelay()
        }
        sockets.last().refuse()
        advanceTimeBy(3_000)

        relays.resetAllConnections()
        assertEquals(5_000, measureRetryDelay())

        sockets.last().refuse()
        assertEquals(16_000, measureRetryDelay())
    }

    @Test
    fun `connecting again does not shorten the delay for a relay that refuses us`() = runTest {
        val relays = relayManager()
        relays.connect()
        runCurrent()
        sockets.last().refuse()

        relays.connect()
        runCurrent()

        assertEquals(1, sockets.size)
        assertEquals(1_000, measureRetryDelay())
    }

    @Test
    fun `new network retries at once and restarts the delay for a relay that was out of reach`() = runTest {
        val relays = relayManager()
        relays.connect()
        runCurrent()
        repeat(5) {
            sockets.last().fail(UnknownHostException("no network"))
            measureRetryDelay()
        }
        sockets.last().fail(UnknownHostException("no network"))

        relays.onNetworkChanged()
        runCurrent()
        assertEquals(7, sockets.size)

        sockets.last().fail(UnknownHostException("not ready yet"))
        assertEquals(1_000, measureRetryDelay())
    }

    @Test
    fun `relay that accepted us again starts with a short delay`() = runTest {
        val relays = relayManager()
        relays.connect()
        runCurrent()
        repeat(4) {
            sockets.last().refuse()
            measureRetryDelay()
        }
        sockets.last().open()

        relays.resetAllConnections()
        runCurrent()

        assertEquals(6, sockets.size)
        sockets.last().refuse()
        assertEquals(1_000, measureRetryDelay())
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
    fun `reset does not connect relays that nobody asked for`() = runTest {
        relayManager().resetAllConnections()
        runCurrent()

        assertTrue(sockets.isEmpty())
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
    fun `event sent while the connection opens goes out once`() = runTest {
        val relays = relayManager()
        relays.connect()
        runCurrent()

        relays.sendEvent(event)
        runCurrent()
        sockets.last().open()
        runCurrent()

        assertEquals(1, sockets.last().timesSent(event))
    }

    @Test
    fun `event sent just as the connection opens goes out once`() = runTest {
        val relays = relayManager()
        relays.connect()
        runCurrent()

        relays.sendEvent(event)
        sockets.last().open()
        runCurrent()

        assertEquals(1, sockets.last().timesSent(event))
    }

    @Test
    fun `event sent while the connection opens is kept when it fails`() = runTest {
        val relays = relayManager()
        relays.connect()
        runCurrent()
        relays.sendEvent(event)
        runCurrent()

        sockets.last().fail(IOException("connection lost"))
        waitForRetry()
        sockets.last().open()
        runCurrent()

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
    fun `end of stored events tells when the subscription was opened on that connection`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val manager = connectedRelayManager()
        val openedAt = mutableListOf<Long>()
        val firstOpening = START_UNIX_TIME_MS + currentTime
        manager.subscribe(NostrFilter(), "messages", handler = {}, onEndOfStoredEvents = openedAt::add)
        runCurrent()

        advanceTimeBy(5_000)
        sockets.single().endStoredEvents("messages")
        runCurrent()
        sockets.single().fail(IOException())
        waitForRetry()
        val secondOpening = START_UNIX_TIME_MS + currentTime
        sockets.last().open()
        advanceTimeBy(5_000)
        sockets.last().endStoredEvents("messages")
        runCurrent()

        assertEquals(listOf(firstOpening, secondOpening), openedAt)
        Dispatchers.resetMain()
    }

    @Test
    fun `relay for one purpose never sees a subscription for another`() = runTest {
        val manager = relayManager()
        manager.connect()
        runCurrent()
        manager.subscribe(NostrFilter(), "account", {}, targetRelayUrls = listOf("wss://relay.primal.net"))
        manager.subscribe(NostrFilter(), "location", {}, targetRelayUrls = listOf("wss://relay.damus.io"))

        sockets.single().open()
        otherSockets.single().open()
        runCurrent()

        assertFalse(sockets.single().sentText.any { "account" in it })
        assertFalse(otherSockets.single().sentText.any { "location" in it })
    }

    @Test
    fun `relay with two purposes keeps the location chat after a reconnection`() = runTest {
        val manager = connectedRelayManager()
        manager.subscribe(NostrFilter(), "account", {}, targetRelayUrls = NostrRelayManager.defaultRelays())
        manager.subscribe(NostrFilter(), "location", {}, targetRelayUrls = listOf("wss://relay.damus.io"))
        manager.subscribe(NostrFilter(), "location messages", {})
        runCurrent()

        sockets.single().fail(IOException("lost"))
        waitForRetry()
        sockets.last().open()
        runCurrent()

        assertEquals(2, sockets.size)
        sockets.forEach { socket ->
            listOf("account", "location", "location messages").forEach { id ->
                assertEquals(1, socket.sentText.count { "\"$id\"" in it })
            }
        }
    }

    @Test
    fun `prepared event is sent once per connection, no matter how often it is handed over`() = runTest {
        val relays = connectedRelayManager()

        repeat(2) { relays.sendPreparedEvent(event, NostrRelayManager.defaultRelays()) }
        runCurrent()

        assertEquals(1, sockets.last().timesSent(event))
    }

    @Test
    fun `prepared event waits on a new connection until it is handed over again`() = runTest {
        val relays = connectedRelayManager()
        relays.sendPreparedEvent(event, NostrRelayManager.defaultRelays())
        runCurrent()

        relays.onNetworkChanged()
        runCurrent()
        sockets.last().open()
        runCurrent()
        assertEquals(0, sockets.last().timesSent(event))

        relays.sendPreparedEvent(event, NostrRelayManager.defaultRelays())
        runCurrent()
        assertEquals(1, sockets.last().timesSent(event))
    }

    @Test
    fun `prepared event that one relay accepted goes to the others by itself`() = runTest {
        val relays = relayManager()
        relays.connect()
        runCurrent()
        otherSockets.single().open()
        sockets.last().fail(IOException())
        relays.sendPreparedEvent(event, NostrRelayManager.defaultRelays())
        runCurrent()
        otherSockets.single().accept(event)

        waitForRetry()
        sockets.last().open()

        assertEquals(2, sockets.size)
        assertEquals(1, sockets.last().timesSent(event))
    }

    @Test
    fun `cancelled event is not sent on the next connection`() = runTest {
        val relays = connectedRelayManager()
        relays.sendEvent(event)
        runCurrent()

        relays.cancelEvent(event.id)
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

        const val LONGEST_RETRY_DELAY_MS = 375_000L
        const val START_UNIX_TIME_MS = 1_800_000_000_000L
    }
}
