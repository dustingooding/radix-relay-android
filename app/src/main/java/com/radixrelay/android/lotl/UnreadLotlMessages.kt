package com.radixrelay.android.lotl

import com.radixrelay.android.services.SeenMessageStore
import java.util.concurrent.ConcurrentHashMap

/**
 * Deletes stored messages when the user has read them.
 *
 * @param forget deletes the message that came with the given event
 */
class UnreadLotlMessages(
    private val seenMessages: SeenMessageStore,
    private val forget: (eventID: String) -> Unit
) {
    private val events = ConcurrentHashMap<String, Set<String>>()

    init {
        seenMessages.onRead = ::onRead
    }

    fun keepUntilRead(eventID: String, messageID: String) {
        events.merge(messageID, setOf(eventID), Set<String>::plus)
        if (seenMessages.hasRead(messageID)) onRead(messageID)
    }

    fun clear() = events.clear()

    private fun onRead(messageID: String) {
        events.remove(messageID)?.forEach(forget)
    }
}
