package com.radixrelay.android.mesh

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothManager
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.util.concurrent.CyclicBarrier
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class BluetoothServerStartTest {
    private val application = RuntimeEnvironment.getApplication()
    private val adapter =
        (application.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private lateinit var server: BluetoothGattServerManager

    @Before
    fun createServer() {
        shadowOf(application).grantPermissions(
            Manifest.permission.BLUETOOTH, Manifest.permission.BLUETOOTH_ADMIN,
            Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION
        )
        shadowOf(adapter).setIsMultipleAdvertisementSupported(true)
        shadowOf(adapter).setEnabled(true)
        val powerManager = PowerManager(application)
        server = BluetoothGattServerManager(
            application, scope, BluetoothConnectionTracker(scope, powerManager),
            BluetoothPermissionManager(application), powerManager, null, "0123456789abcdef"
        )
    }

    @After
    fun stopServer() = scope.cancel()

    private fun serversSetUp() =
        ShadowLog.getLogsForTag("BluetoothGattServerManager").count { it.msg == "GATT server setup complete" }

    private fun runningAdvertisements() =
        shadowOf(adapter.bluetoothLeAdvertiser).advertisementRequestCount

    private fun waitForAdvertising() = Thread.sleep(1000)

    @Test
    fun `starts at the same time start one server`() {
        val callers = 8
        val together = CyclicBarrier(callers)

        List(callers) { thread { together.await(); server.start() } }.forEach(Thread::join)
        waitForAdvertising()

        assertEquals(1, serversSetUp())
        assertEquals(1, runningAdvertisements())
    }

    @Test
    fun `a power mode change during the start leaves one advertisement`() {
        server.start()
        server.restartAdvertising()
        waitForAdvertising()

        assertEquals(1, runningAdvertisements())
    }

    @Test
    fun `a server stopped during its start does not advertise`() {
        server.start()
        server.stop()
        waitForAdvertising()

        assertEquals(0, runningAdvertisements())
    }
}
