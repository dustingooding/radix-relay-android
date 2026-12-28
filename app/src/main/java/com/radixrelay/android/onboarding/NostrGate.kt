package com.radixrelay.android.onboarding

import android.content.Context

/** Keeps Nostr from connecting and publishing until the user has finished onboarding once */
class NostrGate(context: Context, private val startNostr: () -> Unit) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private var isOpen = false

    /** Call when the app starts */
    fun openIfOnboarded() {
        if (prefs.getBoolean(KEY_ONBOARDED, false)) open()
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

    private companion object {
        const val PREFS_NAME = "nostr_gate"
        const val KEY_ONBOARDED = "onboarding_finished"
    }
}
