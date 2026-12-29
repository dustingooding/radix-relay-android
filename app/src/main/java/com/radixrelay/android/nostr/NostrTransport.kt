package com.radixrelay.android.nostr

import android.content.Context
import android.util.Log
import com.radixrelay.android.favorites.FavoritesPersistenceService
import com.radixrelay.android.lotl.LotlContact
import com.radixrelay.android.lotl.LotlService
import com.radixrelay.android.model.ReadReceipt
import com.radixrelay.android.model.NoisePayloadType
import kotlinx.coroutines.*
import java.util.*
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Minimal Nostr transport for offline sending
 * Direct port from iOS NostrTransport for 100% compatibility
 */
class NostrTransport(
    private val context: Context,
    var senderPeerID: String = ""
) {
    
    companion object {
        private const val TAG = "NostrTransport"
        private const val READ_ACK_INTERVAL = com.radixrelay.android.util.AppConstants.Nostr.READ_ACK_INTERVAL_MS // ~3 per second (0.35s interval like iOS)
        
        @Volatile
        private var INSTANCE: NostrTransport? = null
        
        fun getInstance(context: Context): NostrTransport {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: NostrTransport(context.applicationContext).also { INSTANCE = it }
            }
        }
    }
    
    // Throttle READ receipts to avoid relay rate limits (like iOS)
    private data class QueuedRead(
        val receipt: ReadReceipt,
        val peerID: String
    )
    
    private val readQueue = ConcurrentLinkedQueue<QueuedRead>()
    private var isSendingReadAcks = false
    private val lotl by lazy { LotlService.getInstance(context) }
    private val accountRelays by lazy { AccountRelays(NostrRelayManager.getInstance(context)) }
    private val transportScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    
    // MARK: - Transport Interface Methods
    
    val myPeerID: String get() = senderPeerID
    
    /** Contacts who use lotl are only ever written to over lotl */
    fun isLotlContact(pubkeyHex: String): Boolean = lotl.findContact(pubkeyHex) != null

    /** Finds the lotl contact behind any kind of conversation key */
    fun findLotlContact(peerID: String): LotlContact? =
        runCatching { resolveRecipientHex(peerID) }.getOrNull()?.let(lotl::findContact)

    fun sendPrivateMessage(
        content: String,
        to: String,
        recipientNickname: String,
        messageID: String
    ) {
        transportScope.launch {
            try {
                val recipientHex = resolveRecipientHex(to) ?: return@launch
                if (isLotlContact(recipientHex)) {
                    sendPrivateMessageToLotlContact(content, recipientHex, messageID)
                    return@launch
                }

                // Strict: lookup the recipient's current BitChat peer ID using favorites mapping
                val recipientPeerID = FavoritesPersistenceService.shared.findPeerIDForNostrPubkey(recipientHex)
                if (recipientPeerID.isNullOrBlank()) {
                    Log.e(TAG, "No peerID stored for recipient ${recipientHex.take(16)}...; cannot embed PM")
                    return@launch
                }
                val embedded = NostrEmbeddedBitChat.encodePMForNostr(
                    content = content,
                    messageID = messageID,
                    recipientPeerID = recipientPeerID,
                    senderPeerID = senderPeerID
                ) ?: return@launch
                sendOverNip17(embedded, recipientHex)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to send private message via Nostr: ${e.message}")
            }
        }
    }

    /** Answers someone who wrote to our account over NIP-17 without being a favorite */
    fun sendPrivateMessageFromAccount(content: String, recipientHex: String, messageID: String) {
        transportScope.launch {
            try {
                val packet = NostrEmbeddedBitChat.encodePMForNostrNoRecipient(content, messageID)
                if (packet == null) {
                    Log.e(TAG, "Failed to embed private message")
                    return@launch
                }
                sendOverNip17(packet, recipientHex)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to answer from our account: ${e.message}")
            }
        }
    }

    private fun sendPrivateMessageToLotlContact(content: String, recipientHex: String, messageID: String) {
        // Packets hold at most 255 bytes. Longer messages go as plain text, without receipts.
        val packet = NostrEmbeddedBitChat.encodePMForNostrNoRecipient(content, messageID)
        lotl.send(recipientHex, packet ?: content, text = content, messageID = messageID)
    }

    fun sendAckToLotlContact(type: NoisePayloadType, messageID: String, recipientHex: String) {
        val packet = NostrEmbeddedBitChat.encodeAckForNostrNoRecipient(type, messageID) ?: return
        lotl.send(recipientHex, packet)
    }

    /** Acknowledges a message to our account over NIP-17, also from people who are not favorites */
    fun sendAckFromAccount(type: NoisePayloadType, messageID: String, recipientHex: String) {
        transportScope.launch {
            try {
                val ack = NostrEmbeddedBitChat.encodeAckForNostrNoRecipient(type, messageID) ?: return@launch
                sendOverNip17(ack, recipientHex)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to acknowledge from our account: ${e.message}")
            }
        }
    }

    /** Sends an ack over the protocol that the recipient uses */
    private fun sendAck(type: NoisePayloadType, messageID: String, to: String) {
        val recipientHex = resolveRecipientHex(to) ?: return
        if (isLotlContact(recipientHex)) {
            sendAckToLotlContact(type, messageID, recipientHex)
            return
        }
        val ack = NostrEmbeddedBitChat.encodeAckForNostr(
            type = type,
            messageID = messageID,
            recipientPeerID = to,
            senderPeerID = senderPeerID
        ) ?: return
        sendOverNip17(ack, recipientHex)
    }

    private fun sendOverNip17(content: String, recipientHex: String) {
        val senderIdentity = NostrIdentityBridge.getCurrentNostrIdentity(context)
        if (senderIdentity == null) {
            Log.e(TAG, "No Nostr identity available")
            return
        }
        NostrProtocol.createPrivateMessage(content, recipientHex, senderIdentity).forEach(accountRelays::send)
    }

    fun sendReadReceipt(receipt: ReadReceipt, to: String) {
        // Enqueue and process with throttling to avoid relay rate limits
        readQueue.offer(QueuedRead(receipt, to))
        processReadQueueIfNeeded()
    }
    
    fun clearQueuedReceipts() = readQueue.clear()

    private fun processReadQueueIfNeeded() {
        if (isSendingReadAcks) return
        if (readQueue.isEmpty()) return
        
        isSendingReadAcks = true
        sendNextReadAck()
    }
    
    private fun sendNextReadAck() {
        val item = readQueue.poll()
        if (item == null) {
            isSendingReadAcks = false
            return
        }
        
        transportScope.launch {
            try {
                sendAck(NoisePayloadType.READ_RECEIPT, item.receipt.originalMessageID, item.peerID)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to send read receipt via Nostr: ${e.message}")
            }
            scheduleNextReadAck()
        }
    }
    
    private fun scheduleNextReadAck() {
        transportScope.launch {
            delay(READ_ACK_INTERVAL)
            isSendingReadAcks = false
            processReadQueueIfNeeded()
        }
    }
    
    fun sendFavoriteNotification(to: String, isFavorite: Boolean) {
        transportScope.launch {
            try {
                val recipientHex = resolveRecipientHex(to) ?: return@launch
                val npub = NostrIdentityBridge.getCurrentNostrIdentity(context)?.npub ?: return@launch
                val content = if (isFavorite) "[FAVORITED]:$npub" else "[UNFAVORITED]:$npub"
                val embedded = NostrEmbeddedBitChat.encodePMForNostr(
                    content = content,
                    messageID = UUID.randomUUID().toString(),
                    recipientPeerID = to,
                    senderPeerID = senderPeerID
                ) ?: return@launch

                if (isLotlContact(recipientHex)) {
                    lotl.send(recipientHex, embedded)
                } else {
                    sendOverNip17(embedded, recipientHex)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to send favorite notification via Nostr: ${e.message}")
            }
        }
    }
    
    // MARK: - Geohash ACK helpers (for per-geohash identity DMs)
    
    fun sendDeliveryAckGeohash(
        messageID: String,
        toRecipientHex: String,
        fromIdentity: NostrIdentity
    ) {
        transportScope.launch {
            try {
                Log.d(TAG, "GeoDM: send DELIVERED -> recip=${toRecipientHex.take(8)}... mid=${messageID.take(8)}... from=${fromIdentity.publicKeyHex.take(8)}...")
                
                val embedded = NostrEmbeddedBitChat.encodeAckForNostrNoRecipient(
                    type = NoisePayloadType.DELIVERED,
                    messageID = messageID
                )
                
                if (embedded == null) return@launch
                
                val giftWraps = NostrProtocol.createPrivateMessage(
                    content = embedded,
                    recipientPubkey = toRecipientHex,
                    senderIdentity = fromIdentity
                )
                
                // Register pending gift wrap for deduplication and send all
                giftWraps.forEach { event ->
                    NostrRelayManager.registerPendingGiftWrap(event.id)
                    NostrRelayManager.getInstance(context).sendEvent(event)
                }
                
            } catch (e: Exception) {
                Log.e(TAG, "Failed to send geohash delivery ack: ${e.message}")
            }
        }
    }
    
    fun sendReadReceiptGeohash(
        messageID: String,
        toRecipientHex: String,
        fromIdentity: NostrIdentity
    ) {
        transportScope.launch {
            try {
                Log.d(TAG, "GeoDM: send READ -> recip=${toRecipientHex.take(8)}... mid=${messageID.take(8)}... from=${fromIdentity.publicKeyHex.take(8)}...")
                
                val embedded = NostrEmbeddedBitChat.encodeAckForNostrNoRecipient(
                    type = NoisePayloadType.READ_RECEIPT,
                    messageID = messageID
                )
                
                if (embedded == null) return@launch
                
                val giftWraps = NostrProtocol.createPrivateMessage(
                    content = embedded,
                    recipientPubkey = toRecipientHex,
                    senderIdentity = fromIdentity
                )
                
                // Register pending gift wrap for deduplication and send all
                giftWraps.forEach { event ->
                    NostrRelayManager.registerPendingGiftWrap(event.id)
                    NostrRelayManager.getInstance(context).sendEvent(event)
                }
                
            } catch (e: Exception) {
                Log.e(TAG, "Failed to send geohash read receipt: ${e.message}")
            }
        }
    }
    
    // MARK: - Geohash DMs (per-geohash identity)
    
    fun sendPrivateMessageGeohash(
        content: String,
        toRecipientHex: String,
        messageID: String,
        geohash: String
    ) {
        val fromIdentity = try {
            NostrIdentityBridge.deriveIdentity(geohash, context)
        } catch (e: Exception) {
            Log.e(TAG, "NostrTransport: cannot derive geohash identity for $geohash: ${e.message}")
            return
        }
        
        transportScope.launch {
            try {
                if (toRecipientHex.isEmpty()) return@launch

                Log.d(
                    TAG,
                    "GeoDM: send PM -> recip=${toRecipientHex.take(8)}... mid=${messageID.take(8)}... from=${fromIdentity.publicKeyHex.take(8)}... geohash=$geohash"
                )

                // Build embedded BitChat packet without recipient peer ID
                val embedded = NostrEmbeddedBitChat.encodePMForNostrNoRecipient(
                    content = content,
                    messageID = messageID
                ) ?: run {
                    Log.e(TAG, "NostrTransport: failed to embed geohash PM packet")
                    return@launch
                }

                val giftWraps = NostrProtocol.createPrivateMessage(
                    content = embedded,
                    recipientPubkey = toRecipientHex,
                    senderIdentity = fromIdentity
                )

                giftWraps.forEach { event ->
                    Log.d(TAG, "NostrTransport: sending geohash PM giftWrap id=${event.id.take(16)}...")
                    NostrRelayManager.registerPendingGiftWrap(event.id)
                    NostrRelayManager.getInstance(context).sendEvent(event)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to send geohash private message: ${e.message}")
            }
        }
    }
    
    // MARK: - Helper Methods

    /** Finds the account key of a favorite, or of a lotl contact's `nostr_` conversation.
     *  Location chats have none, because our account must not write there. */
    private fun resolveRecipientHex(peerID: String): String? {
        if (NostrChatKey.geohashOf(peerID) != null) return null
        GeohashAliasRegistry.get(peerID)?.takeIf { isLotlContact(it) }?.let { return it }

        val npub = resolveNostrPublicKey(peerID)
        if (npub == null) {
            Log.w(TAG, "No Nostr public key found for peerID: $peerID")
            return null
        }
        val (hrp, data) = Bech32.decode(npub)
        return if (hrp == "npub") data.toHexString() else null
    }

    /**
     * Resolve Nostr public key for a peer ID
     */
    private fun resolveNostrPublicKey(peerID: String): String? {
        try {
            // 1) Fast path: direct peerID→npub mapping (mutual favorites after mesh mapping)
            com.radixrelay.android.favorites.FavoritesPersistenceService.shared.findNostrPubkeyForPeerID(peerID)?.let { return it }

            // 2) Legacy path: resolve by noise public key association
            val noiseKey = hexStringToByteArray(peerID)
            val favoriteStatus = com.radixrelay.android.favorites.FavoritesPersistenceService.shared.getFavoriteStatus(noiseKey)
            if (favoriteStatus?.peerNostrPublicKey != null) return favoriteStatus.peerNostrPublicKey

            // 3) Prefix match on noiseHex from 16-hex peerID
            if (peerID.length == 16) {
                val fallbackStatus = com.radixrelay.android.favorites.FavoritesPersistenceService.shared.getFavoriteStatus(peerID)
                return fallbackStatus?.peerNostrPublicKey
            }
            
            return null
        } catch (e: Exception) {
            Log.e(TAG, "Failed to resolve Nostr public key for $peerID: ${e.message}")
            return null
        }
    }
    
    /**
     * Convert full hex string to byte array
     */
    private fun hexStringToByteArray(hexString: String): ByteArray {
        val clean = if (hexString.length % 2 == 0) hexString else "0$hexString"
        return clean.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }
    
    fun cleanup() {
        transportScope.cancel()
    }
}
