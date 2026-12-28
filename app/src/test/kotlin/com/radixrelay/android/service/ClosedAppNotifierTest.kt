package com.radixrelay.android.service

import android.app.Application
import android.app.Notification
import android.content.Context
import androidx.core.app.NotificationManagerCompat
import com.radixrelay.android.lotl.LotlContact
import com.radixrelay.android.lotl.LotlReceipt
import com.radixrelay.android.model.NoisePayloadType
import com.radixrelay.android.nostr.NostrEmbeddedBitChat
import com.radixrelay.android.services.SeenMessageStore
import com.radixrelay.android.ui.NotificationDetailsPreference
import com.radixrelay.android.ui.NotificationManager
import com.radixrelay.android.ui.NotificationTestContext
import com.radixrelay.android.util.NotificationIntervalManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class ClosedAppNotifierTest {
    private val application = RuntimeEnvironment.getApplication()
    private val seen = SeenMessageStore({ null }, { })
    private val blocked = mutableSetOf<String>()
    private val recorded = mutableListOf<Triple<String, String, Long>>()
    private val lotlContacts = mutableMapOf<String, LotlContact>()

    private val notifier = ClosedAppNotifier(
        seenMessages = seen,
        notifications = NotificationManager(
            NotificationTestContext(application),
            NotificationManagerCompat.from(application),
            NotificationIntervalManager()
        ),
        isBlocked = blocked::contains,
        findLotlContact = lotlContacts::get,
        nicknameOf = { null },
        recordChat = { pubkey, name, sentAtMs -> recorded += Triple(pubkey, name, sentAtMs) }
    )

    private val shown: List<Notification>
        get() = shadowOf(
            application.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        ).allNotifications

    private fun lotlMessage(text: String) = LotlReceipt.Message(
        1, LotlContact(accountPubkey = null, lotlPubkey = ALICE), "fingerprint", text, 1
    )

    private fun packet(text: String, id: String = "message") =
        NostrEmbeddedBitChat.encodePMForNostrNoRecipient(text, id, "0123456789abcdef")!!

    @Test
    fun `lotl message causes one notification, even if it comes again`() {
        NotificationDetailsPreference.setEnabled(application, true)

        notifier.onLotlMessage(lotlMessage("hello"))
        notifier.onLotlMessage(lotlMessage("hello"))

        assertEquals("hello", shown.single().extras.getCharSequence(Notification.EXTRA_TEXT).toString())
    }

    @Test
    fun `NIP-17 message causes one notification, although every check receives it again`() {
        notifier.onNip17Message("event", ALICE, packet("hello"), 5)
        notifier.onNip17Message("copy", ALICE, packet("hello"), 5)

        assertEquals(1, shown.size)
        assertTrue(!seen.isNew("message"))
        assertEquals(listOf(Triple(ALICE, "anon", 5L)), recorded)
    }

    @Test
    fun `message that the app has shown before causes no notification`() {
        seen.markDelivered("message")

        notifier.onNip17Message("event", ALICE, packet("hello"), 5)

        assertTrue(shown.isEmpty())
    }

    @Test
    fun `nothing to read means no notification`() {
        notifier.onNip17Message("1", ALICE, "lotl1:{}", 5)
        notifier.onNip17Message("2", ALICE, packet("[FAVORITED]:npub1"), 5)
        val receipt = NostrEmbeddedBitChat.encodeAckForNostrNoRecipient(
            NoisePayloadType.READ_RECEIPT, "message", "0123456789abcdef"
        )!!
        notifier.onLotlMessage(lotlMessage(receipt))

        assertTrue(shown.isEmpty())
    }

    @Test
    fun `blocked people cause no notification`() {
        blocked += ALICE

        notifier.onLotlMessage(lotlMessage("hello"))
        notifier.onNip17Message("event", ALICE, packet("hello"), 5)

        assertTrue(shown.isEmpty())
        assertTrue(recorded.isEmpty())
    }

    @Test
    fun `NIP-17 message in the name of a lotl contact causes no notification`() {
        lotlContacts[ALICE] = LotlContact(lotlPubkey = "b".repeat(64), accountPubkey = ALICE, hasWritten = true)

        notifier.onNip17Message("event", ALICE, packet("hello"), 5)

        assertTrue(shown.isEmpty())
    }

    private companion object {
        val ALICE = "a".repeat(64)
    }
}
