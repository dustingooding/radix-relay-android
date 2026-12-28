package com.radixrelay.android.mesh

import android.app.Application
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class PowerManagerTest {
    private val scanned = CountDownLatch(1)
    private val powerManager = PowerManager(RuntimeEnvironment.getApplication()).apply {
        delegate = object : PowerManagerDelegate {
            override fun onPowerModeChanged(newMode: PowerManager.PowerMode) = Unit
            override fun onScanStateChanged(shouldScan: Boolean) = scanned.countDown()
        }
    }

    @After
    fun stop() = powerManager.stop()

    private fun openApp() =
        powerManager.onStateChanged(ProcessLifecycleOwner.get(), Lifecycle.Event.ON_START)

    @Test
    fun `scan timer does not run before Bluetooth is started`() {
        openApp()

        assertFalse(scanned.await(500, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `scan timer runs once Bluetooth is started`() {
        powerManager.start()

        assertTrue(scanned.await(5, TimeUnit.SECONDS))
    }
}
