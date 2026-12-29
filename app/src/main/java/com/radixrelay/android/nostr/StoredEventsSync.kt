package com.radixrelay.android.nostr

import okhttp3.WebSocket
import java.util.concurrent.ConcurrentHashMap

/** One attempt to get everything that a relay has stored for a subscription */
interface StoredEventsSync {
    /** Where the requests start, in seconds, or null to ask for everything */
    val since: Long?

    /**
     * Called when a relay has delivered the stored events for a request, after the subscription's
     * handler got the new ones.
     *
     * Most relays deliver only the newest events, so call [requestOlder] with a time in seconds to
     * get those until then.
     *
     * @param events all that the relay delivered, also those that were known from another relay
     */
    fun onStoredEvents(events: List<NostrEvent>, requestOlder: (until: Long) -> Unit)
}

/** Collects the stored events of every request that belongs to a [StoredEventsSync] */
internal class StoredEventsCollector {
    class Page(val sync: StoredEventsSync) {
        val events = mutableListOf<NostrEvent>()
        internal var supersededRequests = 0
    }

    private val pages = ConcurrentHashMap<WebSocket, ConcurrentHashMap<String, Page>>()

    /** Call before sending the request */
    fun begin(connection: WebSocket, requestID: String, sync: StoredEventsSync) {
        pages.computeIfAbsent(connection) { ConcurrentHashMap() }.compute(requestID) { _, unfinished ->
            Page(sync).apply {
                supersededRequests = unfinished?.let { it.supersededRequests + 1 } ?: 0
            }
        }
    }

    fun add(connection: WebSocket, requestID: String, event: NostrEvent) {
        pages[connection]?.get(requestID)?.events?.add(event)
    }

    /** Returns null if the relay has only finished an earlier request with the same ID */
    fun finish(connection: WebSocket, requestID: String): Page? {
        val page = pages[connection]?.get(requestID) ?: return null
        if (page.supersededRequests > 0) {
            page.supersededRequests--
            page.events.clear()
            return null
        }
        pages[connection]?.remove(requestID)
        return page
    }

    fun forget(connection: WebSocket) {
        pages.remove(connection)
    }

    fun forget(requestID: String) = pages.values.forEach { it.remove(requestID) }
}
