package com.radixrelay.android.mesh

import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter

/** Reports when Bluetooth is switched off or on while the mesh runs */
class BluetoothStateListener(
    private val context: Context,
    private val onSwitchedOff: () -> Unit,
    private val onSwitchedOn: () -> Unit
) {
    private var isListening = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                BluetoothAdapter.STATE_OFF -> onSwitchedOff()
                BluetoothAdapter.STATE_ON -> onSwitchedOn()
            }
        }
    }

    @Synchronized
    fun start() {
        if (isListening) return
        context.registerReceiver(receiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
        isListening = true
    }

    @Synchronized
    fun stop() {
        if (!isListening) return
        context.unregisterReceiver(receiver)
        isListening = false
    }
}
