package com.radixrelay.android.lotl

import com.radixrelay.android.nostr.NostrEvent
import com.radixrelay.android.nostr.NostrFilter
import com.radixrelay.android.nostr.NostrRelayManager

/**
 * Carries lotl traffic.
 *
 * Only relays that the desktop app uses may accept a message, because the first acceptance takes it
 * out of the queue. Location relays are left out, because they could connect the traffic to a place.
 */
class LotlRelays(private val relays: NostrRelayManager) {
    private val urls = NostrRelayManager.defaultRelays()

    fun isConnected(): Boolean = relays.isConnectedToAny(urls)

    /** See [NostrRelayManager.sendEvent] */
    fun publish(event: NostrEvent) = relays.sendEvent(event, urls)

    /** See [NostrRelayManager.sendPreparedEvent] */
    fun publishMessage(event: NostrEvent) = relays.sendPreparedEvent(event, urls)

    /** See [NostrRelayManager.sendOnceIfConnected] */
    fun publishOnce(event: NostrEvent) = relays.sendOnceIfConnected(event, urls)

    fun subscribe(
        filter: NostrFilter,
        id: String,
        handler: (NostrEvent) -> Unit,
        onEndOfStoredEvents: ((openedAtMs: Long) -> Unit)? = null
    ) {
        relays.subscribe(filter, id, handler, urls, onEndOfStoredEvents)
    }
}
