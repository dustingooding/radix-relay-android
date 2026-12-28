package com.radixrelay.android.lotl

import com.radixrelay.android.favorites.FavoriteRelationship
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Date

class ReachableFavoriteTest {
    private fun relationship(isFavorite: Boolean, pubkey: String? = PUBKEY) = FavoriteRelationship(
        peerNoisePublicKey = ByteArray(32), peerNostrPublicKey = pubkey, peerNickname = "alice",
        isFavorite = isFavorite, theyFavoritedUs = true, favoritedAt = Date(0), lastUpdated = Date(0)
    )

    @Test
    fun `mutual favorite is reachable`() =
        assertTrue(relationship(isFavorite = true).canReceiveOverNostr { false })

    @Test
    fun `removed favorite is reachable only over lotl`() {
        assertTrue(relationship(isFavorite = false).canReceiveOverNostr { it == PUBKEY })
        assertFalse(relationship(isFavorite = false).canReceiveOverNostr { false })
    }

    @Test
    fun `nobody is reachable without a Nostr key`() =
        assertFalse(relationship(isFavorite = true, pubkey = null).canReceiveOverNostr { true })

    private companion object {
        val PUBKEY = "a".repeat(64)
    }
}
