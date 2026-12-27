package com.radixrelay.android.lotl

import com.google.gson.Gson
import com.radixrelay.android.identity.SecretStore
import com.radixrelay.android.nostr.NostrEvent

/** @property event the encrypted message, or null while it cannot be encrypted or sent */
data class QueuedMessage(
    val lotlPubkey: String,
    val payload: String,
    val messageID: String?,
    val event: NostrEvent? = null
)

/** Holds messages until a relay accepts them, in protected storage so that they survive a restart */
class OutgoingQueue(private val secrets: SecretStore) {
    private val gson = Gson()
    private val messages: MutableList<QueuedMessage> by lazy { load() }

    @Synchronized
    fun add(message: QueuedMessage) {
        messages.add(message)
        save()
    }

    @Synchronized
    fun encryptedEvents(): List<NostrEvent> = messages.mapNotNull { it.event }

    /** Replaces each message with the result of [transform], or removes it if the result is null */
    @Synchronized
    fun update(transform: (QueuedMessage) -> QueuedMessage?) {
        val updated = messages.mapNotNull(transform)
        if (updated == messages) return
        messages.clear()
        messages.addAll(updated)
        save()
    }

    @Synchronized
    fun clear() {
        messages.clear()
        secrets.remove(STORAGE_KEY)
    }

    private fun save() {
        if (messages.isEmpty()) secrets.remove(STORAGE_KEY) else secrets.put(STORAGE_KEY, gson.toJson(messages))
    }

    private fun load(): MutableList<QueuedMessage> {
        val json = secrets.get(STORAGE_KEY) ?: return mutableListOf()
        return gson.fromJson(json, Array<QueuedMessage>::class.java).toMutableList()
    }

    private companion object {
        const val STORAGE_KEY = "lotl_outgoing_queue"
    }
}
