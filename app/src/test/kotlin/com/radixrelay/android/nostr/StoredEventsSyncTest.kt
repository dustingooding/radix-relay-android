package com.radixrelay.android.nostr

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.WebSocket
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** How a subscription gets everything that each relay has stored for it */
@OptIn(ExperimentalCoroutinesApi::class)
class StoredEventsSyncTest {
    private val sockets = mutableMapOf<String, FakeSocket>()
    private val primal get() = sockets.getValue("relay.primal.net")
    private val ditto get() = sockets.getValue("relay.ditto.pub")

    private val syncs = mutableListOf<FakeSync>()
    private val received = mutableListOf<NostrEvent>()

    /** Asks for older events for as long as the test has times left */
    private class FakeSync(val relay: String, override val since: Long?, private val untils: MutableList<Long>) :
        StoredEventsSync {
        val pages = mutableListOf<List<NostrEvent>>()

        override fun onStoredEvents(events: List<NostrEvent>, requestOlder: (until: Long) -> Unit) {
            pages += events
            untils.removeFirstOrNull()?.let(requestOlder)
        }
    }

    private fun TestScope.subscribe(since: (relay: String) -> Long? = { null }, vararg untils: Long): NostrRelayManager {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val manager = NostrRelayManager(
            webSocketFactory = {
                WebSocket.Factory { request, listener ->
                    FakeSocket(request, listener).also { sockets[request.url.host] = it }
                }
            },
            scope = backgroundScope,
            clockMs = { currentTime }
        )
        manager.connect()
        runCurrent()
        manager.subscribeToMessages(since, untils)
        runCurrent()
        listOf(primal, ditto).forEach { it.open() }
        runCurrent()
        return manager
    }

    private fun NostrRelayManager.subscribeToMessages(since: (relay: String) -> Long?, untils: LongArray) = subscribe(
        filter = NostrFilter.lotlMessagesFor("key"),
        id = "messages",
        handler = received::add,
        targetRelayUrls = listOf("wss://relay.primal.net", "wss://relay.ditto.pub"),
        startSync = { relay -> FakeSync(relay, since(relay), untils.toMutableList()).also { syncs += it } }
    )

    private fun syncsWith(host: String) = syncs.filter { it.relay == "wss://$host" }

    private fun requests(socket: FakeSocket) = socket.sentText.filter { it.startsWith("""["REQ"""") }

    @After
    fun resetMain() = Dispatchers.resetMain()

    @Test
    fun `every relay is asked from its own start`() = runTest {
        subscribe(since = { relay -> if ("primal" in relay) 1_700_000_000 else null })

        assertEquals(
            listOf("""["REQ","messages",{"kinds":[1059],"since":1700000000,"#p":["key"]}]"""), requests(primal)
        )
        assertEquals(listOf("""["REQ","messages",{"kinds":[1059],"#p":["key"]}]"""), requests(ditto))
    }

    @Test
    fun `new connection starts a new sync`() = runTest {
        var start = 1_700_000_000L
        subscribe(since = { start })

        start = 1_800_000_000
        primal.fail(IOException("lost"))
        advanceTimeBy(2_000)
        runCurrent()
        primal.open()

        assertTrue("1800000000" in requests(primal).last())
    }

    @Test
    fun `page holds events that another relay delivered before, but the handler gets them once`() = runTest {
        subscribe()
        val event = message(1)

        primal.deliver(event, "messages")
        ditto.deliver(event, "messages")
        listOf(primal, ditto).forEach { it.endStoredEvents("messages") }
        runCurrent()

        assertEquals(listOf(listOf(event)), syncsWith("relay.primal.net").last().pages)
        assertEquals(listOf(listOf(event)), syncsWith("relay.ditto.pub").last().pages)
        assertEquals(listOf(event), received)
    }

    @Test
    fun `older events are requested from the same relay while the subscription stays open`() = runTest {
        subscribe(since = { 1_000 }, 5_000, 3_000)
        val (newest, older, oldest, live) = List(4) { message(10 + it) }

        primal.deliver(newest, "messages")
        primal.endStoredEvents("messages")
        runCurrent()
        assertTrue(""""since":1000,"until":5000""" in requests(primal).last())
        primal.deliver(older, "messages-older")
        primal.endStoredEvents("messages-older")
        runCurrent()
        assertTrue(""""since":1000,"until":3000""" in requests(primal).last())
        primal.deliver(oldest, "messages-older")
        primal.endStoredEvents("messages-older")
        primal.deliver(live, "messages")
        runCurrent()

        assertEquals(listOf(listOf(newest), listOf(older), listOf(oldest)), syncsWith("relay.primal.net").last().pages)
        assertEquals(listOf(newest, older, oldest, live), received)
        assertEquals(3, requests(primal).size)
        assertEquals(2, primal.sentText.count { it == """["CLOSE","messages-older"]""" })
        assertEquals(1, requests(ditto).size)
    }

    @Test
    fun `subscription that ended asks for nothing older`() = runTest {
        val manager = subscribe(since = { null }, 5_000)

        primal.endStoredEvents("messages")
        manager.unsubscribe("messages")
        runCurrent()

        assertEquals(1, requests(primal).size)
    }

    @Test
    fun `answer to a replaced request does not end the sync of the new one`() = runTest {
        val manager = subscribe()
        manager.subscribeToMessages({ null }, longArrayOf())
        runCurrent()
        val sync = syncsWith("relay.primal.net").last()

        primal.endStoredEvents("messages")
        runCurrent()
        assertTrue(sync.pages.isEmpty())

        val event = message(20)
        primal.deliver(event, "messages")
        primal.endStoredEvents("messages")
        runCurrent()
        assertEquals(listOf(listOf(event)), sync.pages)
    }

    /** Numbers differ between tests, because the app remembers known events across relay managers */
    private fun message(number: Int) = NostrEvent(
        id = "5c" + number.toString().padStart(62, '0'), pubkey = "b".repeat(64), createdAt = 1,
        kind = NostrKind.GIFT_WRAP, tags = listOf(listOf("p", "key")), content = "", sig = "c".repeat(128)
    )
}
