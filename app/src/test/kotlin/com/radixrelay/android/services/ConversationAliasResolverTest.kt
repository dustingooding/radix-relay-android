package com.radixrelay.android.services

import com.radixrelay.android.nostr.NostrChatKey
import org.junit.Assert.assertEquals
import org.junit.Test

class ConversationAliasResolverTest {

    private val favoritePubkey = "ab".repeat(32)
    private val favoriteNoiseKey = ByteArray(32) { 7 }

    @Test
    fun `account chats with a favorite continue in the favorite's chat`() {
        val noiseHex = "07".repeat(32)

        assertEquals(noiseHex, resolve(NostrChatKey.forAccount(favoritePubkey)))
    }

    @Test
    fun `location chats never continue in a favorite's chat`() {
        val locationChat = NostrChatKey.forLocation(favoritePubkey, "u33d")

        assertEquals(locationChat, resolve(locationChat))
    }

    private fun resolve(chatKey: String) = ConversationAliasResolver.resolveCanonicalPeerID(
        selectedPeerID = chatKey,
        connectedPeers = emptyList(),
        meshNoiseKeyForPeer = { null },
        meshHasPeer = { false },
        nostrPubHexForAlias = { favoritePubkey },
        findNoiseKeyForNostr = { favoriteNoiseKey }
    )
}
