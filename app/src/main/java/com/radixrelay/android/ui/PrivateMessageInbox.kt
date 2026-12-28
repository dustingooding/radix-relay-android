package com.radixrelay.android.ui

import com.radixrelay.android.model.BitchatMessage
import com.radixrelay.android.services.SeenMessageStore

/** Puts private messages from Nostr into their chats. Call on the main thread. */
class PrivateMessageInbox(
    private val state: ChatState,
    private val privateChatManager: PrivateChatManager,
    private val notificationManager: NotificationManager,
    private val seenMessages: SeenMessageStore
) {
    /**
     * Relays deliver recent messages again after a restart, so only messages that are seen for the
     * first time cause a notification.
     */
    fun receive(message: BitchatMessage) {
        val peerID = message.senderPeerID ?: return
        val wasRead = seenMessages.hasRead(message.id)
        val isNew = !wasRead && !seenMessages.hasDelivered(message.id)

        seenMessages.markDelivered(message.id)
        if (peerID == chatOnScreen()) seenMessages.markRead(message.id)
        privateChatManager.handleIncomingPrivateMessage(message, wasRead)

        if (isNew) {
            notificationManager.showPrivateMessageNotification(
                senderPeerID = peerID,
                senderNickname = message.sender,
                messageContent = NotificationTextUtils.buildPrivateMessagePreview(message)
            )
        }
    }

    /**
     * Call when the app returns to the screen.
     *
     * @return the messages that are read now, because their chat was still open
     */
    fun readOpenChat(): List<BitchatMessage> {
        val peerID = chatOnScreen() ?: return emptyList()
        notificationManager.clearNotificationsForSender(peerID)
        return state.getPrivateChatsValue()[peerID].orEmpty()
            .filter { it.senderPeerID == peerID && !seenMessages.hasRead(it.id) }
            .onEach { seenMessages.markRead(it.id) }
    }

    private fun chatOnScreen(): String? =
        state.getSelectedPrivateChatPeerValue().takeUnless { notificationManager.getAppBackgroundState() }
}
