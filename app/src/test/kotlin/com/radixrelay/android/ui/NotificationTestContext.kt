package com.radixrelay.android.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import com.radixrelay.android.R

/** Supplies the texts of notifications, because unit tests run without the resources of the app */
@Suppress("DEPRECATION")
class NotificationTestContext(base: Context) : ContextWrapper(base) {
    private val resources = object : Resources(base.assets, base.resources.displayMetrics, base.resources.configuration) {
        override fun getText(id: Int): CharSequence =
            if (id == R.string.notification_new_message) "New message" else "text"

        override fun getQuantityText(id: Int, quantity: Int): CharSequence = "text"
    }

    override fun getResources(): Resources = resources
}
