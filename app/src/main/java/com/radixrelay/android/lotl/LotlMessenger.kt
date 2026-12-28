package com.radixrelay.android.lotl

import android.util.Log
import com.radixrelay.android.nostr.NostrEvent
import com.radixrelay.android.nostr.NostrKind
import kotlinx.coroutines.flow.StateFlow
import uniffi.lotl.Lotl
import uniffi.lotl.LotlException
import uniffi.lotl.NostrAnnouncement
import uniffi.lotl.NostrPublishedBundle
import uniffi.lotl.NostrReceiveResult
import uniffi.lotl.ReceivedMessage

/** What a [LotlMessenger] needs from the app around it */
interface LotlEnvironment {
    /** Whether [publish] can reach a relay now */
    fun isConnected(): Boolean

    /**
     * Sends the event on every connection until a relay accepts it. Then call
     * [LotlMessenger.onAccepted].
     */
    fun publish(event: NostrEvent)

    /**
     * Like [publish], but a new connection waits for [LotlMessenger.sendWaiting], which hands over
     * the event again or replaces it
     */
    fun publishMessage(event: NostrEvent)

    fun stopPublishing(eventID: String)

    /** Replaces the authors whose prekey bundles are delivered to [LotlMessenger.onBundle] */
    fun watchBundles(authors: List<String>)

    /** The published bundle holds a used key, so [LotlMessenger.publishBundle] should run soon */
    fun onBundleStale()

    /** A relay has accepted the message */
    fun onSent(messageID: String)

    fun onSendFailed(messageID: String, reason: String)
}

sealed class LotlReceipt {
    /** Stays stored until [LotlMessenger.forget] is called with its [historyID] */
    data class Message(
        val historyID: Long,
        val contact: LotlContact,
        val fingerprint: String,
        val text: String,
        val sentAtMs: Long
    ) : LotlReceipt() {
        /** Identifies the message in its chat, also after a wipe, when history IDs start again */
        val messageID: String get() = "lotl-$historyID-$sentAtMs"
    }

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
    private val environment: LotlEnvironment
) {
    private var lotl: Lotl? = null
    private var isStarted = false
    private val directory = BundleDirectory()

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
        lotl?.performKeyMaintenance()
        publishBundle()
        sendWaiting()
    }

    /** Makes it possible to receive messages without announcing anything */
    @Synchronized
    fun open() {
        if (lotl != null) return
        val opened = database.open()
        publicKey = opened.nostrPublicKey(RadixProtocol.NOSTR_CONFIG)
        fingerprint = opened.getFingerprint()
        lotl = opened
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
        directory.clear()
        publicKey = null
        fingerprint = null
        lotl?.close()
        lotl = null
        isStarted = false
        contacts.clear()
        database.delete()
        return withdrawal
    }

    // MARK: - Our keys

    /** Publishes the prekeys that others need to write to us */
    @Synchronized
    fun publishBundle() {
        val lotl = lotl ?: return
        environment.publish(parse(lotl.announceNostrBundle(announcementTags(lotl), RadixProtocol.NOSTR_CONFIG)))
    }

    /** Failing to sign the withdrawal must not stop a wipe */
    private fun signWithdrawal(lotl: Lotl): NostrEvent? = try {
        parse(lotl.withdrawNostrBundle(announcementTags(lotl), RadixProtocol.NOSTR_CONFIG))
    } catch (e: Exception) {
        Log.w(TAG, "Could not withdraw our bundle: ${e.message}")
        null
    }

    /** Released desktop apps ignore announcements without a version, also withdrawals */
    private fun announcementTags(lotl: Lotl) = listOf(
        listOf("rdx", lotl.getFingerprint()),
        listOf(RadixProtocol.VERSION_TAG, RadixProtocol.VERSION),
        listOf("bundle_timestamp", (System.currentTimeMillis() / 1000).toString())
    )

    /**
     * Rotates keys that are due.
     *
     * @return whether [publishBundle] must be called, because no relay has accepted our newest keys
     */
    @Synchronized
    fun maintainKeys(): Boolean {
        val lotl = lotl ?: return false
        lotl.performKeyMaintenance()
        return !lotl.isNostrBundleCurrent(RadixProtocol.NOSTR_CONFIG)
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
        val newKey = contacts.find(contact.lotlPubkey)?.offeredKey?.lotlPubkey
        if (newKey == null || newKey != contact.offeredKey?.lotlPubkey) return false
        // First, because nothing holds messages to the old key once the new one is accepted
        orNull("move waiting messages to a new key") {
            lotl?.redirectQueuedNostrMessages(contact.lotlPubkey, newKey)
        } ?: return false
        contacts.acceptOfferedKey(contact) ?: return false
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
        lotl.addContactFromNostrBundle(bundle.payload, null, RadixProtocol.NOSTR_CONFIG)
        return contacts.add(bundle.author, fingerprint).lotlPubkey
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
        val announcement = try {
            lotl.readNostrAnnouncement(
                event.toJsonString(), RadixProtocol.REQUIRED_VERSION, RadixProtocol.NOSTR_CONFIG
            )
        } catch (e: LotlException) {
            Log.w(TAG, "Ignored an unusable bundle: ${e.message}")
            return
        }
        when (announcement) {
            is NostrAnnouncement.Published -> {
                directory.add(announcement.bundle)
                if (contacts.withoutSession().any { it.lotlPubkey == announcement.bundle.author }) openMissingSessions()
            }
            is NostrAnnouncement.Withdrawn -> directory.remove(announcement.author)
            is NostrAnnouncement.Incompatible -> {
                Log.w(TAG, "Ignored a bundle from an incompatible release: ${announcement.version}")
                directory.remove(announcement.author)
            }
            is NostrAnnouncement.Irrelevant -> Unit
        }
    }

    private fun openSession(lotl: Lotl, bundle: NostrPublishedBundle) {
        try {
            lotl.processNostrBundle(bundle.payload, null, RadixProtocol.NOSTR_CONFIG)
            contacts.recordSession(bundle.author, bundle.fingerprint)
        } catch (e: Exception) {
            Log.w(TAG, "Could not open a session: ${e.message}")
        }
    }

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
        try {
            open()
            checkNotNull(lotl).queueNostrMessage(contact.lotlPubkey, payload.toByteArray(Charsets.UTF_8), messageID)
        } catch (e: Exception) {
            fail(messageID, e.message ?: "encryption is unavailable")
            return
        }
        sendWaiting()
    }

    /**
     * Encrypts and publishes what can be sent. Call when a relay connects, and regularly while one
     * is connected, because lotl replaces events that recipients may no longer look for.
     */
    @Synchronized
    fun sendWaiting() {
        if (!environment.isConnected()) return
        val onHold = contacts.withOfferedKey().map { it.lotlPubkey }
        val update = orNull("prepare waiting messages") {
            lotl?.prepareQueuedNostrMessages(onHold, RadixProtocol.NOSTR_CONFIG)
        } ?: return
        update.failed.forEach { fail(it.reference, it.reason) }
        update.ready.forEach { outgoing ->
            outgoing.replacesEventId?.let(environment::stopPublishing)
            environment.publishMessage(parse(outgoing.eventJson))
        }
    }

    /** Call when a relay has accepted an event */
    @Synchronized
    fun onAccepted(eventId: String) {
        val message = orNull("record that a relay accepted a message") { lotl?.recordNostrMessageAccepted(eventId) }
        message?.reference?.let(environment::onSent)
        orNull("record that a relay accepted our bundle") { lotl?.recordNostrAnnouncementAccepted(eventId) }
    }

    @Synchronized
    fun receive(event: NostrEvent): LotlReceipt {
        val lotl = lotl ?: return LotlReceipt.NotLotl
        if (listOf("p", publicKey) !in event.tags) return LotlReceipt.NotLotl

        return try {
            when (val result = lotl.receiveFromNostr(event.toJsonString(), RadixProtocol.NOSTR_CONFIG)) {
                is NostrReceiveResult.Message -> {
                    if (result.preKeyConsumed) environment.onBundleStale()
                    toReceipt(lotl, result.message).also { sendWaiting() }
                }
                is NostrReceiveResult.AlreadyProcessed -> LotlReceipt.Nothing
                is NostrReceiveResult.NotLotl -> LotlReceipt.NotLotl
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
        return lotl.receivedMessages().map { toReceipt(lotl, it) }
    }

    /** Deletes a received message from storage */
    @Synchronized
    fun forget(historyID: Long) {
        orNull("delete a read message, will try again at the next start") { lotl?.deleteMessage(historyID) }
    }

    /**
     * Deletes the messages exchanged with a contact, also those that were not sent yet. The contact
     * and the session stay, so that messages to them never return to NIP-17.
     */
    @Synchronized
    fun forgetConversation(pubkey: String) {
        val contact = contacts.find(pubkey) ?: return
        orNull("delete a conversation") {
            lotl?.removeQueuedNostrMessagesFor(contact.lotlPubkey)
                ?.mapNotNull { it.eventId }
                ?.forEach(environment::stopPublishing)
            contact.fingerprint?.let { lotl?.deleteConversation(it) }
        }
    }

    private fun toReceipt(lotl: Lotl, message: ReceivedMessage): LotlReceipt.Message {
        val lotlPubkey = checkNotNull(lotl.getPeerNostrPubkey(message.fingerprint))
        val contact = contacts.recordMessage(lotlPubkey, message.fingerprint)
        val text = String(message.plaintext, Charsets.UTF_8)
        return LotlReceipt.Message(message.historyId, contact, message.fingerprint, text, message.sentAtMs)
    }

    // MARK: - Catching up

    /** When a message subscription must start, in milliseconds, or null to ask for everything */
    @Synchronized
    fun messagesSinceMs(): Long? =
        orNull("read the last sync") { lotl?.nostrSubscriptionStart() }?.let { it.toLong() * 1000 }

    /** Call when a relay has delivered every stored message for a subscription that was opened at the given time */
    @Synchronized
    fun recordSync(subscribedAtMs: Long) {
        orNull("record a sync") { lotl?.recordNostrSync((subscribedAtMs / 1000).toULong()) }
    }

    // MARK: - Helpers

    /** For work that may fail without harm */
    private fun <T> orNull(purpose: String, work: () -> T?): T? = try {
        work()
    } catch (e: LotlException) {
        Log.w(TAG, "Could not $purpose: ${e.message}")
        null
    }

    private fun fail(messageID: String?, reason: String) {
        Log.e(TAG, "Could not send lotl message: $reason")
        messageID?.let { environment.onSendFailed(it, reason) }
    }

    private fun sign(lotl: Lotl, tags: List<List<String>>, content: String): NostrEvent {
        val json = lotl.signNostrEvent(
            NostrKind.APP_DATA.toUShort(), tags, content, RadixProtocol.NOSTR_CONFIG
        )
        return parse(json)
    }

    private fun parse(eventJson: String): NostrEvent = checkNotNull(NostrEvent.fromJsonString(eventJson))

    companion object {
        private const val TAG = "LotlMessenger"
        private const val INTRODUCTION_TAG = "radix_account_link_v1"

        /** Apps that do not know this prefix ignore the message */
        const val INTRODUCTION_PREFIX = "lotl1:"
    }
}
