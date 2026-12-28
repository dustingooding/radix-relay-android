package com.radixrelay.android.mesh

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class BluetoothReturnsTest {
    private val application = RuntimeEnvironment.getApplication()
    private val adapter =
        (application.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    private lateinit var connections: BluetoothConnectionManager

    @Before
    fun startMesh() {
        shadowOf(application).grantPermissions(
            Manifest.permission.BLUETOOTH, Manifest.permission.BLUETOOTH_ADMIN,
            Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION
        )
        shadowOf(adapter).setIsMultipleAdvertisementSupported(true)
        shadowOf(adapter).setEnabled(true)
        connections = BluetoothConnectionManager(application, "0123456789abcdef")
        assertTrue(connections.startServices())
        assertTrue("advertising", eventually { advertisingStarts() > 0 })
    }

    @After
    fun stopMesh() = connections.stopServices()

    private fun advertisingStarts() = shadowOf(adapter.bluetoothLeAdvertiser).advertisementRequestCount

    private fun eventually(condition: () -> Boolean): Boolean {
        repeat(50) {
            if (condition()) return true
            Thread.sleep(100)
        }
        return false
    }

    private fun switchBluetooth(on: Boolean) {
        shadowOf(adapter).setEnabled(on)
        val state = if (on) BluetoothAdapter.STATE_ON else BluetoothAdapter.STATE_OFF
        application.sendBroadcast(
            Intent(BluetoothAdapter.ACTION_STATE_CHANGED).putExtra(BluetoothAdapter.EXTRA_STATE, state)
        )
        shadowOf(android.os.Looper.getMainLooper()).idle()
        Thread.sleep(500)
    }

    @Test
    fun `advertising starts again when Bluetooth comes back`() {
        switchBluetooth(on = false)
        val before = advertisingStarts()

        switchBluetooth(on = true)

        assertTrue(eventually { advertisingStarts() > before })
    }

    @Test
    fun `a stopped mesh stays stopped when Bluetooth comes back`() {
        connections.stopServices()
        switchBluetooth(on = false)
        val before = advertisingStarts()

        switchBluetooth(on = true)

        assertEquals(before, advertisingStarts())
    }
}
