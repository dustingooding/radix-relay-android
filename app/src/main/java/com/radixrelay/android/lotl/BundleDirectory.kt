package com.radixrelay.android.lotl

import com.radixrelay.android.nostr.NostrEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A bundle whose signatures were checked. Someone other than its owner may have published it. */
data class PublishedBundle(val event: NostrEvent, val fingerprint: String)

/**
 * Remembers the latest bundle from each author, because the relay manager delivers an event only
 * once, no matter how many subscriptions ask for it.
 */
class BundleDirectory {
    private val latestEvents = mutableMapOf<String, NostrEvent>()
    private val bundles = mutableMapOf<String, PublishedBundle>()
    private val _fingerprints = MutableStateFlow<List<String>>(emptyList())

    /** Everyone who currently publishes a bundle */
    val fingerprints: StateFlow<List<String>> = _fingerprints.asStateFlow()

    @Synchronized
    fun isOutdated(event: NostrEvent): Boolean =
        latestEvents[event.pubkey]?.let { event.createdAt <= it.createdAt } == true

    /** @param fingerprint the bundle's owner, or null if the author withdrew their bundle */
    @Synchronized
    fun record(event: NostrEvent, fingerprint: String?) {
        latestEvents[event.pubkey] = event
        if (fingerprint == null) {
            bundles.remove(event.pubkey)
        } else {
            bundles[event.pubkey] = PublishedBundle(event, fingerprint)
        }
        publishFingerprints()
    }

    @Synchronized
    fun findByAuthor(pubkey: String): PublishedBundle? = bundles[pubkey]

    @Synchronized
    fun findByFingerprint(fingerprint: String): PublishedBundle? =
        bundles.values.firstOrNull { it.fingerprint == fingerprint }

    @Synchronized
    fun clear() {
        latestEvents.clear()
        bundles.clear()
        publishFingerprints()
    }

    private fun publishFingerprints() {
        _fingerprints.value = bundles.values.map { it.fingerprint }.distinct().sorted()
    }
}
