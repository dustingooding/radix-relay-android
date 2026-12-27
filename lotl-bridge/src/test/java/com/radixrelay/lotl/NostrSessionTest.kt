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
import uniffi.lotl.NostrDecryptResult
import uniffi.lotl.NostrUnwrapResult
import uniffi.lotl.nostrTimestampJitterSeconds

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

    private fun Lotl.meet(peer: Lotl): String =
        processNostrBundle(peer.generateNostrBundle(nostr).payload, null, nostr)

    private fun Lotl.wrap(fingerprint: String, text: String): String =
        wrapForNostr(fingerprint, text.toByteArray(), nostr)

    private fun Lotl.receive(event: String): NostrDecryptResult =
        (unwrapFromNostr(event, nostr) as NostrUnwrapResult.Message).message

    @Test
    fun `strangers can hold a conversation`() {
        val alice = openPeer("alice")
        val bob = openPeer("bob")
        val bobFingerprint = alice.meet(bob)
        val before = System.currentTimeMillis()

        val received = bob.receive(alice.wrap(bobFingerprint, "hello"))

        assertArrayEquals("hello".toByteArray(), received.plaintext)
        assertEquals(alice.getFingerprint(), received.fingerprint)
        assertTrue(received.isNewContact)
        assertTrue(received.preKeyConsumed)
        assertTrue(received.sentAtMs.toLong() in before..System.currentTimeMillis())

        val answer = alice.receive(bob.wrap(received.fingerprint, "hi"))

        assertArrayEquals("hi".toByteArray(), answer.plaintext)
        assertFalse(answer.isNewContact)
    }

    @Test
    fun `event reveals its recipient but not its sender`() {
        val alice = openPeer("alice")
        val bob = openPeer("bob")

        val event = alice.wrap(alice.meet(bob), "hello")

        assertTrue(event.contains(bob.nostrPublicKey(nostr)))
        assertFalse(event.contains(alice.nostrPublicKey(nostr)))
    }

    @Test
    fun `redelivered event is reported as already processed`() {
        val alice = openPeer("alice")
        val bob = openPeer("bob")
        val event = alice.wrap(alice.meet(bob), "hello")
        bob.receive(event)

        assertEquals(NostrUnwrapResult.AlreadyProcessed, bob.unwrapFromNostr(event, nostr))
    }

    @Test
    fun `gift wrap for someone else is not a lotl message`() {
        val alice = openPeer("alice")
        val bob = openPeer("bob")
        val carol = openPeer("carol")

        val event = alice.wrap(alice.meet(bob), "hello")

        assertEquals(NostrUnwrapResult.NotLotl, carol.unwrapFromNostr(event, nostr))
    }

    @Test
    fun `event that is not a gift wrap is rejected`() {
        val alice = openPeer("alice")
        val note = alice.signNostrEvent(1u, emptyList(), "hello", nostr)

        assertThrows(LotlException::class.java) { alice.unwrapFromNostr(note, nostr) }
    }

    @Test
    fun `bundle reveals its owner's fingerprint without adding a contact`() {
        val alice = openPeer("alice")
        val bob = openPeer("bob")
        val bundle = bob.generateNostrBundle(nostr).payload

        assertEquals(bob.getFingerprint(), alice.fingerprintFromNostrBundle(bundle, nostr))

        assertTrue(alice.listContacts().isEmpty())
        assertThrows(LotlException::class.java) {
            alice.fingerprintFromNostrBundle(byteArrayOf(1, 2, 3), nostr)
        }
    }

    @Test
    fun `contact added from a bundle has a proven key but no session`() {
        val alice = openPeer("alice")
        val bob = openPeer("bob")

        val fingerprint = alice.addContactFromNostrBundle(bob.generateNostrBundle(nostr).payload, null, nostr)

        assertEquals(bob.nostrPublicKey(nostr), alice.getPeerNostrPubkey(fingerprint))
        assertFalse(alice.hasSession(fingerprint))
    }

    @Test
    fun `signed event carries the lotl key and the given tags`() {
        val alice = openPeer("alice")

        val event = alice.signNostrEvent(30078u, listOf(listOf("d", "some-tag")), "content", nostr)

        assertTrue(event.contains(alice.nostrPublicKey(nostr)))
        assertTrue(event.contains("""["d","some-tag"]"""))
    }

    @Test
    fun `timestamp jitter is two days`() {
        assertEquals(2uL * 24u * 60u * 60u, nostrTimestampJitterSeconds())
    }

    @Test
    fun `identity persists and requires the same database key`() {
        val fingerprint = openPeer("alice").use { it.getFingerprint() }

        openPeer("alice").use { assertEquals(fingerprint, it.getFingerprint()) }
        assertThrows(LotlException::class.java) { openPeer("alice", ByteArray(32) { 8 }) }
        assertThrows(LotlException::class.java) { openPeer("alice", ByteArray(5)) }
    }

    /** Documents a limit of lotl 0.3.0: a published bundle holds one one-time prekey */
    @Test
    fun `second stranger to use a bundle is unreadable until the recipient writes to them`() {
        val alice = openPeer("alice")
        val bob = openPeer("bob")
        val carol = openPeer("carol")
        val aliceBundle = alice.generateNostrBundle(nostr).payload
        val aliceFingerprint = bob.processNostrBundle(aliceBundle, null, nostr)
        carol.processNostrBundle(aliceBundle, null, nostr)
        alice.receive(bob.wrap(aliceFingerprint, "first"))

        assertThrows(LotlException::class.java) {
            alice.receive(carol.wrap(aliceFingerprint, "second"))
        }

        carol.receive(alice.wrap(alice.meet(carol), "hello carol"))
        val retry = alice.receive(carol.wrap(aliceFingerprint, "second, again"))
        assertArrayEquals("second, again".toByteArray(), retry.plaintext)
    }
}
