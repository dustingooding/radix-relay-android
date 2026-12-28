package com.radixrelay.android.ui

import android.Manifest
import android.app.Application
import android.app.Notification
import android.content.Context
import androidx.core.app.NotificationManagerCompat
import com.radixrelay.android.model.BitchatMessage
import com.radixrelay.android.services.AppStateStore
import com.radixrelay.android.services.SeenMessageStore
import com.radixrelay.android.util.NotificationIntervalManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.Date

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class PrivateMessageInboxTest {
    private val application = RuntimeEnvironment.getApplication()
    private val state = ChatState(CoroutineScope(Dispatchers.Unconfined))
    private val messageManager = MessageManager(state)
    private var storedSeenMessages: String? = null
    private lateinit var seen: SeenMessageStore
    private lateinit var notifications: NotificationManager
    private lateinit var chats: PrivateChatManager
    private lateinit var inbox: PrivateMessageInbox
    private val recordedChats = mutableListOf<String>()
    private val receiptsOverNostr = mutableListOf<String>()
    private val receiptsOverBluetooth = mutableListOf<String>()

    private val sessions = object : NoiseSessionDelegate {
        override fun hasEstablishedSession(peerID: String) = false
        override fun initiateHandshake(peerID: String) = Unit
        override fun getMyPeerID() = "0000000000000000"
    }

    @Before
    fun launchApp() {
        shadowOf(application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        seen = SeenMessageStore({ storedSeenMessages }, { storedSeenMessages = it })
        notifications = NotificationManager(
            NotificationTestContext(application),
            NotificationManagerCompat.from(application),
            NotificationIntervalManager()
        )
        chats = PrivateChatManager(state, messageManager, DataManager(application), sessions, readReceipts())
        inbox = PrivateMessageInbox(
            state,
            chats,
            notifications,
            seen,
            recordChat = { recordedChats += it.id }
        )
    }

    private fun readReceipts() = ReadReceiptSender(
        seenMessages = seen,
        sendOverNostr = { id, _ -> receiptsOverNostr += id },
        sendOverBluetooth = { id, _ -> receiptsOverBluetooth += id }
    )

    @After
    fun clearStore() = AppStateStore.clear()

    private fun message(id: String, text: String = id, from: String = PEER) = BitchatMessage(
        id = id, sender = "alice", content = text, timestamp = Date(1), isRelay = false,
        isPrivate = true, senderPeerID = from
    )

    private fun openChat(peer: String) {
        state.setSelectedPrivateChatPeer(peer)
        notifications.setCurrentPrivateChatPeer(peer)
        notifications.setPrivateChatFocused(true)
    }

    private fun shownNotifications(): List<Notification> =
        shadowOf(application.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager)
            .allNotifications

    @Test
    fun `message in the background shows a notification`() {
        notifications.setAppBackgroundState(true)

        inbox.receive(message("1", "hello"))

        assertEquals(1, shownNotifications().size)
        assertEquals(listOf("1"), state.getPrivateChatsValue().getValue(PEER).map { it.id })
    }

    @Test
    fun `message for the chat on screen shows no notification and is read`() {
        openChat(PEER)

        inbox.receive(message("1"))

        assertTrue(shownNotifications().isEmpty())
        assertTrue(seen.hasRead("1"))
    }

    @Test
    fun `message for another chat shows a notification and stays unread`() {
        openChat(OTHER_PEER)

        inbox.receive(message("1"))

        assertEquals(1, shownNotifications().size)
        assertFalse(seen.hasRead("1"))
    }

    @Test
    fun `open chat in the background shows a notification and stays unread`() {
        openChat(PEER)
        notifications.setAppBackgroundState(true)

        inbox.receive(message("1"))

        assertEquals(1, shownNotifications().size)
        assertFalse(seen.hasRead("1"))
    }

    @Test
    fun `open chat behind the notification shade or a dialog shows a notification and stays unread`() {
        openChat(PEER)
        notifications.setPrivateChatFocused(false)

        inbox.receive(message("1"))

        assertEquals(1, shownNotifications().size)
        assertFalse(seen.hasRead("1"))
    }

    @Test
    fun `message that was already read shows no notification`() {
        notifications.setAppBackgroundState(true)
        seen.markRead("1")

        inbox.receive(message("1"))

        assertTrue(shownNotifications().isEmpty())
    }

    @Test
    fun `only messages that were not read before put their sender on the list of chats`() {
        seen.markRead("old")

        inbox.receive(message("old"))
        inbox.receive(message("new"))

        assertEquals(listOf("new"), recordedChats)
    }

    @Test
    fun `message shows a notification only once, even after a restart`() {
        notifications.setAppBackgroundState(true)
        inbox.receive(message("1"))
        notifications.clearAllNotifications()

        launchApp()
        notifications.setAppBackgroundState(true)
        inbox.receive(message("1"))

        assertTrue(shownNotifications().isEmpty())
    }

    @Test
    fun `message that caused a notification while the app was closed is unread but not notified again`() {
        seen.markNotified("1")

        launchApp()
        notifications.setAppBackgroundState(true)
        inbox.receive(message("1"))

        assertTrue(shownNotifications().isEmpty())
        assertEquals(setOf(PEER), state.getUnreadPrivateMessagesValue())
    }

    @Test
    fun `unread message that is restored after a restart is unread but not notified again`() {
        notifications.setAppBackgroundState(true)
        inbox.receive(message("1"))
        notifications.clearAllNotifications()
        state.setUnreadPrivateMessages(emptySet())
        state.setPrivateChats(emptyMap())

        launchApp()
        inbox.receive(message("1"))

        assertEquals(setOf(PEER), state.getUnreadPrivateMessagesValue())
        assertEquals(listOf("1"), state.getPrivateChatsValue().getValue(PEER).map { it.id })
        assertTrue(shownNotifications().isEmpty())
    }

    @Test
    fun `returning to an open chat reads what arrived in the background`() {
        openChat(PEER)
        notifications.setAppBackgroundState(true)
        inbox.receive(message("1"))
        messageManager.addPrivateMessage(OTHER_PEER, message("2", from = OTHER_PEER))

        notifications.setAppBackgroundState(false)
        inbox.readOpenChat()
        inbox.readOpenChat()

        assertTrue(seen.hasRead("1"))
        assertFalse(seen.hasRead("2"))
        assertEquals(listOf("1"), receiptsOverNostr)
        assertTrue(shownNotifications().isEmpty())
    }

    @Test
    fun `an open chat that is still covered is not read`() {
        openChat(PEER)
        notifications.setPrivateChatFocused(false)
        inbox.receive(message("1"))

        inbox.readOpenChat()

        assertFalse(seen.hasRead("1"))
        assertTrue(receiptsOverNostr.isEmpty())
    }

    @Test
    fun `returning to an open nearby chat sends the receipt over Bluetooth`() {
        openChat(NEARBY_PEER)
        messageManager.addPrivateMessage(NEARBY_PEER, message("1", from = NEARBY_PEER))

        inbox.readOpenChat()

        assertEquals(listOf("1"), receiptsOverBluetooth)
        assertTrue(receiptsOverNostr.isEmpty())
    }

    @Test
    fun `messages of a removed chat are gone, and nobody is told that they were read`() {
        inbox.receive(message("1"))
        inbox.receive(message("2", from = OTHER_PEER))

        chats.removeChat(PEER, seen)

        assertEquals(setOf(OTHER_PEER), state.getPrivateChatsValue().keys)
        assertEquals(setOf(OTHER_PEER), AppStateStore.privateMessages.value.keys)
        assertEquals(setOf(OTHER_PEER), state.getUnreadPrivateMessagesValue())
        assertTrue(seen.hasRead("1"))
        assertFalse(seen.hasRead("2"))
        assertTrue(receiptsOverNostr.isEmpty())
    }

    private companion object {
        const val PEER = "nostr_0123456789abcdef"
        const val OTHER_PEER = "nostr_fedcba9876543210"
        const val NEARBY_PEER = "fedcba9876543210"
    }
}
