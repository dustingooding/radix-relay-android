package com.radixrelay.android.nostr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import android.app.Application

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class NostrProtocolTest {
    private val alice = NostrIdentity.fromSeed("alice")
    private val bob = NostrIdentity.fromSeed("bob")

    private fun wrap(content: String, privateKeyHex: String, publicKeyHex: String, kind: Int) = NostrEvent(
        pubkey = publicKeyHex,
        createdAt = 1,
        kind = kind,
        tags = emptyList(),
        content = NostrCrypto.encryptNIP44(content, bob.publicKeyHex, privateKeyHex)
    ).sign(privateKeyHex)

    @Test
    fun `message sealed with the sender's own key proves the sender`() {
        val giftWrap = NostrProtocol.createPrivateMessage("hello", bob.publicKeyHex, alice).single()

        val message = NostrProtocol.decryptPrivateMessage(giftWrap, bob)!!

        assertEquals("hello", message.content)
        assertEquals(alice.publicKeyHex, message.senderPubkey)
        assertTrue(message.isSenderProven)
    }

    @Test
    fun `message sealed with another key only claims its sender`() {
        val (throwawayPrivate, throwawayPublic) = NostrCrypto.generateKeyPair()
        val rumor = NostrEvent(
            pubkey = alice.publicKeyHex, createdAt = 1, kind = NostrKind.DIRECT_MESSAGE,
            tags = emptyList(), content = "hello"
        )
        val seal = wrap(rumor.toJsonString(), throwawayPrivate, throwawayPublic, NostrKind.SEAL)
        val giftWrap = wrap(seal.toJsonString(), throwawayPrivate, throwawayPublic, NostrKind.GIFT_WRAP)

        val message = NostrProtocol.decryptPrivateMessage(giftWrap, bob)!!

        assertEquals(alice.publicKeyHex, message.senderPubkey)
        assertFalse(message.isSenderProven)
    }
}
