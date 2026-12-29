package com.radixrelay.android.nostr

import android.app.Application
import android.util.Base64
import com.radixrelay.android.model.NoisePayloadType
import com.radixrelay.android.protocol.BitchatPacket
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class NostrEmbeddedBitChatTest {

    private fun senderIdOf(embedded: String?): String {
        val data = Base64.decode(embedded!!.removePrefix("bitchat1:"), Base64.URL_SAFE)
        return BitchatPacket.fromBinaryData(data)!!.senderID.joinToString("") { "%02x".format(it) }
    }

    @Test
    fun `packets without a recipient cannot be linked by their sender ID`() {
        val senderIds = List(3) {
            listOf(
                NostrEmbeddedBitChat.encodePMForNostrNoRecipient("hello", "message"),
                NostrEmbeddedBitChat.encodeAckForNostrNoRecipient(NoisePayloadType.DELIVERED, "message")
            )
        }.flatten().map { senderIdOf(it) }

        assertEquals(6, senderIds.toSet().size)
    }

    @Test
    fun `packets to favorites carry our peer ID`() {
        val message = NostrEmbeddedBitChat.encodePMForNostr("hello", "message", RECIPIENT, SENDER)
        val receipt = NostrEmbeddedBitChat.encodeAckForNostr(NoisePayloadType.DELIVERED, "message", RECIPIENT, SENDER)

        assertEquals(listOf(SENDER, SENDER), listOf(message, receipt).map { senderIdOf(it) })
    }

    private companion object {
        const val SENDER = "0123456789abcdef"
        const val RECIPIENT = "fedcba9876543210"
    }
}
