package com.radixrelay.android.onboarding

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class NostrGateTest {
    private var starts = 0

    private fun launchApp() = NostrGate(RuntimeEnvironment.getApplication()) { starts++ }

    @Test
    fun `nothing starts before onboarding is finished`() {
        launchApp().openIfOnboarded()

        assertEquals(0, starts)
    }

    @Test
    fun `finishing onboarding starts Nostr once`() {
        val gate = launchApp()

        gate.onOnboardingFinished()
        gate.onOnboardingFinished()

        assertEquals(1, starts)
    }

    @Test
    fun `later launches start Nostr at once`() {
        launchApp().onOnboardingFinished()
        starts = 0

        val gate = launchApp()
        gate.openIfOnboarded()
        gate.onOnboardingFinished()

        assertEquals(1, starts)
    }

    @Test
    fun `restart does not bypass onboarding`() {
        val gate = launchApp()

        gate.restart()
        assertEquals(0, starts)

        gate.onOnboardingFinished()
        gate.restart()
        assertEquals(2, starts)
    }
}
