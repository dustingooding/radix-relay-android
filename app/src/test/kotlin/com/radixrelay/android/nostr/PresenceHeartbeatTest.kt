package com.radixrelay.android.nostr

import com.radixrelay.android.geohash.ChannelID
import com.radixrelay.android.geohash.GeohashChannel
import com.radixrelay.android.geohash.GeohashChannelLevel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class PresenceHeartbeatTest {
    private val openChannel = MutableStateFlow<ChannelID>(ChannelID.Mesh)
    private val announced = mutableListOf<String>()

    private fun TestScope.startHeartbeat(announce: suspend (String) -> Unit = { announced += it }) {
        backgroundScope.launch { PresenceHeartbeat(openChannel, announce).run() }
    }

    private fun open(level: GeohashChannelLevel, geohash: String) {
        openChannel.value = ChannelID.Location(GeohashChannel(level, geohash))
    }

    @Test
    fun `nothing is announced while no location channel is open`() = runTest {
        startHeartbeat()

        advanceTimeBy(TEN_MINUTES)

        assertTrue(announced.isEmpty())
    }

    @Test
    fun `presence is announced about once a minute, only in the open channel`() = runTest {
        startHeartbeat()
        open(GeohashChannelLevel.CITY, "u33db")

        advanceTimeBy(TEN_MINUTES)

        assertEquals(setOf("u33db"), announced.toSet())
        assertTrue("${announced.size} times", announced.size in 7..15)
    }

    @Test
    fun `first announcement comes soon after opening a channel`() = runTest {
        startHeartbeat()
        open(GeohashChannelLevel.CITY, "u33db")

        advanceTimeBy(11_000)

        assertEquals(listOf("u33db"), announced)
    }

    @Test
    fun `opening another channel ends the announcements in the last one`() = runTest {
        startHeartbeat()
        open(GeohashChannelLevel.CITY, "u33db")
        advanceTimeBy(TEN_MINUTES)
        announced.clear()

        open(GeohashChannelLevel.REGION, "9q")
        advanceTimeBy(TEN_MINUTES)
        assertEquals(setOf("9q"), announced.toSet())
        announced.clear()

        openChannel.value = ChannelID.Mesh
        advanceTimeBy(TEN_MINUTES)
        assertTrue(announced.isEmpty())
    }

    @Test
    fun `channels that would reveal the neighborhood stay silent`() = runTest {
        startHeartbeat()
        listOf(
            GeohashChannelLevel.NEIGHBORHOOD to "u33dbf",
            GeohashChannelLevel.BLOCK to "u33dbfc",
            GeohashChannelLevel.BUILDING to "u33dbfcp"
        ).forEach { (level, geohash) ->
            open(level, geohash)
            advanceTimeBy(TEN_MINUTES)
        }

        assertTrue(announced.isEmpty())
    }

    @Test
    fun `failed announcement does not end the heartbeat`() = runTest {
        var attempts = 0
        startHeartbeat { attempts++; throw IOException("no relay") }
        open(GeohashChannelLevel.CITY, "u33db")

        advanceTimeBy(TEN_MINUTES)

        assertTrue(attempts > 1)
    }

    private companion object {
        const val TEN_MINUTES = 10 * 60 * 1000L
    }
}
