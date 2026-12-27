package com.radixrelay.android.lotl

import android.util.Log
import com.radixrelay.android.identity.SecretStore
import com.radixrelay.android.nostr.NostrEvent
import com.radixrelay.android.nostr.NostrKind
import uniffi.lotl.Lotl
import uniffi.lotl.LotlException
import uniffi.lotl.NostrDecryptResult
import uniffi.lotl.NostrUnwrapResult
import uniffi.lotl.nostrTimestampJitterSeconds
import java.util.Base64

/** What a [LotlMessenger] needs from the app around it */
interface LotlEnvironment {
    fun publish(event: NostrEvent)

    /** Replaces the authors whose prekey bundles are delivered to [LotlMessenger.onBundle] */
    fun watchBundles(authors: List<String>)

    /** The published bundle holds a used key, so [LotlMessenger.publishBundle] should run soon */
    fun onBundleStale()

    fun onSendFailed(messageID: String, reason: String)

    fun currentTimeMillis(): Long
}

sealed class LotlReceipt {
    data class Message(
        val contact: LotlContact,
        val fingerprint: String,
        val text: String,
        val sentAtMs: Long
    ) : LotlReceipt()

    /** Belongs to lotl, but holds nothing to show */
    object Nothing : LotlReceipt()

    object NotLotl : LotlReceipt()
}

/**
 * Exchanges account-level private messages through lotl.
 *
 * Methods block on cryptography and disk access, so call them off the main thread. The exceptions
 * are [findContact], and [wipe], which must finish before the app continues.
 */
class LotlMessenger(
    private val database: LotlDatabase,
    private val contacts: LotlContacts,
    private val secrets: SecretStore,
    private val environment: LotlEnvironment
) {
    private class QueuedMessage(val lotlPubkey: String, val payload: String, val messageID: String?)

    private var lotl: Lotl? = null
    private var isUnavailable = false
    private val queue = mutableListOf<QueuedMessage>()

    /** Our Nostr key for lotl, or null while the messenger is not started */
    @get:Synchronized
    var publicKey: String? = null
        private set

    // MARK: - Lifecycle

    @Synchronized
    fun start() {
        if (lotl != null) return
        try {
            val opened = database.open()
            publicKey = opened.nostrPublicKey(RadixProtocol.NOSTR_CONFIG)
            lotl = opened
            isUnavailable = false
        } catch (e: Exception) {
            isUnavailable = true
            queue.toList().forEach { fail(it, "encryption is unavailable") }
            queue.clear()
            throw e
        }
        maintainKeys()
        publishBundle()
        flushQueue()
    }

    /** Closes and deletes the database, its key, and everything we know about lotl contacts */
    @Synchronized
    fun wipe() {
        queue.clear()
        publicKey = null
        lotl?.close()
        lotl = null
        contacts.clear()
        secrets.remove(CAUGHT_UP_KEY)
        database.delete()
    }

    // MARK: - Our keys

    /** Publishes the prekeys that others need to write to us */
    @Synchronized
    fun publishBundle() {
        val lotl = lotl ?: return
        val bundle = lotl.generateNostrBundle(RadixProtocol.NOSTR_CONFIG).payload
        val timestamp = environment.currentTimeMillis() / 1000
        val tags = listOf(
            listOf("d", RadixProtocol.BUNDLE_TAG),
            listOf("rdx", lotl.getFingerprint()),
            listOf("radix_version", RadixProtocol.VERSION),
            listOf("bundle_timestamp", timestamp.toString())
        )
        environment.publish(sign(lotl, tags, Base64.getEncoder().encodeToString(bundle)))
    }

    @Synchronized
    fun maintainKeys() {
        val result = lotl?.performKeyMaintenance() ?: return
        val hasNewKeys = result.signedPreKeyRotated || result.kyberPreKeyRotated ||
            result.preKeysGenerated > 0u
        if (hasNewKeys) environment.onBundleStale()
    }

    // MARK: - Contacts

    fun findContact(pubkey: String): LotlContact? = contacts.find(pubkey)

    /** Creates the statement that tells a NIP-17 contact which lotl key is ours */
    @Synchronized
    fun createIntroduction(ourAccountPubkey: String): String? {
        val lotl = lotl ?: return null
        val statement = sign(lotl, listOf(listOf("d", INTRODUCTION_TAG)), ourAccountPubkey)
        return INTRODUCTION_PREFIX + statement.toJsonString()
    }

    /**
     * Links a contact to the lotl key that they introduced.
     *
     * The lotl key signed the account key, so a contact cannot claim someone else's lotl key. The
     * caller must have verified that [senderAccountPubkey] really sent the introduction.
     */
    @Synchronized
    fun acceptIntroduction(text: String, senderAccountPubkey: String): Boolean {
        val statement = NostrEvent.fromJsonString(text.removePrefix(INTRODUCTION_PREFIX))
        val isProven = statement != null &&
            statement.kind == NostrKind.APP_DATA &&
            listOf("d", INTRODUCTION_TAG) in statement.tags &&
            statement.content == senderAccountPubkey &&
            statement.isValidSignature()
        if (!isProven || !contacts.link(senderAccountPubkey, statement!!.pubkey)) {
            Log.w(TAG, "Rejected a lotl introduction")
            return false
        }
        watchMissingBundles()
        return true
    }

    @Synchronized
    fun watchMissingBundles() {
        environment.watchBundles(contacts.withoutSession().map { it.lotlPubkey })
    }

    /** Opens a session with a contact whose bundle we were waiting for */
    @Synchronized
    fun onBundle(event: NostrEvent) {
        val lotl = lotl ?: return
        val contact = contacts.find(event.pubkey) ?: return
        val isWanted = contact.lotlPubkey == event.pubkey && contact.fingerprint == null
        if (!isWanted || event.content.isEmpty() || !event.isValidSignature()) return

        val version = event.tags.firstOrNull { it.size > 1 && it[0] == "radix_version" }?.get(1)
        if (version == null || !RadixProtocol.isCompatible(version)) {
            Log.w(TAG, "Ignored a bundle from an incompatible release: $version")
            return
        }

        try {
            val bundle = Base64.getDecoder().decode(event.content)
            val fingerprint = lotl.processNostrBundle(bundle, null, RadixProtocol.NOSTR_CONFIG)
            if (lotl.getPeerNostrPubkey(fingerprint) != event.pubkey) {
                Log.w(TAG, "Ignored a bundle published under someone else's key")
                return
            }
            contacts.recordSession(event.pubkey, fingerprint)
        } catch (e: Exception) {
            Log.w(TAG, "Ignored an unusable bundle: ${e.message}")
            return
        }
        // A bundle's one-time key works once. If someone else used the contact's, or ours was
        // used, this gives both sides a working session before anyone types a message.
        send(contact.lotlPubkey, GREETING, GREETING, null)
        flushQueue()
        watchMissingBundles()
    }

    // MARK: - Messages

    /**
     * Sends a message now, or as soon as there is a session with the contact.
     *
     * @param packet `bitchat1:` packet, for contacts who understand them
     * @param text plain text for other contacts, or null if they should not receive anything
     */
    @Synchronized
    fun send(pubkey: String, packet: String, text: String?, messageID: String?) {
        val contact = contacts.find(pubkey) ?: return
        val payload = (if (contact.understandsPackets) packet else text) ?: return
        val message = QueuedMessage(contact.lotlPubkey, payload, messageID)
        if (isUnavailable) {
            fail(message, "encryption is unavailable")
            return
        }
        if (!trySend(message)) queue.add(message)
    }

    @Synchronized
    fun receive(event: NostrEvent): LotlReceipt {
        val lotl = lotl ?: return LotlReceipt.NotLotl
        if (listOf("p", publicKey) !in event.tags) return LotlReceipt.NotLotl

        return try {
            when (val result = lotl.unwrapFromNostr(event.toJsonString(), RadixProtocol.NOSTR_CONFIG)) {
                is NostrUnwrapResult.Message -> onMessage(lotl, result.message)
                is NostrUnwrapResult.AlreadyProcessed -> LotlReceipt.Nothing
                is NostrUnwrapResult.NotLotl -> LotlReceipt.NotLotl
            }
        } catch (e: LotlException) {
            Log.w(TAG, "Could not read lotl message: ${e.message}")
            LotlReceipt.Nothing
        }
    }

    private fun onMessage(lotl: Lotl, message: NostrDecryptResult): LotlReceipt {
        if (message.preKeyConsumed) environment.onBundleStale()

        val lotlPubkey = checkNotNull(lotl.getPeerNostrPubkey(message.fingerprint))
        val contact = contacts.recordMessage(lotlPubkey, message.fingerprint)
        flushQueue()

        val text = String(message.plaintext, Charsets.UTF_8)
        if (text == GREETING) return LotlReceipt.Nothing

        // A sender whose clock runs ahead must not pin their message to the end of the chat
        val sentAtMs = message.sentAtMs.toLong().coerceIn(0, environment.currentTimeMillis())
        return LotlReceipt.Message(contact, message.fingerprint, text, sentAtMs)
    }

    // MARK: - Catching up

    /** When a message subscription must start, in milliseconds, or null to ask for everything */
    fun messagesSinceMs(): Long? {
        val caughtUpAt = secrets.get(CAUGHT_UP_KEY)?.toLongOrNull() ?: return null
        return caughtUpAt - nostrTimestampJitterSeconds().toLong() * 1000
    }

    /** Call when a relay has delivered every stored message */
    @Synchronized
    fun recordCaughtUp() {
        if (lotl == null) return
        secrets.put(CAUGHT_UP_KEY, environment.currentTimeMillis().toString())
    }

    // MARK: - Helpers

    private fun flushQueue() {
        val waiting = queue.toList()
        queue.clear()
        waiting.filterNotTo(queue) { trySend(it) }
    }

    /** Returns false if the message must wait. Never falls back to another protocol. */
    private fun trySend(message: QueuedMessage): Boolean {
        val lotl = lotl ?: return false
        val fingerprint = contacts.find(message.lotlPubkey)?.fingerprint ?: return false
        try {
            val event = lotl.wrapForNostr(
                fingerprint,
                message.payload.toByteArray(Charsets.UTF_8),
                RadixProtocol.NOSTR_CONFIG
            )
            environment.publish(checkNotNull(NostrEvent.fromJsonString(event)))
        } catch (e: Exception) {
            fail(message, e.message ?: "encryption failed")
        }
        return true
    }

    private fun fail(message: QueuedMessage, reason: String) {
        Log.e(TAG, "Could not send lotl message: $reason")
        message.messageID?.let { environment.onSendFailed(it, reason) }
    }

    private fun sign(lotl: Lotl, tags: List<List<String>>, content: String): NostrEvent {
        val json = lotl.signNostrEvent(
            NostrKind.APP_DATA.toUShort(), tags, content, RadixProtocol.NOSTR_CONFIG
        )
        return checkNotNull(NostrEvent.fromJsonString(json))
    }

    companion object {
        private const val TAG = "LotlMessenger"
        private const val CAUGHT_UP_KEY = "lotl_caught_up_at"
        private const val INTRODUCTION_TAG = "radix_account_link_v1"
        private const val GREETING = "lotl1:hello"

        /** Apps that do not know this prefix ignore the message */
        const val INTRODUCTION_PREFIX = "lotl1:"
    }
}
