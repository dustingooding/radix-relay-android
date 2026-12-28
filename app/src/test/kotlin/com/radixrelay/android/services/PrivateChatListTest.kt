package com.radixrelay.android.services

import com.radixrelay.android.identity.SecretStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivateChatListTest {
    private val stored = mutableMapOf<String, String>()
    private val secrets = object : SecretStore {
        override fun get(key: String) = stored[key]
        override fun put(key: String, value: String) { stored[key] = value }
        override fun remove(vararg keys: String) = keys.forEach(stored::remove)
    }
    private var chats = PrivateChatList(secrets)

    private fun restartApp() { chats = PrivateChatList(secrets) }

    private fun names() = chats.all.value.map { it.name }

    @Test
    fun `chats survive a restart with the latest first`() {
        chats.record(ALICE, "alice", null, 1)
        chats.record(BOB, "bob", "u33d", 2)

        restartApp()

        assertEquals(
            listOf(PrivateChatEntry(BOB, "bob", "u33d", 2), PrivateChatEntry(ALICE, "alice", null, 1)),
            chats.all.value
        )
    }

    @Test
    fun `another message updates the entry`() {
        chats.record(ALICE, "alice", null, 1)
        chats.record(BOB, "bob", null, 2)

        chats.record(ALICE, "alice2", null, 3)

        assertEquals(listOf("alice2", "bob"), names())
    }

    @Test
    fun `message that arrives late does not turn back the time`() {
        chats.record(ALICE, "alice", null, 5)

        chats.record(ALICE, "alice", null, 1)

        assertEquals(5, chats.all.value.single().lastMessageAtMs)
    }

    @Test
    fun `removed entry does not return after a restart`() {
        chats.record(ALICE, "alice", null, 1)
        chats.record(BOB, "bob", null, 2)

        chats.remove(chats.all.value.last())
        restartApp()

        assertEquals(listOf("bob"), names())
    }

    @Test
    fun `same person has separate chats per location`() {
        chats.record(ALICE, "alice", null, 1)
        chats.record(ALICE, "alice#1234", "u33d", 2)

        chats.remove(chats.all.value.first())

        assertEquals(listOf(PrivateChatEntry(ALICE, "alice", null, 1)), chats.all.value)
    }

    @Test
    fun `names of strangers differ, no matter who wrote first`() {
        val stranger = "c".repeat(60) + "1234"
        chats.record(ALICE, "anon", null, 1)
        chats.record(stranger, "anon#1234", null, 2)

        assertEquals(listOf("anon#1234", "anon#aaaa"), chats.all.value.map { it.uniqueName })
    }

    @Test
    fun `missing name does not replace a known one`() {
        chats.record(ALICE, "alice", "u33d", 1)

        chats.record(ALICE, "anon#aaaa", "u33d", 2)

        assertEquals(PrivateChatEntry(ALICE, "alice", "u33d", 2), chats.all.value.single())
    }

    @Test
    fun `wipe leaves nothing behind`() {
        chats.record(ALICE, "alice", null, 1)

        chats.clear()

        assertTrue(chats.all.value.isEmpty())
        assertTrue(stored.isEmpty())
    }

    @Test
    fun `strangers cannot fill the storage`() {
        repeat(500) { chats.record("$it".padStart(64, '0'), "anon", null, it.toLong()) }

        assertEquals(200, chats.all.value.size)
        assertEquals(499, chats.all.value.first().lastMessageAtMs)
    }

    private companion object {
        val ALICE = "a".repeat(64)
        val BOB = "b".repeat(64)
    }
}
