package com.radixrelay.android.services

import android.content.Context
import com.google.gson.Gson
import com.radixrelay.android.identity.SecretStore
import com.radixrelay.android.identity.SecureIdentityStateManager
import com.radixrelay.android.nostr.NostrChatKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Someone who wrote to us over Nostr */
data class PrivateChatEntry(
    /** The key that they wrote with, which for a location chat is valid only there */
    val pubkey: String,
    /** What they call themselves, which others can do too */
    val name: String,
    /** Where the chat started, or null if it is not a location chat */
    val geohash: String?,
    val lastMessageAtMs: Long
) {
    /** Identifies the chat in the UI */
    val conversationKey: String
        get() = if (geohash == null) NostrChatKey.forAccount(pubkey) else NostrChatKey.forLocation(pubkey, geohash)

    val uniqueName: String get() = "$name${suffixOf(pubkey)}"

    fun isSameChat(other: PrivateChatEntry): Boolean = pubkey == other.pubkey && geohash == other.geohash
}

private fun suffixOf(pubkey: String) = "#${pubkey.takeLast(4)}"

/** Remembers who wrote to us over Nostr, but not what they wrote */
class PrivateChatList(private val secrets: SecretStore) {
    private val gson = Gson()
    private val entries by lazy { MutableStateFlow(load()) }

    /** The latest chat comes first */
    val all: StateFlow<List<PrivateChatEntry>> get() = entries.asStateFlow()

    @Synchronized
    fun record(pubkey: String, name: String, geohash: String?, messageAtMs: Long) {
        val received = PrivateChatEntry(pubkey, name.removeSuffix(suffixOf(pubkey)), geohash, messageAtMs)
        val known = entries.value.firstOrNull(received::isSameChat)
        val entry = received.copy(
            name = if (received.name == UNKNOWN_NAME && known != null) known.name else received.name,
            lastMessageAtMs = maxOf(messageAtMs, known?.lastMessageAtMs ?: 0)
        )
        if (entry == known) return
        save((entries.value - setOfNotNull(known) + entry).sortedByDescending { it.lastMessageAtMs }.take(MAX_ENTRIES))
    }

    @Synchronized
    fun remove(entry: PrivateChatEntry) = save(entries.value.filterNot(entry::isSameChat))

    @Synchronized
    fun clear() {
        entries.value = emptyList()
        secrets.remove(STORAGE_KEY)
    }

    private fun save(updated: List<PrivateChatEntry>) {
        secrets.put(STORAGE_KEY, gson.toJson(updated))
        entries.value = updated
    }

    private fun load(): List<PrivateChatEntry> {
        val json = secrets.get(STORAGE_KEY) ?: return emptyList()
        return gson.fromJson(json, Array<PrivateChatEntry>::class.java).toList()
    }

    companion object {
        private const val STORAGE_KEY = "private_chats"

        /** Private messages do not carry a name, so this stands in until the sender writes publicly */
        private const val UNKNOWN_NAME = "anon"

        /** Anyone can write to us, so strangers must not be able to fill the storage */
        private const val MAX_ENTRIES = 200

        @Volatile
        private var instance: PrivateChatList? = null

        fun getInstance(context: Context): PrivateChatList = instance ?: synchronized(this) {
            instance ?: PrivateChatList(SecureIdentityStateManager(context.applicationContext).secretStore)
                .also { instance = it }
        }
    }
}
