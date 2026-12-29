package com.radixrelay.android.nostr

import android.util.Log
import com.radixrelay.android.geohash.ChannelID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlin.random.Random

/**
 * Tells the people in the open location channel that we are there.
 *
 * Other channels get nothing, not even those around us, because that would reveal where we are to
 * people and relays that we have not chosen.
 */
class PresenceHeartbeat(
    private val openChannel: Flow<ChannelID>,
    private val announce: suspend (geohash: String) -> Unit
) {
    /** Runs until it is cancelled */
    suspend fun run() = openChannel.map(::geohashToAnnounce).distinctUntilChanged().collectLatest { geohash ->
        if (geohash == null) return@collectLatest
        // Random times make it harder to link the announcements of one person
        delay(Random.nextLong(FIRST_DELAY_MS.first, FIRST_DELAY_MS.last))
        while (true) {
            tryToAnnounce(geohash)
            delay(Random.nextLong(INTERVAL_MS.first, INTERVAL_MS.last))
        }
    }

    private fun geohashToAnnounce(channel: ChannelID): String? =
        (channel as? ChannelID.Location)?.channel
            ?.takeIf { it.level.precision <= MOST_PRECISE_LEVEL }
            ?.geohash

    private suspend fun tryToAnnounce(geohash: String) {
        try {
            announce(geohash)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Could not announce our presence: ${e.message}")
        }
    }

    private companion object {
        const val TAG = "PresenceHeartbeat"

        /** City. Smaller areas would reveal too much, see docs/GeohashPresenceSpec.md. */
        const val MOST_PRECISE_LEVEL = 5
        val FIRST_DELAY_MS = 1_000L..10_000L
        val INTERVAL_MS = 40_000L..80_000L
    }
}
