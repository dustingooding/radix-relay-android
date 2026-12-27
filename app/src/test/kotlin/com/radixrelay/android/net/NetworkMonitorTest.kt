package com.radixrelay.android.net

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowNetwork

@RunWith(RobolectricTestRunner::class)
class NetworkMonitorTest {
    private val wifi = ShadowNetwork.newInstance(1)
    private val mobile = ShadowNetwork.newInstance(2)
    private var changes = 0

    @Test
    fun `network that the app started with is not a change`() {
        NetworkMonitor(wifi) { changes++ }.onAvailable(wifi)

        assertEquals(0, changes)
    }

    @Test
    fun `first network after an offline start is a change`() {
        NetworkMonitor(null) { changes++ }.onAvailable(wifi)

        assertEquals(1, changes)
    }

    @Test
    fun `switching networks and coming back online are changes`() {
        val monitor = NetworkMonitor(wifi) { changes++ }

        monitor.onAvailable(mobile)
        monitor.onLost(wifi)
        assertEquals(1, changes)

        monitor.onLost(mobile)
        assertEquals(1, changes)
        monitor.onAvailable(mobile)
        assertEquals(2, changes)
    }
}
