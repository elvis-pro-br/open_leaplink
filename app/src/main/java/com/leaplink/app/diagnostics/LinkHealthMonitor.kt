package com.leaplink.app.diagnostics

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.os.Debug
import com.leaplink.app.ui.projection.WifiScanWarning
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Saúde da conexão de projeção, por cabo e sem fio (28/10/2026).
 *
 * Uma amostra por segundo alimenta a [LinkLossWindow] (a conta do painel do motorista) e o
 * [WifiScanWarning] do balão do Wi-Fi da central. A cada [REPORT_SECONDS], com projeção em
 * curso, uma linha `link health` no log junta o que até aqui só se cruzava à mão:
 *
 * - perda (vídeo, música) e cortes da música na janela;
 * - coletas de lixo da ART no intervalo (`art.gc.*`: quantas, quanto tempo, quantas bloqueantes);
 * - no cabo, a entrada do NCM ([ncmInFrame]): maior intervalo entre quadros com tráfego e a
 *   maior escrita no túnel — travada nossa aparece aqui, travada do iPhone não;
 * - sem fio: Wi-Fi da central ligado e buscas de rede no intervalo.
 *
 * Nada aqui mede por conta própria o que outro já mede: lê [LiveQuality], as estatísticas do
 * decoder e os contadores da ART.
 */
object LinkHealthMonitor {
    private const val REPORT_SECONDS = 5
    /** Intervalo entre quadros do NCM acima disto é ociosidade, não travada. */
    private const val NCM_IDLE_GAP_NANOS = 2_000_000_000L

    private val started = AtomicBoolean(false)
    private val warning = WifiScanWarning()
    private val loss = LinkLossWindow()
    private val _wifiBalloon = MutableStateFlow(false)
    /** O balão do Wi-Fi da central deve estar à mostra. */
    val wifiBalloon: StateFlow<Boolean> = _wifiBalloon.asStateFlow()

    private val wifiScans = AtomicInteger()
    private val ncmLastFrameNanos = AtomicLong()
    private val ncmMaxGapNanos = AtomicLong()
    private val ncmMaxWriteNanos = AtomicLong()
    private val ncmFrames = AtomicLong()

    private var seconds = 0
    private var lastReceived = 0L
    private var lastGc = GcCounters.read()
    private var lastRebuffers = 0L

    fun start(context: Context) {
        if (!started.compareAndSet(false, true)) return
        val app = context.applicationContext
        val wifi = app.getSystemService(WifiManager::class.java)
        runCatching {
            app.registerReceiver(object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) { wifiScans.incrementAndGet() }
            }, IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION))
        }
        Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "link-health").apply { isDaemon = true } }
            .scheduleWithFixedDelay({ runCatching { tick(wifi) } }, 1, 1, TimeUnit.SECONDS)
    }

    /** Toque no balão. */
    fun dismissWifiBalloon() {
        synchronized(this) { warning.dismiss(System.currentTimeMillis()) }
        _wifiBalloon.value = false
    }

    /** Thread de entrada do NCM: um quadro entregue ao túnel, e quanto a escrita levou. */
    fun ncmInFrame(nowNanos: Long, writeNanos: Long) {
        ncmFrames.incrementAndGet()
        val last = ncmLastFrameNanos.getAndSet(nowNanos)
        if (last != 0L) {
            val gap = nowNanos - last
            if (gap < NCM_IDLE_GAP_NANOS) ncmMaxGapNanos.accumulateAndGet(gap) { a, b -> maxOf(a, b) }
        }
        ncmMaxWriteNanos.accumulateAndGet(writeNanos) { a, b -> maxOf(a, b) }
    }

    @Synchronized
    private fun tick(wifi: WifiManager?) {
        val stats = com.leaplink.app.session.SessionManager.instanceOrNull()?.videoStats?.value
        val received = stats?.framesReceived ?: 0L
        // Hotspot do LeapLink no ar = projeção sem fio (o único caminho sem fio desde a 0.4.1e).
        val wireless = LiveQuality.hotspot != null
        val now = System.currentTimeMillis()
        val musicLive = now - LiveQuality.mediaAtMs < 3_000
        val projecting = received > lastReceived || musicLive
        lastReceived = received
        if (!projecting && !wireless) {
            loss.clear()
            seconds = 0
        } else {
            loss.add(received, stats?.framesDropped ?: 0L)
        }
        val wifiOn = runCatching { wifi?.isWifiEnabled }.getOrNull() == true
        val show = warning.update(now, wireless, wifiOn && wireless, loss.full, loss.lossPct())
        if (show && !_wifiBalloon.value) {
            DiagnosticLog.w("connection", "Balão Wi-Fi da central: perda %.1f%% (vídeo %.1f%%, música %.1f%%) em 10 s com o Wi-Fi ligado"
                .format(java.util.Locale.ROOT, loss.lossPct(), loss.videoDropPct(), loss.audioDropPct()))
        } else if (!show && _wifiBalloon.value) {
            DiagnosticLog.i("connection", "Balão Wi-Fi da central some: ${warning.lastHideReason}")
        }
        _wifiBalloon.value = show
        if (!projecting) return
        if (++seconds % REPORT_SECONDS == 0) report(wireless, wifiOn)
    }

    private fun report(wireless: Boolean, wifiOn: Boolean) {
        val gc = GcCounters.read()
        val d = gc - lastGc
        lastGc = gc
        val rebuffers = LiveQuality.mediaRebuffers
        val cuts = rebuffers - lastRebuffers
        lastRebuffers = rebuffers
        val line = buildString {
            append("link health transport=").append(if (wireless) "wifi" else "usb")
            append(" loss=%.1f%% video=%.1f%% music=%.1f%%".format(java.util.Locale.ROOT,
                loss.lossPct(), loss.videoDropPct(), loss.audioDropPct()))
            append(" musicLevelMs=").append(LiveQuality.mediaLevelMs).append(" cuts=+").append(cuts)
            append(" gc=+").append(d.count).append('/').append(d.timeMs).append("ms")
            append(" blockingGc=+").append(d.blockingCount).append('/').append(d.blockingTimeMs).append("ms")
            if (wireless) {
                append(" wifiOn=").append(wifiOn).append(" wifiScans=+").append(wifiScans.getAndSet(0))
            } else {
                wifiScans.set(0)
                append(" ncmFrames=+").append(ncmFrames.getAndSet(0))
                append(" ncmMaxGapMs=").append(ncmMaxGapNanos.getAndSet(0) / 1_000_000)
                append(" ncmMaxTunWriteMs=").append(ncmMaxWriteNanos.getAndSet(0) / 1_000_000)
            }
        }
        DiagnosticLog.i("link", line)
    }

    /** Contadores acumulados da ART (`Debug.getRuntimeStat`); `0` quando a central não os expõe. */
    private data class GcCounters(val count: Long, val timeMs: Long, val blockingCount: Long, val blockingTimeMs: Long) {
        operator fun minus(o: GcCounters) =
            GcCounters(count - o.count, timeMs - o.timeMs, blockingCount - o.blockingCount, blockingTimeMs - o.blockingTimeMs)

        companion object {
            private fun stat(name: String) = runCatching { Debug.getRuntimeStat(name)?.toLong() }.getOrNull() ?: 0L
            fun read() = GcCounters(stat("art.gc.gc-count"), stat("art.gc.gc-time"),
                stat("art.gc.blocking-gc-count"), stat("art.gc.blocking-gc-time"))
        }
    }
}
