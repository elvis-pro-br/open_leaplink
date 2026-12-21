package com.leaplink.app.transport.usb.carplay

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import java.io.Closeable

/**
 * Tira o iPhone do Bluetooth do carro enquanto o CarPlay está de pé, e o devolve no fim.
 *
 * No C10 o Bluetooth do Android **é** o do carro: o iPhone fica ligado nele como fonte
 * de música (A2DP_SINK), controle (AVRCP) e viva-voz (HEADSET_CLIENT). Um carro com
 * CarPlay de fábrica solta esses perfis quando o CarPlay começa — o iPhone pede isso
 * com o `disableBluetooth`. Com eles ligados, o iPhone mantém a música e as chamadas
 * no Bluetooth: no sem fio com o áudio pelo CarPlay ele nem abre o fluxo de áudio
 * (C10, 15/10: "iPhone has not opened an audio SETUP" a sessão inteira, com
 * `a2dpSinkState=2`), e no cabo as chamadas tocam pelo carro, não pelo CarPlay.
 *
 * O DiPlay resolve desligando o rádio inteiro por ADB (`bt_suspend_during_carplay`,
 * desligado por padrão). O AutoKit da própria LeapOS (`cn.manstep.phonemirrorBox`)
 * desliga o rádio com `BluetoothAdapter.disable()` quando o celular começa a projetar
 * e religa com `enable()` quando ele sai — API pública, sem ADB, no Android 11 do C10.
 *
 * Aqui, primeiro só os perfis do iPhone saem, pelo `disconnect` oculto de cada perfil:
 * o pareamento não muda e o rádio fica ligado. Se o iPhone religar um perfil durante a
 * sessão, ele sai de novo (até [MAX_RETRIES]). Se o Android recusar o `disconnect`, o
 * rádio desliga como no AutoKit ([RADIO_FALLBACK_DELAY_MS] depois), com uma marca
 * guardada para religar mesmo se o app morrer ([restoreIfLeftOff]). No [close], cada
 * perfil que saiu é pedido de volta, e o rádio que desligamos religa.
 */
internal class CarPlayCarBluetooth private constructor(
    context: Context,
    private val reason: String,
    private val log: (String) -> Unit,
) : Closeable {

    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val adapter: BluetoothAdapter? =
        appContext.getSystemService(BluetoothManager::class.java)?.adapter ?: BluetoothAdapter.getDefaultAdapter()
    private val proxies = HashMap<Int, BluetoothProfile>()
    /** Perfis e aparelhos que saíram por nossa conta: voltam no [close]. */
    private val released = LinkedHashSet<Pair<Int, String>>()
    private val retries = HashMap<Pair<Int, String>, Int>()
    @Volatile private var phoneMac: String? = null
    @Volatile private var phoneName: String? = null
    @Volatile private var closed = false
    private var receiverRegistered = false
    private var refused = false
    private var radioOffByUs = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val profile = ACTIONS[intent.action] ?: return
            if (intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1) != BluetoothProfile.STATE_CONNECTED) return
            @Suppress("DEPRECATION")
            val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
            main.post { if (!closed) releaseIfPhone(profile, device, again = true) }
        }
    }

    private fun start(mac: String?, name: String?) {
        phoneMac = mac
        phoneName = name
        val bt = adapter
        if (bt == null || !bt.isEnabled) {
            log("carplay car bluetooth: rádio desligado ou ausente; nada a soltar ($reason)")
            return
        }
        log("carplay car bluetooth: soltando o iPhone do Bluetooth do carro ($reason) mac=${mac ?: "?"} name=${name?.length ?: 0}ch")
        runCatching {
            val filter = IntentFilter().apply { ACTIONS.keys.forEach(::addAction) }
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                appContext.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                appContext.registerReceiver(receiver, filter)
            }
            receiverRegistered = true
        }.onFailure { log("carplay car bluetooth: sem receptor de estado (${it.javaClass.simpleName})") }
        for (profile in PROFILES.keys) {
            val asked = runCatching {
                bt.getProfileProxy(appContext, object : BluetoothProfile.ServiceListener {
                    override fun onServiceConnected(id: Int, proxy: BluetoothProfile) {
                        main.post {
                            if (closed) { runCatching { bt.closeProfileProxy(id, proxy) }; return@post }
                            proxies[id] = proxy
                            val devices = runCatching { proxy.connectedDevices.orEmpty() }.getOrDefault(emptyList())
                            devices.forEach { releaseIfPhone(id, it, again = false) }
                        }
                    }
                    override fun onServiceDisconnected(id: Int) { main.post { proxies.remove(id) } }
                }, profile)
            }.getOrDefault(false)
            if (!asked) log("carplay car bluetooth: perfil ${PROFILES[profile]} indisponível")
        }
    }

    /** O MAC do iPhone chegou depois (0x4e0e): passa a valer para os próximos. */
    fun updatePhone(mac: String?) {
        if (mac.isNullOrBlank()) return
        main.post {
            if (closed || phoneMac.equals(mac, ignoreCase = true)) return@post
            phoneMac = mac
            proxies.forEach { (id, proxy) ->
                runCatching { proxy.connectedDevices.orEmpty() }.getOrDefault(emptyList())
                    .forEach { releaseIfPhone(id, it, again = false) }
            }
        }
    }

    private fun isPhone(device: BluetoothDevice, connectedOnProfile: Int): Boolean {
        phoneMac?.let { return device.address.equals(it, ignoreCase = true) }
        val name = runCatching { device.name }.getOrNull()
        phoneName?.let { wanted -> if (name != null && name == wanted) return true }
        // Sem MAC nem nome que bata: só o único aparelho ligado no perfil (o C10 tem um pareado).
        val proxy = proxies[connectedOnProfile] ?: return false
        return runCatching { proxy.connectedDevices.orEmpty().size == 1 }.getOrDefault(false)
    }

    private fun releaseIfPhone(profile: Int, device: BluetoothDevice, again: Boolean) {
        val proxy = proxies[profile] ?: return
        if (!isPhone(device, profile)) return
        val key = profile to device.address
        if (again) {
            val count = (retries[key] ?: 0) + 1
            retries[key] = count
            if (count > MAX_RETRIES) {
                if (count == MAX_RETRIES + 1) log("carplay car bluetooth: ${PROFILES[profile]} religou $MAX_RETRIES vezes; deixando")
                return
            }
        }
        val ok = invoke(proxy, "disconnect", device)
        if (ok == true) released.add(key)
        // `false` também: o perfil continua ligado (Android 11 devolve false sem permissão).
        if (ok != true && !refused) {
            refused = true
            main.postDelayed({ if (!closed) turnRadioOff() }, RADIO_FALLBACK_DELAY_MS)
        }
        log("carplay car bluetooth: ${PROFILES[profile]} ${if (again) "religou; " else ""}disconnect=" +
            (ok?.toString() ?: "recusado"))
    }

    /** Chama o `connect`/`disconnect` oculto do perfil; `null` se o Android recusou a chamada. */
    private fun invoke(proxy: BluetoothProfile, method: String, device: BluetoothDevice): Boolean? = runCatching {
        proxy.javaClass.getMethod(method, BluetoothDevice::class.java).invoke(proxy, device) as? Boolean
    }.onFailure {
        log("carplay car bluetooth: $method recusado (${(it.cause ?: it).javaClass.simpleName})")
    }.getOrNull()

    /** O Android recusou soltar os perfis: desliga o rádio, como o AutoKit da LeapOS. */
    private fun turnRadioOff() {
        val bt = adapter ?: return
        if (!bt.isEnabled) return
        if (!journal(appContext).edit().putBoolean(KEY_RADIO_OFF, true).commit()) return
        @Suppress("DEPRECATION")
        val ok = runCatching { bt.disable() }.getOrDefault(false)
        radioOffByUs = ok
        if (!ok) journal(appContext).edit().putBoolean(KEY_RADIO_OFF, false).apply()
        log("carplay car bluetooth: perfis recusados; rádio do carro desligado=$ok (como o AutoKit)")
    }

    override fun close() {
        main.post {
            if (closed) return@post
            closed = true
            if (receiverRegistered) runCatching { appContext.unregisterReceiver(receiver) }
            val bt = adapter
            // Devolve o que saiu: o carro volta a ter música, controle e viva-voz do iPhone.
            for ((profile, address) in released) {
                val proxy = proxies[profile] ?: continue
                val device = runCatching { bt?.getRemoteDevice(address) }.getOrNull() ?: continue
                val ok = invoke(proxy, "connect", device)
                log("carplay car bluetooth: ${PROFILES[profile]} devolvido connect=${ok?.toString() ?: "recusado"}")
            }
            released.clear()
            proxies.forEach { (id, proxy) -> runCatching { bt?.closeProfileProxy(id, proxy) } }
            proxies.clear()
            if (radioOffByUs) {
                radioOffByUs = false
                restoreIfLeftOff(appContext, log)
            }
        }
    }

    companion object {
        private const val A2DP_SINK = 11
        private const val AVRCP_CONTROLLER = 12
        private const val HEADSET_CLIENT = 16
        private const val MAX_RETRIES = 5
        /** Espera antes do rádio desligar: dá tempo de o túnel do sem fio assumir o iAP2. */
        private const val RADIO_FALLBACK_DELAY_MS = 3_000L
        private const val PREFS = "carplay_car_bluetooth"
        private const val KEY_RADIO_OFF = "radio_off_by_leaplink"

        private fun journal(context: Context) =
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        /**
         * Religa o rádio que o LeapLink desligou e não religou (sessão que acabou, ou app
         * que morreu no meio). Nunca liga um rádio que o usuário deixou desligado.
         */
        fun restoreIfLeftOff(context: Context, log: (String) -> Unit = {}) {
            val prefs = journal(context)
            if (!prefs.getBoolean(KEY_RADIO_OFF, false)) return
            val bt = context.applicationContext.getSystemService(BluetoothManager::class.java)?.adapter
                ?: BluetoothAdapter.getDefaultAdapter()
            @Suppress("DEPRECATION")
            val ok = bt?.isEnabled == true || runCatching { bt?.enable() == true }.getOrDefault(false)
            if (ok) prefs.edit().putBoolean(KEY_RADIO_OFF, false).apply()
            log("carplay car bluetooth: rádio do carro religado=$ok")
        }

        private val PROFILES = linkedMapOf(
            A2DP_SINK to "A2DP_SINK",
            AVRCP_CONTROLLER to "AVRCP_CONTROLLER",
            HEADSET_CLIENT to "HEADSET_CLIENT",
        )

        private val ACTIONS = mapOf(
            "android.bluetooth.a2dp-sink.profile.action.CONNECTION_STATE_CHANGED" to A2DP_SINK,
            "android.bluetooth.avrcp-controller.profile.action.CONNECTION_STATE_CHANGED" to AVRCP_CONTROLLER,
            "android.bluetooth.headsetclient.profile.action.CONNECTION_STATE_CHANGED" to HEADSET_CLIENT,
        )

        /** Começa a soltar o iPhone; o [Closeable] o devolve. Nunca lança. */
        fun hold(context: Context, reason: String, phoneMac: String?, phoneName: String?, log: (String) -> Unit): CarPlayCarBluetooth =
            CarPlayCarBluetooth(context, reason, log).also { holder ->
                Handler(Looper.getMainLooper()).post {
                    runCatching { holder.start(phoneMac, phoneName) }
                        .onFailure { log("carplay car bluetooth: falhou ao soltar (${it.javaClass.simpleName})") }
                }
            }
    }
}
