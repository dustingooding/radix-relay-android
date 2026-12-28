package com.radixrelay.android.nostr

import android.util.Base64
import com.radixrelay.android.model.NoisePayload
import com.radixrelay.android.model.NoisePayloadType
import com.radixrelay.android.model.PrivateMessagePacket
import com.radixrelay.android.protocol.BitchatPacket
import com.radixrelay.android.protocol.MessageType

/** Reads the packets that travel as text inside private Nostr messages */
object EmbeddedPacket {
    private const val PREFIX = "bitchat1:"
    private const val FAVORITED = "[FAVORITED]"
    private const val UNFAVORITED = "[UNFAVORITED]"

    /** Returns null if the text is not a packet */
    fun decode(text: String): NoisePayload? {
        if (!text.startsWith(PREFIX)) return null
        val packetData = decodeBase64Url(text.removePrefix(PREFIX)) ?: return null
        val packet = BitchatPacket.fromBinaryData(packetData) ?: return null
        if (packet.type != MessageType.NOISE_ENCRYPTED.value) return null
        return NoisePayload.decode(packet.payload)
    }

    /**
     * ID of the chat message that a private message becomes, or null if there is nothing to read
     *
     * @param payload the packet inside the message, or null for plain text
     */
    fun shownMessageID(eventID: String, payload: NoisePayload?): String? = when (payload?.type) {
        null, NoisePayloadType.FILE_TRANSFER -> eventID
        NoisePayloadType.PRIVATE_MESSAGE ->
            PrivateMessagePacket.decode(payload.data)?.takeUnless { isFavoriteNotification(it.content) }?.messageID
        else -> null
    }

    fun isFavoriteNotification(text: String) = isFavorited(text) || text.startsWith(UNFAVORITED)

    fun isFavorited(text: String) = text.startsWith(FAVORITED)

    private fun decodeBase64Url(input: String): ByteArray? = try {
        Base64.decode(input.replace('-', '+').replace('_', '/'), Base64.DEFAULT)
    } catch (e: IllegalArgumentException) {
        null
    }
}
