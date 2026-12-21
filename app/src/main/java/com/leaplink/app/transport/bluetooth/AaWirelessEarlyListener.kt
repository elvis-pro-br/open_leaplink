package com.leaplink.app.transport.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import com.leaplink.app.AppPermissions
import com.leaplink.app.diagnostics.OalLog
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Registro do Android Auto sem fio publicado antes da tentativa de conexão.
 *
 * O app Android Auto do celular só procura o registro (SDP) do carro quando o
 * Bluetooth do celular conecta ao carro. Mas é essa mesma conexão que dispara a
 * tentativa, e o registro só era publicado depois que o hotspot subia, 7 a 9 s
 * depois: o celular já tinha procurado e não achado (teste45, 19/10, 12 tentativas
 * sem nenhuma chamada do celular). Aqui o registro fica publicado enquanto o
 * anunciante de verdade ([AaWirelessBtServer]) está parado. Se o celular chamar,
 * a conexão fica guardada por até [HOLD_MS] e o anunciante a assume ao subir.
 */
@SuppressLint("MissingPermission")
object AaWirelessEarlyListener {
    private const val TAG = "AaWirelessEarly"
    /** Hotspot (7 a 9 s) mais a sessão: folga para o anunciante assumir a chamada. */
    const val HOLD_MS = 30_000L

    private val lock = Any()
    private var appContext: Context? = null
    private var server: BluetoothServerSocket? = null
    private var pending: BluetoothSocket? = null
    private var pendingAt = 0L
    private val expiry = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "AaWirelessEarly-Expiry").apply { isDaemon = true }
    }

    fun init(context: Context) {
        val app = context.applicationContext
        if (appContext != null) return
        appContext = app
        // O rádio volta com a ignição no seu próprio tempo: publica quando ligar.
        androidx.core.content.ContextCompat.registerReceiver(app, object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                if (intent?.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1) == BluetoothAdapter.STATE_ON) start("bluetooth-on")
                if (intent?.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1) == BluetoothAdapter.STATE_OFF) stopListening("bluetooth-off")
            }
        }, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    fun start(reason: String) {
        val ctx = appContext ?: return
        if (!AppPermissions.bluetoothConnectGranted(ctx)) return
        @Suppress("DEPRECATION")
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return
        if (!adapter.isEnabled) return
        val socket = synchronized(lock) {
            if (server != null || AaWirelessBtControl.isAdvertiserLive()) return
            runCatching {
                adapter.listenUsingRfcommWithServiceRecord(AaWirelessBtServer.SDP_NAME, AaWirelessBtServer.AA_UUID)
            }.getOrElse {
                OalLog.w(TAG, "registro antecipado falhou reason=$reason: ${it.message}")
                return
            }.also { server = it }
        }
        OalLog.i(TAG, "registro antecipado publicado reason=$reason")
        Thread({ acceptLoop(socket) }, "AaWirelessEarly-Accept").apply { isDaemon = true }.start()
    }

    private fun acceptLoop(socket: BluetoothServerSocket) {
        while (true) {
            val client = try {
                socket.accept()
            } catch (_: Exception) {
                break
            } ?: break
            val remote = runCatching { client.remoteDevice?.address }.getOrNull() ?: "?"
            val replaced = synchronized(lock) {
                val old = pending
                pending = client
                pendingAt = SystemClock.elapsedRealtime()
                old
            }
            replaced?.let { runCatching { it.close() } }
            OalLog.i(TAG, "o celular chamou o registro antecipado ($remote); guardando até o anunciante subir")
            expiry.schedule({ expire(client) }, HOLD_MS, TimeUnit.MILLISECONDS)
        }
        synchronized(lock) { if (server === socket) server = null }
    }

    private fun expire(client: BluetoothSocket) {
        val expired = synchronized(lock) {
            if (pending !== client) return
            pending = null
            true
        }
        if (expired) {
            runCatching { client.close() }
            OalLog.i(TAG, "chamada antecipada descartada: o anunciante não subiu em ${HOLD_MS / 1000} s")
        }
    }

    /** Sai do ar para o anunciante de verdade publicar o mesmo UUID. */
    fun stopListening(reason: String) {
        val socket = synchronized(lock) { server.also { server = null } } ?: return
        runCatching { socket.close() }
        OalLog.i(TAG, "registro antecipado retirado reason=$reason")
    }

    /** A chamada guardada, se ainda estiver no prazo. */
    fun takePending(): BluetoothSocket? {
        val (client, ageMs) = synchronized(lock) {
            val c = pending ?: return null
            pending = null
            c to SystemClock.elapsedRealtime() - pendingAt
        }
        if (ageMs > HOLD_MS) {
            runCatching { client.close() }
            return null
        }
        OalLog.i(TAG, "anunciante assumiu a chamada antecipada (${ageMs} ms de espera)")
        return client
    }
}
