package com.radixrelay.android.lotl

import com.google.gson.Gson
import com.radixrelay.android.identity.SecretStore
import com.radixrelay.android.nostr.NostrChatKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A different lotl key that a contact introduced, which the user has not accepted yet */
data class OfferedKey(val lotlPubkey: String, val introducedAt: Int)

data class LotlContact(
    /** Key the contact uses for NIP-17, or null if they never introduced themselves over it */
    val accountPubkey: String?,
    val lotlPubkey: String,
    val fingerprint: String? = null,
    /** Name the user gave to the contact */
    val nickname: String? = null,
    val hasSession: Boolean = false,
    /** Whether a lotl message from the contact has reached us */
    val hasWritten: Boolean = false,
    /** When the contact signed the introduction of [lotlPubkey], in seconds since the Unix epoch */
    val introducedAt: Int = 0,
    val offeredKey: OfferedKey? = null
) {
    val conversationPubkey: String get() = accountPubkey ?: lotlPubkey

    /** Identifies the contact's chat in the UI */
    val conversationKey: String get() = NostrChatKey.forAccount(conversationPubkey)

    val displayName: String get() = nickname ?: (fingerprint ?: lotlPubkey).take(12)

    /** Only this app sends introductions, and only this app reads `bitchat1:` packets */
    val understandsPackets: Boolean get() = accountPubkey != null
}

enum class IntroductionResult { LINKED, KEY_CHANGED, NOTHING_NEW, REJECTED }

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

    /** Contacts whose new key the user has not accepted yet, so nothing may be sent to them */
    fun withOfferedKey(): List<LotlContact> = contacts.value.filter { it.offeredKey != null }

    @Synchronized
    fun add(lotlPubkey: String, fingerprint: String): LotlContact =
        store(findOrCreate(lotlPubkey).copy(fingerprint = fingerprint))

    @Synchronized
    fun rename(lotlPubkey: String, nickname: String) {
        find(lotlPubkey)?.let { store(it.copy(nickname = nickname)) }
    }

    /**
     * Links a contact's account to the lotl key that they introduced.
     *
     * A different key than before is only offered to the user. Relays deliver old introductions
     * again, so one that is not newer than the last is rejected.
     */
    @Synchronized
    fun link(accountPubkey: String, lotlPubkey: String, introducedAt: Int): IntroductionResult {
        val owner = contacts.value.firstOrNull { it.lotlPubkey == lotlPubkey }
        if (owner?.accountPubkey == accountPubkey) {
            if (introducedAt > owner.introducedAt) store(owner.copy(introducedAt = introducedAt))
            return IntroductionResult.NOTHING_NEW
        }
        if (owner?.accountPubkey != null) return IntroductionResult.REJECTED

        val contact = contacts.value.firstOrNull { it.accountPubkey == accountPubkey }
        if (contact == null) {
            val linked = findOrCreate(lotlPubkey)
            store(linked.copy(accountPubkey = accountPubkey, introducedAt = introducedAt))
            return IntroductionResult.LINKED
        }

        val offered = contact.offeredKey
        if (introducedAt > (offered?.introducedAt ?: contact.introducedAt)) {
            store(contact.copy(offeredKey = OfferedKey(lotlPubkey, introducedAt)))
            if (offered?.lotlPubkey != lotlPubkey) return IntroductionResult.KEY_CHANGED
        }
        return if (offered?.lotlPubkey == lotlPubkey) IntroductionResult.NOTHING_NEW else IntroductionResult.REJECTED
    }

    /**
     * Replaces the contact's key with the one they offered.
     *
     * @param contact as the user saw it, in case another key was offered since
     * @return the updated contact, or null if nothing was replaced
     */
    @Synchronized
    fun acceptOfferedKey(contact: LotlContact): LotlContact? {
        val current = find(contact.lotlPubkey) ?: return null
        val offered = current.offeredKey ?: return null
        if (offered.lotlPubkey != contact.offeredKey?.lotlPubkey) return null
        val newKey = findOrCreate(offered.lotlPubkey)
        val accepted = newKey.copy(
            accountPubkey = current.accountPubkey,
            nickname = current.nickname ?: newKey.nickname,
            introducedAt = offered.introducedAt
        )
        val others = contacts.value.filter {
            it.lotlPubkey != current.lotlPubkey && it.lotlPubkey != accepted.lotlPubkey
        }
        save(others + accepted)
        return accepted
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
