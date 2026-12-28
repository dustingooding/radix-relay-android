package com.radixrelay.android.lotl

import com.radixrelay.android.services.SeenMessageStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class UnreadLotlMessagesTest {
    private val seen = SeenMessageStore({ null }, { })
    private val forgotten = mutableListOf<Long>()
    private val unread = UnreadLotlMessages(seen, forgotten::add)

    @Test
    fun `message is forgotten once it is read`() {
        unread.keepUntilRead(historyID = 1, messageID = "message")
        assertTrue(forgotten.isEmpty())

        seen.markRead("message")
        seen.markRead("message")

        assertEquals(listOf(1L), forgotten)
    }

    @Test
    fun `reading another message changes nothing`() {
        unread.keepUntilRead(historyID = 1, messageID = "message")

        seen.markRead("other")

        assertTrue(forgotten.isEmpty())
    }

    @Test
    fun `message that was read just before the app died is forgotten`() {
        seen.markRead("message")

        unread.keepUntilRead(historyID = 1, messageID = "message")

        assertEquals(listOf(1L), forgotten)
    }

    @Test
    fun `message that arrived twice is forgotten completely`() {
        unread.keepUntilRead(historyID = 1, messageID = "message")
        unread.keepUntilRead(historyID = 2, messageID = "message")

        seen.markRead("message")

        assertEquals(setOf(1L, 2L), forgotten.toSet())
    }
}
