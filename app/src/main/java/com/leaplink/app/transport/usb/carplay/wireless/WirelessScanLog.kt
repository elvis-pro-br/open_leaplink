package com.leaplink.app.transport.usb.carplay.wireless

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pManager
import android.os.SystemClock

/**
 * Enquanto a sessão sem fio existe, cada busca de redes Wi-Fi vai para o log.
 *
 * No teste32 (carro, 16/10) a central buscou redes a cada 10 s, o tempo todo, e as
 * pausas de chegada da música terminavam junto com essas buscas. As linhas
 * "Wi-Fi scan" daqui se comparam com as pausas do "Receive: audio type=102".
 *
 * A trava de Wi-Fi de baixa latência do teste32 saiu: não impediu as buscas, e o
 * teste32 teve mais pausas longas que o teste31. Sem ela dá para separar o efeito
 * da trava do efeito da rede de cada viagem.
 */
internal class WirelessScanLog(
    context: Context,
    private val onDiagnostic: (String) -> Unit,
) : AutoCloseable {
    private val appContext = context.applicationContext
    private val startedMs = SystemClock.elapsedRealtime()
    private var scans = 0
    private var lastScanMs = 0L
    @Volatile private var closed = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (closed || intent == null) return
            val now = SystemClock.elapsedRealtime()
            when (intent.action) {
                WifiManager.SCAN_RESULTS_AVAILABLE_ACTION -> {
                    scans++
                    val sinceLast = if (lastScanMs == 0L) -1 else now - lastScanMs
                    lastScanMs = now
                    onDiagnostic("Wi-Fi scan done n=$scans " +
                        "updated=${intent.getBooleanExtra(WifiManager.EXTRA_RESULTS_UPDATED, false)} " +
                        "sinceLastMs=$sinceLast sessionMs=${now - startedMs}")
                }
                WifiP2pManager.WIFI_P2P_DISCOVERY_CHANGED_ACTION -> {
                    val state = intent.getIntExtra(WifiP2pManager.EXTRA_DISCOVERY_STATE, -1)
                    onDiagnostic("Wi-Fi P2P discovery " +
                        "${if (state == WifiP2pManager.WIFI_P2P_DISCOVERY_STARTED) "started" else "stopped"} " +
                        "sessionMs=${now - startedMs}")
                }
            }
        }
    }

    private val registered = runCatching {
        appContext.registerReceiver(receiver, IntentFilter().apply {
            addAction(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_DISCOVERY_CHANGED_ACTION)
        })
        true
    }.onFailure { onDiagnostic("Wi-Fi scan log falhou: ${it.javaClass.simpleName} ${it.message}") }.getOrDefault(false)

    init {
        onDiagnostic("Wi-Fi scan log started=$registered lock=none")
    }

    override fun close() {
        if (closed) return
        closed = true
        if (registered) runCatching { appContext.unregisterReceiver(receiver) }
        onDiagnostic("Wi-Fi scan log stopped scans=$scans sessionMs=${SystemClock.elapsedRealtime() - startedMs}")
    }
}
