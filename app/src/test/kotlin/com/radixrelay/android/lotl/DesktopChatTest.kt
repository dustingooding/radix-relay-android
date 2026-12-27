package com.radixrelay.android.lotl

import com.radixrelay.android.identity.SecretStore
import com.radixrelay.android.nostr.NostrEvent
import com.radixrelay.android.nostr.NostrKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import uniffi.lotl.Lotl
import uniffi.lotl.LotlConfig
import uniffi.lotl.NostrUnwrapResult
import java.util.Base64

/** Chats with the C++ app, which has no NIP-17 account and exchanges raw text */
class DesktopChatTest {
    @get:Rule
    val folder = TemporaryFolder()

    private class MemorySecrets : SecretStore {
        val values = mutableMapOf<String, String>()
        override fun get(key: String) = values[key]
        override fun put(key: String, value: String) { values[key] = value }
        override fun remove(vararg keys: String) { keys.forEach(values::remove) }
    }

    /** Drives the native library the way the C++ app does */
    private inner class Desktop(name: String) {
        val lotl = Lotl(
            LotlConfig(
                dbPath = folder.root.resolve("$name.db").path,
                dbKey = ByteArray(32) { 9 },
                fingerprintSalt = "radix-identity-fingerprint",
                fingerprintPrefix = "RDX:"
            )
        )
        val fingerprint = lotl.getFingerprint()

        fun announce(
            content: String = Base64.getEncoder().encodeToString(bundle()),
            rdxTag: String = fingerprint
        ): NostrEvent {
            val tags = listOf(
                listOf("d", "radix_prekey_bundle_v1"),
                listOf("rdx", rdxTag),
                listOf("radix_version", "0.6.0"),
                listOf("bundle_timestamp", "1")
            )
            return NostrEvent.fromJsonString(
                lotl.signNostrEvent(30078u, tags, content, RadixProtocol.NOSTR_CONFIG)
            )!!
        }

        fun bundle(): ByteArray = lotl.generateNostrBundle(RadixProtocol.NOSTR_CONFIG).payload

        /** The C++ `/trust` command */
        fun trust(announcement: NostrEvent): String = lotl.processNostrBundle(
            Base64.getDecoder().decode(announcement.content), null, RadixProtocol.NOSTR_CONFIG
        )

        fun write(fingerprint: String, text: String): NostrEvent = NostrEvent.fromJsonString(
            lotl.wrapForNostr(fingerprint, text.toByteArray(), RadixProtocol.NOSTR_CONFIG)
        )!!

        fun read(event: NostrEvent) =
            (lotl.unwrapFromNostr(event.toJsonString(), RadixProtocol.NOSTR_CONFIG) as NostrUnwrapResult.Message)
                .message
    }

    private inner class Phone : LotlEnvironment {
        val secrets = MemorySecrets()
        val published = mutableListOf<NostrEvent>()
        val sent = mutableListOf<String>()
        var watchedAuthors = emptyList<String>()
        var messenger = launch()

        fun launch(): LotlMessenger {
            val database = LotlDatabase(folder.root.resolve("phone.db"), secrets)
            return LotlMessenger(database, LotlContacts(secrets), secrets, this).also { it.start() }
        }

        override fun isConnected() = true
        override fun publish(event: NostrEvent) {
            published += event
            if (event.kind == NostrKind.GIFT_WRAP) messenger.onAccepted(event.id)
        }
        override fun watchBundles(authors: List<String>) { watchedAuthors = authors }
        override fun onBundleStale() = Unit
        override fun onSent(messageID: String) { sent += messageID }
        override fun onSendFailed(messageID: String, reason: String) = throw AssertionError(reason)
        override fun currentTimeMillis() = System.currentTimeMillis()

        fun bundle() = published.last { it.kind == NostrKind.APP_DATA }
        fun messages() = published.filter { it.kind == NostrKind.GIFT_WRAP }
        fun receive(event: NostrEvent) = messenger.receive(event) as LotlReceipt.Message
        fun write(contact: LotlContact, text: String) =
            messenger.send(contact.conversationPubkey, "packet", text, text)
    }

    @Test
    fun `phone starts a chat with a discovered fingerprint`() {
        val phone = Phone()
        val desktop = Desktop("desktop")
        phone.messenger.onBundle(desktop.announce())
        assertEquals(listOf(desktop.fingerprint), phone.messenger.discoveredFingerprints.value)

        val contact = phone.messenger.addContact(desktop.fingerprint, " Desk ")!!
        assertEquals("Desk", contact.displayName)
        assertNull(contact.accountPubkey)
        phone.write(contact, "héllo 👋")

        val received = desktop.read(phone.messages().single())
        assertEquals("héllo 👋", String(received.plaintext))
        assertEquals(phone.messenger.fingerprint, received.fingerprint)
        assertEquals(listOf("héllo 👋"), phone.sent)

        val reply = phone.receive(desktop.write(received.fingerprint, "grüße 🚀"))
        assertEquals("grüße 🚀", reply.text)
        assertEquals("Desk", reply.contact.displayName)
        assertEquals(contact.conversationKey, reply.contact.conversationKey)
    }

    @Test
    fun `unknown desktop user starts a chat and gets a reply`() {
        val phone = Phone()
        val desktop = Desktop("desktop")

        val first = phone.receive(desktop.write(desktop.trust(phone.bundle()), "hi"))
        assertEquals("hi", first.text)
        assertEquals(desktop.fingerprint, first.fingerprint)
        assertEquals(desktop.fingerprint.take(12), first.contact.displayName)

        phone.write(first.contact, "hello")
        assertEquals("hello", String(desktop.read(phone.messages().single()).plaintext))

        val renamed = phone.messenger.addContact(desktop.fingerprint, "Desk")!!
        assertEquals(first.contact.conversationKey, renamed.conversationKey)
        assertEquals("Desk", renamed.displayName)
    }

    @Test
    fun `two desktop users start chats from the same phone bundle`() {
        val phone = Phone()
        val desktops = listOf(Desktop("first"), Desktop("second"))
        val bundle = phone.bundle()

        val messages = desktops.map { it.write(it.trust(bundle), "hi from ${it.fingerprint}") }

        assertEquals(
            desktops.map { "hi from ${it.fingerprint}" },
            messages.map { phone.receive(it).text }
        )
    }

    @Test
    fun `chat with a desktop user continues after a restart`() {
        val phone = Phone()
        val desktop = Desktop("desktop")
        phone.messenger.onBundle(desktop.announce())
        phone.messenger.addContact(desktop.fingerprint, "Desk")

        phone.messenger = phone.launch()

        val contact = phone.messenger.allContacts.value.single()
        assertEquals("Desk", contact.displayName)
        phone.write(contact, "still here")
        val received = desktop.read(phone.messages().single())
        assertEquals("still here", String(received.plaintext))
        assertEquals("me too", phone.receive(desktop.write(received.fingerprint, "me too")).text)
    }

    @Test
    fun `receipts are not sent to desktop users`() {
        val phone = Phone()
        val desktop = Desktop("desktop")
        phone.messenger.onBundle(desktop.announce())
        val contact = phone.messenger.addContact(desktop.fingerprint, "")!!

        phone.messenger.send(contact.conversationPubkey, "receipt packet", null, null)

        assertTrue(phone.messages().isEmpty())
    }

    @Test
    fun `discovery opens no sessions and adds no contacts`() {
        val phone = Phone()
        phone.messenger.onBundle(Desktop("desktop").announce())

        assertTrue(phone.messenger.allContacts.value.isEmpty())
        assertTrue(phone.messages().isEmpty())
        assertNull(phone.messenger.addContact("RDX:" + "0".repeat(64), "nobody"))
    }

    @Test
    fun `fingerprint comes from the bundle, not from its tag`() {
        val phone = Phone()
        val mallory = Desktop("mallory")
        val victim = Desktop("victim")

        phone.messenger.onBundle(mallory.announce(rdxTag = victim.fingerprint))

        assertEquals(listOf(mallory.fingerprint), phone.messenger.discoveredFingerprints.value)
    }

    @Test
    fun `forged and unusable announcements are ignored`() {
        val phone = Phone()
        val desktop = Desktop("desktop")
        val genuine = desktop.announce()

        phone.messenger.onBundle(genuine.copy(createdAt = genuine.createdAt + 1))
        phone.messenger.onBundle(desktop.announce(content = "bm9uc2Vuc2U="))
        phone.messenger.onBundle(desktop.announce(content = "not base64!"))
        phone.messenger.onBundle(phone.bundle())

        assertTrue(phone.messenger.discoveredFingerprints.value.isEmpty())
    }

    @Test
    fun `withdrawn bundle disappears`() {
        val phone = Phone()
        val desktop = Desktop("desktop")
        val announcement = desktop.announce()
        phone.messenger.onBundle(announcement)
        Thread.sleep(1_100)

        phone.messenger.onBundle(desktop.announce(content = ""))
        phone.messenger.onBundle(announcement)

        assertTrue(phone.messenger.discoveredFingerprints.value.isEmpty())
    }

    @Test
    fun `bundle republished by someone else leads to its real owner`() {
        val phone = Phone()
        val desktop = Desktop("desktop")
        val mallory = Desktop("mallory")
        val stolen = mallory.announce(content = desktop.announce().content)
        phone.messenger.onBundle(stolen)

        val contact = phone.messenger.addContact(desktop.fingerprint, "Desk")!!

        assertNotNull(contact.lotlPubkey)
        assertFalse(contact.hasSession)
        val owner = desktop.lotl.nostrPublicKey(RadixProtocol.NOSTR_CONFIG)
        assertEquals(owner, contact.lotlPubkey)
        assertEquals(listOf(owner), phone.watchedAuthors)

        phone.write(contact, "hello")
        assertTrue(phone.messages().isEmpty())
        phone.messenger.onBundle(desktop.announce())
        assertEquals("hello", String(desktop.read(phone.messages().single()).plaintext))
    }

    @Test
    fun `fingerprint can be typed in several ways`() {
        val hex = "0123456789abcdef".repeat(4)

        listOf("RDX:$hex", " rdx:$hex\n", hex, hex.uppercase()).forEach {
            assertEquals("RDX:$hex", RadixProtocol.parseFingerprint(it))
        }
        listOf("", "RDX:", hex.drop(1), "RDX:${hex}0", "g".repeat(64)).forEach {
            assertNull(RadixProtocol.parseFingerprint(it))
        }
    }
}
