package com.radixrelay.android.ui

import android.app.Application
import com.radixrelay.android.mesh.BluetoothMeshService
import com.radixrelay.android.model.BitchatMessage
import com.radixrelay.android.services.AppStateStore
import com.radixrelay.android.services.MessageRouter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Date

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class PanicWipeTest {
    private val application = RuntimeEnvironment.getApplication()
    private val peer = "nostr_0123456789abcdef"
    private val state = ChatState(CoroutineScope(Dispatchers.Unconfined))
    private val messageManager = MessageManager(state)

    @After
    fun clearStore() = AppStateStore.clear()

    private fun message(id: String) = BitchatMessage(
        id = id, sender = "peer", content = id, timestamp = Date(1), isRelay = false
    )

    @Test
    fun `wiped messages do not return with the next message`() {
        messageManager.addPrivateMessage(peer, message("private"))
        AppStateStore.addPublicMessage(message("public"))
        AppStateStore.addChannelMessage("#channel", message("channel"))

        messageManager.clearAllMessages()
        messageManager.addPrivateMessage(peer, message("new"))

        assertEquals(listOf("new"), AppStateStore.privateMessages.value.getValue(peer).map { it.id })
        assertTrue(AppStateStore.publicMessages.value.isEmpty())
        assertTrue(AppStateStore.channelMessages.value.isEmpty())
    }

    @Test
    fun `open private chat closes`() {
        state.setSelectedPrivateChatPeer(peer)
        state.setPrivateChatSheetPeer(peer)
        val sessions = object : NoiseSessionDelegate {
            override fun hasEstablishedSession(peerID: String) = false
            override fun initiateHandshake(peerID: String) = Unit
            override fun getMyPeerID() = "0000000000000000"
        }

        PrivateChatManager(state, messageManager, DataManager(application), sessions, noReadReceipts())
            .clearAllPrivateChats()

        assertNull(state.getSelectedPrivateChatPeerValue())
        assertNull(state.getPrivateChatSheetPeerValue())
    }

    @Test
    fun `unsent messages are forgotten`() {
        val router = MessageRouter.getInstance(application, BluetoothMeshService(application))
        val offlinePeer = "0123456789abcdef"
        router.sendPrivate("secret", offlinePeer, "peer", "1")
        assertTrue(router.hasQueuedMessages())

        router.clearQueuedMessages()

        assertFalse(router.hasQueuedMessages())
    }
}
