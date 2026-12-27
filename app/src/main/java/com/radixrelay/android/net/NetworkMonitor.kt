package com.radixrelay.android.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network

/** Calls [onChange] when the device gets another network than the one it had before */
class NetworkMonitor(
    private var current: Network?,
    private val onChange: () -> Unit
) : ConnectivityManager.NetworkCallback() {

    override fun onAvailable(network: Network) {
        if (network == current) return
        current = network
        onChange()
    }

    override fun onLost(network: Network) {
        if (network == current) current = null
    }

    companion object {
        /** Watches the default network until the app stops */
        fun start(context: Context, onChange: () -> Unit) {
            val connectivity = context.getSystemService(ConnectivityManager::class.java)
            connectivity.registerDefaultNetworkCallback(NetworkMonitor(connectivity.activeNetwork, onChange))
        }
    }
}
