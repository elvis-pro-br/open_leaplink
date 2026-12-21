package com.leaplink.app.transport.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import com.leaplink.app.diagnostics.DiagnosticLog
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Pede à central que conecte o Bluetooth (viva-voz, HEADSET_CLIENT) de um celular já
 * pareado. Um celular pareado mas fora do Bluetooth do carro costuma estar assim só
 * porque outro aparelho ocupou a central; o toque nele na lista de conexões recentes
 * pede a conexão em vez de deixá-lo indisponível. É o mesmo `connect` que o CarPlay
 * usa para devolver o viva-voz ao iPhone ([com.leaplink.app.transport.usb.carplay.CarPlayCarBluetooth]).
 */
object CarBluetoothConnect {
    private const val HEADSET_CLIENT = 16
    private const val PROXY_TIMEOUT_MS = 3_000L

    /** `true` se o Android aceitou o pedido (a conexão em si chega depois). */
    @SuppressLint("MissingPermission")
    suspend fun request(context: Context, address: String): Boolean {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            DiagnosticLog.i("connection", "bluetooth connect request skipped: radio off")
            return false
        }
        val device = runCatching { adapter.getRemoteDevice(address) }.getOrNull() ?: return false
        if (device.bondState != BluetoothDevice.BOND_BONDED) return false
        val proxy = withTimeoutOrNull(PROXY_TIMEOUT_MS) {
            suspendCancellableCoroutine<BluetoothProfile?> { continuation ->
                val asked = runCatching {
                    adapter.getProfileProxy(context.applicationContext, object : BluetoothProfile.ServiceListener {
                        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                            if (continuation.isActive) continuation.resume(proxy)
                            else runCatching { adapter.closeProfileProxy(profile, proxy) }
                        }
                        override fun onServiceDisconnected(profile: Int) = Unit
                    }, HEADSET_CLIENT)
                }.getOrDefault(false)
                if (!asked && continuation.isActive) continuation.resume(null)
            }
        }
        if (proxy == null) {
            DiagnosticLog.i("connection", "bluetooth connect request: HEADSET_CLIENT unavailable")
            return false
        }
        val accepted = runCatching {
            proxy.javaClass.getMethod("connect", BluetoothDevice::class.java).invoke(proxy, device) as? Boolean
        }.onFailure {
            DiagnosticLog.i("connection", "bluetooth connect request refused: ${(it.cause ?: it).javaClass.simpleName}")
        }.getOrNull() == true
        runCatching { adapter.closeProfileProxy(HEADSET_CLIENT, proxy) }
        DiagnosticLog.i("connection", "bluetooth connect request accepted=$accepted")
        return accepted
    }
}
