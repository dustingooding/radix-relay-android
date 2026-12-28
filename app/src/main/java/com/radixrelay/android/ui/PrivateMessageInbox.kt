package com.radixrelay.android.ui

import com.radixrelay.android.model.BitchatMessage
import com.radixrelay.android.services.SeenMessageStore

/** Puts private messages from Nostr into their chats. Call on the main thread. */
class PrivateMessageInbox(
    private val state: ChatState,
    private val privateChatManager: PrivateChatManager,
    private val notificationManager: NotificationManager,
    private val seenMessages: SeenMessageStore,
    /** Receives each message that was not read before */
    private val recordChat: (BitchatMessage) -> Unit
) {
    /**
     * Relays deliver recent messages again after a restart, so only messages that are seen for the
     * first time cause a notification.
     */
    fun receive(message: BitchatMessage) {
        val peerID = message.senderPeerID ?: return
        val wasRead = seenMessages.hasRead(message.id)
        val isNew = seenMessages.isNew(message.id)

        seenMessages.markDelivered(message.id)
        if (peerID == chatOnScreen()) seenMessages.markRead(message.id)
        privateChatManager.handleIncomingPrivateMessage(message, wasRead)
        if (!wasRead) recordChat(message)

        if (isNew) {
            notificationManager.showPrivateMessageNotification(
                senderPeerID = peerID,
                senderNickname = message.sender,
                messageContent = NotificationTextUtils.buildPrivateMessagePreview(message)
            )
        }
    }

    /** Call when the user may see the open chat again */
    fun readOpenChat() {
        val peerID = chatOnScreen() ?: return
        notificationManager.clearNotificationsForSender(peerID)
        privateChatManager.sendReadReceiptsForPeer(peerID)
    }

    private fun chatOnScreen(): String? =
        state.getSelectedPrivateChatPeerValue().takeIf { notificationManager.isPrivateChatVisible() }
}
