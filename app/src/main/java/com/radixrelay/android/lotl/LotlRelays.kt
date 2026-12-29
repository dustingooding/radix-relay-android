package com.radixrelay.android.lotl

import com.radixrelay.android.nostr.NostrEvent
import com.radixrelay.android.nostr.NostrFilter
import com.radixrelay.android.nostr.NostrRelayManager
import com.radixrelay.android.nostr.StoredEventsSync

/**
 * Carries lotl traffic.
 *
 * Location relays are left out, because they could connect the traffic to a place.
 */
class LotlRelays(private val relays: NostrRelayManager) {
    val urls = NostrRelayManager.defaultRelays()

    fun isConnected(): Boolean = relays.isConnectedToAny(urls)

    /** See [NostrRelayManager.sendEvent] */
    fun publish(event: NostrEvent) = relays.sendEvent(event, urls)

    /** See [NostrRelayManager.sendPreparedEvent] */
    fun publishPrepared(event: NostrEvent, urls: List<String> = this.urls) = relays.sendPreparedEvent(event, urls)

    /** See [NostrRelayManager.sendOnceIfConnected] */
    fun publishOnce(event: NostrEvent) = relays.sendOnceIfConnected(event, urls)

    fun subscribe(
        filter: NostrFilter,
        id: String,
        handler: (NostrEvent) -> Unit,
        startSync: ((relayUrl: String) -> StoredEventsSync)? = null
    ) {
        relays.subscribe(filter, id, handler, urls, startSync)
    }
}
