package com.radixrelay.android.onboarding

/** The page that asks the user to switch on Bluetooth or location, or null if none is needed */
fun meshPageFor(
    isMeshDeclined: Boolean,
    bluetooth: BluetoothStatus,
    location: LocationStatus
): OnboardingState? = when {
    isMeshDeclined -> null
    bluetooth != BluetoothStatus.ENABLED -> OnboardingState.BLUETOOTH_CHECK
    location != LocationStatus.ENABLED -> OnboardingState.LOCATION_CHECK
    else -> null
}
