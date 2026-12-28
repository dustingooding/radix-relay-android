package com.radixrelay.android.services

import android.content.Context
import android.util.Log
import com.radixrelay.android.identity.SecureIdentityStateManager
import com.google.gson.Gson

/**
 * Persistent store for message IDs we've already acknowledged (DELIVERED) or READ, and for those
 * that the user was only notified about.
 * Limits to last MAX_IDS entries per set to avoid memory bloat.
 */
class SeenMessageStore internal constructor(
    private val loadStored: () -> String?,
    private val store: (String) -> Unit
) {
    companion object {
        private const val TAG = "SeenMessageStore"
        private const val STORAGE_KEY = "seen_message_store_v1"
        private const val MAX_IDS = com.radixrelay.android.util.AppConstants.Services.SEEN_MESSAGE_MAX_IDS

        @Volatile private var INSTANCE: SeenMessageStore? = null
        fun getInstance(appContext: Context): SeenMessageStore {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: create(appContext.applicationContext).also { INSTANCE = it }
            }
        }

        private fun create(context: Context): SeenMessageStore {
            val secure = SecureIdentityStateManager(context)
            return SeenMessageStore(
                loadStored = { secure.getSecureValue(STORAGE_KEY) },
                store = { secure.storeSecureValue(STORAGE_KEY, it) }
            )
        }
    }

    private val gson = Gson()

    /** Called with the ID of each message that the user reads */
    @Volatile var onRead: (String) -> Unit = {}

    private val delivered = LinkedHashSet<String>(MAX_IDS)
    private val read = LinkedHashSet<String>(MAX_IDS)
    private val notified = LinkedHashSet<String>(MAX_IDS)

    init { load() }

    @Synchronized fun hasDelivered(id: String) = delivered.contains(id)
    @Synchronized fun hasRead(id: String) = read.contains(id)

    /** Whether the user does not know about the message yet */
    @Synchronized fun isNew(id: String) = id !in delivered && id !in read && id !in notified

    /** Call for a message that caused a notification while the app was closed */
    @Synchronized fun markNotified(id: String) {
        notified.add(id)
        trim(notified)
        persist()
    }

    @Synchronized fun markDelivered(id: String) {
        if (delivered.remove(id)) delivered.add(id) else {
            delivered.add(id)
            trim(delivered)
        }
        persist()
    }

    @Synchronized fun markRead(id: String) {
        if (read.remove(id)) read.add(id) else {
            read.add(id)
            trim(read)
        }
        persist()
        onRead(id)
    }

    @Synchronized fun clear() {
        delivered.clear()
        read.clear()
        notified.clear()
        persist()
    }

    private fun trim(set: LinkedHashSet<String>) {
        if (set.size <= MAX_IDS) return
        val it = set.iterator()
        while (set.size > MAX_IDS && it.hasNext()) {
            it.next(); it.remove()
        }
    }

    @Synchronized private fun load() {
        try {
            val json = loadStored() ?: return
            val data = gson.fromJson(json, StorePayload::class.java) ?: return
            delivered.clear(); read.clear()
            data.delivered.takeLast(MAX_IDS).forEach { delivered.add(it) }
            data.read.takeLast(MAX_IDS).forEach { read.add(it) }
            notified.clear()
            notified.addAll(data.notified.takeLast(MAX_IDS))
            Log.d(TAG, "Loaded delivered=${delivered.size}, read=${read.size}")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load SeenMessageStore: ${e.message}")
        }
    }

    @Synchronized private fun persist() {
        try {
            val payload = StorePayload(delivered.toList(), read.toList(), notified.toList())
            val json = gson.toJson(payload)
            store(json)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to persist SeenMessageStore: ${e.message}")
        }
    }

    private data class StorePayload(
        val delivered: List<String> = emptyList(),
        val read: List<String> = emptyList(),
        val notified: List<String> = emptyList()
    )
}
