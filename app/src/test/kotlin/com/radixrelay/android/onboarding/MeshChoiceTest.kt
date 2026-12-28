package com.radixrelay.android.onboarding

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class MeshChoiceTest {
    private fun permissions() = PermissionManager(RuntimeEnvironment.getApplication())

    @Test
    fun `Bluetooth and location are asked for by default`() {
        assertFalse(permissions().areRequiredPermissionsGranted())
        assertFalse(permissions().getMissingPermissions().isEmpty())
    }

    @Test
    fun `nothing is required after the user continues without Bluetooth, even after a restart`() {
        permissions().isMeshDeclined = true

        assertTrue(permissions().areRequiredPermissionsGranted())
        assertTrue(permissions().getMissingPermissions().isEmpty())
        assertFalse(permissions().needsBackgroundLocationPermission())
        assertFalse(permissions().areMeshPermissionsGranted())
    }

    @Test
    fun `taking the choice back asks for Bluetooth again`() {
        permissions().isMeshDeclined = true
        permissions().isMeshDeclined = false

        assertFalse(permissions().areRequiredPermissionsGranted())
    }

    @Test
    fun `Bluetooth that is off shows its page before location`() {
        assertEquals(
            OnboardingState.BLUETOOTH_CHECK,
            meshPageFor(false, BluetoothStatus.DISABLED, LocationStatus.DISABLED)
        )
        assertEquals(
            OnboardingState.BLUETOOTH_CHECK,
            meshPageFor(false, BluetoothStatus.NOT_SUPPORTED, LocationStatus.ENABLED)
        )
        assertEquals(
            OnboardingState.LOCATION_CHECK,
            meshPageFor(false, BluetoothStatus.ENABLED, LocationStatus.DISABLED)
        )
    }

    @Test
    fun `no page is shown when both are on`() {
        assertNull(meshPageFor(false, BluetoothStatus.ENABLED, LocationStatus.ENABLED))
    }

    @Test
    fun `no page is shown after the user continues without Bluetooth`() {
        assertNull(meshPageFor(true, BluetoothStatus.DISABLED, LocationStatus.DISABLED))
        assertNull(meshPageFor(true, BluetoothStatus.NOT_SUPPORTED, LocationStatus.NOT_AVAILABLE))
    }
}
