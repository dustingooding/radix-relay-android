package com.radixrelay.android.lotl

import com.radixrelay.android.services.SeenMessageStore
import java.util.concurrent.ConcurrentHashMap

/**
 * Deletes stored messages when the user has read them.
 *
 * @param forget deletes the message from lotl's history
 */
class UnreadLotlMessages(
    private val seenMessages: SeenMessageStore,
    private val forget: (historyID: Long) -> Unit
) {
    private val historyIDs = ConcurrentHashMap<String, Set<Long>>()

    init {
        seenMessages.onRead = ::onRead
    }

    fun keepUntilRead(historyID: Long, messageID: String) {
        historyIDs.merge(messageID, setOf(historyID), Set<Long>::plus)
        if (seenMessages.hasRead(messageID)) onRead(messageID)
    }

    fun clear() = historyIDs.clear()

    private fun onRead(messageID: String) {
        historyIDs.remove(messageID)?.forEach(forget)
    }
}
