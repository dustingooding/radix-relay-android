package com.radixrelay.android.service

import android.Manifest
import android.app.Application
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Android stops an app that starts this service and then cannot show it as a foreground service. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class MeshForegroundServiceStartTest {
    private val application = RuntimeEnvironment.getApplication()

    @Before
    fun allowNotificationsOnly() {
        MeshServicePreferences.init(application)
        shadowOf(application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun allowBluetooth() = shadowOf(application).grantPermissions(
        Manifest.permission.BLUETOOTH_ADVERTISE,
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.ACCESS_COARSE_LOCATION,
        Manifest.permission.ACCESS_FINE_LOCATION
    )

    @Test
    fun `service does not start without Bluetooth permission`() {
        MeshForegroundService.start(application)
        MeshForegroundService.onNotificationPermissionGranted(application)

        assertNull(shadowOf(application).nextStartedService)
    }

    @Test
    fun `service starts with all permissions`() {
        allowBluetooth()

        MeshForegroundService.start(application)

        assertNotNull(shadowOf(application).nextStartedService)
    }

    @Test
    fun `service does not start when background use is switched off`() {
        allowBluetooth()
        MeshServicePreferences.setBackgroundEnabled(false)

        MeshForegroundService.start(application)

        assertNull(shadowOf(application).nextStartedService)
    }
}
