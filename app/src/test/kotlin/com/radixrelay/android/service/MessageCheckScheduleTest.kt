package com.radixrelay.android.service

import android.app.Application
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class MessageCheckScheduleTest {
    private val application = RuntimeEnvironment.getApplication()

    @Before
    fun initializeWorkManager() = WorkManagerTestInitHelper.initializeTestWorkManager(application)

    private fun scheduled(): List<WorkInfo> = WorkManager.getInstance(application)
        .getWorkInfosForUniqueWork(MessageCheckSchedule.WORK_NAME).get()
        .filterNot { it.state.isFinished }

    @Test
    fun `checks run every 15 minutes when there is a network`() {
        MessageCheckSchedule.start(application)

        val check = scheduled().single()
        assertEquals(TimeUnit.MINUTES.toMillis(15), check.periodicityInfo?.repeatIntervalMillis)
        assertEquals(NetworkType.CONNECTED, check.constraints.requiredNetworkType)
    }

    @Test
    fun `opening the app again keeps the schedule`() {
        MessageCheckSchedule.start(application)
        val first = scheduled().single().id

        MessageCheckSchedule.start(application)

        assertEquals(first, scheduled().single().id)
    }

    @Test
    fun `turning the setting off ends the checks, also after the next launch`() {
        MessageCheckSchedule.start(application)

        MessageCheckSchedule.setEnabled(application, false)
        MessageCheckSchedule.start(application)

        assertTrue(scheduled().isEmpty())
    }

    @Test
    fun `turning the setting on again starts the checks`() {
        MessageCheckSchedule.setEnabled(application, false)

        MessageCheckSchedule.setEnabled(application, true)

        assertEquals(1, scheduled().size)
    }

    @Test
    fun `panic wipe ends the checks until Nostr starts with the new identity`() {
        MessageCheckSchedule.start(application)

        MessageCheckSchedule.stop(application)
        assertTrue(scheduled().isEmpty())

        MessageCheckSchedule.start(application)
        assertEquals(1, scheduled().size)
    }
}
