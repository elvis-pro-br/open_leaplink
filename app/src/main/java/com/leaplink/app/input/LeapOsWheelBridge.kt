package com.leaplink.app.input

import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.leaplink.app.diagnostics.OalLog
import org.json.JSONObject

/** Passive OEM broadcasts: never replace the central's exclusive wheel/volume callback. */
internal class LeapOsWheelBridge(
    context: Context,
    private val sendKey: (Int, String) -> Unit,
) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val dedup = WheelEventDeduplicator()
    @Volatile private var active = false
    @Volatile private var wirelessTrackKeysOwned = false
    @Volatile var customKeyMap: Map<Int, Int> = emptyMap()
    private var lastEventAt = 0L
    private var events = 0L

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null) return
            runCatching { event(intent.getIntExtra("action", 0), intent.action.orEmpty()) }
                .onFailure { OalLog.w(TAG, "wheel malformed broadcast=${it.javaClass.simpleName}") }
        }
    }

    init {
        val filter = IntentFilter().apply { addAction(ROOT); addAction("$ROOT.media"); addAction("$ROOT.phone") }
        runCatching {
            // OEM lives in another package/UID: NOT_EXPORTED would discard its events on API 33+.
            ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
            OalLog.i(TAG, "wheel routes registered: OEM root/media/phone; Android Activity/accessibility/MediaSession remain active")
        }.onFailure { OalLog.w(TAG, "wheel receiver failed=${it.javaClass.simpleName}") }
    }

    fun setProjectionActive(value: Boolean) = main.post {
        if (active != value) {
            active = value
            dedup.clear()
            OalLog.i(TAG, "wheel projection=$value events=$events lastEventAgeMs=${if (lastEventAt == 0L) -1 else SystemClock.elapsedRealtime() - lastEventAt}")
        }
    }
    // Older installs may retain the experimental preference. It cannot acquire OEM priority now.
    fun setBinderEnabled(value: Boolean) {
        if (value) OalLog.i(TAG, "wheel exclusive callback disabled: native volume preserved; passive routes active")
    }

    fun setWirelessTrackKeysOwned(value: Boolean) = main.post {
        if (wirelessTrackKeysOwned == value) return@post
        wirelessTrackKeysOwned = value
        val adapter = runCatching { app.getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter }.getOrNull()
        val a2dp = profileConnectionState(adapter, 11)
        val avrcp = profileConnectionState(adapter, 12)
        OalLog.i(TAG, "wheel track control=${if (value) "acquired" else "released"} scope=wcp keys=next,previous " +
            "route=${if (value) "carplay_projection" else "system_default"} " +
            "a2dpSinkState=$a2dp avrcpControllerState=$avrcp exclusiveBinder=false")
    }

    private fun profileConnectionState(adapter: BluetoothAdapter?, profile: Int): Int? = try {
        adapter?.getProfileConnectionState(profile)
    } catch (_: SecurityException) {
        OalLog.w(TAG, "wheel Bluetooth profile=$profile state unavailable: permission denied")
        null
    } catch (error: RuntimeException) {
        OalLog.w(TAG, "wheel Bluetooth profile=$profile state unavailable=${error.javaClass.simpleName}")
        null
    }

    private fun event(action: Int, source: String) {
        val now = SystemClock.elapsedRealtime()
        events++
        lastEventAt = now
        val phoneState = runCatching {
            JSONObject(Settings.Global.getString(app.contentResolver, "C11_PHONE_STATE") ?: "{}")
                .optJSONObject("data")?.optString("state").orEmpty()
        }.getOrDefault("")
        val phoneOwns = source.endsWith(".phone") || phoneState.isNotBlank() &&
            phoneState != "end" && phoneState != "bluetoothDisconnected"
        val duplicate = action in 1..11 && dedup.duplicate(action, source, now)
        val outcome = route(action, phoneOwns, duplicate, source)
        OalLog.i(TAG, "wheel source=$source action=$action name=${LeapOsWheelPolicy.actionName(action)} " +
            "at=$now atNs=${System.nanoTime()} active=$active phoneState=${phoneState.take(80)} duplicate=$duplicate " +
            "outcome=$outcome")
    }

    /**
     * Leva a tecla à projeção, ou diz por que não: o log mostra se o volante
     * parou porque o app achou que a central ainda estava numa ligação
     * (`phone`), não por falta de evento.
     */
    private fun route(action: Int, phoneOwns: Boolean, duplicate: Boolean, source: String): String {
        if (action !in 1..11) return "ignored:release"
        if (phoneOwns) return "ignored:phone"
        if (duplicate) return "ignored:duplicate"
        if (action in 1..9 && KeyCaptureBus.captureCode(LeapOsWheelPolicy.captureKey(action))) return "captured"
        if (!active) return "ignored:inactive"
        if (action in 10..11) return "observed:volume" // OEM owns volume.
        // Duplo clique no centro: próxima tela do painel do motorista, se o usuário não
        // deu outra função a ele nas configurações.
        if (action == PANEL_NEXT_ACTION && LeapOsWheelPolicy.captureKey(action) !in customKeyMap) {
            com.leaplink.app.cluster.panel.PanelCarousel.next()
            return "panel:next"
        }
        val key = LeapOsWheelPolicy.keyCode(action, customKeyMap) ?: return "ignored:unmapped"
        sendKey(key, source)
        return "sent:$key"
    }

    companion object {
        private const val TAG = "LeapOsWheel"
        private const val ROOT = "com.leapmotor.steerwheelcontrol"
        /** Duplo clique no botão do centro ([LeapOsWheelPolicy.actionName] 9). */
        private const val PANEL_NEXT_ACTION = 9
    }
}
