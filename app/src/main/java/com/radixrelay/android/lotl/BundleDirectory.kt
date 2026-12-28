package com.radixrelay.android.lotl

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import uniffi.lotl.NostrPublishedBundle

/**
 * Remembers the latest bundle from each author, because the relay manager delivers an event only
 * once, no matter how many subscriptions ask for it.
 */
class BundleDirectory {
    private val bundles = mutableMapOf<String, NostrPublishedBundle>()
    private val _fingerprints = MutableStateFlow<List<String>>(emptyList())

    /** Everyone who currently publishes a bundle */
    val fingerprints: StateFlow<List<String>> = _fingerprints.asStateFlow()

    @Synchronized
    fun add(bundle: NostrPublishedBundle) {
        bundles[bundle.author] = bundle
        publishFingerprints()
    }

    @Synchronized
    fun remove(author: String) {
        bundles.remove(author)
        publishFingerprints()
    }

    @Synchronized
    fun findByAuthor(pubkey: String): NostrPublishedBundle? = bundles[pubkey]

    @Synchronized
    fun findByFingerprint(fingerprint: String): NostrPublishedBundle? =
        bundles.values.firstOrNull { it.fingerprint == fingerprint }

    @Synchronized
    fun clear() {
        bundles.clear()
        publishFingerprints()
    }

    private fun publishFingerprints() {
        _fingerprints.value = bundles.values.map { it.fingerprint }.sorted()
    }
}
