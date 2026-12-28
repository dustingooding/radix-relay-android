package com.radixrelay.android.nostr

import android.app.Application
import android.util.Log
import com.radixrelay.android.favorites.FavoritesPersistenceService
import com.radixrelay.android.lotl.IntroductionResult
import com.radixrelay.android.lotl.LotlMessenger
import com.radixrelay.android.lotl.LotlReceipt
import com.radixrelay.android.lotl.LotlService
import com.radixrelay.android.lotl.nostrPubkeyHex
import com.radixrelay.android.model.BitchatFilePacket
import com.radixrelay.android.model.BitchatMessage
import com.radixrelay.android.model.DeliveryStatus
import com.radixrelay.android.model.NoisePayload
import com.radixrelay.android.model.NoisePayloadType
import com.radixrelay.android.model.PrivateMessagePacket
import com.radixrelay.android.model.ReadReceipt
import com.radixrelay.android.protocol.BitchatPacket
import com.radixrelay.android.services.AppStateStore
import com.radixrelay.android.services.SeenMessageStore
import com.radixrelay.android.ui.ChatState
import com.radixrelay.android.ui.MeshDelegateHandler
import com.radixrelay.android.ui.NotificationManager
import com.radixrelay.android.ui.PrivateChatManager
import com.radixrelay.android.ui.PrivateMessageInbox
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.withContext
import java.util.Date

class NostrDirectMessageHandler(
    private val application: Application,
    private val state: ChatState,
    private val privateChatManager: PrivateChatManager,
    private val meshDelegateHandler: MeshDelegateHandler,
    private val notificationManager: NotificationManager,
    parentScope: CoroutineScope,
    private val repo: GeohashRepository,
    private val dataManager: com.radixrelay.android.ui.DataManager
) {
    companion object {
        private const val TAG = "NostrDirectMessageHandler"
        private const val PACKET_PREFIX = "bitchat1:"
        private const val FAVORITED = "[FAVORITED]"
        private const val UNFAVORITED = "[UNFAVORITED]"
    }

    private val tasks = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = parentScope + tasks
    private val seenStore by lazy { SeenMessageStore.getInstance(application) }
    private val inbox by lazy {
        PrivateMessageInbox(state, privateChatManager, notificationManager, seenStore)
    }
    private val lotl by lazy { LotlService.getInstance(application) }
    private val nostrTransport by lazy { NostrTransport.getInstance(application) }
    private val reportedDowngrades = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    // Simple event deduplication
    private val processedIds = ArrayDeque<String>()
    private val seen = HashSet<String>()
    private val max = 2000

    private fun dedupe(id: String): Boolean {
        if (seen.contains(id)) return true
        seen.add(id)
        processedIds.addLast(id)
        if (processedIds.size > max) {
            val old = processedIds.removeFirst()
            seen.remove(old)
        }
        return false
    }

    /** Drops messages that were received but not shown yet */
    fun cancelAll() {
        tasks.cancelChildren()
        reportedDowngrades.clear()
    }

    /** Call when the app returns to the screen */
    fun readOpenChat() = inbox.readOpenChat().forEach { message ->
        message.senderPeerID?.let { nostrTransport.sendReadReceipt(ReadReceipt(message.id), it) }
    }

    /** Handles a gift wrap for either of our account keys: lotl's, or the one used for NIP-17 */
    fun onAccountGiftWrap(giftWrap: NostrEvent, identity: NostrIdentity) {
        scope.launch(lotl.dispatcher) {
            try {
                when (val receipt = lotl.receive(giftWrap)) {
                    is LotlReceipt.Message -> onLotlMessage(receipt)
                    is LotlReceipt.Nothing -> Unit
                    is LotlReceipt.NotLotl -> onGiftWrap(giftWrap, "", identity)
                }
            } catch (e: Exception) {
                Log.e(TAG, "onAccountGiftWrap error: ${e.message}")
            }
        }
    }

    /** Shows a stored message again, unless it is still in its chat */
    fun onUnreadLotlMessage(receipt: LotlReceipt.Message) {
        scope.launch(lotl.dispatcher) {
            try {
                onLotlMessage(receipt)
            } catch (e: Exception) {
                Log.e(TAG, "onUnreadLotlMessage error: ${e.message}")
            }
        }
    }

    private suspend fun onLotlMessage(receipt: LotlReceipt.Message) {
        val senderPubkey = receipt.contact.conversationPubkey
        if (dataManager.isGeohashUserBlocked(senderPubkey)) {
            lotl.forget(receipt.eventID)
            return
        }

        val payload = receipt.text.takeIf { it.startsWith(PACKET_PREFIX) }?.let(::decodePacket)
        val messageID = shownMessageID(receipt.eventID, payload)
        if (messageID == null) {
            handleLotlPayload(receipt, payload)
            lotl.forget(receipt.eventID)
            return
        }
        lotl.keepUntilRead(receipt.eventID, messageID)
        if (!isInChat(messageID)) handleLotlPayload(receipt, payload)
    }

    /** ID of the chat message that the payload becomes, or null if there is nothing to read */
    private fun shownMessageID(eventID: String, payload: NoisePayload?): String? = when (payload?.type) {
        null, NoisePayloadType.FILE_TRANSFER -> eventID
        NoisePayloadType.PRIVATE_MESSAGE ->
            PrivateMessagePacket.decode(payload.data)?.takeUnless { isFavoriteNotification(it.content) }?.messageID
        else -> null
    }

    private fun isInChat(messageID: String): Boolean =
        AppStateStore.privateMessages.value.values.any { chat -> chat.any { it.id == messageID } }

    private suspend fun handleLotlPayload(receipt: LotlReceipt.Message, payload: NoisePayload?) {
        val senderPubkey = receipt.contact.conversationPubkey
        val convKey = registerConversation(senderPubkey)
        val senderNickname = favoriteWithPubkey(senderPubkey)?.peerNickname
            ?: receipt.contact.displayName
        repo.cacheNickname(senderPubkey, senderNickname)
        val sentAt = Date(receipt.sentAtMs)

        if (payload == null) {
            val message = privateMessage(receipt.eventID, receipt.text, convKey, senderNickname, sentAt)
            withContext(Dispatchers.Main) { inbox.receive(message) }
            return
        }
        if (payload.type == NoisePayloadType.PRIVATE_MESSAGE) {
            val content = PrivateMessagePacket.decode(payload.data)?.content ?: return
            if (updateFavorite(content, senderPubkey)) return
        }
        processNoisePayload(receipt.eventID, payload, convKey, senderNickname, sentAt) { type, messageID ->
            nostrTransport.sendAckToLotlContact(type, messageID, senderPubkey)
        }
    }

    private fun isFavoriteNotification(content: String) =
        content.startsWith(FAVORITED) || content.startsWith(UNFAVORITED)

    /** Applies a favorite notification. Returns false if the message is something else. */
    private fun updateFavorite(content: String, senderPubkey: String): Boolean {
        if (!isFavoriteNotification(content)) return false
        favoriteWithPubkey(senderPubkey)?.let {
            FavoritesPersistenceService.shared.updatePeerFavoritedUs(
                it.peerNoisePublicKey, content.startsWith(FAVORITED)
            )
        }
        return true
    }

    private fun favoriteWithPubkey(pubkey: String) =
        FavoritesPersistenceService.shared.getOurFavorites().firstOrNull { it.nostrPubkeyHex() == pubkey }

    private suspend fun onIntroduction(message: DecryptedPrivateMessage) {
        val isFromFavorite = favoriteWithPubkey(message.senderPubkey) != null
        if (!message.isSenderProven || !isFromFavorite) {
            Log.w(TAG, "Ignored a lotl introduction from an unproven or unknown sender")
            return
        }
        val result = withContext(lotl.dispatcher) {
            lotl.acceptIntroduction(message.content, message.senderPubkey)
        }
        if (result == IntroductionResult.KEY_CHANGED) {
            showNotice(
                message.senderPubkey,
                "this contact's security key changed. your messages wait until you accept the new key."
            )
        }
    }

    private suspend fun showNotice(contactPubkey: String, text: String) {
        val notice = privateMessage(
            id = java.util.UUID.randomUUID().toString(),
            content = text,
            convKey = registerConversation(contactPubkey),
            senderNickname = "system",
            timestamp = Date()
        )
        withContext(Dispatchers.Main) { privateChatManager.handleIncomingPrivateMessage(notice) }
    }

    /**
     * Refuses NIP-17 messages from contacts who write to us over lotl. Anyone can forge the sender
     * of a NIP-17 message in the iOS app's style, and a real contact has no reason to go back.
     */
    private suspend fun refuseDowngrade(payload: NoisePayload, senderPubkey: String) {
        Log.w(TAG, "Refused a NIP-17 message in the name of a lotl contact")
        if (payload.type != NoisePayloadType.PRIVATE_MESSAGE || !reportedDowngrades.add(senderPubkey)) return
        showNotice(
            senderPubkey,
            "refused a message that claims to be from this contact but lacks their usual encryption."
        )
    }

    private fun privateMessage(
        id: String,
        content: String,
        convKey: String,
        senderNickname: String,
        timestamp: Date
    ) = BitchatMessage(
        id = id,
        sender = senderNickname,
        content = content,
        timestamp = timestamp,
        isRelay = false,
        isPrivate = true,
        recipientNickname = state.getNicknameValue(),
        senderPeerID = convKey
    )

    /** Lets the UI and [NostrTransport] find the sender again from the conversation key */
    private fun registerConversation(senderPubkey: String): String {
        val convKey = "nostr_${senderPubkey.take(16)}"
        repo.putNostrKeyMapping(convKey, senderPubkey)
        GeohashAliasRegistry.put(convKey, senderPubkey)
        return convKey
    }

    private fun decodePacket(content: String): NoisePayload? {
        val packetData = base64URLDecode(content.removePrefix(PACKET_PREFIX)) ?: return null
        val packet = BitchatPacket.fromBinaryData(packetData) ?: return null
        if (packet.type != com.radixrelay.android.protocol.MessageType.NOISE_ENCRYPTED.value) return null
        return NoisePayload.decode(packet.payload)
    }

    fun onGiftWrap(giftWrap: NostrEvent, geohash: String, identity: NostrIdentity) {
        scope.launch(Dispatchers.Default) {
            try {
                if (dedupe(giftWrap.id)) return@launch

                val messageAge = System.currentTimeMillis() / 1000 - giftWrap.createdAt
                if (messageAge > 173700) return@launch // 48 hours + 15 mins

                val decryptResult = NostrProtocol.decryptPrivateMessage(giftWrap, identity)
                if (decryptResult == null) {
                    Log.w(TAG, "Failed to decrypt Nostr message")
                    return@launch
                }

                val (content, senderPubkey, sentAtSeconds) = decryptResult

                // If sender is blocked for geohash contexts, drop any events from this pubkey
                // Applies to both geohash DMs (geohash != "") and account DMs (geohash == "")
                if (dataManager.isGeohashUserBlocked(senderPubkey)) return@launch
                if (geohash.isEmpty() && content.startsWith(LotlMessenger.INTRODUCTION_PREFIX)) {
                    onIntroduction(decryptResult)
                    return@launch
                }
                if (!content.startsWith(PACKET_PREFIX)) return@launch

                val noisePayload = decodePacket(content) ?: return@launch
                // The gift wrap's own timestamp is random
                val messageTimestamp = Date(minOf(sentAtSeconds * 1000L, System.currentTimeMillis()))
                if (geohash.isEmpty() && lotl.findContact(senderPubkey)?.hasWritten == true) {
                    refuseDowngrade(noisePayload, senderPubkey)
                    return@launch
                }

                val convKey = registerConversation(senderPubkey)
                if (geohash.isNotEmpty()) {
                    // Remember which geohash this conversation belongs to so we can subscribe on-demand
                    repo.setConversationGeohash(convKey, geohash)
                    GeohashConversationRegistry.set(convKey, geohash)
                }

                // Ensure sender appears in geohash people list even if they haven't posted publicly yet
                if (geohash.isNotEmpty()) {
                    // Cache a best-effort nickname and mark as participant
                    val cached = repo.getCachedNickname(senderPubkey)
                    if (cached == null) {
                        val base = repo.displayNameForNostrPubkeyUI(senderPubkey).substringBefore("#")
                        repo.cacheNickname(senderPubkey, base)
                    }
                    repo.updateParticipant(geohash, senderPubkey, messageTimestamp)
                }

                val senderNickname = repo.displayNameForNostrPubkeyUI(senderPubkey)

                processNoisePayload(giftWrap.id, noisePayload, convKey, senderNickname, messageTimestamp) { type, messageID ->
                    sendAck(type, messageID, senderPubkey, identity)
                }

            } catch (e: Exception) {
                Log.e(TAG, "onGiftWrap error: ${e.message}")
            }
        }
    }

    private fun sendAck(
        type: NoisePayloadType,
        messageID: String,
        recipientPubkey: String,
        ourIdentity: NostrIdentity
    ) {
        when {
            lotl.findContact(recipientPubkey) != null ->
                nostrTransport.sendAckToLotlContact(type, messageID, recipientPubkey)
            type == NoisePayloadType.DELIVERED ->
                nostrTransport.sendDeliveryAckGeohash(messageID, recipientPubkey, ourIdentity)
            else ->
                nostrTransport.sendReadReceiptGeohash(messageID, recipientPubkey, ourIdentity)
        }
    }

    private suspend fun processNoisePayload(
        eventID: String,
        payload: NoisePayload,
        convKey: String,
        senderNickname: String,
        timestamp: Date,
        acknowledge: (NoisePayloadType, String) -> Unit
    ) {
        when (payload.type) {
            NoisePayloadType.PRIVATE_MESSAGE -> {
                val pm = PrivateMessagePacket.decode(payload.data) ?: return
                val existingMessages = state.getPrivateChatsValue()[convKey] ?: emptyList()
                if (existingMessages.any { it.id == pm.messageID }) return

                val message = BitchatMessage(
                    id = pm.messageID,
                    sender = senderNickname,
                    content = pm.content,
                    timestamp = timestamp,
                    isRelay = false,
                    isPrivate = true,
                    recipientNickname = state.getNicknameValue(),
                    senderPeerID = convKey,
                    deliveryStatus = DeliveryStatus.Delivered(to = state.getNicknameValue() ?: "Unknown", at = Date())
                )

                val wasDelivered = seenStore.hasDelivered(pm.messageID)
                val wasRead = seenStore.hasRead(pm.messageID)

                withContext(Dispatchers.Main) { inbox.receive(message) }

                if (!wasDelivered) acknowledge(NoisePayloadType.DELIVERED, pm.messageID)
                if (!wasRead && seenStore.hasRead(pm.messageID)) {
                    acknowledge(NoisePayloadType.READ_RECEIPT, pm.messageID)
                }
            }
            NoisePayloadType.DELIVERED -> {
                val messageId = String(payload.data, Charsets.UTF_8)
                withContext(Dispatchers.Main) {
                    meshDelegateHandler.didReceiveDeliveryAck(messageId, convKey)
                }
            }
            NoisePayloadType.READ_RECEIPT -> {
                val messageId = String(payload.data, Charsets.UTF_8)
                withContext(Dispatchers.Main) {
                    meshDelegateHandler.didReceiveReadReceipt(messageId, convKey)
                }
            }
            NoisePayloadType.FILE_TRANSFER -> {
                // Properly handle encrypted file transfer
                val file = BitchatFilePacket.decode(payload.data)
                if (file != null) {
                    val savedPath = com.radixrelay.android.features.file.FileUtils.saveIncomingFile(application, file)
                    val message = BitchatMessage(
                        id = eventID,
                        sender = senderNickname,
                        content = savedPath,
                        type = com.radixrelay.android.features.file.FileUtils.messageTypeForMime(file.mimeType),
                        timestamp = timestamp,
                        isRelay = false,
                        isPrivate = true,
                        recipientNickname = state.getNicknameValue(),
                        senderPeerID = convKey
                    )
                    Log.d(TAG, "📄 Saved Nostr encrypted incoming file to $savedPath (msgId=$eventID)")
                    withContext(Dispatchers.Main) { inbox.receive(message) }
                } else {
                    Log.w(TAG, "⚠️ Failed to decode Nostr file transfer from $convKey")
                }
            }
            NoisePayloadType.VERIFY_CHALLENGE,
            NoisePayloadType.VERIFY_RESPONSE -> Unit // Ignore verification payloads in Nostr direct messages
        }
    }

    private fun base64URLDecode(input: String): ByteArray? {
        return try {
            val padded = input.replace("-", "+")
                .replace("_", "/")
                .let { str ->
                    val padding = (4 - str.length % 4) % 4
                    str + "=".repeat(padding)
                }
            android.util.Base64.decode(padded, android.util.Base64.DEFAULT)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to decode base64url: ${e.message}")
            null
        }
    }
}
