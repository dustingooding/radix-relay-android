package com.radixrelay.android.service

import android.app.Application
import android.content.Context
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.radixrelay.android.favorites.FavoritesPersistenceService
import com.radixrelay.android.lotl.LotlService
import com.radixrelay.android.lotl.nostrPubkeyHex
import com.radixrelay.android.net.ArtiTorManager
import com.radixrelay.android.net.TorMode
import com.radixrelay.android.net.TorPreferenceManager
import com.radixrelay.android.nostr.NostrIdentityBridge
import com.radixrelay.android.nostr.NostrProtocol
import com.radixrelay.android.onboarding.NostrGate
import com.radixrelay.android.services.PrivateChatList
import com.radixrelay.android.services.SeenMessageStore
import com.radixrelay.android.ui.DataManager
import com.radixrelay.android.ui.NotificationManager
import com.radixrelay.android.util.NotificationIntervalManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** What a [MessageCheck] needs from the app around it */
interface MessageCheckEnvironment {
    /** Whether the user allows checks and has an identity to receive messages for */
    fun isAllowed(): Boolean

    /** Whether messages arrive without a check, because the app is running and Android keeps it awake */
    fun isAppAwake(): Boolean

    /** Whether the app was opened in this process, so that it handles messages once it is awake */
    fun isAppReceiving(): Boolean

    /** Waits until connections use Tor if the user wants that. Returns false if they would not. */
    suspend fun awaitRequiredTor(): Boolean

    /** Renews the connections of the app */
    suspend fun wakeApp()

    /** Connects, receives, notifies, and disconnects */
    suspend fun receiveOnce()
}

/** Looks once for private messages from Nostr */
class MessageCheck(private val environment: MessageCheckEnvironment) {
    suspend fun run() = with(environment) {
        if (!isAllowed() || isAppAwake() || !awaitRequiredTor()) return
        if (isAppReceiving()) wakeApp() else receiveOnce()
    }
}

class MessageCheckWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    /** Never asks for a retry, because the next check comes soon enough */
    override suspend fun doWork(): Result {
        try {
            MessageCheck(AppMessageCheckEnvironment(applicationContext as Application)).run()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("MessageCheckWorker", "Could not check for messages: ${e.message}")
        }
        return Result.success()
    }
}

private class AppMessageCheckEnvironment(private val application: Application) : MessageCheckEnvironment {
    private val lotl by lazy { LotlService.getInstance(application) }

    override fun isAllowed() = MessageCheckSchedule.isEnabled(application) && NostrGate.isOnboarded(application)

    /** The permanent service alone is not enough: after a reboot it runs without a connection to Nostr */
    override fun isAppAwake(): Boolean {
        val isOnScreen = ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        return isOnScreen || (MeshForegroundService.isKeepingAppAwake && isAppReceiving())
    }

    override fun isAppReceiving() = lotl.isAppReceiving

    override suspend fun awaitRequiredTor(): Boolean {
        if (TorPreferenceManager.get(application) == TorMode.OFF) return true
        val tor = ArtiTorManager.getInstance()
        return withTimeoutOrNull(TOR_TIMEOUT_MS) { tor.statusFlow.first { tor.isProxyEnabled() } } != null
    }

    override suspend fun wakeApp() = lotl.catchUp()

    override suspend fun receiveOnce() {
        val identity = NostrIdentityBridge.getCurrentNostrIdentity(application) ?: return
        val notifier = createNotifier()
        lotl.receiveOnce(identity, notifier::onLotlMessage) { giftWrap ->
            NostrProtocol.decryptPrivateMessage(giftWrap, identity)?.let {
                val sentAtMs = minOf(it.sentAtSeconds * 1000L, System.currentTimeMillis())
                notifier.onNip17Message(giftWrap.id, it.senderPubkey, it.content, sentAtMs)
            }
        }
    }

    private fun createNotifier(): ClosedAppNotifier {
        val settings = DataManager(application).apply { loadGeohashBlockedUsers() }
        return ClosedAppNotifier(
            seenMessages = SeenMessageStore.getInstance(application),
            notifications = NotificationManager(
                application, NotificationManagerCompat.from(application), NotificationIntervalManager()
            ),
            isBlocked = settings::isGeohashUserBlocked,
            findLotlContact = lotl::findContact,
            nicknameOf = { pubkey ->
                FavoritesPersistenceService.shared.getOurFavorites()
                    .firstOrNull { it.nostrPubkeyHex() == pubkey }?.peerNickname
            },
            recordChat = { pubkey, name, sentAtMs ->
                PrivateChatList.getInstance(application).record(pubkey, name, geohash = null, sentAtMs)
            }
        )
    }

    private companion object {
        const val TOR_TIMEOUT_MS = 90_000L
    }
}
