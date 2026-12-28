package com.radixrelay.android.ui

import android.app.Application
import com.radixrelay.android.mesh.BluetoothMeshService
import com.radixrelay.android.model.BitchatMessage
import com.radixrelay.android.services.SeenMessageStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Date

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ReadReceiptSenderTest {
    private val application = RuntimeEnvironment.getApplication()
    private val mesh = BluetoothMeshService(application)
    private val state = ChatState(CoroutineScope(Dispatchers.Unconfined))
    private val seen = SeenMessageStore({ null }, { })
    private val overNostr = mutableListOf<Pair<String, String>>()
    private val overBluetooth = mutableListOf<Pair<String, String>>()
    private val sessions = object : NoiseSessionDelegate {
        override fun hasEstablishedSession(peerID: String) = true
        override fun initiateHandshake(peerID: String) = Unit
        override fun getMyPeerID() = ME
    }
    private val chats = PrivateChatManager(
        state, MessageManager(state), DataManager(application), sessions,
        ReadReceiptSender(
            seenMessages = seen,
            sendOverNostr = { id, peerID -> overNostr += id to peerID },
            sendOverBluetooth = { id, peerID -> overBluetooth += id to peerID }
        )
    )

    private fun messages(chat: String, vararg sentBy: Pair<String, String>) =
        state.setPrivateChats(mapOf(chat to sentBy.map { (id, sender) ->
            BitchatMessage(
                id = id, sender = sender, content = id, timestamp = Date(1), isRelay = false,
                isPrivate = true, senderPeerID = sender
            )
        }))

    @Test
    fun `opening a relay chat sends a receipt for every unread message`() {
        messages(NOSTR_PEER, "1" to NOSTR_PEER, "2" to NOSTR_PEER)

        chats.startPrivateChat(NOSTR_PEER, mesh)

        assertEquals(listOf("1" to NOSTR_PEER, "2" to NOSTR_PEER), overNostr)
        assertTrue(overBluetooth.isEmpty())
        assertTrue(seen.hasRead("1") && seen.hasRead("2"))
    }

    @Test
    fun `opening a nearby chat sends the receipts over Bluetooth`() {
        messages(NEARBY_PEER, "1" to NEARBY_PEER)

        chats.startPrivateChat(NEARBY_PEER, mesh)

        assertEquals(listOf("1" to NEARBY_PEER), overBluetooth)
        assertTrue(overNostr.isEmpty())
    }

    @Test
    fun `a message gets only one receipt`() {
        messages(NOSTR_PEER, "1" to NOSTR_PEER)

        chats.startPrivateChat(NOSTR_PEER, mesh)
        chats.startPrivateChat(NOSTR_PEER, mesh)

        assertEquals(1, overNostr.size)
    }

    @Test
    fun `messages that were read before and our own messages get no receipt`() {
        seen.markRead("read")
        messages(NOSTR_PEER, "read" to NOSTR_PEER, "own" to ME)

        chats.startPrivateChat(NOSTR_PEER, mesh)

        assertTrue(overNostr.isEmpty())
    }

    private companion object {
        const val ME = "0000000000000000"
        const val NOSTR_PEER = "nostr_0123456789abcdef"
        const val NEARBY_PEER = "fedcba9876543210"
    }
}
