package com.radixrelay.android.service

import com.radixrelay.android.lotl.LotlContact
import com.radixrelay.android.lotl.LotlReceipt
import com.radixrelay.android.model.NoisePayload
import com.radixrelay.android.model.NoisePayloadType
import com.radixrelay.android.model.PrivateMessagePacket
import com.radixrelay.android.nostr.NostrChatKey
import com.radixrelay.android.nostr.EmbeddedPacket
import com.radixrelay.android.services.SeenMessageStore
import com.radixrelay.android.ui.NotificationManager
import com.radixrelay.android.ui.NotificationTextUtils

/**
 * Notifies about private messages from Nostr while the app is closed, once per message. The app
 * shows and acknowledges them when the user opens it.
 */
class ClosedAppNotifier(
    private val seenMessages: SeenMessageStore,
    private val notifications: NotificationManager,
    private val isBlocked: (pubkey: String) -> Boolean,
    private val findLotlContact: (pubkey: String) -> LotlContact?,
    private val nicknameOf: (pubkey: String) -> String?
) {
    fun onLotlMessage(message: LotlReceipt.Message) = notify(
        senderPubkey = message.contact.conversationPubkey,
        senderName = message.contact.displayName,
        eventID = message.messageID,
        text = message.text,
        payload = EmbeddedPacket.decode(message.text)
    )

    /** The app ignores plain text over NIP-17, and refuses NIP-17 from contacts who use lotl */
    fun onNip17Message(eventID: String, senderPubkey: String, text: String) {
        val payload = EmbeddedPacket.decode(text) ?: return
        if (findLotlContact(senderPubkey)?.hasWritten == true) return
        notify(senderPubkey, "anon", eventID, text, payload)
    }

    private fun notify(
        senderPubkey: String,
        senderName: String,
        eventID: String,
        text: String,
        payload: NoisePayload?
    ) {
        if (isBlocked(senderPubkey)) return
        val messageID = EmbeddedPacket.shownMessageID(eventID, payload) ?: return
        if (!seenMessages.isNew(messageID)) return

        seenMessages.markNotified(messageID)
        notifications.showPrivateMessageNotification(
            senderPeerID = NostrChatKey.forAccount(senderPubkey),
            senderNickname = nicknameOf(senderPubkey) ?: senderName,
            messageContent = preview(text, payload)
        )
    }

    private fun preview(text: String, payload: NoisePayload?): String = when (payload?.type) {
        NoisePayloadType.PRIVATE_MESSAGE -> PrivateMessagePacket.decode(payload.data)?.content.orEmpty()
        NoisePayloadType.FILE_TRANSFER -> NotificationTextUtils.SENT_FILE
        else -> text
    }
}
