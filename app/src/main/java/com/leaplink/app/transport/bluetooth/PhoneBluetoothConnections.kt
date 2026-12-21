// Sink/client profile selection follows DiPlay (GPL-3.0); see docs/PORTING-CARPLAY.md.
package com.leaplink.app.transport.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Looper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal object PhoneBluetoothConnections {
    /** Call on a worker: absent OEM services must never stall the UI. */
    @SuppressLint("MissingPermission")
    fun connectedAddresses(context: Context, adapter: BluetoothAdapter): Set<String> {
        check(Looper.myLooper() != Looper.getMainLooper())
        val result = java.util.Collections.synchronizedSet(mutableSetOf<String>())
        runCatching { adapter.bondedDevices }.getOrDefault(emptySet()).forEach { device ->
            if (runCatching { device.javaClass.getMethod("isConnected").invoke(device) == true }.getOrDefault(false))
                result.add(device.address)
        }
        for (profile in intArrayOf(BluetoothProfile.A2DP, BluetoothProfile.HEADSET, 11, 16)) {
            if (runCatching { adapter.getProfileConnectionState(profile) }.getOrNull() != BluetoothProfile.STATE_CONNECTED) continue
            val done = CountDownLatch(1)
            val expired = AtomicBoolean(false)
            val listener = object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(id: Int, proxy: BluetoothProfile) {
                    try {
                        if (!expired.get()) runCatching { proxy.connectedDevices }.getOrDefault(emptyList())
                            .forEach { result.add(it.address) }
                    } finally { runCatching { adapter.closeProfileProxy(id, proxy) }; done.countDown() }
                }
                override fun onServiceDisconnected(id: Int) { done.countDown() }
            }
            if (runCatching { adapter.getProfileProxy(context, listener, profile) }.getOrDefault(false)) {
                try { done.await(750, TimeUnit.MILLISECONDS) }
                finally { expired.set(true) }
            }
        }
        return synchronized(result) { result.toSet() }
    }
}
