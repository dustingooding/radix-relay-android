package com.radixrelay.android.nostr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class NostrRouteTest {

    private val pubkey = "ab".repeat(32)
    private val accountChat = NostrChatKey.forAccount(pubkey)
    private val locationChat = NostrChatKey.forLocation(pubkey, "u33d")

    @Test
    fun `answers a stranger who wrote to our account from our account`() {
        assertEquals(NostrRoute.Account, nostrRoute(accountChat, usesLotl = false))
    }

    @Test
    fun `answers in a location chat from the identity of that location`() {
        assertEquals(NostrRoute.Location("u33d"), nostrRoute(locationChat, usesLotl = false))
    }

    @Test
    fun `writes to lotl contacts over lotl`() {
        assertEquals(NostrRoute.Lotl, nostrRoute(accountChat, usesLotl = true))
    }

    @Test
    fun `does not reveal our account to a lotl contact who writes to a location identity`() {
        assertEquals(NostrRoute.Location("u33d"), nostrRoute(locationChat, usesLotl = true))
    }

    @Test
    fun `keeps chats of one person with different identities of ours apart`() {
        assertNotEquals(accountChat, locationChat)
        assertNotEquals(locationChat, NostrChatKey.forLocation(pubkey, "u33e"))
    }

    @Test
    fun `finds no location in the keys of other chats`() {
        listOf(accountChat, "ab".repeat(8), pubkey, "nostr:abababab").forEach { key ->
            assertEquals(null, NostrChatKey.geohashOf(key))
        }
    }
}
