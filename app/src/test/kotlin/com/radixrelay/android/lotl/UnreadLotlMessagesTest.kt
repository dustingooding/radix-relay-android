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
    private val forgotten = mutableListOf<String>()
    private val unread = UnreadLotlMessages(seen, forgotten::add)

    @Test
    fun `message is forgotten once it is read`() {
        unread.keepUntilRead(eventID = "event", messageID = "message")
        assertTrue(forgotten.isEmpty())

        seen.markRead("message")
        seen.markRead("message")

        assertEquals(listOf("event"), forgotten)
    }

    @Test
    fun `reading another message changes nothing`() {
        unread.keepUntilRead(eventID = "event", messageID = "message")

        seen.markRead("other")

        assertTrue(forgotten.isEmpty())
    }

    @Test
    fun `message that was read just before the app died is forgotten`() {
        seen.markRead("message")

        unread.keepUntilRead(eventID = "event", messageID = "message")

        assertEquals(listOf("event"), forgotten)
    }

    @Test
    fun `message that arrived in two events is forgotten completely`() {
        unread.keepUntilRead(eventID = "event", messageID = "message")
        unread.keepUntilRead(eventID = "sent again", messageID = "message")

        seen.markRead("message")

        assertEquals(setOf("event", "sent again"), forgotten.toSet())
    }
}
