package com.radixrelay.android.nostr

import com.radixrelay.android.lotl.LotlRelays
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.WebSocket
import org.junit.Assert.assertEquals
import org.junit.Test

/** Which relays see our account, lotl, and location traffic */
@OptIn(ExperimentalCoroutinesApi::class)
class RelayRolesTest {
    private val sockets = mutableMapOf<String, FakeSocket>()

    private fun TestScope.connectedRelayManager(): NostrRelayManager {
        val relays = NostrRelayManager(
            webSocketFactory = {
                WebSocket.Factory { request, listener ->
                    FakeSocket(request, listener).also { sockets[request.url.host] = it }
                }
            },
            scope = backgroundScope,
            clockMs = { currentTime },
            unixTimeMs = { currentTime },
            nearestRelays = { _, _ -> listOf("wss://$LOCATION_RELAY") }
        )
        relays.connect()
        relays.subscribeForGeohash("u33d", NostrFilter(), "location", {})
        runCurrent()
        return relays
    }

    private fun TestScope.openAll() {
        sockets.values.toList().forEach { it.open() }
        runCurrent()
    }

    private fun relaysThatSaw(text: String) =
        sockets.filterValues { socket -> socket.sentText.any { text in it } }.keys

    @Test
    fun `the app connects to all relays of our account`() {
        assertEquals(
            (LOTL_RELAYS + BITCHAT_RELAYS).map { "wss://$it" }.toSet(),
            NostrRelayManager.shared.getRelayStatuses().map { it.url }.toSet()
        )
    }

    @Test
    fun `account messages go to our default relays and those of bitchat`() = runTest {
        val account = AccountRelays(connectedRelayManager())

        account.subscribe(ACCOUNT, sinceMs = 0, id = "account", handler = {})
        account.send(event)
        openAll()

        assertEquals(setOf(LOCATION_RELAY), relaysThatSaw("location"))
        assertEquals(LOTL_RELAYS + BITCHAT_RELAYS, relaysThatSaw(ACCOUNT))
        assertEquals(LOTL_RELAYS + BITCHAT_RELAYS, relaysThatSaw(event.id))
    }

    @Test
    fun `lotl traffic stays on the relays that the desktop app uses`() = runTest {
        val lotl = LotlRelays(connectedRelayManager())

        lotl.subscribe(NostrFilter(), "messages", {})
        lotl.publish(event)
        lotl.publishMessage(message)
        openAll()
        lotl.publishMessage(message)
        lotl.publishOnce(farewell)
        runCurrent()

        listOf("messages", event.id, message.id, farewell.id).forEach { text ->
            assertEquals(LOTL_RELAYS, relaysThatSaw(text))
        }
    }

    @Test
    fun `relay that refuses an account message does not keep it from the others`() = runTest {
        val relays = connectedRelayManager()
        sockets.getValue("relay.damus.io").open()
        AccountRelays(relays).send(event)
        runCurrent()

        sockets.getValue("relay.damus.io").reject(event)
        runCurrent()
        (LOTL_RELAYS + BITCHAT_RELAYS - "relay.damus.io").forEach { sockets.getValue(it).open() }
        runCurrent()

        assertEquals(LOTL_RELAYS + BITCHAT_RELAYS, relaysThatSaw(event.id))
    }

    private companion object {
        const val LOCATION_RELAY = "location.example"
        val LOTL_RELAYS = setOf("relay.damus.io", "relay.primal.net", "offchain.pub", "nostr21.com")
        val BITCHAT_RELAYS =
            setOf("relay.primal.net", "relay.ditto.pub", "nostr.bitcoiner.social", "nostr.data.haus")
        val ACCOUNT = "a".repeat(64)

        val event = giftWrap("1")
        val message = giftWrap("2")
        val farewell = giftWrap("3")

        fun giftWrap(digit: String) = NostrEvent(
            id = digit.repeat(64), pubkey = "b".repeat(64), createdAt = 1, kind = NostrKind.GIFT_WRAP,
            tags = emptyList(), content = "", sig = "c".repeat(128)
        )
    }
}
