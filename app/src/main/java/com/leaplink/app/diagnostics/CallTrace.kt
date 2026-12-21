package com.leaplink.app.diagnostics

import android.app.ActivityManager
import android.bluetooth.BluetoothManager
import android.content.Context
import android.database.ContentObserver
import android.media.AudioManager
import android.os.Build
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import org.json.JSONObject
import java.io.File

/**
 * O que acontece em volta de uma ligação, para achar onde ela falha.
 *
 * No carro (16/10), quem ligava não ouvia o motorista. Depois da chamada, o
 * volante parou e a central ficou lenta. Quem segura o microfone, o modo de áudio
 * e o estado de telefone da Leapmotor não iam para o log. Agora vão:
 *
 * - **Telefone da central**: cada mudança de `C11_PHONE_STATE`, o estado que o
 *   volante consulta para ceder as teclas ao telefone da Leapmotor.
 * - **Áudio**: durante a chamada e por [AFTER_CALL_MS] depois dela, a cada
 *   [WATCH_MS], quando algo muda: modo de áudio, microfone mudo, viva-voz, SCO, quem
 *   grava (fonte e se foi silenciado), o que toca e o Bluetooth de telefone.
 * - **Saúde do app**: threads, memória, descritores, CPU e memória livre da
 *   central, a cada [HEALTH_MS], ou a cada [WATCH_MS] perto de uma chamada.
 * - **Mortes anteriores do app**: o motivo que o Android guardou, na abertura.
 *
 * As chamadas vêm do Android Auto, do CarPlay e do Carlinkit por [event].
 * Nada de número ou nome de quem liga.
 */
object CallTrace {
    private const val TAG = "CallTrace"
    private const val WATCH_MS = 2_000L
    private const val AFTER_CALL_MS = 120_000L
    private const val HEALTH_MS = 60_000L
    private const val PHONE_STATE_KEY = "C11_PHONE_STATE"

    /** Perfis Bluetooth ocultos do lado do carro: telefone (HFP) e música (A2DP, AVRCP). */
    private val BT_PROFILES = linkedMapOf("hfpClient" to 16, "a2dpSink" to 11, "avrcpController" to 12)

    private lateinit var app: Context
    private lateinit var handler: Handler
    private var installed = false
    private var watchUntil = 0L
    private var activeCalls = mutableSetOf<String>()
    private var lastAudio = ""
    private var lastPhoneState: String? = null
    private var lastCpuMs = 0L
    private var lastHealthAt = 0L

    @Synchronized fun install(context: Context) {
        if (installed) return
        installed = true
        app = context.applicationContext
        handler = Handler(HandlerThread("leaplink-call-trace", Process.THREAD_PRIORITY_BACKGROUND).apply { start() }.looper)
        handler.post {
            logExitReasons()
            phoneStateChanged("início")
            health("início")
        }
        runCatching {
            app.contentResolver.registerContentObserver(Settings.Global.getUriFor(PHONE_STATE_KEY), false,
                object : ContentObserver(handler) {
                    override fun onChange(selfChange: Boolean) = phoneStateChanged("mudou")
                })
        }.onFailure { OalLog.w(TAG, "telefone da central: sem observador (${it.javaClass.simpleName})") }
        handler.postDelayed(::tick, WATCH_MS)
    }

    /**
     * Um evento de chamada de [source] ("aa", "carplay", "carlinkit", "central").
     * [active] true abre a chamada, false fecha, null só registra.
     */
    fun event(source: String, what: String, active: Boolean? = null) {
        if (!installed) return
        handler.post {
            // "Sem chamada" de quem não estava em chamada (a projeção abrindo) não é evento.
            if (active == false && source !in activeCalls) return@post
            when (active) {
                true -> activeCalls += source
                false -> activeCalls -= source
                null -> Unit
            }
            watchUntil = SystemClock.elapsedRealtime() + AFTER_CALL_MS
            OalLog.i(TAG, "chamada $source: $what ativas=${activeCalls.joinToString(",").ifEmpty { "-" }}")
            audio("evento", force = true)
            health("evento")
        }
    }

    private fun tick() {
        val now = SystemClock.elapsedRealtime()
        val watching = activeCalls.isNotEmpty() || now < watchUntil
        if (watching) {
            audio("acompanhando")
            if (now - lastHealthAt >= WATCH_MS * 5) health("chamada")
        } else if (now - lastHealthAt >= HEALTH_MS) {
            health("periódico")
        }
        handler.postDelayed(::tick, WATCH_MS)
    }

    private fun phoneStateChanged(reason: String) {
        val raw = runCatching { Settings.Global.getString(app.contentResolver, PHONE_STATE_KEY) }.getOrNull()
        val data = runCatching { JSONObject(raw ?: "{}").optJSONObject("data") }.getOrNull()
        val state = data?.optString("state")
        // O JSON também traz nome e número de quem liga, e o tempo de chamada, que muda a
        // cada segundo: só estado, callState e as chaves, e só quando mudam.
        val callState = data?.opt("callState")?.toString()?.take(40)
        val keys = data?.keys()?.asSequence()?.toList()?.joinToString(",")
        val summary = "state=${state ?: "-"} callState=${callState ?: "-"} chaves=${keys ?: "-"}"
        if (summary == lastPhoneState) return
        lastPhoneState = summary
        OalLog.i(TAG, "telefone da central ($reason): $summary")
        val inCall = !state.isNullOrBlank() && state != "end" && state != "bluetoothDisconnected"
        if (inCall != ("central" in activeCalls)) {
            if (inCall) activeCalls += "central" else activeCalls -= "central"
            watchUntil = SystemClock.elapsedRealtime() + AFTER_CALL_MS
            audio("telefone da central", force = true)
        }
    }

    private fun audio(reason: String, force: Boolean = false) {
        val text = runCatching { audioSnapshot() }.getOrElse { "indisponível=${it.javaClass.simpleName}" }
        if (!force && text == lastAudio) return
        lastAudio = text
        OalLog.i(TAG, "áudio ($reason): $text")
    }

    private fun audioSnapshot(): String {
        val audio = app.getSystemService(AudioManager::class.java) ?: return "sem AudioManager"
        val recording = audio.activeRecordingConfigurations.joinToString(";") { config ->
            val silenced = if (Build.VERSION.SDK_INT >= 29) config.isClientSilenced.toString() else "?"
            "fonte=${config.clientAudioSource} sessão=${config.clientAudioSessionId} silenciado=$silenced " +
                "aparelho=${config.audioDevice?.type ?: -1}"
        }.ifEmpty { "-" }
        val playing = audio.activePlaybackConfigurations.joinToString(",") { config ->
            "uso=${config.audioAttributes.usage}"
        }.ifEmpty { "-" }
        val bluetooth = runCatching {
            val adapter = app.getSystemService(BluetoothManager::class.java)?.adapter
            BT_PROFILES.entries.joinToString(",") { (name, id) -> "$name=${adapter?.getProfileConnectionState(id)}" }
        }.getOrElse { "indisponível=${it.javaClass.simpleName}" }
        @Suppress("DEPRECATION")
        return "modo=${audio.mode} micMudo=${audio.isMicrophoneMute} vivaVoz=${audio.isSpeakerphoneOn} " +
            "sco=${audio.isBluetoothScoOn} gravando=[$recording] tocando=[$playing] bt=[$bluetooth]"
    }

    private fun health(reason: String) {
        lastHealthAt = SystemClock.elapsedRealtime()
        val text = runCatching {
            val runtime = Runtime.getRuntime()
            val heapMb = (runtime.totalMemory() - runtime.freeMemory()) / 1_048_576
            val nativeMb = Debug.getNativeHeapAllocatedSize() / 1_048_576
            val cpuMs = Process.getElapsedCpuTime()
            val cpuDelta = cpuMs - lastCpuMs
            lastCpuMs = cpuMs
            val fds = File("/proc/self/fd").list()?.size ?: -1
            val memory = ActivityManager.MemoryInfo()
            app.getSystemService(ActivityManager::class.java)?.getMemoryInfo(memory)
            "threads=${Thread.activeCount()}/${File("/proc/self/task").list()?.size ?: -1} heapMb=$heapMb/${runtime.maxMemory() / 1_048_576} " +
                "nativeMb=$nativeMb fds=$fds cpuMs=+$cpuDelta centralLivreMb=${memory.availMem / 1_048_576} " +
                "centralPouca=${memory.lowMemory} limiteMb=${memory.threshold / 1_048_576}"
        }.getOrElse { "indisponível=${it.javaClass.simpleName}" }
        OalLog.i(TAG, "saúde ($reason): $text")
    }

    private fun logExitReasons() {
        if (Build.VERSION.SDK_INT < 30) return
        runCatching {
            val manager = app.getSystemService(ActivityManager::class.java) ?: return
            manager.getHistoricalProcessExitReasons(app.packageName, 0, 5).forEach { exit ->
                OalLog.i(TAG, "saída anterior do app: motivo=${exit.reason} status=${exit.status} " +
                    "importância=${exit.importance} pssMb=${exit.pss / 1024} rssMb=${exit.rss / 1024} " +
                    "quando=${java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.ROOT).format(exit.timestamp)} " +
                    "descrição=${exit.description?.take(120) ?: "-"}")
            }
        }.onFailure { OalLog.w(TAG, "saídas anteriores indisponíveis=${it.javaClass.simpleName}") }
    }
}
