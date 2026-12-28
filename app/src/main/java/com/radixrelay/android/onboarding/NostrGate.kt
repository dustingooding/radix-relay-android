package com.radixrelay.android.onboarding

import android.content.Context

/** Keeps Nostr from connecting and publishing until the user has finished onboarding once */
class NostrGate(private val context: Context, private val startNostr: () -> Unit) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private var isOpen = false

    /** Call when the app starts */
    fun openIfOnboarded() {
        if (isOnboarded(context)) open()
    }

    fun onOnboardingFinished() {
        prefs.edit().putBoolean(KEY_ONBOARDED, true).apply()
        open()
    }

    /** Starts Nostr again after a panic wipe, if it was running */
    fun restart() {
        if (isOpen) startNostr()
    }

    private fun open() {
        if (isOpen) return
        isOpen = true
        startNostr()
    }

    companion object {
        private const val PREFS_NAME = "nostr_gate"
        private const val KEY_ONBOARDED = "onboarding_finished"

        fun isOnboarded(context: Context): Boolean =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_ONBOARDED, false)
    }
}
