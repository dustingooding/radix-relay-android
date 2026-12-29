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
import uniffi.lotl.Lotl
import uniffi.lotl.LotlConfig
import uniffi.lotl.NostrBundleState
import uniffi.lotl.NostrConfig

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
        val sent = mutableListOf<String>()
        val failures = mutableMapOf<String, String>()
        var watchedAuthors = emptyList<String>()
        var staleBundles = 0
        var isOnline = true
        var relayAnswers = true
        override var relays = listOf(RELAY)
        val bundleRelays = mutableListOf<List<String>>()
        lateinit var messenger: LotlMessenger

        /** Keys last for a week, so tests only pretend that one was rotated */
        var hasRotatedKey = false

        private inner class LotlWithRotatedKey(config: LotlConfig) : Lotl(config) {
            override fun nostrBundleState(config: NostrConfig) =
                if (hasRotatedKey) NostrBundleState.NEEDS_REPLACING else super.nostrBundleState(config)

            override fun announceNostrBundle(appTags: List<List<String>>, config: NostrConfig): String {
                hasRotatedKey = false
                return super.announceNostrBundle(appTags, config)
            }
        }

        init {
            launch()
        }

        fun launch(): LotlMessenger {
            val file = folder.root.resolve("$name.db")
            val database = LotlDatabase(file, secrets) { LotlWithRotatedKey(it) }
            messenger = LotlMessenger(database, LotlContacts(secrets), this)
            return messenger
        }

        override fun isConnected() = isOnline
        override fun publish(event: NostrEvent, relays: List<String>) {
            published += event
            if (event.kind == NostrKind.APP_DATA) bundleRelays += relays
            if (relayAnswers) relays.forEach { messenger.onAccepted(event.id, it) }
        }
        override fun stopPublishing(eventID: String) { published.removeAll { it.id == eventID } }
        override fun watchBundles(authors: List<String>) { watchedAuthors = authors }
        override fun onBundleStale() { staleBundles++ }
        override fun onSent(messageID: String) { sent += messageID }
        override fun onSendFailed(messageID: String, reason: String) { failures[messageID] = reason }

        fun bundle() = published.last { it.kind == NostrKind.APP_DATA }

        /** Publishes a bundle as if a different release had done it */
        fun bundleFromVersion(version: String?): NostrEvent {
            val tags = listOfNotNull(version?.let { listOf("radix_version", it) })
            val json = withDatabase { it.announceNostrBundle(tags, RadixProtocol.NOSTR_CONFIG) }
            return NostrEvent.fromJsonString(json)!!
        }

        fun bundles() = published.filter { it.kind == NostrKind.APP_DATA }

        /** Lets the desktop library act on the same database, while the app is closed */
        fun <T> withDatabase(action: (Lotl) -> T): T =
            LotlDatabase(folder.root.resolve("$name.db"), secrets).open().use(action)

        fun messages() = published.filter { it.kind == NostrKind.GIFT_WRAP }

        fun takeMessages() = messages().also { published -= it.toSet() }

        fun meet(peer: Device): IntroductionResult = messenger.acceptIntroduction(
            peer.messenger.createIntroduction(peer.accountPubkey)!!, peer.accountPubkey
        )

        fun contact(peer: Device) = messenger.findContact(peer.accountPubkey)!!

        fun send(peer: Device, text: String, id: String = text) =
            messenger.send(peer.accountPubkey, "packet:$text", text, id)

        fun receiveFrom(peer: Device): List<LotlReceipt.Message> = peer.takeMessages()
            .map { messenger.receive(it) }
            .filterIsInstance<LotlReceipt.Message>()
    }

    private fun device(name: String, account: Char) =
        Device(name, account.toString().repeat(64)).also { it.messenger.start() }

    /** The same account on a new installation. Introductions carry whole seconds, so wait for the next. */
    private fun reinstall(device: Device): Device {
        Thread.sleep(1_100)
        return Device("${device.name}-reinstalled", device.accountPubkey).also { it.messenger.start() }
    }

    private fun befriend(alice: Device, bob: Device) {
        assertEquals(IntroductionResult.LINKED, alice.meet(bob))
        assertEquals(IntroductionResult.LINKED, bob.meet(alice))
        alice.messenger.onBundle(bob.bundle())
        bob.messenger.onBundle(alice.bundle())
    }

    @Test
    fun `opened messenger receives without announcing anything`() {
        val alice = device("alice", 'a')
        val bob = device("bob", 'b')
        befriend(alice, bob)
        alice.send(bob, "hello")
        bob.published.clear()

        bob.launch().open()

        assertEquals("packet:hello", bob.receiveFrom(alice).single().text)
        assertTrue(bob.published.isEmpty())
    }

    @Test
    fun `starting after a background check announces our keys once`() {
        val alice = Device("alice", "a".repeat(64))
        alice.messenger.open()

        alice.messenger.start()
        alice.messenger.start()

        assertEquals(1, alice.published.count { it.kind == NostrKind.APP_DATA })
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
    fun `session opens without sending anything`() {
        val alice = device("alice", 'a')
        val bob = device("bob", 'b')

        befriend(alice, bob)

        assertTrue(alice.messages().isEmpty())
        assertTrue(alice.contact(bob).hasSession)
        assertFalse(alice.contact(bob).hasWritten)
    }

    @Test
    fun `message waits for the contact's bundle`() {
        val alice = device("alice", 'a')
        val bob = device("bob", 'b')
        assertEquals(IntroductionResult.LINKED, alice.meet(bob))
        assertEquals(listOf(bob.messenger.publicKey), alice.watchedAuthors)

        alice.send(bob, "hello")
        assertTrue(alice.messages().isEmpty())
        assertTrue(alice.sent.isEmpty())

        alice.messenger.onBundle(bob.bundle())
        assertEquals("packet:hello", bob.receiveFrom(alice).single().text)
        assertEquals(listOf("hello"), alice.sent)
        assertTrue(alice.watchedAuthors.isEmpty())
    }

    @Test
    fun `bundle seen before the introduction is still used`() {
        val alice = device("alice", 'a')
        val bob = device("bob", 'b')
        alice.messenger.onBundle(bob.bundle())
        assertNull(alice.messenger.findContact(bob.accountPubkey))

        assertEquals(IntroductionResult.LINKED, alice.meet(bob))
        alice.send(bob, "hello")

        assertEquals("packet:hello", bob.receiveFrom(alice).single().text)
    }

    @Test
    fun `waiting message survives a restart and is sent once`() {
        val alice = device("alice", 'a')
        val bob = device("bob", 'b')
        assertEquals(IntroductionResult.LINKED, alice.meet(bob))
        alice.send(bob, "hello")

        alice.launch().run {
            start()
            onBundle(bob.bundle())
        }
        assertEquals("packet:hello", bob.receiveFrom(alice).single().text)

        alice.launch().start()
        assertTrue(bob.receiveFrom(alice).isEmpty())
    }

    @Test
    fun `message written offline is sent after a restart`() {
        val alice = device("alice", 'a')
        val bob = device("bob", 'b')
        befriend(alice, bob)
        alice.isOnline = false

        alice.send(bob, "hello")
        assertTrue(alice.messages().isEmpty())
        assertTrue(alice.sent.isEmpty())

        alice.launch().start()
        alice.isOnline = true
        alice.messenger.sendWaiting()
        assertEquals("packet:hello", bob.receiveFrom(alice).single().text)
        assertEquals(listOf("hello"), alice.sent)
    }

    @Test
    fun `message is sent again after a restart until a relay accepts it`() {
        val alice = device("alice", 'a')
        val bob = device("bob", 'b')
        befriend(alice, bob)
        alice.relayAnswers = false

        alice.send(bob, "hello")
        val lost = alice.takeMessages().single()
        assertTrue(alice.sent.isEmpty())

        alice.relayAnswers = true
        alice.launch().start()
        assertEquals(listOf(lost), alice.messages())
        assertEquals("packet:hello", bob.receiveFrom(alice).single().text)
        assertEquals(listOf("hello"), alice.sent)

        alice.launch().start()
        assertTrue(alice.messages().isEmpty())
    }

    @Test
    fun `unanswered message is handed over again as the same event`() {
        val alice = device("alice", 'a')
        val bob = device("bob", 'b')
        befriend(alice, bob)
        alice.relayAnswers = false
        alice.send(bob, "hello")
        val event = alice.takeMessages().single()

        alice.messenger.sendWaiting()

        assertEquals(listOf(event), alice.messages())
    }

    @Test
    fun `message written before the start is sent after it`() {
        val alice = device("alice", 'a')
        val bob = device("bob", 'b')
        befriend(alice, bob)
        alice.isOnline = false
        alice.launch()

        alice.send(bob, "hello")
        alice.isOnline = true
        alice.messenger.start()

        assertEquals("packet:hello", bob.receiveFrom(alice).single().text)
    }

    @Test
    fun `wipe forgets unanswered messages`() {
        val alice = device("alice", 'a')
        val bob = device("bob", 'b')
        befriend(alice, bob)
        alice.relayAnswers = false
        alice.send(bob, "hello")
        alice.takeMessages()

        alice.messenger.wipe()
        alice.launch().start()

        assertTrue(alice.messages().isEmpty())
    }

    @Test
    fun `introduction is only valid from the account it names`() {
        val alice = device("alice", 'a')
        val bob = device("bob", 'b')
        val mallory = device("mallory", 'e')
        val introduction = bob.messenger.createIntroduction(bob.accountPubkey)!!

        listOf(introduction, "lotl1:nonsense").forEach {
            assertEquals(
                IntroductionResult.REJECTED,
                alice.messenger.acceptIntroduction(it, mallory.accountPubkey)
            )
        }
        assertNull(alice.messenger.findContact(mallory.accountPubkey))
    }

    @Test
    fun `later introduction keeps the session of a plain contact`() {
        val alice = device("alice", 'a')
        val bob = device("bob", 'b')
        assertEquals(IntroductionResult.LINKED, bob.meet(alice))
        bob.messenger.onBundle(alice.bundle())
        bob.send(alice, "hi")
        assertNull(alice.receiveFrom(bob).single().contact.accountPubkey)

        assertEquals(IntroductionResult.LINKED, alice.meet(bob))
        alice.send(bob, "hello")

        assertEquals("packet:hello", bob.receiveFrom(alice).single().text)
        assertTrue(alice.contact(bob).hasWritten)
    }

    @Test
    fun `new key waits for approval while the old one stays`() {
        val alice = device("alice", 'a')
        val bob = device("bob", 'b')
        befriend(alice, bob)
        val reinstalled = reinstall(bob)

        assertEquals(IntroductionResult.KEY_CHANGED, alice.meet(reinstalled))
        assertEquals(IntroductionResult.NOTHING_NEW, alice.meet(reinstalled))
        alice.messenger.onBundle(reinstalled.bundle())
        alice.send(bob, "held")

        assertTrue(alice.messages().isEmpty())
        assertEquals(bob.messenger.publicKey, alice.contact(bob).lotlPubkey)
        bob.send(alice, "still me")
        assertEquals("packet:still me", alice.receiveFrom(bob).single().text)
    }

    @Test
    fun `accepted key receives the held messages`() {
        val alice = device("alice", 'a')
        val bob = device("bob", 'b')
        befriend(alice, bob)
        val reinstalled = reinstall(bob)
        assertEquals(IntroductionResult.KEY_CHANGED, alice.meet(reinstalled))
        alice.send(bob, "held")

        val relaunched = alice.launch().also { it.start() }
        assertTrue(relaunched.acceptOfferedKey(relaunched.findContact(bob.accountPubkey)!!))
        relaunched.onBundle(reinstalled.bundle())

        assertEquals("packet:held", reinstalled.receiveFrom(alice).single().text)
        val contact = relaunched.findContact(bob.accountPubkey)!!
        assertEquals(reinstalled.messenger.publicKey, contact.lotlPubkey)
        assertNull(contact.offeredKey)
        assertNull(relaunched.findContact(bob.messenger.publicKey!!))
    }

    @Test
    fun `approval covers only the key that the user saw`() {
        val alice = device("alice", 'a')
        val bob = device("bob", 'b')
        assertEquals(IntroductionResult.LINKED, alice.meet(bob))
        val second = reinstall(bob)
        alice.meet(second)
        val seenByUser = alice.contact(bob)
        val third = reinstall(second)
        assertEquals(IntroductionResult.KEY_CHANGED, alice.meet(third))

        assertFalse(alice.messenger.acceptOfferedKey(seenByUser))

        assertEquals(bob.messenger.publicKey, alice.contact(bob).lotlPubkey)
        assertEquals(third.messenger.publicKey, alice.contact(bob).offeredKey!!.lotlPubkey)
    }

    @Test
    fun `old introduction cannot bring back a replaced key`() {
        val alice = device("alice", 'a')
        val bob = device("bob", 'b')
        val oldIntroduction = bob.messenger.createIntroduction(bob.accountPubkey)!!
        alice.messenger.acceptIntroduction(oldIntroduction, bob.accountPubkey)
        assertEquals(IntroductionResult.KEY_CHANGED, alice.meet(reinstall(bob)))
        assertTrue(alice.messenger.acceptOfferedKey(alice.contact(bob)))

        assertEquals(
            IntroductionResult.REJECTED,
            alice.messenger.acceptIntroduction(oldIntroduction, bob.accountPubkey)
        )
        assertNull(alice.contact(bob).offeredKey)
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
        LotlContacts(alice.secrets).link(bob.accountPubkey, bob.messenger.publicKey!!, 1)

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
    fun `unread messages survive a restart in the order they came`() {
        val alice = device("alice", 'a')
        val bob = device("bob", 'b')
        befriend(alice, bob)
        alice.send(bob, "first")
        alice.send(bob, "second")
        val received = bob.receiveFrom(alice)

        bob.launch().start()

        assertEquals(received, bob.messenger.unreadMessages())
        assertEquals(listOf("packet:first", "packet:second"), received.map { it.text })
    }

    @Test
    fun `forgotten message does not come back after a restart`() {
        val alice = device("alice", 'a')
        val bob = device("bob", 'b')
        befriend(alice, bob)
        alice.send(bob, "read")
        alice.send(bob, "unread")
        val (read, unread) = bob.receiveFrom(alice)

        bob.messenger.forget(read.historyID)
        bob.launch().start()

        assertEquals(listOf(unread), bob.messenger.unreadMessages())
    }

    @Test
    fun `forgotten conversation leaves no messages, but the contact stays`() {
        val alice = device("alice", 'a')
        val bob = device("bob", 'b')
        val carol = device("carol", 'c')
        befriend(alice, bob)
        befriend(carol, bob)
        alice.send(bob, "unread")
        carol.send(bob, "from carol")
        val fromAlice = bob.receiveFrom(alice).single()
        val fromCarol = bob.receiveFrom(carol).single()
        bob.relayAnswers = false
        bob.send(alice, "unanswered")
        assertEquals(1, bob.messages().size)

        bob.messenger.forgetConversation(alice.accountPubkey)

        assertTrue(bob.messages().isEmpty())
        bob.launch().start()
        assertTrue(bob.messages().isEmpty())
        assertEquals(listOf(fromCarol), bob.messenger.unreadMessages())
        assertEquals(fromAlice.contact, bob.contact(alice))

        bob.relayAnswers = true
        alice.send(bob, "again")
        assertEquals("packet:again", bob.receiveFrom(alice).single().text)
    }

    @Test
    fun `wipe erases unread messages`() {
        val alice = device("alice", 'a')
        val bob = device("bob", 'b')
        befriend(alice, bob)
        alice.send(bob, "secret")
        assertEquals(1, bob.receiveFrom(alice).size)

        bob.messenger.wipe()
        bob.messenger.start()

        assertTrue(bob.messenger.unreadMessages().isEmpty())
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
        assertEquals(IntroductionResult.LINKED, alice.meet(bob))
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
    fun `bundle that every relay accepted is not published again`() {
        val alice = device("alice", 'a')

        alice.messenger.maintainKeys()
        alice.messenger.onConnected()
        alice.launch().start()

        assertEquals(1, alice.bundles().size)
    }

    @Test
    fun `relay that was out of reach gets the same bundle later, also after a restart`() {
        val alice = Device("alice", "a".repeat(64)).also { it.relayAnswers = false }
        alice.relays = listOf(RELAY, OTHER_RELAY)
        alice.messenger.start()
        alice.messenger.onAccepted(alice.bundle().id, RELAY)

        alice.launch().open()
        alice.messenger.onConnected()

        assertEquals(listOf(listOf(RELAY, OTHER_RELAY), listOf(OTHER_RELAY)), alice.bundleRelays)
        assertEquals(1, alice.bundles().distinct().size)
    }

    @Test
    fun `used bundle is replaced on every relay and no longer sent`() {
        val alice = Device("alice", "a".repeat(64)).also { it.relayAnswers = false }
        alice.relays = listOf(RELAY, OTHER_RELAY)
        alice.messenger.start()
        val old = alice.bundle()
        alice.messenger.onAccepted(old.id, RELAY)
        alice.hasRotatedKey = true

        alice.messenger.maintainKeys()

        assertFalse(old in alice.published)
        assertNotEquals(old, alice.bundles().single())
        assertEquals(listOf(RELAY, OTHER_RELAY), alice.bundleRelays.last())
    }

    @Test
    fun `withdrawn bundle is never replaced by itself, but relays still get the withdrawal`() {
        val alice = device("alice", 'a')
        alice.withDatabase { it.withdrawNostrBundle(emptyList(), RadixProtocol.NOSTR_CONFIG) }
        alice.published.clear()

        alice.launch().start()
        alice.messenger.maintainKeys()
        alice.messenger.renewBundle()

        assertEquals("", alice.bundles().single().content)
    }

    @Test
    fun `each relay is asked from two days before its own last sync`() {
        val alice = device("alice", 'a')
        val sync = alice.messenger.startSync(RELAY)
        assertNull(sync.since)
        val startedAt = System.currentTimeMillis() / 1000

        assertNull(sync.nextUntil(emptyList()))

        val start = alice.messenger.startSync(RELAY).since!!
        assertTrue(startedAt - TWO_DAYS - start in 0..2)
        assertNull(alice.messenger.startSync(OTHER_RELAY).since)
    }

    @Test
    fun `sync is recorded only after the relay delivered nothing new`() {
        val alice = device("alice", 'a')
        val bob = device("bob", 'b')
        befriend(alice, bob)
        alice.send(bob, "hello")
        val page = alice.messages()
        val sync = bob.messenger.startSync(RELAY)

        assertEquals(page.single().createdAt.toLong(), sync.nextUntil(page))
        assertNull(bob.messenger.startSync(RELAY).since)
        assertEquals(page.single().createdAt.toLong() - 1, sync.nextUntil(page))
        assertNull(bob.messenger.startSync(RELAY).since)

        assertNull(sync.nextUntil(emptyList()))
        assertTrue(bob.messenger.startSync(RELAY).since != null)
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
        assertNull(alice.messenger.startSync(RELAY).nextUntil(emptyList()))
        assertEquals(IntroductionResult.LINKED, alice.meet(device("carol", 'c')))
        alice.messenger.send("c".repeat(64), "packet:waiting", null, null)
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

    @Test
    fun `wipe withdraws the published bundle`() {
        val alice = device("alice", 'a')
        val bob = device("bob", 'b')
        bob.messenger.onBundle(alice.bundle())
        assertEquals(listOf(alice.messenger.fingerprint), bob.messenger.discoveredFingerprints.value)
        Thread.sleep(1_100)

        val withdrawal = alice.messenger.wipe()!!
        bob.messenger.onBundle(withdrawal)

        assertTrue(bob.messenger.discoveredFingerprints.value.isEmpty())
        assertFalse(withdrawal in alice.published)
        assertTrue(alice.secrets.values.isEmpty())
    }

    @Test
    fun `wipe without an open database withdraws nothing`() {
        assertNull(Device("alice", "a".repeat(64)).messenger.wipe())
    }

    private companion object {
        const val RELAY = "wss://relay.example"
        const val OTHER_RELAY = "wss://other.example"
        const val TWO_DAYS = 2 * 24 * 60 * 60L
    }
}
