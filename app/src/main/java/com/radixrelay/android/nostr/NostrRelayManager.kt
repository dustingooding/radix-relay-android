package com.radixrelay.android.nostr

import android.util.Log
import com.google.gson.Gson
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import com.google.gson.JsonArray
import com.google.gson.JsonParser
import com.radixrelay.android.net.OkHttpProvider
import kotlinx.coroutines.*
import okhttp3.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

/**
 * Manages WebSocket connections to Nostr relays
 * Compatible with iOS implementation with Android-specific optimizations
 */
class NostrRelayManager internal constructor(
    /** Called for every connection, because the client depends on the Tor setting */
    private val webSocketFactory: () -> WebSocket.Factory = OkHttpProvider::webSocketClient,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
    private val random: Random = Random.Default,
    /** Any steadily growing time, because only differences matter */
    private val clockMs: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) },
    private val nearestRelays: (geohash: String, count: Int) -> List<String> =
        RelayDirectory::closestRelaysForGeohash
) {
    
    companion object {
        /**
         * These relays carry private messages, so they must return the gift wraps and the lotl key
         * bundles that they accept. All but offchain.pub are also default relays of the bitchat apps.
         */
        private val DEFAULT_RELAYS = listOf(
            "wss://relay.primal.net",
            "wss://offchain.pub",
            "wss://relay.ditto.pub",
            "wss://nostr.bitcoiner.social",
            "wss://nostr.data.haus"
        )

        /** Reads the list above when it is created */
        @JvmStatic
        val shared = NostrRelayManager()
        
        private const val TAG = "NostrRelayManager"

        private const val OLDER_EVENTS_SUFFIX = "-older"
        
        /**
         * Get instance for Android compatibility (context-aware calls)
         */
        fun getInstance(context: android.content.Context): NostrRelayManager {
            return shared
        }

        // Exponential backoff configuration (same as iOS)
        private const val INITIAL_BACKOFF_INTERVAL = com.radixrelay.android.util.AppConstants.Nostr.INITIAL_BACKOFF_INTERVAL_MS  // 1 second
        private const val MAX_BACKOFF_INTERVAL = com.radixrelay.android.util.AppConstants.Nostr.MAX_BACKOFF_INTERVAL_MS    // 5 minutes
        private const val BACKOFF_MULTIPLIER = com.radixrelay.android.util.AppConstants.Nostr.BACKOFF_MULTIPLIER
        private const val MAX_BACKOFF_JITTER = com.radixrelay.android.util.AppConstants.Nostr.MAX_BACKOFF_JITTER
        
        // Track gift-wraps we initiated for logging
        private val pendingGiftWrapIDs = ConcurrentHashMap.newKeySet<String>()
        
        fun registerPendingGiftWrap(id: String) {
            pendingGiftWrapIDs.add(id)
        }

        fun defaultRelays(): List<String> = DEFAULT_RELAYS

        private fun <T> signalFlow() = MutableSharedFlow<T>(
            extraBufferCapacity = 256,
            onBufferOverflow = BufferOverflow.DROP_OLDEST
        )
    }
    
    /**
     * Relay status information
     */
    data class Relay(
        val url: String,
        var isConnected: Boolean = false,
        var lastError: Throwable? = null,
        var lastConnectedAt: Long? = null,
        var messagesSent: Int = 0,
        var messagesReceived: Int = 0,
        var reconnectAttempts: Int = 0,
        var lastDisconnectedAt: Long? = null,
        /** On the clock of the relay manager, which is not the time of day */
        var nextReconnectTime: Long? = null,
        /** The server answered the last attempt, but did not open a WebSocket */
        var isRefusing: Boolean = false
    )
    
    // Published state
    private val _relays = MutableStateFlow<List<Relay>>(emptyList())
    val relays: StateFlow<List<Relay>> = _relays.asStateFlow()
    
    private val _isConnected = MutableStateFlow<Boolean>(false)
    val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

    private val _connectedRelays = signalFlow<String>()

    /** Emits the URL of every relay that connects */
    val connectedRelays: SharedFlow<String> = _connectedRelays.asSharedFlow()

    data class Acceptance(val eventID: String, val relayUrl: String)

    private val _acceptedEvents = signalFlow<Acceptance>()

    /** Emits every event of ours that a relay accepts */
    val acceptedEvents: SharedFlow<Acceptance> = _acceptedEvents.asSharedFlow()
    
    // Internal state
    private val relaysList = mutableListOf<Relay>()
    private val connections = ConcurrentHashMap<String, WebSocket>()
    private val connectionLock = Any()
    private val reconnectJobs = ConcurrentHashMap<String, Job>()

    @Volatile
    private var shouldBeConnected = false
    private val subscriptions = ConcurrentHashMap<String, Set<String>>() // relay URL -> subscription IDs
    private val messageHandlers = ConcurrentHashMap<String, (NostrEvent) -> Unit>()
    
    // Persistent subscription tracking for robust reconnection
    private val activeSubscriptions = ConcurrentHashMap<String, SubscriptionInfo>() // subscription ID -> info
    
    /**
     * Information about an active subscription that needs to be maintained across reconnections
     */
    data class SubscriptionInfo(
        val id: String,
        val filter: NostrFilter,
        val handler: (NostrEvent) -> Unit,
        val targetRelayUrls: Set<String>? = null, // null means all relays
        val createdAt: Long = System.currentTimeMillis(),
        val originGeohash: String? = null, // used for logging and grouping
        /** Called whenever the subscription is sent to a relay. Without it, stored events may be missing. */
        val startSync: ((relayUrl: String) -> StoredEventsSync)? = null
    )

    private val storedEvents = StoredEventsCollector()
    
    // Event deduplication system
    private val eventDeduplicator = NostrEventDeduplicator.getInstance()
    
    // Message queue for reliability
    private class PendingEvent(
        val event: NostrEvent,
        relayUrls: List<String>,
        /** Whether a new connection must not carry the event until the caller hands it over again */
        var waitsForCaller: Boolean = false
    ) {
        /** Relays that have not accepted the event, with the connection that it was last sent on */
        val unansweredRelays: MutableMap<String, WebSocket?> = relayUrls.associateWith { null }.toMutableMap()
    }

    /** Events are sent at most once on every connection until the relay accepts them */
    private val messageQueue = mutableListOf<PendingEvent>()
    private val messageQueueLock = Any()
    
    // Subscription validation timer
    private var subscriptionValidationJob: Job? = null
    private val SUBSCRIPTION_VALIDATION_INTERVAL = com.radixrelay.android.util.AppConstants.Nostr.SUBSCRIPTION_VALIDATION_INTERVAL_MS // 30 seconds
    
    private val gson by lazy { NostrRequest.createGson() }
    
    // Per-geohash relay selection
    private val geohashToRelays = ConcurrentHashMap<String, Set<String>>() // geohash -> relay URLs

    // --- Public API for geohash-specific operation ---

    /**
     * Compute and connect to relays for a given geohash (nearest + optional defaults), cache the mapping.
     */
    fun ensureGeohashRelaysConnected(geohash: String, nRelays: Int = 5, includeDefaults: Boolean = false) {
        try {
            val nearest = nearestRelays(geohash, nRelays)
            val selected = if (includeDefaults) {
                (nearest + Companion.defaultRelays()).toSet()
            } else nearest.toSet()
            if (selected.isEmpty()) {
                Log.w(TAG, "No relays selected for geohash=$geohash")
                return
            }
            geohashToRelays[geohash] = selected
            Log.i(TAG, "🌐 Geohash $geohash using ${selected.size} relays: ${selected.joinToString()}")
            ensureConnectionsFor(selected)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to ensure relays for $geohash: ${e.message}")
        }
    }

    /**
     * Get relays mapped to a geohash (empty list if none configured).
     */
    fun getRelaysForGeohash(geohash: String): List<String> {
        return geohashToRelays[geohash]?.toList() ?: emptyList()
    }

    /**
     * Subscribe with explicit geohash routing; ensures connections exist, then targets only those relays.
     */
    fun subscribeForGeohash(
        geohash: String,
        filter: NostrFilter,
        id: String = generateSubscriptionId(),
        handler: (NostrEvent) -> Unit,
        includeDefaults: Boolean = false,
        nRelays: Int = 5
    ): String {
        ensureGeohashRelaysConnected(geohash, nRelays, includeDefaults)
        val relayUrls = getRelaysForGeohash(geohash)
        Log.d(TAG, "📡 Subscribing id=$id for geohash=$geohash on ${relayUrls.size} relays")
        return subscribe(
            filter = filter,
            id = id,
            handler = handler,
            targetRelayUrls = relayUrls
        ).also {
            // update origin geohash for this subscription
            activeSubscriptions[it]?.let { sub ->
                activeSubscriptions[it] = sub.copy(originGeohash = geohash)
            }
        }
    }

    /**
     * Send an event specifically to a geohash's relays (+ optional defaults).
     */
    fun sendEventToGeohash(event: NostrEvent, geohash: String, includeDefaults: Boolean = false, nRelays: Int = 5) {
        ensureGeohashRelaysConnected(geohash, nRelays, includeDefaults)
        val relayUrls = getRelaysForGeohash(geohash)
        if (relayUrls.isEmpty()) {
            Log.w(TAG, "No target relays to send event for geohash=$geohash; falling back to defaults")
            sendEvent(event, Companion.defaultRelays())
            return
        }
        Log.v(TAG, "📤 Sending event kind=${event.kind} to ${relayUrls.size} relays for geohash=$geohash")
        sendEvent(event, relayUrls)
    }

    // --- Internal helpers ---

    private fun ensureConnectionsFor(relayUrls: Set<String>) {
        shouldBeConnected = true
        // Ensure relays are tracked for UI/status
        relayUrls.forEach { url ->
            if (relaysList.none { it.url == url }) {
                relaysList.add(Relay(url))
            }
        }
        updateRelaysList()

        scope.launch {
            relayUrls.forEach { relayUrl ->
                launch {
                    if (!connections.containsKey(relayUrl)) {
                        connectUnlessRefused(relayUrl)
                    }
                }
            }
        }
    }

    init {
        try {
            relaysList.addAll(defaultRelays().map { Relay(it) })
            _relays.value = relaysList.toList()
            updateConnectionStatus()
            Log.d(TAG, "✅ NostrRelayManager initialized with ${relaysList.size} default relays")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize NostrRelayManager: ${e.message}", e)
            // Initialize with empty list as fallback
            _relays.value = emptyList()
            _isConnected.value = false
        }
    }
    
    /**
     * Connect to all configured relays
     */
    fun connect() {
        Log.d(TAG, "🌐 Connecting to ${relaysList.size} Nostr relays")
        shouldBeConnected = true
        
        scope.launch {
            relaysList.forEach { relay ->
                launch {
                    connectUnlessRefused(relay.url)
                }
            }
        }
        
        // Start periodic subscription validation
        startSubscriptionValidation()
    }
    
    /**
     * Disconnect from all relays
     */
    fun disconnect() {
        Log.d(TAG, "Disconnecting from all relays")
        shouldBeConnected = false
        
        // Stop subscription validation
        stopSubscriptionValidation()
        
        reconnectJobs.values.forEach { it.cancel() }
        reconnectJobs.clear()
        synchronized(connectionLock) {
            connections.values.forEach { webSocket ->
                webSocket.close(1000, "Manual disconnect")
            }
            connections.clear()
        }
        relaysList.forEach { it.isConnected = false }
        
        // Clear subscriptions
        subscriptions.clear()
        
        updateConnectionStatus()
    }
    
    /** Sends an event over the connections that are open now, and forgets it */
    fun sendOnceIfConnected(event: NostrEvent, relayUrls: List<String>) {
        relaysList.filter { it.isConnected && it.url in relayUrls }.forEach { relay ->
            connections[relay.url]?.let { sendToRelay(event, it, relay.url) }
        }
    }

    fun isConnectedToAny(relayUrls: List<String>): Boolean =
        relaysList.any { it.isConnected && it.url in relayUrls }

    /** Whether a connected relay has not accepted one of our events yet */
    fun isWaitingForRelays(): Boolean = synchronized(messageQueueLock) {
        messageQueue.any { pending -> isConnectedToAny(pending.unansweredRelays.keys.toList()) }
    }

    /**
     * Send an event to specified relays (or all if none specified)
     */
    fun sendEvent(event: NostrEvent, relayUrls: List<String>? = null) {
        val targetRelays = relayUrls ?: relaysList.map { it.url }
        
        // Add to queue for reliability
        synchronized(messageQueueLock) {
            messageQueue.add(PendingEvent(event, targetRelays))
        }
        
        // Attempt immediate send
        scope.launch {
            targetRelays.forEach { sendPendingEvents(it) }
        }
    }
    
    /**
     * Sends an event on the open connections that have not carried it yet. Later connections carry
     * it only when this is called again, so that the caller can replace an event that got too old.
     * Once a relay has accepted the event, the others get it like any event from [sendEvent].
     */
    fun sendPreparedEvent(event: NostrEvent, relayUrls: List<String>) {
        synchronized(messageQueueLock) {
            if (messageQueue.none { it.event.id == event.id }) {
                messageQueue.add(PendingEvent(event, relayUrls, waitsForCaller = true))
            }
        }
        scope.launch {
            relayUrls.forEach { relayUrl -> sendPending(relayUrl) { it.event.id == event.id } }
        }
    }

    /** Stops sending an event to relays that have not accepted it */
    fun cancelEvent(eventId: String) {
        synchronized(messageQueueLock) { messageQueue.removeAll { it.event.id == eventId } }
    }

    /**
     * Subscribe to events matching a filter
     * The subscription will be automatically re-established on reconnection
     */
    fun subscribe(
        filter: NostrFilter,
        id: String = generateSubscriptionId(),
        handler: (NostrEvent) -> Unit,
        targetRelayUrls: List<String>? = null,
        startSync: ((relayUrl: String) -> StoredEventsSync)? = null
    ): String {
        // Store subscription info for persistent tracking
        val subscriptionInfo = SubscriptionInfo(
            id = id,
            filter = filter,
            handler = handler,
            targetRelayUrls = targetRelayUrls?.toSet(),
            startSync = startSync
        )
        
        activeSubscriptions[id] = subscriptionInfo
        messageHandlers[id] = handler
        
        Log.d(TAG, "📡 Subscribing to Nostr filter id=$id ${filter.getDebugDescription()}")
        
        // Send subscription to appropriate relays
        sendSubscriptionToRelays(subscriptionInfo)
        
        return id
    }
    
    /**
     * Send a subscription to the appropriate relays
     */
    private fun sendSubscriptionToRelays(subscriptionInfo: SubscriptionInfo) {
        scope.launch {
            val targetRelays = subscriptionInfo.targetRelayUrls?.toList() ?: connections.keys.toList()
            
            targetRelays.forEach { relayUrl ->
                // A connection that is still opening gets all subscriptions once it is open
                val webSocket = connections[relayUrl].takeIf { isConnectedToAny(listOf(relayUrl)) }
                if (webSocket != null) {
                    openSubscription(subscriptionInfo, relayUrl, webSocket)
                } else {
                    Log.v(TAG, "⏳ Relay $relayUrl not connected, subscription will be sent on reconnection")
                }
            }
            
            if (connections.isEmpty()) {
                Log.w(TAG, "⚠️ No relay connections available for subscription, will retry on reconnection")
            }
        }
    }
    
    /**
     * Unsubscribe from a subscription
     */
    fun unsubscribe(id: String) {
        // Remove from persistent tracking
        val subscriptionInfo = activeSubscriptions.remove(id)
        messageHandlers.remove(id)
        storedEvents.forget(id)
        storedEvents.forget(id + OLDER_EVENTS_SUFFIX)
        
        if (subscriptionInfo == null) {
            Log.w(TAG, "⚠️ Attempted to unsubscribe from unknown subscription: $id")
            return
        }
        
        Log.d(TAG, "🚫 Unsubscribing from subscription: $id")
        
        val request = NostrRequest.Close(id)
        val message = gson.toJson(request, NostrRequest::class.java)
        
        scope.launch {
            connections.forEach { (relayUrl, webSocket) ->
                val currentSubs = subscriptions[relayUrl]
                if (currentSubs?.contains(id) == true) {
                    try {
                        webSocket.send(message)
                        subscriptions[relayUrl] = currentSubs - id
                        Log.v(TAG, "Unsubscribed '$id' from relay: $relayUrl")
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to unsubscribe from $relayUrl: ${e.message}")
                    }
                }
            }
        }
    }
    
    /**
     * Manually retry connection to a specific relay
     */
    fun retryConnection(relayUrl: String) {
        val relay = relaysList.find { it.url == relayUrl } ?: return
        
        // Reset reconnection attempts
        relay.reconnectAttempts = 0
        relay.nextReconnectTime = null
        
        // Disconnect if connected
        connections[relayUrl]?.close(1000, "Manual retry")
        connections.remove(relayUrl)
        
        // Attempt immediate reconnection
        scope.launch {
            connectToRelay(relayUrl)
        }
    }
    
    /**
     * Reset all relay connections
     * This will automatically restore all subscriptions when reconnected.
     * A relay that refuses us keeps its retry delay, because the reset does not change its answer.
     * Does nothing if nobody has asked for connections yet.
     */
    fun resetAllConnections() {
        if (!shouldBeConnected) return
        disconnect()
        
        relaysList.filterNot { it.isRefusing }.forEach { relay ->
            relay.reconnectAttempts = 0
            relay.nextReconnectTime = null
            relay.lastError = null
        }
        
        // Reconnect - subscriptions will be automatically restored in onOpen
        connect()
    }
    
    /** Call when the device has moved to another network, where the old connections are dead */
    fun onNetworkChanged() = resetAllConnections()

    /**
     * Force re-establishment of all subscriptions on currently connected relays
     * Useful for ensuring subscription consistency after network issues
     */
    fun reestablishAllSubscriptions() {
        Log.d(TAG, "🔄 Force re-establishing all ${activeSubscriptions.size} active subscriptions")
        
        scope.launch {
            connections.forEach { (relayUrl, webSocket) ->
                restoreSubscriptionsForRelay(relayUrl, webSocket)
            }
        }
    }
    
    /**
     * Clear all subscription tracking, message handlers, routing caches, and queued messages.
     * Intended for panic/reset flows prior to reconnecting and re-subscribing from scratch.
     */
    fun clearAllSubscriptions() {
        try {
            // Clear persistent subscription tracking
            activeSubscriptions.clear()
            messageHandlers.clear()
            subscriptions.clear()

            // Clear routing caches (per-geohash relay selections)
            geohashToRelays.clear()

            // Clear any queued messages waiting to be sent
            synchronized(messageQueueLock) {
                messageQueue.clear()
            }

            Log.i(TAG, "🧹 Cleared all Nostr subscriptions and routing caches")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to clear subscriptions: ${e.message}")
        }
    }
    
    /**
     * Forget events without an answer, which are otherwise sent again on every reconnection.
     * After a panic wipe that would connect the old identity to the new one.
     */
    fun clearQueuedEvents() {
        synchronized(messageQueueLock) { messageQueue.clear() }
    }

    /**
     * Get detailed status for all relays
     */
    fun getRelayStatuses(): List<Relay> {
        return relaysList.toList()
    }
    
    /**
     * Get event deduplication statistics
     */
    fun getDeduplicationStats(): DeduplicationStats {
        return eventDeduplicator.getStats()
    }
    
    /**
     * Clear the event deduplication cache (useful for testing or debugging)
     */
    fun clearDeduplicationCache() {
        eventDeduplicator.clear()
        Log.i(TAG, "🧹 Cleared event deduplication cache")
    }
    
    /**
     * Get the count of active subscriptions
     */
    fun getActiveSubscriptionCount(): Int {
        return activeSubscriptions.size
    }
    
    /**
     * Get information about all active subscriptions (for debugging)
     */
    fun getActiveSubscriptions(): Map<String, SubscriptionInfo> {
        return activeSubscriptions.toMap()
    }
    
    /**
     * Validate subscription consistency across all relays
     * Returns a report of any inconsistencies found
     */
    fun validateSubscriptionConsistency(): SubscriptionConsistencyReport {
        val expectedSubs = activeSubscriptions.keys
        val actualSubsByRelay = subscriptions.toMap()
        val inconsistencies = mutableListOf<String>()
        
        connections.keys.forEach { relayUrl ->
            val actualSubs = actualSubsByRelay[relayUrl] ?: emptySet()
            val expectedForRelay = expectedSubs.filter { subId ->
                val subInfo = activeSubscriptions[subId]
                subInfo?.targetRelayUrls == null || subInfo.targetRelayUrls.contains(relayUrl)
            }.toSet()
            
            val missing = expectedForRelay - actualSubs
            val extra = actualSubs - expectedForRelay
            
            if (missing.isNotEmpty()) {
                inconsistencies.add("Relay $relayUrl missing subscriptions: $missing")
            }
            if (extra.isNotEmpty()) {
                inconsistencies.add("Relay $relayUrl has extra subscriptions: $extra")
            }
        }
        
        return SubscriptionConsistencyReport(
            isConsistent = inconsistencies.isEmpty(),
            inconsistencies = inconsistencies,
            totalActiveSubscriptions = activeSubscriptions.size,
            connectedRelayCount = connections.size
        )
    }
    
    data class SubscriptionConsistencyReport(
        val isConsistent: Boolean,
        val inconsistencies: List<String>,
        val totalActiveSubscriptions: Int,
        val connectedRelayCount: Int
    )
    
    /**
     * Start periodic subscription validation to ensure robustness
     */
    private fun startSubscriptionValidation() {
        stopSubscriptionValidation() // Stop any existing validation
        
        subscriptionValidationJob = scope.launch {
            while (isActive) {
                delay(SUBSCRIPTION_VALIDATION_INTERVAL)
                
                try {
                    val report = validateSubscriptionConsistency()
                    if (!report.isConsistent && report.connectedRelayCount > 0) {
                        Log.w(TAG, "⚠️ Subscription inconsistencies detected: ${report.inconsistencies}")
                        
                        // Auto-repair: re-establish subscriptions for relays with missing ones
                        connections.forEach { (relayUrl, webSocket) ->
                            val currentSubs = subscriptions[relayUrl] ?: emptySet()
                            val expectedSubs = activeSubscriptions.keys.filter { subId ->
                                val subInfo = activeSubscriptions[subId]
                                subInfo?.targetRelayUrls == null || subInfo.targetRelayUrls.contains(relayUrl)
                            }.toSet()
                            
                            val missingSubs = expectedSubs - currentSubs
                            if (missingSubs.isNotEmpty()) {
                                Log.i(TAG, "🔧 Auto-repairing ${missingSubs.size} missing subscriptions for $relayUrl")
                                restoreSubscriptionsForRelay(relayUrl, webSocket)
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error during subscription validation: ${e.message}")
                }
            }
        }
        
        Log.d(TAG, "🔄 Started periodic subscription validation (${SUBSCRIPTION_VALIDATION_INTERVAL / 1000}s interval)")
    }
    
    /**
     * Stop periodic subscription validation
     */
    private fun stopSubscriptionValidation() {
        subscriptionValidationJob?.cancel()
        subscriptionValidationJob = null
        Log.v(TAG, "⏹️ Stopped subscription validation")
    }
    
    // MARK: - Private Methods
    
    private fun connectUnlessRefused(relayUrl: String) {
        val remainingDelay = relaysList.find { it.url == relayUrl && it.isRefusing }
            ?.nextReconnectTime?.minus(clockMs()) ?: 0
        if (remainingDelay > 0) reconnectAfter(remainingDelay, relayUrl) else connectToRelay(relayUrl)
    }

    private fun reconnectAfter(delayMs: Long, relayUrl: String) {
        val reconnection = scope.launch {
            delay(delayMs)
            connectToRelay(relayUrl)
        }
        reconnectJobs.put(relayUrl, reconnection)?.cancel()
    }

    private fun connectToRelay(urlString: String) {
        // Listeners take the same lock, so they never see a socket that is not registered yet
        synchronized(connectionLock) {
            if (!connections.containsKey(urlString)) openConnection(urlString)
        }
    }

    private fun openConnection(urlString: String) {
        Log.v(TAG, "Attempting to connect to Nostr relay: $urlString")
        
        try {
            val request = Request.Builder()
                .url(urlString)
                .build()
            
            val webSocket = webSocketFactory().newWebSocket(request, RelayWebSocketListener(urlString))
            connections[urlString] = webSocket
            
        } catch (e: Exception) {
            Log.e(TAG, "❌ Failed to create WebSocket connection to $urlString: ${e.message}")
            scheduleReconnection(urlString, e)
        }
    }
    
    private fun sendPendingEvents(relayUrl: String) = sendPending(relayUrl) { !it.waitsForCaller }

    /** A connection that is still opening keeps the events until it is open, or loses them if it fails */
    private fun sendPending(relayUrl: String, isDue: (PendingEvent) -> Boolean) = synchronized(messageQueueLock) {
        val webSocket = connections[relayUrl] ?: return
        messageQueue
            .filter(isDue)
            .filter { relayUrl in it.unansweredRelays && it.unansweredRelays[relayUrl] !== webSocket }
            .filter { sendToRelay(it.event, webSocket, relayUrl) }
            .forEach { it.unansweredRelays[relayUrl] = webSocket }
    }

    /** Returns whether the connection has taken the event, which does not mean that it arrives */
    private fun sendToRelay(event: NostrEvent, webSocket: WebSocket, relayUrl: String): Boolean {
        try {
            val request = NostrRequest.Event(event)
            val message = gson.toJson(request, NostrRequest::class.java)
            
            Log.v(TAG, "📤 Sending Nostr event (kind: ${event.kind}) to relay: $relayUrl")
            
            val success = webSocket.send(message)
            if (success) {
                // Update relay stats
                val relay = relaysList.find { it.url == relayUrl }
                relay?.messagesSent = (relay?.messagesSent ?: 0) + 1
                updateRelaysList()
            } else {
                Log.e(TAG, "❌ Failed to send event to $relayUrl: WebSocket send failed")
            }
            return success
        } catch (e: Exception) {
            Log.e(TAG, "❌ Failed to send event to $relayUrl: ${e.message}")
            return false
        }
    }
    
    private fun handleMessage(message: String, relayUrl: String, webSocket: WebSocket) {
        try {
            val jsonElement = JsonParser.parseString(message)
            if (!jsonElement.isJsonArray) {
                Log.w(TAG, "Received non-array message from $relayUrl")
                return
            }
            
            val response = NostrResponse.fromJsonArray(jsonElement.asJsonArray)
            
            when (response) {
                is NostrResponse.Event -> {
                    storedEvents.add(webSocket, response.subscriptionId, response.event)
                    val subscriptionId = response.subscriptionId.removeSuffix(OLDER_EVENTS_SUFFIX)
                    if (!activeSubscriptions.containsKey(subscriptionId)) return
                    // Update relay stats
                    val relay = relaysList.find { it.url == relayUrl }
                    relay?.messagesReceived = (relay?.messagesReceived ?: 0) + 1
                    updateRelaysList()
                    
                    // CLIENT-SIDE FILTER ENFORCEMENT: Ensure this event matches the subscription's filter
                    activeSubscriptions[subscriptionId]?.let { subInfo ->
                        val matches = try { subInfo.filter.matches(response.event) } catch (e: Exception) { true }
                        if (!matches) {
                            Log.v(TAG, "🚫 Dropping event ${response.event.id.take(16)}... not matching filter for sub=$subscriptionId")
                            // Do NOT call deduplicator here to allow the correct subscription to process it later
                            return
                        }
                    }
                    
                    // DEDUPLICATION: Check if we've already processed this event
                    val wasProcessed = eventDeduplicator.processEvent(response.event) { event ->
                        // Only log non-gift-wrap events to reduce noise
                        if (event.kind != NostrKind.GIFT_WRAP) {
                            val originGeo = activeSubscriptions[subscriptionId]?.originGeohash
                            if (originGeo != null) {
                                Log.v(TAG, "📥 Processing event (kind=${event.kind}) from relay=$relayUrl geo=$originGeo sub=$subscriptionId")
                            } else {
                                Log.v(TAG, "📥 Processing event (kind=${event.kind}) from relay=$relayUrl sub=$subscriptionId")
                            }
                        }
                        
                        // Call handler for new events only
                        val handler = messageHandlers[subscriptionId]
                        if (handler != null) {
                            scope.launch(Dispatchers.Main) {
                                handler(event)
                            }
                        } else {
                            Log.w(TAG, "⚠️ No handler for subscription $subscriptionId")
                        }
                    }
                    
                    if (!wasProcessed) {
                        //Log.v(TAG, "🔄 Duplicate event ${response.event.id.take(16)}... from relay: $relayUrl")
                    }
                }
                
                is NostrResponse.EndOfStoredEvents -> {
                    Log.v(TAG, "End of stored events for subscription: ${response.subscriptionId}")
                    onEndOfStoredEvents(response.subscriptionId, webSocket)
                }
                
                is NostrResponse.Ok -> {
                    val wasGiftWrap = pendingGiftWrapIDs.remove(response.eventId)
                    if (response.accepted) {
                        recordAcceptance(response.eventId, relayUrl)
                        _acceptedEvents.tryEmit(Acceptance(response.eventId, relayUrl))
                        Log.d(TAG, "✅ Event accepted id=${response.eventId.take(16)}... by relay: $relayUrl")
                    } else {
                        val level = if (wasGiftWrap) Log.WARN else Log.ERROR
                        Log.println(level, TAG, "📮 Event ${response.eventId.take(16)}... rejected by relay: ${response.message ?: "no reason"}")
                    }
                }
                
                is NostrResponse.Notice -> {
                    Log.i(TAG, "📢 Notice from $relayUrl: ${response.message}")
                }
                
                is NostrResponse.Unknown -> {
                    Log.v(TAG, "Unknown message type from $relayUrl: ${response.raw}")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse message from $relayUrl: ${e.message}")
        }
    }
    
    private fun recordAcceptance(eventId: String, relayUrl: String) = synchronized(messageQueueLock) {
        messageQueue.filter { it.event.id == eventId }.forEach {
            it.unansweredRelays.remove(relayUrl)
            it.waitsForCaller = false
        }
        messageQueue.removeAll { it.unansweredRelays.isEmpty() }
    }

    private fun isCurrent(relayUrl: String, webSocket: WebSocket): Boolean =
        synchronized(connectionLock) { connections[relayUrl] === webSocket }

    private fun handleDisconnection(relayUrl: String, webSocket: WebSocket, error: Throwable, isRefusal: Boolean = false) {
        storedEvents.forget(webSocket)
        // A replaced socket may close long after its successor has connected
        val wasCurrent = synchronized(connectionLock) { connections.remove(relayUrl, webSocket) }
        if (wasCurrent) scheduleReconnection(relayUrl, error, isRefusal)
    }

    private fun scheduleReconnection(relayUrl: String, error: Throwable, isRefusal: Boolean = false) {
        // Subscriptions stay registered, so that they are restored on reconnection
        updateRelayStatus(relayUrl, false, error)
        
        val relay = relaysList.find { it.url == relayUrl } ?: return
        relay.reconnectAttempts++
        relay.isRefusing = isRefusal
        
        // Calculate backoff interval
        val backoffInterval = min(
            INITIAL_BACKOFF_INTERVAL * BACKOFF_MULTIPLIER.pow(relay.reconnectAttempts - 1.0),
            MAX_BACKOFF_INTERVAL.toDouble()
        ).withJitter()
        
        relay.nextReconnectTime = clockMs() + backoffInterval
        
        Log.d(TAG, "Scheduling reconnection to $relayUrl in ${backoffInterval / 1000}s (attempt ${relay.reconnectAttempts})")
        
        reconnectAfter(backoffInterval, relayUrl)
    }

    /** Keeps clients that lost a relay at the same time from returning at the same time */
    private fun Double.withJitter(): Long = (this * (1 + MAX_BACKOFF_JITTER * random.nextDouble())).toLong()
    
    private fun updateRelayStatus(url: String, isConnected: Boolean, error: Throwable? = null) {
        val relay = relaysList.find { it.url == url } ?: return
        
        relay.isConnected = isConnected
        relay.lastError = error
        
        if (isConnected) {
            relay.lastConnectedAt = System.currentTimeMillis()
            relay.reconnectAttempts = 0
            relay.nextReconnectTime = null
            relay.isRefusing = false
        } else {
            relay.lastDisconnectedAt = System.currentTimeMillis()
        }
        
        updateRelaysList()
        updateConnectionStatus()
    }
    
    private fun updateRelaysList() {
        _relays.value = relaysList.toList()
    }
    
    private fun updateConnectionStatus() {
        val connected = relaysList.any { it.isConnected }
        _isConnected.value = connected
    }
    
    private fun generateSubscriptionId(): String {
        return "sub-${System.currentTimeMillis()}-${(Math.random() * 1000).toInt()}"
    }
    
    /**
     * Restore all active subscriptions for a specific relay that just reconnected
     */
    private fun restoreSubscriptionsForRelay(relayUrl: String, webSocket: WebSocket) {
        val subscriptionsToRestore = activeSubscriptions.values.filter { subscriptionInfo ->
            // Include subscription if it targets all relays or specifically targets this relay
            subscriptionInfo.targetRelayUrls == null || subscriptionInfo.targetRelayUrls.contains(relayUrl)
        }
        
        if (subscriptionsToRestore.isEmpty()) {
            Log.v(TAG, "🔄 No subscriptions to restore for relay: $relayUrl")
            return
        }
        
        Log.d(TAG, "🔄 Restoring ${subscriptionsToRestore.size} subscriptions for relay: $relayUrl")
        
        subscriptionsToRestore.forEach { openSubscription(it, relayUrl, webSocket) }
    }

    private fun openSubscription(subscription: SubscriptionInfo, relayUrl: String, webSocket: WebSocket) {
        val sync = subscription.startSync?.invoke(relayUrl)
        val isOpen = if (sync == null) {
            request(subscription.id, subscription.filter, webSocket)
        } else {
            storedEvents.begin(webSocket, subscription.id, sync)
            request(subscription.id, subscription.filter.copy(since = sync.since?.toInt()), webSocket)
        }
        if (isOpen) {
            subscriptions[relayUrl] = subscriptions[relayUrl].orEmpty() + subscription.id
            Log.v(TAG, "✅ Subscription '${subscription.id}' sent to relay: $relayUrl")
        } else {
            Log.w(TAG, "❌ Failed to send subscription '${subscription.id}' to $relayUrl")
        }
    }

    /** Asks for older events next to the subscription, which stays open for new ones */
    private fun requestOlderEvents(
        subscription: SubscriptionInfo,
        sync: StoredEventsSync,
        until: Long,
        webSocket: WebSocket
    ) {
        if (activeSubscriptions[subscription.id] !== subscription) return
        val requestID = subscription.id + OLDER_EVENTS_SUFFIX
        storedEvents.begin(webSocket, requestID, sync)
        request(requestID, subscription.filter.copy(since = sync.since?.toInt(), until = until.toInt()), webSocket)
    }

    private fun onEndOfStoredEvents(requestID: String, webSocket: WebSocket) {
        if (requestID.endsWith(OLDER_EVENTS_SUFFIX)) {
            webSocket.send(gson.toJson(NostrRequest.Close(requestID), NostrRequest::class.java))
        }
        val page = storedEvents.finish(webSocket, requestID) ?: return
        val subscription = activeSubscriptions[requestID.removeSuffix(OLDER_EVENTS_SUFFIX)] ?: return
        // Same dispatcher as event handlers, so this runs after the stored events
        scope.launch(Dispatchers.Main) {
            page.sync.onStoredEvents(page.events) { until ->
                requestOlderEvents(subscription, page.sync, until, webSocket)
            }
        }
    }

    private fun request(id: String, filter: NostrFilter, webSocket: WebSocket): Boolean =
        webSocket.send(gson.toJson(NostrRequest.Subscribe(id, listOf(filter)), NostrRequest::class.java))
    
    /**
     * WebSocket listener for relay connections
     */
    private inner class RelayWebSocketListener(private val relayUrl: String) : WebSocketListener() {
        
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (!isCurrent(relayUrl, webSocket)) return
            Log.d(TAG, "✅ Connected to Nostr relay: $relayUrl")
            updateRelayStatus(relayUrl, true)
            
            // Restore all active subscriptions for this relay
            restoreSubscriptionsForRelay(relayUrl, webSocket)
            
            // Process any queued messages for this relay
            sendPendingEvents(relayUrl)
            _connectedRelays.tryEmit(relayUrl)
        }
        
        override fun onMessage(webSocket: WebSocket, text: String) {
            handleMessage(text, relayUrl, webSocket)
        }
        
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            Log.d(TAG, "WebSocket closing for $relayUrl: $code $reason")
        }
        
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            Log.d(TAG, "WebSocket closed for $relayUrl: $code $reason")
            val error = Exception("WebSocket closed: $code $reason")
            handleDisconnection(relayUrl, webSocket, error)
        }
        
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            Log.e(TAG, "❌ WebSocket failure for $relayUrl: ${t.message}")
            handleDisconnection(relayUrl, webSocket, t, isRefusal = response != null)
        }
    }
}
