package com.radixrelay.android.net

import android.app.Application
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class ArtiTorManagerTest {
    private val application: Application = RuntimeEnvironment.getApplication()
    private var connectionResets = 0

    private fun TestScope.torManager() =
        ArtiTorManager(appScope = backgroundScope, resetConnections = { connectionResets++ })

    @Test
    fun `launch with Tor off leaves the connections alone`() = runTest {
        TorPreferenceManager.set(application, TorMode.OFF)

        torManager().init(application)
        advanceTimeBy(ONE_MINUTE_MS)

        assertEquals(0, connectionResets)
    }

    @Test
    fun `launch with Tor on leaves the connections alone while Tor starts`() = runTest {
        TorPreferenceManager.set(application, TorMode.ON)

        val tor = torManager()
        tor.init(application)
        runCurrent()

        assertNotNull(tor.currentSocksAddress())
        assertEquals(ArtiTorManager.TorState.STARTING, tor.statusFlow.value.state)
        assertEquals(0, connectionResets)
    }

    @Test
    fun `turning Tor off when it is off takes no time`() = runTest {
        torManager().applyMode(application, TorMode.OFF)

        assertEquals(0, currentTime)
        assertEquals(0, connectionResets)
    }

    @Test
    fun `connections are reset when Tor is turned on or off`() = runTest {
        val tor = torManager()

        tor.applyMode(application, TorMode.ON)
        assertNotNull(tor.currentSocksAddress())
        assertEquals(1, connectionResets)

        tor.applyMode(application, TorMode.OFF)
        assertNull(tor.currentSocksAddress())
        assertEquals(2, connectionResets)
    }

    private companion object {
        const val ONE_MINUTE_MS = 60_000L
    }
}
