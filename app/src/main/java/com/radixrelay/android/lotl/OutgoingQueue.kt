package com.radixrelay.android.lotl

import com.google.gson.Gson
import com.radixrelay.android.identity.SecretStore

data class QueuedMessage(val lotlPubkey: String, val payload: String, val messageID: String?)

/** Holds messages that cannot be encrypted yet, in protected storage so that they survive a restart */
class OutgoingQueue(private val secrets: SecretStore) {
    private val gson = Gson()
    private val messages: MutableList<QueuedMessage> by lazy { load() }

    @Synchronized
    fun add(message: QueuedMessage) {
        messages.add(message)
        save()
    }

    /** Removes the messages that [send] accepts */
    @Synchronized
    fun drain(send: (QueuedMessage) -> Boolean) {
        val waiting = messages.toList()
        if (messages.removeAll(waiting.filter(send).toSet())) save()
    }

    /** Readdresses messages to a contact who has a new key */
    @Synchronized
    fun readdress(oldPubkey: String, newPubkey: String) {
        messages.replaceAll { if (it.lotlPubkey == oldPubkey) it.copy(lotlPubkey = newPubkey) else it }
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
