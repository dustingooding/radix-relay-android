package com.radixrelay.android.nostr

/**
 * Carries the NIP-17 messages of our account.
 *
 * Location relays are left out, because they could connect our account to a place.
 */
class AccountRelays(private val relays: NostrRelayManager) {
    private val urls = NostrRelayManager.accountRelays()

    fun send(event: NostrEvent) = relays.sendEvent(event, urls)

    fun subscribe(pubkey: String, sinceMs: Long, id: String, handler: (NostrEvent) -> Unit) {
        relays.subscribe(NostrFilter.giftWrapsFor(pubkey, sinceMs), id, handler, urls)
    }
}
