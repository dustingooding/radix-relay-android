package com.radixrelay.lotl

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import uniffi.lotl.Lotl
import uniffi.lotl.LotlConfig
import uniffi.lotl.LotlException
import uniffi.lotl.NostrConfig

class NostrSessionTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val nostr = NostrConfig(
        derivationContext = "radix_relay_nostr_derivation",
        bundleTag = "radix_prekey_bundle_v1"
    )

    private fun openPeer(name: String, dbKey: ByteArray = ByteArray(32) { 7 }) = Lotl(
        LotlConfig(
            dbPath = folder.root.resolve("$name.db").path,
            dbKey = dbKey,
            fingerprintSalt = "radix-identity-fingerprint",
            fingerprintPrefix = "RDX:"
        )
    )

    private fun Lotl.nostrPubkey() = deriveNostrKeypair(nostr).publicKey

    @Test
    fun `strangers can hold a conversation`() {
        val alice = openPeer("alice")
        val bob = openPeer("bob")
        val bobFingerprint =
            alice.processNostrBundle(bob.generateNostrBundle(nostr).payload, "bob", nostr)

        val opening = alice.encryptForNostr(bobFingerprint, "hello".toByteArray(), nostr)
        val received = bob.decryptFromNostr(alice.nostrPubkey(), opening, nostr)

        assertArrayEquals("hello".toByteArray(), received.plaintext)
        assertEquals(alice.getFingerprint(), received.fingerprint)
        assertTrue(received.isNewContact)

        val reply = bob.encryptForNostr(received.fingerprint, "hi".toByteArray(), nostr)
        val answer = alice.decryptFromNostr(bob.nostrPubkey(), reply, nostr)

        assertArrayEquals("hi".toByteArray(), answer.plaintext)
        assertFalse(answer.isNewContact)
    }

    @Test
    fun `message from an unproven author is rejected`() {
        val alice = openPeer("alice")
        val bob = openPeer("bob")
        val mallory = openPeer("mallory")
        val bobFingerprint =
            alice.processNostrBundle(bob.generateNostrBundle(nostr).payload, "bob", nostr)
        val opening = alice.encryptForNostr(bobFingerprint, "hello".toByteArray(), nostr)

        assertThrows(LotlException::class.java) {
            bob.decryptFromNostr(mallory.nostrPubkey(), opening, nostr)
        }
        assertTrue(bob.listContacts().isEmpty())
    }

    @Test
    fun `identity persists and requires the same database key`() {
        val fingerprint = openPeer("alice").use { it.getFingerprint() }

        openPeer("alice").use { assertEquals(fingerprint, it.getFingerprint()) }
        assertThrows(LotlException::class.java) { openPeer("alice", ByteArray(32) { 8 }) }
        assertThrows(LotlException::class.java) { openPeer("alice", ByteArray(5)) }
    }
}
