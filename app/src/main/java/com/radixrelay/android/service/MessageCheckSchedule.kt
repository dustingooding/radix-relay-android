package com.radixrelay.android.service

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.Operation
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

/** Decides whether Android runs a [MessageCheck] from time to time. The user can turn it off. */
object MessageCheckSchedule {
    const val WORK_NAME = "message_check"
    private const val PREFS_NAME = "radix_message_check_prefs"
    private const val KEY_ENABLED = "enabled"

    /** Android allows no shorter interval, and often waits longer */
    private const val INTERVAL_MINUTES = 15L

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
        if (enabled) start(context) else stop(context)
    }

    /** Call when the user has an identity and has finished onboarding */
    fun start(context: Context) {
        if (!isEnabled(context)) return
        val check = PeriodicWorkRequestBuilder<MessageCheckWorker>(INTERVAL_MINUTES, TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(context)
            .enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, check)
    }

    /** Also ends a check that is running. It stays stopped until [start] is called. */
    fun stop(context: Context): Operation = WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
