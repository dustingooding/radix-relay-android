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
import uniffi.lotl.NostrAnnouncement
import uniffi.lotl.NostrBundleState
import uniffi.lotl.NostrConfig
import uniffi.lotl.NostrHistoryPager
import uniffi.lotl.NostrPublishedBundle
import uniffi.lotl.NostrQueueUpdate
import uniffi.lotl.NostrReceiveResult
import uniffi.lotl.NostrVersionRequirement
import uniffi.lotl.ReceivedMessage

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
        processNostrBundle(readBundle(peer.announce()).payload, null, nostr)

    private fun Lotl.announce(version: String = "0.6.0"): String =
        announceNostrBundle(listOf(listOf("version", version)), nostr)

    private fun Lotl.read(announcement: String): NostrAnnouncement =
        readNostrAnnouncement(announcement, NostrVersionRequirement("version", "0.6.0"), nostr)

    private fun Lotl.readBundle(announcement: String): NostrPublishedBundle =
        (read(announcement) as NostrAnnouncement.Published).bundle

    private fun Lotl.wrap(fingerprint: String, text: String): String {
        val queueId = queueNostrMessage(getPeerNostrPubkey(fingerprint)!!, text.toByteArray(), null)
        return prepare().ready.single { it.queueId == queueId }.eventJson
    }

    private fun Lotl.prepare(onHold: List<String> = emptyList()): NostrQueueUpdate =
        prepareQueuedNostrMessages(onHold, nostr)

    private fun Lotl.receive(event: String): ReceivedMessage =
        (receiveFromNostr(event, nostr) as NostrReceiveResult.Message).message

    @Test
    fun `strangers can hold a conversation`() {
        val alice = openPeer("alice")
        val bob = openPeer("bob")
        val bobFingerprint = alice.meet(bob)
        val before = System.currentTimeMillis()

        val received = bob.receive(alice.wrap(bobFingerprint, "hello"))

        assertArrayEquals("hello".toByteArray(), received.plaintext)
        assertEquals(alice.getFingerprint(), received.fingerprint)
        assertTrue(received.sentAtMs in before..System.currentTimeMillis())

        val answer = alice.receive(bob.wrap(received.fingerprint, "hi"))

        assertArrayEquals("hi".toByteArray(), answer.plaintext)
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

        assertEquals(NostrReceiveResult.AlreadyProcessed, bob.receiveFromNostr(event, nostr))
    }

    @Test
    fun `gift wrap for someone else is not a lotl message`() {
        val alice = openPeer("alice")
        val bob = openPeer("bob")
        val carol = openPeer("carol")

        val event = alice.wrap(alice.meet(bob), "hello")

        assertEquals(NostrReceiveResult.NotLotl, carol.receiveFromNostr(event, nostr))
    }

    @Test
    fun `event that is not a gift wrap is rejected`() {
        val alice = openPeer("alice")
        val note = alice.signNostrEvent(1u, emptyList(), "hello", nostr)

        assertThrows(LotlException::class.java) { alice.receiveFromNostr(note, nostr) }
    }

    @Test
    fun `announcement reveals its owner's fingerprint without adding a contact`() {
        val alice = openPeer("alice")
        val bob = openPeer("bob")

        val bundle = alice.readBundle(bob.announce())

        assertEquals(bob.getFingerprint(), bundle.fingerprint)
        assertEquals(bob.nostrPublicKey(nostr), bundle.author)
        assertTrue(alice.listContacts().isEmpty())
    }

    @Test
    fun `withdrawn, incompatible and older announcements offer no bundle`() {
        val alice = openPeer("alice")
        val bob = openPeer("bob")
        val author = bob.nostrPublicKey(nostr)
        val first = bob.announce()
        val old = bob.announce(version = "0.5.0")
        val withdrawal = bob.withdrawNostrBundle(listOf(listOf("version", "0.6.0")), nostr)

        assertTrue(alice.read(first) is NostrAnnouncement.Published)
        assertEquals(NostrAnnouncement.Incompatible(author, "0.5.0"), alice.read(old))
        assertEquals(NostrAnnouncement.Withdrawn(author), alice.read(withdrawal))
        assertEquals(NostrAnnouncement.Irrelevant, alice.read(first))
        assertEquals(NostrAnnouncement.Irrelevant, bob.read(first))
    }

    @Test
    fun `received message stays stored until it is deleted`() {
        val alice = openPeer("alice")
        val bob = openPeer("bob")
        val received = bob.receive(alice.wrap(alice.meet(bob), "hello"))
        bob.close()

        val reopened = openPeer("bob")
        assertEquals(received.historyId, reopened.receivedMessages().single().historyId)

        reopened.deleteMessage(received.historyId)
        assertTrue(reopened.receivedMessages().isEmpty())
    }

    @Test
    fun `contact added from a bundle has a proven key but no session`() {
        val alice = openPeer("alice")
        val bob = openPeer("bob")

        val fingerprint = alice.addContactFromNostrBundle(alice.readBundle(bob.announce()).payload, null, nostr)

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
    fun `subscription starts two days before the last sync with the same relay`() {
        val alice = openPeer("alice")
        assertEquals(null, alice.nostrSubscriptionStart("wss://one.example"))

        alice.recordNostrSync("wss://one.example", 1_700_000_000u)

        val expected = 1_700_000_000uL - 2uL * 24u * 60u * 60u
        assertEquals(expected, alice.nostrSubscriptionStart("wss://one.example"))
        assertEquals(null, alice.nostrSubscriptionStart("wss://two.example"))
    }

    @Test
    fun `history pager continues at the oldest event until a relay has no more`() {
        val alice = openPeer("alice")
        val event = alice.signNostrEvent(30078u, emptyList(), "content", nostr)
        val createdAt = Regex(""""created_at":(\d+)""").find(event)!!.groupValues[1].toULong()
        val pager = NostrHistoryPager(null)

        assertEquals(createdAt, pager.nextUntil(listOf(event)))
        assertEquals(createdAt - 1uL, pager.nextUntil(listOf(event)))
        assertEquals(null, pager.nextUntil(emptyList()))
    }

    @Test
    fun `every relay gets the bundle until it accepts it`() {
        val alice = openPeer("alice")
        assertEquals(NostrBundleState.NEVER_ANNOUNCED, alice.nostrBundleState(nostr))

        val bundle = alice.announceNostrBundle(emptyList(), nostr)
        assertEquals(NostrBundleState.CURRENT, alice.nostrBundleState(nostr))
        val id = Regex(""""id":"(\w+)"""").find(bundle)!!.groupValues[1]
        alice.recordNostrAnnouncementAccepted("wss://one.example", id)

        assertEquals(null, alice.nostrAnnouncementForRelay("wss://one.example", nostr))
        assertEquals(bundle, alice.nostrAnnouncementForRelay("wss://two.example", nostr))
    }

    @Test
    fun `withdrawn bundle is reported as withdrawn`() {
        val alice = openPeer("alice")
        alice.announceNostrBundle(emptyList(), nostr)

        alice.withdrawNostrBundle(emptyList(), nostr)

        assertEquals(NostrBundleState.WITHDRAWN, alice.nostrBundleState(nostr))
    }

    @Test
    fun `queued message is returned until a relay accepts it`() {
        val alice = openPeer("alice")
        val bob = openPeer("bob")
        val bobKey = bob.nostrPublicKey(nostr)
        alice.queueNostrMessage(bobKey, "hello".toByteArray(), "message-1")
        assertTrue(alice.prepare().ready.isEmpty())

        alice.meet(bob)
        val event = alice.prepare().ready.single()
        assertEquals(event, alice.prepare().ready.single())

        assertEquals("message-1", alice.recordNostrMessageAccepted(event.eventId)?.reference)
        assertEquals(null, alice.recordNostrMessageAccepted(event.eventId))
        assertTrue(alice.prepare().ready.isEmpty())
    }

    @Test
    fun `message on hold can be redirected to another key`() {
        val alice = openPeer("alice")
        val bob = openPeer("bob")
        val newBob = openPeer("new-bob")
        alice.meet(bob)
        alice.meet(newBob)
        val oldKey = bob.nostrPublicKey(nostr)
        alice.queueNostrMessage(oldKey, "hello".toByteArray(), null)
        assertTrue(alice.prepare(onHold = listOf(oldKey)).ready.isEmpty())

        alice.redirectQueuedNostrMessages(oldKey, newBob.nostrPublicKey(nostr))

        assertArrayEquals("hello".toByteArray(), newBob.receive(alice.prepare().ready.single().eventJson).plaintext)
    }

    @Test
    fun `identity persists and requires the same database key`() {
        val fingerprint = openPeer("alice").use { it.getFingerprint() }

        openPeer("alice").use { assertEquals(fingerprint, it.getFingerprint()) }
        assertThrows(LotlException::class.java) { openPeer("alice", ByteArray(32) { 8 }) }
        assertThrows(LotlException::class.java) { openPeer("alice", ByteArray(5)) }
    }

    @Test
    fun `several strangers can use one published bundle`() {
        val alice = openPeer("alice")
        val strangers = listOf(openPeer("bob"), openPeer("carol"))
        val aliceBundle = alice.announce()

        val firstMessages = strangers.map { it.wrap(it.processNostrBundle(it.readBundle(aliceBundle).payload, null, nostr), "hello") }

        strangers.zip(firstMessages).forEach { (stranger, message) ->
            val received = alice.receive(message)
            assertArrayEquals("hello".toByteArray(), received.plaintext)
            assertEquals(stranger.getFingerprint(), received.fingerprint)
            val answer = stranger.receive(alice.wrap(received.fingerprint, "hi"))
            assertArrayEquals("hi".toByteArray(), answer.plaintext)
        }
    }
}
