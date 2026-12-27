package com.radixrelay.android.net

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class OkHttpProviderTest {
    @Test
    fun `relay connections are checked with pings`() {
        assertEquals(60_000, OkHttpProvider.webSocketClient().pingIntervalMillis)
    }
}
