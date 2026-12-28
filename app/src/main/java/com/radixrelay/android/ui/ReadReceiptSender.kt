package com.radixrelay.android.ui

import com.radixrelay.android.model.BitchatMessage
import com.radixrelay.android.services.SeenMessageStore

/** Tells people that we read their messages, once per message */
class ReadReceiptSender(
    private val seenMessages: SeenMessageStore,
    private val sendOverNostr: (messageID: String, peerID: String) -> Unit,
    private val sendOverBluetooth: (messageID: String, peerID: String) -> Unit
) {
    fun sendForUnread(messages: List<BitchatMessage>, peerID: String) {
        val send = if (peerID.startsWith("nostr_")) sendOverNostr else sendOverBluetooth
        messages.filter { it.senderPeerID == peerID && !seenMessages.hasRead(it.id) }.forEach {
            send(it.id, peerID)
            seenMessages.markRead(it.id)
        }
    }
}
