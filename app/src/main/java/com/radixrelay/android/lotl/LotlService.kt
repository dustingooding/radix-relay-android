package com.radixrelay.android.lotl

import android.content.Context
import android.util.Log
import com.radixrelay.android.favorites.FavoriteRelationship
import com.radixrelay.android.favorites.FavoritesChangeListener
import com.radixrelay.android.favorites.FavoritesPersistenceService
import com.radixrelay.android.identity.SecureIdentityStateManager
import com.radixrelay.android.model.DeliveryStatus
import com.radixrelay.android.nostr.AccountRelays
import com.radixrelay.android.nostr.Bech32
import com.radixrelay.android.nostr.NostrEvent
import com.radixrelay.android.nostr.NostrFilter
import com.radixrelay.android.nostr.NostrIdentity
import com.radixrelay.android.nostr.NostrIdentityBridge
import com.radixrelay.android.nostr.NostrProtocol
import com.radixrelay.android.nostr.NostrRelayManager
import com.radixrelay.android.nostr.StoredEventsSync
import com.radixrelay.android.nostr.toHexString
import com.radixrelay.android.services.AppStateStore
import com.radixrelay.android.services.SeenMessageStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue

/** Connects [LotlMessenger] to relays, favorites, and app storage */
class LotlService private constructor(private val context: Context) : LotlEnvironment {
    private val secrets = SecureIdentityStateManager(context).secretStore
    private val relayManager = NostrRelayManager.getInstance(context)
    private val lotlRelays = LotlRelays(relayManager)
    private val accountRelays = AccountRelays(relayManager)
    private val messenger = LotlMessenger(
        LotlDatabase(File(context.noBackupFilesDir, "lotl.db"), secrets),
        LotlContacts(secrets),
        this
    )

    /** Runs one task at a time, so that events are handled in the order they were launched */
    val dispatcher = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val unread = UnreadLotlMessages(SeenMessageStore.getInstance(context), ::forget)

    @Volatile
    private var maintenanceJob: Job? = null
    @Volatile
    private var resendJob: Job? = null
    @Volatile
    private var republishJob: Job? = null
    @Volatile
    private var isDiscovering = false
    private val introducedTo = mutableSetOf<String>()

    @Volatile
    private var appHandler: ((NostrEvent) -> Unit)? = null

    /** What a background check has received, but only the app can show */
    private val keptForApp = ConcurrentLinkedQueue<NostrEvent>()

    /** Whether the app itself receives messages, which it does from its first launch until the process ends */
    val isAppReceiving: Boolean get() = appHandler != null

    private val favoritesListener = object : FavoritesChangeListener {
        override fun onFavoriteChanged(noiseKeyHex: String) {
            scope.launch { introduceToFavorites() }
        }

        override fun onAllCleared() = Unit
    }

    init {
        scope.launch { relayManager.connectedRelays.collect { if (it in lotlRelays.urls) messenger.onConnected() } }
        scope.launch { relayManager.acceptedEvents.collect { messenger.onAccepted(it.eventID, it.relayUrl) } }
    }

    /**
     * Starts receiving. Call again to replace the callbacks.
     *
     * @param onUnread receives the messages that were not read yet, also those from before a restart
     */
    fun start(onUnread: (LotlReceipt.Message) -> Unit, onGiftWrap: (NostrEvent) -> Unit) {
        appHandler = onGiftWrap
        scope.launch {
            // A background check may just have disconnected
            relayManager.connect()
            generateSequence(keptForApp::poll).forEach(onGiftWrap)
            try {
                messenger.start()
                messenger.unreadMessages().forEach(onUnread)
            } catch (e: Exception) {
                Log.e(TAG, "lotl is unavailable: ${e.message}")
                return@launch
            }
            subscribeToMessages(onGiftWrap)
            messenger.openMissingSessions()
            FavoritesPersistenceService.shared.addListener(favoritesListener)
            introduceToFavorites()
            startKeyMaintenance()
            startResending()
        }
    }

    /**
     * Receives what waits on the relays while the app is closed, then disconnects. Publishes only
     * messages that the user has already sent, and new keys if the published ones cannot be used
     * anymore.
     *
     * @param onMessage receives lotl messages, which stay stored for the app
     * @param onOtherGiftWrap receives what does not belong to lotl
     */
    suspend fun receiveOnce(
        identity: NostrIdentity,
        onMessage: (LotlReceipt.Message) -> Unit,
        onOtherGiftWrap: (NostrEvent) -> Unit
    ) {
        if (isAppReceiving) return
        val storedEventsEnded = CompletableDeferred<Unit>()
        try {
            withContext(dispatcher) {
                messenger.open()
                subscribeForCheck(identity, onMessage, onOtherGiftWrap) { storedEventsEnded.complete(Unit) }
                relayManager.connect()
            }
            withTimeoutOrNull(CHECK_TIMEOUT_MS) { storedEventsEnded.await() } ?: return
            delay(SLOWER_RELAYS_MS)
            withContext(dispatcher) { replaceUnusableKeys() }
            withTimeoutOrNull(PUBLISH_TIMEOUT_MS) {
                while (relayManager.isWaitingForRelays()) delay(POLL_INTERVAL_MS)
            }
        } finally {
            withContext(NonCancellable + dispatcher) {
                relayManager.unsubscribe(CHECK_SUBSCRIPTION)
                relayManager.unsubscribe(CHECK_OTHERS_SUBSCRIPTION)
                if (!isAppReceiving) relayManager.disconnect()
            }
        }
    }

    /** Renews connections that may have died while Android had stopped the app, and lets messages arrive */
    suspend fun catchUp() {
        NostrRelayManager.defaultRelays().forEach(relayManager::retryConnection)
        delay(CATCH_UP_MS)
    }

    private fun subscribeForCheck(
        identity: NostrIdentity,
        onMessage: (LotlReceipt.Message) -> Unit,
        onOtherGiftWrap: (NostrEvent) -> Unit,
        onEndOfStoredEvents: () -> Unit
    ) {
        val publicKey = checkNotNull(messenger.publicKey)
        val handler = { event: NostrEvent -> onCheckedGiftWrap(event, onMessage, onOtherGiftWrap) }
        accountRelays.subscribe(
            pubkey = identity.publicKeyHex,
            sinceMs = System.currentTimeMillis() - NIP17_LOOKBACK_MS,
            id = CHECK_OTHERS_SUBSCRIPTION,
            handler = handler
        )
        lotlRelays.subscribe(
            filter = NostrFilter.lotlMessagesFor(publicKey),
            id = CHECK_SUBSCRIPTION,
            handler = handler,
            startSync = { relay -> startSync(relay, onEndOfStoredEvents) }
        )
    }

    private fun onCheckedGiftWrap(
        event: NostrEvent,
        onMessage: (LotlReceipt.Message) -> Unit,
        onOtherGiftWrap: (NostrEvent) -> Unit
    ) {
        scope.launch {
            // The user may have opened the app during the check
            appHandler?.let { it(event); return@launch }
            when (val receipt = messenger.receive(event)) {
                is LotlReceipt.Message -> onMessage(receipt)
                is LotlReceipt.Nothing -> Unit
                is LotlReceipt.NotLotl -> {
                    keptForApp += event
                    onOtherGiftWrap(event)
                }
            }
        }
    }

    private fun replaceUnusableKeys() {
        if (isAppReceiving) return
        republishJob?.cancel()
        messenger.maintainKeys()
    }

    /**
     * Destroys the lotl identity. Returns when nothing is left on disk.
     *
     * Open connections carry one last event that withdraws the identity. Offline, it is skipped.
     */
    fun wipe() {
        maintenanceJob?.cancel()
        maintenanceJob = null
        resendJob?.cancel()
        resendJob = null
        republishJob?.cancel()
        listOf(MESSAGES_SUBSCRIPTION, BUNDLES_SUBSCRIPTION, DIRECTORY_SUBSCRIPTION).forEach(relayManager::unsubscribe)
        isDiscovering = false
        val withdrawal = messenger.wipe()
        unread.clear()
        keptForApp.clear()
        synchronized(introducedTo) { introducedTo.clear() }
        withdrawal?.let { lotlRelays.publishOnce(it) }
    }

    val contacts: StateFlow<List<LotlContact>> get() = messenger.allContacts

    val discoveredFingerprints: StateFlow<List<String>> = messenger.discoveredFingerprints

    fun findContact(pubkey: String): LotlContact? = messenger.findContact(pubkey)

    suspend fun ourFingerprint(): String? = withContext(dispatcher) { messenger.fingerprint }

    /** Collects the bundles of all Radix Relay users until the app stops */
    fun discoverContacts() {
        scope.launch {
            if (messenger.publicKey == null || isDiscovering) return@launch
            isDiscovering = true
            lotlRelays.subscribe(
                filter = NostrFilter.preKeyBundles(RadixProtocol.BUNDLE_TAG),
                id = DIRECTORY_SUBSCRIPTION,
                handler = ::onBundle
            )
        }
    }

    /** See [LotlMessenger.addContact] */
    suspend fun addContact(fingerprint: String, nickname: String): LotlContact? =
        withContext(dispatcher) { messenger.addContact(fingerprint, nickname) }

    /** See [LotlMessenger.acceptOfferedKey] */
    fun acceptOfferedKey(contact: LotlContact) {
        scope.launch {
            if (!messenger.acceptOfferedKey(contact)) return@launch
            // Whoever has a new key may no longer know ours
            synchronized(introducedTo) { introducedTo.remove(contact.accountPubkey) }
            introduceToFavorites()
        }
    }

    /** See [LotlMessenger.send] */
    fun send(pubkey: String, packet: String, text: String? = null, messageID: String? = null) {
        scope.launch { messenger.send(pubkey, packet, text, messageID) }
    }

    /** Call on [dispatcher] */
    fun receive(event: NostrEvent): LotlReceipt = messenger.receive(event)

    /** See [UnreadLotlMessages.keepUntilRead] */
    fun keepUntilRead(historyID: Long, messageID: String) = unread.keepUntilRead(historyID, messageID)

    /** See [LotlMessenger.forget] */
    fun forget(historyID: Long) {
        scope.launch { messenger.forget(historyID) }
    }

    /** See [LotlMessenger.forgetConversation] */
    fun forgetConversation(pubkey: String) {
        scope.launch { messenger.forgetConversation(pubkey) }
    }

    /** Call on [dispatcher] */
    fun acceptIntroduction(text: String, senderAccountPubkey: String): IntroductionResult =
        messenger.acceptIntroduction(text, senderAccountPubkey)

    // MARK: - LotlEnvironment

    override val relays: List<String> get() = lotlRelays.urls

    override fun isConnected(): Boolean = lotlRelays.isConnected()

    override fun publish(event: NostrEvent, relays: List<String>) = lotlRelays.publishPrepared(event, relays)

    override fun stopPublishing(eventID: String) = relayManager.cancelEvent(eventID)

    override fun watchBundles(authors: List<String>) {
        if (authors.isEmpty()) {
            relayManager.unsubscribe(BUNDLES_SUBSCRIPTION)
            return
        }
        lotlRelays.subscribe(
            filter = NostrFilter.preKeyBundles(RadixProtocol.BUNDLE_TAG, authors),
            id = BUNDLES_SUBSCRIPTION,
            handler = ::onBundle
        )
    }

    /**
     * Waits for a burst of messages to finish. Relays keep only one of several bundles published
     * within a second, and it might not be the newest.
     */
    override fun onBundleStale() {
        republishJob?.cancel()
        republishJob = scope.launch {
            delay(REPUBLISH_DELAY_MS)
            messenger.renewBundle()
        }
    }

    override fun onSent(messageID: String) =
        AppStateStore.updatePrivateMessageStatus(messageID, DeliveryStatus.Sent)

    override fun onSendFailed(messageID: String, reason: String) =
        AppStateStore.updatePrivateMessageStatus(messageID, DeliveryStatus.Failed(reason))

    // MARK: - Helpers

    private fun onBundle(event: NostrEvent) {
        scope.launch { messenger.onBundle(event) }
    }

    private fun subscribeToMessages(onGiftWrap: (NostrEvent) -> Unit) {
        val publicKey = messenger.publicKey ?: return
        lotlRelays.subscribe(
            filter = NostrFilter.lotlMessagesFor(publicKey),
            id = MESSAGES_SUBSCRIPTION,
            handler = onGiftWrap,
            startSync = { relay -> startSync(relay) }
        )
    }

    /** @param onComplete called when the relay has delivered everything it had stored */
    private fun startSync(relay: String, onComplete: () -> Unit = {}): StoredEventsSync {
        val sync = messenger.startSync(relay)
        return object : StoredEventsSync {
            override val since = sync.since

            override fun onStoredEvents(events: List<NostrEvent>, requestOlder: (until: Long) -> Unit) {
                scope.launch {
                    val until = sync.nextUntil(events)
                    if (until == null) onComplete() else requestOlder(until)
                }
            }
        }
    }

    private fun startKeyMaintenance() {
        if (maintenanceJob?.isActive == true) return
        maintenanceJob = scope.launch {
            while (isActive) {
                delay(MAINTENANCE_INTERVAL_MS)
                messenger.maintainKeys()
            }
        }
    }

    private fun startResending() {
        if (resendJob?.isActive == true) return
        resendJob = scope.launch {
            while (isActive) {
                delay(RESEND_INTERVAL_MS)
                messenger.sendWaiting()
            }
        }
    }

    /**
     * Tells mutual favorites which lotl key is ours, once per launch until they use it.
     *
     * The introduction travels over NIP-17, because that is the only channel we share so far.
     */
    private fun introduceToFavorites() {
        val identity = NostrIdentityBridge.getCurrentNostrIdentity(context) ?: return
        FavoritesPersistenceService.shared.getMutualFavorites()
            .mapNotNull { it.nostrPubkeyHex() }
            .filter { messenger.findContact(it)?.hasWritten != true }
            .forEach { recipient ->
                val introduction = messenger.createIntroduction(identity.publicKeyHex) ?: return
                val isNew = synchronized(introducedTo) { introducedTo.add(recipient) }
                if (isNew) {
                    NostrProtocol.createPrivateMessage(introduction, recipient, identity)
                        .forEach(lotlRelays::publish)
                }
            }
    }

    companion object {
        private const val TAG = "LotlService"
        private const val MESSAGES_SUBSCRIPTION = "lotl-messages"
        private const val BUNDLES_SUBSCRIPTION = "lotl-bundles"
        private const val DIRECTORY_SUBSCRIPTION = "lotl-directory"
        private const val CHECK_SUBSCRIPTION = "lotl-check"
        private const val CHECK_OTHERS_SUBSCRIPTION = "chat-check"
        private const val CHECK_TIMEOUT_MS = 30_000L
        private const val SLOWER_RELAYS_MS = 5_000L
        private const val PUBLISH_TIMEOUT_MS = 5_000L
        private const val POLL_INTERVAL_MS = 200L
        private const val CATCH_UP_MS = 20_000L
        private const val NIP17_LOOKBACK_MS = 48 * 60 * 60 * 1000L
        private const val REPUBLISH_DELAY_MS = 3_000L

        /** Keys need care once a day, but this timer stops while the device sleeps */
        private const val MAINTENANCE_INTERVAL_MS = 60 * 60 * 1000L

        /** Keeps events close to the one hour after which lotl replaces them */
        private const val RESEND_INTERVAL_MS = 10 * 60 * 1000L

        @Volatile
        private var instance: LotlService? = null

        fun getInstance(context: Context): LotlService = instance ?: synchronized(this) {
            instance ?: LotlService(context.applicationContext).also { instance = it }
        }
    }
}

/** The peer's NIP-17 account key, normalized to hex */
fun FavoriteRelationship.nostrPubkeyHex(): String? = peerNostrPublicKey?.let { key ->
    if (!key.startsWith("npub1")) return key.lowercase()
    runCatching { Bech32.decode(key) }.getOrNull()?.second?.toHexString()
}

/** Contacts who use lotl can be answered even after the user removed them from the favorites */
fun FavoriteRelationship.canReceiveOverNostr(usesLotl: (pubkey: String) -> Boolean): Boolean {
    val pubkey = nostrPubkeyHex() ?: return false
    return isMutual || usesLotl(pubkey)
}
