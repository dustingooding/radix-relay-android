package com.radixrelay.android.lotl

import com.google.gson.Gson
import com.radixrelay.android.identity.SecretStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class LotlContact(
    /** Key the contact uses for NIP-17, or null if they never introduced themselves over it */
    val accountPubkey: String?,
    val lotlPubkey: String,
    val fingerprint: String? = null,
    /** Name the user gave to the contact */
    val nickname: String? = null,
    val hasSession: Boolean = false,
    /** Whether a lotl message from the contact has reached us */
    val hasWritten: Boolean = false
) {
    val conversationPubkey: String get() = accountPubkey ?: lotlPubkey

    /** Identifies the contact's chat in the UI */
    val conversationKey: String get() = "nostr_${conversationPubkey.take(16)}"

    val displayName: String get() = nickname ?: (fingerprint ?: lotlPubkey).take(12)

    /** Only this app sends introductions, and only this app reads `bitchat1:` packets */
    val understandsPackets: Boolean get() = accountPubkey != null
}

/**
 * Remembers which contacts use lotl.
 *
 * Entries are never downgraded, because messages to these contacts must not return to NIP-17.
 */
class LotlContacts(private val secrets: SecretStore) {
    private val gson = Gson()
    private val contacts by lazy { MutableStateFlow(load()) }

    val all: StateFlow<List<LotlContact>> get() = contacts.asStateFlow()

    /** Finds a contact by either of their Nostr keys */
    fun find(pubkey: String): LotlContact? =
        contacts.value.firstOrNull { it.accountPubkey == pubkey || it.lotlPubkey == pubkey }

    fun findByFingerprint(fingerprint: String): LotlContact? =
        contacts.value.firstOrNull { it.fingerprint == fingerprint }

    fun withoutSession(): List<LotlContact> = contacts.value.filter { !it.hasSession }

    @Synchronized
    fun add(lotlPubkey: String, fingerprint: String): LotlContact =
        store(findOrCreate(lotlPubkey).copy(fingerprint = fingerprint))

    @Synchronized
    fun rename(lotlPubkey: String, nickname: String) {
        find(lotlPubkey)?.let { store(it.copy(nickname = nickname)) }
    }

    /** Returns false if either key already belongs to a different contact */
    @Synchronized
    fun link(accountPubkey: String, lotlPubkey: String): Boolean {
        val byAccount = contacts.value.firstOrNull { it.accountPubkey == accountPubkey }
        if (byAccount != null) return byAccount.lotlPubkey == lotlPubkey

        val contact = findOrCreate(lotlPubkey)
        if (contact.accountPubkey != null) return false
        store(contact.copy(accountPubkey = accountPubkey))
        return true
    }

    @Synchronized
    fun recordSession(lotlPubkey: String, fingerprint: String): LotlContact =
        store(findOrCreate(lotlPubkey).copy(fingerprint = fingerprint, hasSession = true))

    @Synchronized
    fun recordMessage(lotlPubkey: String, fingerprint: String): LotlContact = store(
        findOrCreate(lotlPubkey).copy(fingerprint = fingerprint, hasSession = true, hasWritten = true)
    )

    @Synchronized
    fun clear() {
        contacts.value = emptyList()
        secrets.remove(STORAGE_KEY)
    }

    private fun findOrCreate(lotlPubkey: String): LotlContact =
        contacts.value.firstOrNull { it.lotlPubkey == lotlPubkey } ?: LotlContact(null, lotlPubkey)

    private fun store(contact: LotlContact): LotlContact {
        val current = contacts.value
        val index = current.indexOfFirst { it.lotlPubkey == contact.lotlPubkey }
        when {
            index < 0 -> save(current + contact)
            current[index] != contact -> save(current.toMutableList().also { it[index] = contact })
        }
        return contact
    }

    private fun save(updated: List<LotlContact>) {
        secrets.put(STORAGE_KEY, gson.toJson(updated))
        contacts.value = updated
    }

    private fun load(): List<LotlContact> {
        val json = secrets.get(STORAGE_KEY) ?: return emptyList()
        return gson.fromJson(json, Array<LotlContact>::class.java).toList()
    }

    private companion object {
        const val STORAGE_KEY = "lotl_contacts"
    }
}
