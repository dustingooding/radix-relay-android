package com.radixrelay.android.ui

import android.app.Application
import android.app.Notification
import android.content.Context
import android.os.Bundle
import android.os.Parcel
import androidx.core.app.NotificationManagerCompat
import com.radixrelay.android.util.NotificationIntervalManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class NotificationContentTest {
    private val application = RuntimeEnvironment.getApplication()
    private val notifications = NotificationManager(
        NotificationTestContext(application), NotificationManagerCompat.from(application), NotificationIntervalManager()
    )

    private fun shown(): List<Notification> =
        shadowOf(application.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager)
            .allNotifications

    private fun Notification.title() = extras.getCharSequence(Notification.EXTRA_TITLE).toString()
    private fun Notification.text() = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()

    /** Everything that the system and other apps with access to notifications can read */
    private fun Notification.reveals(secret: String): Boolean {
        val everything = Bundle(extras).apply { remove("android.appInfo") }
        val parcel = Parcel.obtain()
        everything.writeToParcel(parcel, 0)
        val visible = String(parcel.marshall(), Charsets.UTF_16LE) +
            String(parcel.marshall().drop(2).toByteArray(), Charsets.UTF_16LE) +
            everything.keySet().joinToString { "${everything.get(it)}" } + tickerText
        parcel.recycle()
        return visible.contains(secret)
    }

    private fun assertRevealsNothing(notification: Notification) = SECRETS.forEach {
        assertFalse("reveals $it", notification.reveals(it))
        assertFalse("reveals $it on the lock screen", notification.publicVersion?.reveals(it) ?: false)
    }

    private fun showPrivateMessages() {
        notifications.showPrivateMessageNotification(ALICE_ID, "alice", "meet at nine")
        notifications.showPrivateMessageNotification(ALICE_ID, "alice", "📄 plans.pdf")
        notifications.showPrivateMessageNotification(BOB_ID, "bob", "all clear")
    }

    @Test
    fun `by default a private message says only New message`() {
        notifications.showPrivateMessageNotification(ALICE_ID, "alice", "meet at nine")

        val notification = shown().single()
        assertEquals("New message", notification.title())
        assertEquals(null, notification.text())
        assertRevealsNothing(notification)
    }

    @Test
    fun `by default the notifications for several people and their summary reveal nothing`() {
        showPrivateMessages()

        assertEquals(3, shown().size)
        assertTrue(shown().all { it.title() == "New message" })
        shown().forEach(::assertRevealsNothing)
    }

    @Test
    fun `by default mentions and verifications reveal no name and no text`() {
        notifications.setAppBackgroundState(true)
        notifications.showMeshMentionNotification("alice", "meet at nine", ALICE_ID)
        notifications.showMeshMentionNotification("bob", "all clear", BOB_ID)
        notifications.showGeohashNotification("u33d", "alice", "meet at nine", isMention = true)
        notifications.showGeohashNotification("u33d", "bob", "all clear")
        notifications.showVerificationNotification("Verified", "You verified alice", ALICE_ID)

        assertEquals(3, shown().size)
        shown().forEach(::assertRevealsNothing)
    }

    @Test
    fun `the setting brings back the sender and the text`() {
        NotificationDetailsPreference.setEnabled(application, true)

        notifications.showPrivateMessageNotification(ALICE_ID, "alice", "meet at nine")

        assertEquals("alice", shown().single().title())
        assertEquals("meet at nine", shown().single().text())
    }

    @Test
    fun `with the setting on, the lock screen version still says only New message`() {
        NotificationDetailsPreference.setEnabled(application, true)
        notifications.setAppBackgroundState(true)

        showPrivateMessages()
        notifications.showMeshMentionNotification("alice", "meet at nine", ALICE_ID)
        notifications.showGeohashNotification("u33d", "alice", "meet at nine", isMention = true)
        notifications.showGeohashNotification("u33e", "bob", "all clear")
        notifications.showVerificationNotification("Verified", "You verified alice", ALICE_ID)

        assertEquals(8, shown().size)
        shown().forEach {
            assertEquals(Notification.VISIBILITY_PRIVATE, it.visibility)
            assertEquals("New message", it.publicVersion.title())
            assertRevealsNothing(it.publicVersion)
        }
    }

    private companion object {
        const val ALICE_ID = "nostr_0123456789abcdef"
        const val BOB_ID = "nostr_fedcba9876543210"
        val SECRETS = listOf("alice", "bob", "nine", "plans", "clear", ALICE_ID, BOB_ID)
    }
}
