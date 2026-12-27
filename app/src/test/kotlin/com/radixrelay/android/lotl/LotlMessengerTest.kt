package com.radixrelay.android.lotl

import com.radixrelay.android.identity.SecretStore
import com.radixrelay.android.nostr.NostrEvent
import com.radixrelay.android.nostr.NostrKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LotlMessengerTest {
    @get:Rule
    val folder = TemporaryFolder()

    private class MemorySecrets : SecretStore {
        val values = mutableMapOf<String, String>()
        override fun get(key: String) = values[key]
        override fun put(key: String, value: String) { values[key] = value }
        override fun remove(vararg keys: String) { keys.forEach(values::remove) }
    }

    /** An installed app, whose account key stands in for its NIP-17 identity */
    private inner class Device(val name: String, val accountPubkey: String) : LotlEnvironment {
        val secrets = MemorySecrets()
        val published = mutableListOf<NostrEvent>()
        val failures = mutableMapOf<String, String>()
        var watchedAuthors = emptyList<String>()
        var staleBundles = 0
        var clock: Long? = null
        val messenger = launch()

        fun launch(): LotlMessenger {
            val file = folder.root.resolve("$name.db")
            return LotlMessenger(LotlDatabase(file, secrets), LotlContacts(secrets), secrets, this)
        }

        override fun publish(event: NostrEvent) { published += event }
        override fun watchBundles(authors: List<String>) { watchedAuthors = authors }
        override fun onBundleStale() { staleBundles++ }
        override fun onSendFailed(messageID: String, reason: String) { failures[messageID] = reason }
        override fun currentTimeMillis() = clock ?: System.currentTimeMillis()

        fun bundle() = published.last { it.kind == NostrKind.APP_DATA }

        /** Signs the current bundle again, as if a different release had published it */
        fun bundleFromVersion(version: String?): NostrEvent {
            val tags = bundle().tags.filter { it[0] != "radix_version" } +
                listOfNotNull(version?.let { listOf("radix_version", it) })
            val json = LotlDatabase(folder.root.resolve("$name.db"), secrets).open().use {
                it.signNostrEvent(
                    NostrKind.APP_DATA.toUShort(), tags, bundle().content, RadixProtocol.NOSTR_CONFIG
                )
            }
            return NostrEvent.fromJsonString(json)!!
        }

        fun messages() = published.filter { it.kind == NostrKind.GIFT_WRAP }

        fun takeMessages() = messages().also { published -= it.toSet() }

        fun isIntroducedBy(peer: Device): Boolean = messenger.acceptIntroduction(
            peer.messenger.createIntroduction(peer.accountPubkey)!!, peer.accountPubkey
        )

        fun send(peer: Device, text: String, id: String = text) =
            messenger.send(peer.accountPubkey, "packet:$text", text, id)

        fun receiveFrom(peer: Device): List<LotlReceipt.Message> = peer.takeMessages()
            .map { messenger.receive(it) }
            .filterIsInstance<LotlReceipt.Message>()
    }

    private fun device(name: String, account: Char) =
        Device(name, account.toString().repeat(64)).also { it.messenger.start() }

    private fun befriend(alice: Device, bob: Device) {
        assertTrue(alice.isIntroducedBy(bob))
        assertTrue(bob.isIntroducedBy(alice))
        alice.messenger.onBundle(bob.bundle())
        bob.messenger.onBundle(alice.bundle())
        alice.receiveFrom(bob)
        bob.receiveFrom(alice)
    }

    @Test
    fun `introduced contacts exchange packets under their account keys`() {
        val alice = device("alice", 'a')
        val bob = device("bob", 'b')
        befriend(alice, bob)

        alice.send(bob, "hello")
        val received = bob.receiveFrom(alice).single()
        assertEquals("packet:hello", received.text)
        assertEquals(alice.accountPubkey, received.contact.conversationPubkey)

        bob.send(alice, "hi")
        assertEquals("packet:hi", alice.receiveFrom(bob).single().text)
    }

    @Test
    fun `greeting proves that a contact uses lotl without showing a message`() {
        val alice = device("alice", 'a')
        val bob = device("bob", 'b')
        assertTrue(alice.isIntroducedBy(bob))
        assertTrue(bob.isIntroducedBy(alice))
        assertFalse(bob.messenger.findContact(alice.accountPubkey)!!.hasWritten)

        alice.messenger.onBundle(bob.bundle())

        assertTrue(bob.receiveFrom(alice).isEmpty())
        assertTrue(bob.messenger.findContact(alice.accountPubkey)!!.hasWritten)
    }

    @Test
    fun `message waits for the contact's bundle`() {
        val alice = device("alice", 'a')
        val bob = device("bob", 'b')
        assertTrue(alice.isIntroducedBy(bob))
        assertEquals(listOf(bob.messenger.publicKey), alice.watchedAuthors)

        alice.send(bob, "hello")
        assertTrue(alice.messages().isEmpty())
        assertTrue(alice.failures.isEmpty())

        alice.messenger.onBundle(bob.bundle())
        assertEquals("packet:hello", bob.receiveFrom(alice).single().text)
        assertTrue(alice.watchedAuthors.isEmpty())
    }

    @Test
    fun `contacts who used the same one-time key recover through greetings`() {
        val alice = device("alice", 'a')
        val bob = device("bob", 'b')
        val carol = device("carol", 'c')
        val sharedBundle = alice.bundle()
        listOf(bob, carol).forEach {
            assertTrue(alice.isIntroducedBy(it))
            assertTrue(it.isIntroducedBy(alice))
            it.messenger.onBundle(sharedBundle)
            alice.receiveFrom(it)
        }
        assertFalse(alice.messenger.findContact(carol.accountPubkey)!!.hasWritten)

        alice.messenger.onBundle(carol.bundle())
        carol.receiveFrom(alice)
        carol.send(alice, "hello")

        assertEquals("packet:hello", alice.receiveFrom(carol).single().text)
    }

    @Test
    fun `introduction is only valid from the account it names`() {
        val alice = device("alice", 'a')
        val bob = device("bob", 'b')
        val mallory = device("mallory", 'e')
        val introduction = bob.messenger.createIntroduction(bob.accountPubkey)!!

        assertFalse(alice.messenger.acceptIntroduction(introduction, mallory.accountPubkey))
        assertFalse(alice.messenger.acceptIntroduction("lotl1:nonsense", mallory.accountPubkey))
        assertNull(alice.messenger.findContact(mallory.accountPubkey))
    }

    @Test
    fun `contact's lotl key cannot be replaced`() {
        val alice = device("alice", 'a')
        val bob = device("bob", 'b')
        val impostor = Device("impostor", bob.accountPubkey).also { it.messenger.start() }
        assertTrue(alice.isIntroducedBy(bob))

        assertFalse(alice.isIntroducedBy(impostor))

        assertEquals(
            bob.messenger.publicKey,
            alice.messenger.findContact(bob.accountPubkey)!!.lotlPubkey
        )
        assertTrue(alice.isIntroducedBy(bob))
    }

    @Test
    fun `contact without an introduction exchanges plain text`() {
        val alice = device("alice", 'a')
        val desktop = device("desktop", 'd')
        assertTrue(desktop.isIntroducedBy(alice))
        desktop.messenger.onBundle(alice.bundle())
        val lotlPubkey = desktop.messenger.publicKey!!

        assertTrue(alice.receiveFrom(desktop).isEmpty())
        val contact = alice.messenger.findContact(lotlPubkey)!!
        assertEquals(lotlPubkey, contact.conversationPubkey)

        alice.messenger.send(lotlPubkey, "packet:hello", "hello", "1")
        alice.messenger.send(lotlPubkey, "receipt packet", null, null)
        assertEquals(listOf("hello"), desktop.receiveFrom(alice).map { it.text })
    }

    @Test
    fun `later introduction keeps the session of a plain contact`() {
        val alice = device("alice", 'a')
        val bob = device("bob", 'b')
        assertTrue(bob.isIntroducedBy(alice))
        bob.messenger.onBundle(alice.bundle())
        alice.receiveFrom(bob)

        assertTrue(alice.isIntroducedBy(bob))
        alice.send(bob, "hello")

        assertEquals("packet:hello", bob.receiveFrom(alice).single().text)
        assertTrue(alice.messenger.findContact(bob.accountPubkey)!!.hasWritten)
    }

    @Test
    fun `message that cannot be encrypted is reported as failed`() {
        val alice = device("alice", 'a')
        val bob = device("bob", 'b')
        befriend(alice, bob)

        alice.send(bob, "x".repeat(70_000), id = "too long")

        assertTrue(alice.messages().isEmpty())
        assertEquals(setOf("too long"), alice.failures.keys)
    }

    @Test
    fun `message fails when the database cannot be opened`() {
        val alice = device("alice", 'a')
        val bob = device("bob", 'b')
        befriend(alice, bob)
        alice.messenger.wipe()
        folder.root.resolve("alice.db").writeText("not a database")
        alice.secrets.put("lotl_database_key", "07".repeat(32))
        LotlContacts(alice.secrets).link(bob.accountPubkey, bob.messenger.publicKey!!)

        val relaunched = alice.launch()
        relaunched.send(bob.accountPubkey, "packet", "text", "early")
        assertTrue(runCatching { relaunched.start() }.isFailure)
        relaunched.send(bob.accountPubkey, "packet", "text", "late")

        assertEquals(setOf("early", "late"), alice.failures.keys)
    }

    @Test
    fun `events that are not for lotl are left to other handlers`() {
        val alice = device("alice", 'a')
        val giftWrap = NostrEvent(
            pubkey = "f".repeat(64),
            createdAt = 1,
            kind = NostrKind.GIFT_WRAP,
            tags = listOf(listOf("p", alice.accountPubkey)),
            content = "something else"
        )

        assertEquals(LotlReceipt.NotLotl, alice.messenger.receive(giftWrap))
    }

    @Test
    fun `redelivered message is received once`() {
        val alice = device("alice", 'a')
        val bob = device("bob", 'b')
        befriend(alice, bob)
        alice.send(bob, "hello")
        val event = alice.takeMessages().single()

        assertTrue(bob.messenger.receive(event) is LotlReceipt.Message)
        assertEquals(LotlReceipt.Nothing, bob.messenger.receive(event))
    }

    @Test
    fun `sender cannot date a message in the future`() {
        val alice = device("alice", 'a')
        val bob = device("bob", 'b')
        befriend(alice, bob)
        bob.clock = 1_700_000_000_000

        alice.send(bob, "hello")

        assertEquals(1_700_000_000_000, bob.receiveFrom(alice).single().sentAtMs)
    }

    @Test
    fun `bundle announcement matches the desktop app's format`() {
        val alice = device("alice", 'a')

        val bundle = alice.bundle()

        assertEquals(30078, bundle.kind)
        assertEquals(alice.messenger.publicKey, bundle.pubkey)
        assertEquals(listOf("d", "radix_prekey_bundle_v1"), bundle.tags[0])
        assertEquals("rdx", bundle.tags[1][0])
        assertTrue(bundle.tags[1][1].startsWith("RDX:"))
        assertEquals(listOf("radix_version", "0.6.0"), bundle.tags[2])
        assertEquals("bundle_timestamp", bundle.tags[3][0])
        assertTrue(bundle.isValidSignature())
    }

    @Test
    fun `bundle from a release that cannot read our messages is ignored`() {
        val alice = device("alice", 'a')
        val bob = device("bob", 'b')
        assertTrue(alice.isIntroducedBy(bob))
        alice.send(bob, "hello")

        listOf("0.5.0", "0.5.99", "nonsense", "", null).forEach {
            alice.messenger.onBundle(bob.bundleFromVersion(it))
        }
        assertTrue(alice.messages().isEmpty())
        assertEquals(listOf(bob.messenger.publicKey), alice.watchedAuthors)

        alice.messenger.onBundle(bob.bundleFromVersion("0.10.0"))
        assertEquals("packet:hello", bob.receiveFrom(alice).single().text)
    }

    @Test
    fun `used one-time key makes the bundle stale`() {
        val alice = device("alice", 'a')
        val bob = device("bob", 'b')
        assertTrue(alice.isIntroducedBy(bob))
        val before = bob.staleBundles
        alice.messenger.onBundle(bob.bundle())

        bob.receiveFrom(alice)

        assertEquals(before + 1, bob.staleBundles)
    }

    @Test
    fun `subscription reaches two days before the last catch-up`() {
        val alice = device("alice", 'a')
        assertNull(alice.messenger.messagesSinceMs())

        alice.clock = 1_700_000_000_000
        alice.messenger.recordCaughtUp()

        assertEquals(1_700_000_000_000 - 2 * 24 * 60 * 60 * 1000, alice.messenger.messagesSinceMs())
    }

    @Test
    fun `identity and contacts survive a restart`() {
        val alice = device("alice", 'a')
        val bob = device("bob", 'b')
        befriend(alice, bob)

        val relaunched = alice.launch()
        relaunched.start()
        relaunched.send(bob.accountPubkey, "packet:after restart", "", "1")

        assertEquals(alice.messenger.publicKey, relaunched.publicKey)
        assertEquals("packet:after restart", bob.receiveFrom(alice).single().text)
    }

    @Test
    fun `wipe leaves no files, secrets, or contacts, and the next start is a new identity`() {
        val alice = device("alice", 'a')
        val bob = device("bob", 'b')
        befriend(alice, bob)
        alice.messenger.recordCaughtUp()
        val oldPublicKey = alice.messenger.publicKey

        alice.messenger.wipe()

        val leftovers = folder.root.list()!!.filter { it.startsWith("alice") }
        assertEquals(emptyList<String>(), leftovers)
        assertTrue(alice.secrets.values.isEmpty())
        assertNull(alice.messenger.findContact(bob.accountPubkey))
        assertNull(alice.messenger.publicKey)

        alice.messenger.start()
        assertNotEquals(oldPublicKey, alice.messenger.publicKey)
    }
}
