package com.leaplink.app.session

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.hardware.usb.UsbManager
import com.leaplink.app.diagnostics.OalLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Conexão automática, sem botão (pedido do dono em 11/10/2026): ao abrir o app, ou
 * quando um iPhone pareado liga o Bluetooth com a central, procura cabo e sem fio e
 * conecta o que responder primeiro.
 *
 * - O cabo já é automático ([com.leaplink.app.transport.usb.UsbConnectionManager]):
 *   aparelho no barramento monta na hora. Aqui só se decide o sem fio.
 * - Telefone no cabo agora: o cabo ganha, o sem fio nem começa.
 * - Cabo chegando com o sem fio ainda montando (sem imagem): o cabo assume
 *   ([com.leaplink.app.transport.usb.carplay.CarPlayController.yieldWirelessForCable]).
 *
 * Todos os gatilhos apenas acordam o mesmo supervisor no ProjectionViewModel.
 * A prioridade vem dos cinco últimos aparelhos que realmente projetaram sem fio.
 */
object AutoConnect {
    private const val TAG = "AutoConnect"
    private const val PREFS = "auto_connect"
    private const val KEY_LAST = "last_transport"
    private const val KEY_LAST_IPHONE = "last_iphone"
    const val TRANSPORT_USB = "usb"
    const val TRANSPORT_WIRELESS = "wireless"
    /** Extra da MainActivity: por que ela abriu (ex.: "bt-acl"). */
    const val EXTRA_REASON = "auto_connect_reason"

    data class Request(val sequence: Long, val reason: String)
    private val mutableRequests = MutableStateFlow(Request(0, "app-open"))
    val requests = mutableRequests.asStateFlow()

    fun lastTransport(context: Context): String =
        prefs(context).getString(KEY_LAST, "").orEmpty()

    fun lastIphoneAddress(context: Context): String =
        prefs(context).getString(KEY_LAST_IPHONE, "").orEmpty()

    fun clearHistory(context: Context) {
        prefs(context).edit().remove(KEY_LAST_IPHONE).remove(KEY_LAST).apply()
    }

    /** Chamado quando uma sessão passa a projetar. */
    fun recordProjecting(context: Context, transport: String, iphoneAddress: String? = null) {
        // USB does not change wireless priority or leave a phone in the visible history.
        if (transport != TRANSPORT_WIRELESS) return
        val edit = prefs(context).edit().putString(KEY_LAST, transport)
        if (!iphoneAddress.isNullOrEmpty()) edit.putString(KEY_LAST_IPHONE, iphoneAddress)
        edit.apply()
        OalLog.i(TAG, "último transporte=$transport iphone=${iphoneAddress ?: "-"}")
    }

    /** A paired phone can wake either wireless protocol, including a custom Bluetooth name. */
    @SuppressLint("MissingPermission")
    fun isCarPlayCandidate(context: Context, device: BluetoothDevice?): Boolean {
        device ?: return false
        return runCatching {
            if (device.bondState != BluetoothDevice.BOND_BONDED) return false
            if (com.leaplink.app.data.WirelessPhonesStore.get(context).phones.value.any {
                    it.address.equals(device.address, true) }) return true
            if (device.address.equals(lastIphoneAddress(context), ignoreCase = true)) return true
            com.leaplink.app.transport.bluetooth.PhoneDiscoveryPolicy.isPhone(
                device.bluetoothClass?.majorDeviceClass, device.name.orEmpty(),
                device.uuids.orEmpty().map { it.uuid.toString() }.toSet())
        }.getOrDefault(false)
    }

    /** Última vez que um celular entrou ou saiu do cabo (relógio desde o boot). */
    @Volatile private var lastUsbPhoneActivityMs = 0L

    /** Um celular (ou o modo acessório dele) entrou ou saiu do barramento USB. */
    fun noteUsbPhoneActivity(vendorId: Int) {
        if (vendorId in PHONE_VENDORS) lastUsbPhoneActivityMs = android.os.SystemClock.elapsedRealtime()
    }

    /**
     * Houve celular no cabo há pouco: ele pode estar reenumerando (troca para o modo
     * acessório, reinício da porta) ou a sessão do cabo acabou de cair. Nesse tempo o sem
     * fio automático espera, para não disputar o mesmo celular com o cabo.
     */
    fun usbPhoneRecentlyActive(): Boolean {
        val last = lastUsbPhoneActivityMs
        return last > 0 && android.os.SystemClock.elapsedRealtime() - last < USB_CABLE_GRACE_MS
    }

    private const val USB_CABLE_GRACE_MS = 10_000L

    /** Telefone (qualquer fabricante do filtro do manifesto) no cabo agora. */
    internal fun phoneOnUsb(context: Context): Boolean = runCatching {
        val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
        usb.deviceList.values.any { it.vendorId in PHONE_VENDORS }
    }.getOrDefault(false)

    /**
     * Wake the one owner of automatic selection; never start a second network here.
     */
    @Synchronized fun tryWireless(context: Context, reason: String) {
        if (!com.leaplink.app.access.VinAccess.allowed) return
        mutableRequests.value = Request(mutableRequests.value.sequence + 1, reason)
        OalLog.i(TAG, "automatic selection wake reason=$reason")
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Os mesmos fabricantes de `res/xml/usb_device_filter.xml`. */
    private val PHONE_VENDORS = setOf(
        0x05AC, 0x18D1, 0x04E8, 0x2717, 0x22B8, 0x12D1, 0x2A70, 0x0BB4, 0x1004, 0x0FCE, 0x2D95, 0x22D9, 0x1EBF,
    )
}
