package com.radixrelay.android.ui

import android.content.Context

/** Whether notifications show who wrote and what they wrote. Off unless the user turns it on. */
object NotificationDetailsPreference {
    private const val PREFS_NAME = "radix_notification_prefs"
    private const val KEY_SHOW_DETAILS = "show_details"

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_SHOW_DETAILS, false)

    fun setEnabled(context: Context, enabled: Boolean) =
        prefs(context).edit().putBoolean(KEY_SHOW_DETAILS, enabled).apply()

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
