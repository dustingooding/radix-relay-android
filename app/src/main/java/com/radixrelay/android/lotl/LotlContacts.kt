package com.radixrelay.android.lotl

import com.google.gson.Gson
import com.radixrelay.android.identity.SecretStore

data class LotlContact(
    /** Key the contact uses for NIP-17, or null if they never introduced themselves over it */
    val accountPubkey: String?,
    val lotlPubkey: String,
    /** Known once we have a session with the contact */
    val fingerprint: String? = null,
    /** Whether a lotl message from the contact has reached us */
    val hasWritten: Boolean = false
) {
    val conversationPubkey: String get() = accountPubkey ?: lotlPubkey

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
    private val contacts: MutableList<LotlContact> by lazy { load() }

    /** Finds a contact by either of their Nostr keys */
    @Synchronized
    fun find(pubkey: String): LotlContact? =
        contacts.firstOrNull { it.accountPubkey == pubkey || it.lotlPubkey == pubkey }

    @Synchronized
    fun withoutSession(): List<LotlContact> = contacts.filter { it.fingerprint == null }

    /** Returns false if either key already belongs to a different contact */
    @Synchronized
    fun link(accountPubkey: String, lotlPubkey: String): Boolean {
        val byAccount = contacts.firstOrNull { it.accountPubkey == accountPubkey }
        if (byAccount != null) return byAccount.lotlPubkey == lotlPubkey

        val byLotlKey = contacts.firstOrNull { it.lotlPubkey == lotlPubkey }
        if (byLotlKey?.accountPubkey != null) return false

        store(byLotlKey?.copy(accountPubkey = accountPubkey) ?: LotlContact(accountPubkey, lotlPubkey))
        return true
    }

    @Synchronized
    fun recordSession(lotlPubkey: String, fingerprint: String): LotlContact =
        store(findOrCreate(lotlPubkey).copy(fingerprint = fingerprint))

    @Synchronized
    fun recordMessage(lotlPubkey: String, fingerprint: String): LotlContact =
        store(findOrCreate(lotlPubkey).copy(fingerprint = fingerprint, hasWritten = true))

    @Synchronized
    fun clear() {
        contacts.clear()
        secrets.remove(STORAGE_KEY)
    }

    private fun findOrCreate(lotlPubkey: String): LotlContact =
        contacts.firstOrNull { it.lotlPubkey == lotlPubkey } ?: LotlContact(null, lotlPubkey)

    private fun store(contact: LotlContact): LotlContact {
        val index = contacts.indexOfFirst { it.lotlPubkey == contact.lotlPubkey }
        when {
            index < 0 -> contacts.add(contact)
            contacts[index] == contact -> return contact
            else -> contacts[index] = contact
        }
        secrets.put(STORAGE_KEY, gson.toJson(contacts))
        return contact
    }

    private fun load(): MutableList<LotlContact> {
        val json = secrets.get(STORAGE_KEY) ?: return mutableListOf()
        return gson.fromJson(json, Array<LotlContact>::class.java).toMutableList()
    }

    private companion object {
        const val STORAGE_KEY = "lotl_contacts"
    }
}
