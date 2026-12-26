package com.radixrelay.android.model

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Date

class ConversationOrderTest {
    private fun message(id: String, time: Long) =
        BitchatMessage(id = id, sender = "peer", content = id, timestamp = Date(time), isRelay = false)

    private fun List<BitchatMessage>.ids() = joinToString("") { it.id }

    @Test
    fun `late delivery is placed where it was sent`() {
        val conversation = listOf(message("a", 1), message("c", 3))

        assertEquals("abc", conversation.insertByTimestamp(message("b", 2)).ids())
        assertEquals("acd", conversation.insertByTimestamp(message("d", 3)).ids())
        assertEquals("zac", conversation.insertByTimestamp(message("z", 0)).ids())
        assertEquals("a", emptyList<BitchatMessage>().insertByTimestamp(message("a", 1)).ids())
    }

    @Test
    fun `merged conversations interleave without reordering either one`() {
        val mesh = listOf(message("a", 1), message("d", 5), message("e", 4))
        val nostr = listOf(message("b", 2), message("c", 3), message("f", 9))

        assertEquals("abcdef", mesh.mergeByTimestamp(nostr).ids())
        assertEquals("bcf", emptyList<BitchatMessage>().mergeByTimestamp(nostr).ids())
    }
}
