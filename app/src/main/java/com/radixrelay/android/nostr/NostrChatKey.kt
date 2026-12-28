package com.radixrelay.android.nostr

/**
 * Keys of private chats over Nostr. We have one identity per location besides our account, and a
 * chat belongs to exactly one of them, so that nobody learns that they are the same person.
 */
object NostrChatKey {
    private const val PREFIX = "nostr_"
    private const val PUBKEY_LENGTH = 16

    fun forAccount(pubkeyHex: String): String = PREFIX + pubkeyHex.take(PUBKEY_LENGTH)

    fun forLocation(pubkeyHex: String, geohash: String): String = "${forAccount(pubkeyHex)}_$geohash"

    /** The location whose identity the chat belongs to, or null for any other chat */
    fun geohashOf(chatKey: String): String? =
        if (chatKey.startsWith(PREFIX)) chatKey.removePrefix(PREFIX).substringAfter('_', "").ifEmpty { null }
        else null
}

sealed interface NostrRoute {
    data object Lotl : NostrRoute
    /** NIP-17 from our account */
    data object Account : NostrRoute
    /** NIP-17 from our identity for the location */
    data class Location(val geohash: String) : NostrRoute
}

fun nostrRoute(chatKey: String, usesLotl: Boolean): NostrRoute {
    val geohash = NostrChatKey.geohashOf(chatKey)
    return when {
        geohash != null -> NostrRoute.Location(geohash)
        usesLotl -> NostrRoute.Lotl
        else -> NostrRoute.Account
    }
}
