package com.radixrelay.android.lotl

import android.util.Log
import com.radixrelay.android.identity.SecretStore
import com.radixrelay.android.nostr.NostrEvent
import com.radixrelay.android.nostr.NostrKind
import kotlinx.coroutines.flow.StateFlow
import uniffi.lotl.Lotl
import uniffi.lotl.LotlException
import uniffi.lotl.NostrUnwrapResult
import uniffi.lotl.nostrTimestampJitterSeconds
import java.util.Base64

/** What a [LotlMessenger] needs from the app around it */
interface LotlEnvironment {
    /** Whether [publish] can reach a relay now */
    fun isConnected(): Boolean

    /**
     * Sends the event on every connection until a relay accepts it. Then call
     * [LotlMessenger.onAccepted].
     */
    fun publish(event: NostrEvent)

    /** Replaces the authors whose prekey bundles are delivered to [LotlMessenger.onBundle] */
    fun watchBundles(authors: List<String>)

    /** The published bundle holds an old or used key, so [LotlMessenger.publishBundle] should run soon */
    fun onBundleStale()

    /** A relay has accepted the message */
    fun onSent(messageID: String)

    fun onSendFailed(messageID: String, reason: String)

    fun currentTimeMillis(): Long
}

sealed class LotlReceipt {
    /** Stays stored until [LotlMessenger.forget] is called with its [eventID] */
    data class Message(
        val eventID: String,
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
    private var lotl: Lotl? = null
    private var isUnavailable = false
    private var isStarted = false
    private val queue = OutgoingQueue(secrets)
    private val directory = BundleDirectory()

    /** Events that the environment sends again by itself until a relay accepts them */
    private val publishedSinceStart = mutableSetOf<String>()

    /** Fingerprints of everyone whose bundle we have seen */
    val discoveredFingerprints: StateFlow<List<String>> = directory.fingerprints

    /** Our Nostr key for lotl, or null while the messenger is not started */
    @get:Synchronized
    var publicKey: String? = null
        private set

    /** Identifies us to people who want to write to us */
    @get:Synchronized
    var fingerprint: String? = null
        private set

    // MARK: - Lifecycle

    /** Starts receiving, and announces our keys so that others can write to us */
    @Synchronized
    fun start() {
        open()
        if (isStarted) return
        isStarted = true
        maintainKeys()
        publishBundle()
        sendWaiting()
    }

    /** Makes it possible to receive messages without announcing anything */
    @Synchronized
    fun open() {
        if (lotl != null) return
        try {
            val opened = database.open()
            publicKey = opened.nostrPublicKey(RadixProtocol.NOSTR_CONFIG)
            fingerprint = opened.getFingerprint()
            lotl = opened
            isUnavailable = false
        } catch (e: Exception) {
            isUnavailable = true
            queue.update { fail(it, "encryption is unavailable"); null }
            throw e
        }
    }

    /**
     * Closes and deletes the database, its key, and everything we know about lotl contacts.
     *
     * @return an announcement that withdraws our bundle, so that nobody writes to the lost identity,
     * or null if there is none
     */
    @Synchronized
    fun wipe(): NostrEvent? {
        val withdrawal = lotl?.let(::signWithdrawal)
        queue.clear()
        publishedSinceStart.clear()
        directory.clear()
        publicKey = null
        fingerprint = null
        lotl?.close()
        lotl = null
        isStarted = false
        contacts.clear()
        secrets.remove(CAUGHT_UP_KEY)
        database.delete()
        return withdrawal
    }

    // MARK: - Our keys

    /** Publishes the prekeys that others need to write to us */
    @Synchronized
    fun publishBundle() {
        val lotl = lotl ?: return
        val bundle = lotl.generateNostrBundle(RadixProtocol.NOSTR_CONFIG).payload
        environment.publish(signAnnouncement(lotl, Base64.getEncoder().encodeToString(bundle)))
    }

    /** An empty bundle replaces the one that relays hold. Failing to sign it must not stop a wipe. */
    private fun signWithdrawal(lotl: Lotl): NostrEvent? = try {
        signAnnouncement(lotl, "")
    } catch (e: Exception) {
        Log.w(TAG, "Could not withdraw our bundle: ${e.message}")
        null
    }

    private fun signAnnouncement(lotl: Lotl, content: String): NostrEvent {
        val timestamp = environment.currentTimeMillis() / 1000
        val tags = listOf(
            listOf("d", RadixProtocol.BUNDLE_TAG),
            listOf("rdx", lotl.getFingerprint()),
            listOf("radix_version", RadixProtocol.VERSION),
            listOf("bundle_timestamp", timestamp.toString())
        )
        return sign(lotl, tags, content)
    }

    @Synchronized
    fun maintainKeys() {
        val result = lotl?.performKeyMaintenance() ?: return
        if (result.signedPreKeyRotated || result.kyberPreKeyRotated) environment.onBundleStale()
    }

    // MARK: - Contacts

    val allContacts: StateFlow<List<LotlContact>> get() = contacts.all

    fun findContact(pubkey: String): LotlContact? = contacts.find(pubkey)

    /** Creates the statement that tells a NIP-17 contact which lotl key is ours */
    @Synchronized
    fun createIntroduction(ourAccountPubkey: String): String? {
        val lotl = lotl ?: return null
        val statement = sign(lotl, listOf(listOf("d", INTRODUCTION_TAG)), ourAccountPubkey)
        return INTRODUCTION_PREFIX + statement.toJsonString()
    }

    /**
     * Links a contact to the lotl key that they introduced. If they had another one, messages to
     * them wait until [acceptOfferedKey].
     *
     * The lotl key signed the account key, so a contact cannot claim someone else's lotl key. The
     * caller must have verified that [senderAccountPubkey] really sent the introduction.
     */
    @Synchronized
    fun acceptIntroduction(text: String, senderAccountPubkey: String): IntroductionResult {
        val statement = NostrEvent.fromJsonString(text.removePrefix(INTRODUCTION_PREFIX))
        val isProven = statement != null &&
            statement.kind == NostrKind.APP_DATA &&
            listOf("d", INTRODUCTION_TAG) in statement.tags &&
            statement.content == senderAccountPubkey &&
            statement.isValidSignature()
        if (!isProven) {
            Log.w(TAG, "Rejected a lotl introduction that proves nothing")
            return IntroductionResult.REJECTED
        }
        val result = contacts.link(senderAccountPubkey, statement!!.pubkey, statement.createdAt)
        if (result == IntroductionResult.LINKED) openMissingSessions()
        return result
    }

    /** Call after the user agreed to trust the contact's new key */
    @Synchronized
    fun acceptOfferedKey(contact: LotlContact): Boolean {
        val accepted = contacts.acceptOfferedKey(contact) ?: return false
        queue.update {
            val isHeld = it.lotlPubkey == contact.lotlPubkey && it.event == null
            if (isHeld) it.copy(lotlPubkey = accepted.lotlPubkey) else it
        }
        openMissingSessions()
        return true
    }

    /**
     * Adds someone from [discoveredFingerprints], or renames an existing contact.
     *
     * @return the contact, or null if nobody with this fingerprint was discovered
     */
    @Synchronized
    fun addContact(fingerprint: String, nickname: String): LotlContact? {
        val lotlPubkey = contacts.findByFingerprint(fingerprint)?.lotlPubkey
            ?: addDiscoveredContact(fingerprint)
            ?: return null
        if (nickname.isNotBlank()) contacts.rename(lotlPubkey, nickname.trim())
        openMissingSessions()
        return contacts.find(lotlPubkey)
    }

    private fun addDiscoveredContact(fingerprint: String): String? {
        val lotl = lotl ?: return null
        val bundle = directory.findByFingerprint(fingerprint) ?: return null
        return contacts.add(findOwner(lotl, bundle), fingerprint).lotlPubkey
    }

    /** Opens sessions from the bundles we have, and asks relays for the others */
    @Synchronized
    fun openMissingSessions() {
        val lotl = lotl ?: return
        contacts.withoutSession()
            .mapNotNull { directory.findByAuthor(it.lotlPubkey) }
            .forEach { openSession(lotl, it) }
        sendWaiting()
        environment.watchBundles(contacts.withoutSession().map { it.lotlPubkey })
    }

    /** Remembers who published a bundle, and opens a session only if they are a contact */
    @Synchronized
    fun onBundle(event: NostrEvent) {
        val lotl = lotl ?: return
        val isBundle = event.kind == NostrKind.APP_DATA &&
            listOf("d", RadixProtocol.BUNDLE_TAG) in event.tags
        val isOurs = event.pubkey == publicKey
        if (!isBundle || isOurs || directory.isOutdated(event) || !event.isValidSignature()) return

        if (event.content.isEmpty()) {
            directory.record(event, null)
            return
        }
        val version = event.tags.firstOrNull { it.size > 1 && it[0] == "radix_version" }?.get(1)
        if (version == null || !RadixProtocol.isCompatible(version)) {
            Log.w(TAG, "Ignored a bundle from an incompatible release: $version")
            return
        }
        val owner = try {
            lotl.fingerprintFromNostrBundle(decodeBundle(event), RadixProtocol.NOSTR_CONFIG)
        } catch (e: Exception) {
            Log.w(TAG, "Ignored an unusable bundle: ${e.message}")
            return
        }
        if (owner == fingerprint) return
        directory.record(event, owner)
        if (contacts.withoutSession().any { it.lotlPubkey == event.pubkey }) openMissingSessions()
    }

    private fun openSession(lotl: Lotl, bundle: PublishedBundle) {
        try {
            if (findOwner(lotl, bundle) != bundle.event.pubkey) {
                Log.w(TAG, "Ignored a bundle published under someone else's key")
                return
            }
            lotl.processNostrBundle(decodeBundle(bundle.event), null, RadixProtocol.NOSTR_CONFIG)
            contacts.recordSession(bundle.event.pubkey, bundle.fingerprint)
        } catch (e: Exception) {
            Log.w(TAG, "Could not open a session: ${e.message}")
        }
    }

    /** Returns the Nostr key that a bundle proves, which may differ from the event's author */
    private fun findOwner(lotl: Lotl, bundle: PublishedBundle): String {
        val fingerprint = lotl.addContactFromNostrBundle(
            decodeBundle(bundle.event), null, RadixProtocol.NOSTR_CONFIG
        )
        return checkNotNull(lotl.getPeerNostrPubkey(fingerprint))
    }

    private fun decodeBundle(event: NostrEvent): ByteArray = Base64.getDecoder().decode(event.content)

    // MARK: - Messages

    /**
     * Sends a message now, or as soon as a relay is connected and the contact can receive it. The
     * message survives a restart until a relay accepts it.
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
        queue.add(message)
        sendWaiting()
    }

    /** Call when a relay is connected */
    @Synchronized
    fun onConnected() = sendWaiting()

    /** Call when a relay has accepted an event */
    @Synchronized
    fun onAccepted(eventId: String) {
        queue.update { message ->
            if (message.event?.id != eventId) return@update message
            message.messageID?.let(environment::onSent)
            null
        }
        publishedSinceStart.remove(eventId)
    }

    @Synchronized
    fun receive(event: NostrEvent): LotlReceipt {
        val lotl = lotl ?: return LotlReceipt.NotLotl
        if (listOf("p", publicKey) !in event.tags) return LotlReceipt.NotLotl

        return try {
            when (val result = lotl.unwrapFromNostr(event.toJsonString(), RadixProtocol.NOSTR_CONFIG)) {
                is NostrUnwrapResult.Message -> {
                    val message = result.message
                    if (message.preKeyConsumed) environment.onBundleStale()
                    val receipt = toReceipt(
                        lotl, event.id, message.fingerprint, message.plaintext, message.sentAtMs
                    )
                    sendWaiting()
                    receipt
                }
                is NostrUnwrapResult.AlreadyProcessed -> LotlReceipt.Nothing
                is NostrUnwrapResult.NotLotl -> LotlReceipt.NotLotl
            }
        } catch (e: LotlException) {
            Log.w(TAG, "Could not read lotl message: ${e.message}")
            LotlReceipt.Nothing
        }
    }

    /** Messages that were received, perhaps before a restart, and not forgotten yet */
    @Synchronized
    fun unreadMessages(): List<LotlReceipt.Message> {
        val lotl = lotl ?: return emptyList()
        return lotl.unreadMessages().map {
            toReceipt(lotl, it.eventId, it.fingerprint, it.plaintext, it.sentAtMs)
        }
    }

    /** Deletes a received message from storage */
    @Synchronized
    fun forget(eventID: String) {
        try {
            lotl?.deleteUnreadMessage(eventID)
        } catch (e: LotlException) {
            Log.w(TAG, "Could not delete a read message, will try again at the next start: ${e.message}")
        }
    }

    private fun toReceipt(
        lotl: Lotl,
        eventID: String,
        fingerprint: String,
        plaintext: ByteArray,
        claimedSentAtMs: ULong
    ): LotlReceipt.Message {
        val lotlPubkey = checkNotNull(lotl.getPeerNostrPubkey(fingerprint))
        val contact = contacts.recordMessage(lotlPubkey, fingerprint)
        val text = String(plaintext, Charsets.UTF_8)

        // A sender whose clock runs ahead must not pin their message to the end of the chat
        val sentAtMs = claimedSentAtMs.toLong().coerceIn(0, environment.currentTimeMillis())
        return LotlReceipt.Message(eventID, contact, fingerprint, text, sentAtMs)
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

    /**
     * Encrypts and publishes what can be sent. Messages stay readable in the queue while offline,
     * because the date inside an encrypted event decides whether recipients still look for it.
     */
    private fun sendWaiting() {
        if (!environment.isConnected()) return
        queue.update(::encryptIfPossible)
        queue.encryptedEvents()
            .filter { publishedSinceStart.add(it.id) }
            .forEach(environment::publish)
    }

    /** Returns null if encryption failed. Never falls back to another protocol. */
    private fun encryptIfPossible(message: QueuedMessage): QueuedMessage? {
        val lotl = lotl ?: return message
        val contact = contacts.find(message.lotlPubkey) ?: return message
        val fingerprint = contact.fingerprint
        if (message.event != null || !contact.canReceive || fingerprint == null) return message
        return try {
            val event = lotl.wrapForNostr(
                fingerprint,
                message.payload.toByteArray(Charsets.UTF_8),
                RadixProtocol.NOSTR_CONFIG
            )
            message.copy(event = checkNotNull(NostrEvent.fromJsonString(event)))
        } catch (e: Exception) {
            fail(message, e.message ?: "encryption failed")
            null
        }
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

        /** Apps that do not know this prefix ignore the message */
        const val INTRODUCTION_PREFIX = "lotl1:"
    }
}
