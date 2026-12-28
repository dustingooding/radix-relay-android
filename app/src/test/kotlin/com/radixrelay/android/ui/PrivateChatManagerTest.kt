package com.radixrelay.android.ui

import android.app.Application
import com.radixrelay.android.mesh.BluetoothMeshService
import com.radixrelay.android.model.BitchatMessage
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
class PrivateChatManagerTest {
    private val state = ChatState(CoroutineScope(Dispatchers.Unconfined))
    private val handshakes = mutableListOf<String>()
    private val noSessions = object : NoiseSessionDelegate {
        override fun hasEstablishedSession(peerID: String) = false
        override fun initiateHandshake(peerID: String) { handshakes += peerID }
        override fun getMyPeerID() = "0000000000000000"
    }
    private val manager = PrivateChatManager(
        state, MessageManager(state), DataManager(RuntimeEnvironment.getApplication()), noSessions,
        noReadReceipts()
    )

    @Test
    fun `chat with a relay contact opens without a mesh handshake`() {
        val mesh = BluetoothMeshService(RuntimeEnvironment.getApplication())
        val contact = "nostr_0123456789abcdef"

        assertTrue(manager.startPrivateChat(contact, mesh))

        assertEquals(contact, state.getSelectedPrivateChatPeerValue())
        assertEquals(emptyList<String>(), handshakes)
    }

    @Test
    fun `opening a chat leaves other people's conversations alone`() {
        val stranger = "nostr_0123456789abcdef"
        val message = BitchatMessage(
            sender = "stranger", content = "hi", timestamp = Date(1), isRelay = false, senderPeerID = stranger
        )
        state.setPrivateChats(mapOf(stranger to listOf(message)))

        manager.consolidateNostrTempConversationIfNeeded("a".repeat(64))

        assertEquals(mapOf(stranger to listOf(message)), state.getPrivateChatsValue())
    }
}
