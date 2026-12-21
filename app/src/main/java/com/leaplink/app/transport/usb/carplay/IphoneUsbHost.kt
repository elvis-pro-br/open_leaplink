package com.leaplink.app.transport.usb.carplay

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import com.leaplink.app.diagnostics.OalLog
import com.leaplink.app.transport.usb.CarPlayUsbGadget
import java.io.Closeable
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/** Quais identidades USB da Apple este host aceita. */
class IphoneUsbMatcher private constructor(
    private val allowedDevices: Set<CarPlayUsbDeviceId>?,
    private val allowAnyAppleProduct: Boolean,
) {
    constructor(allowedDevices: Collection<CarPlayUsbDeviceId>) : this(
        allowedDevices.toSet(),
        allowAnyAppleProduct = false,
    )

    init {
        require(allowedDevices == null || allowedDevices.isNotEmpty()) {
            "é preciso ao menos uma identidade USB quando não se usa descoberta por fabricante"
        }
        require(allowedDevices == null || allowedDevices.all {
            CarPlayUsbGadget.isApple(it.vendorId)
        }) {
            "identidades de iPhone têm de usar o fabricante Apple " +
                "0x${CarPlayUsbGadget.APPLE_VENDOR_ID.toString(16)}"
        }
    }

    fun matches(vendorId: Int, productId: Int): Boolean =
        if (allowAnyAppleProduct) {
            CarPlayUsbGadget.isApple(vendorId)
        } else {
            CarPlayUsbDeviceId(vendorId, productId) in allowedDevices.orEmpty()
        }

    companion object {
        /**
         * Aceita qualquer aparelho Apple, casando só o fabricante.
         *
         * É o padrão, e é deliberado: a Apple troca de PID por modelo e por
         * estado (bloqueado, confiado, já reenumerado em CarPlay), então uma
         * lista de PIDs envelheceria a cada aparelho novo. Mesmo critério do
         * catálogo em [CarPlayUsbGadget].
         */
        fun appleVendor(): IphoneUsbMatcher = IphoneUsbMatcher(null, allowAnyAppleProduct = true)
    }
}

/**
 * O bring-up do USB Host do CarPlay: permissão, pedido vendor, reenumeração e
 * abertura do pipe do multiplexador.
 *
 * ## Por que a reenumeração é assíncrona em dois passos
 *
 * O pedido de fornecedor (`0x52`) faz o iPhone **reenumerar**: a conexão atual
 * morre e o aparelho reaparece no barramento como outro `UsbDevice`. O Android
 * não tem primitiva síncrona de reenumeração nem o controle de configuração do
 * sysfs do Linux, então não há como "esperar" isso dentro de uma chamada. O
 * fluxo é obrigatoriamente partido:
 *
 * 1. [requestCarPlayReenumerationAsync] manda o pedido e **fecha** a conexão;
 * 2. o chamador espera um `ACTION_USB_DEVICE_ATTACHED` novo
 *    ([registerAttachReceiver] / [parseAttachedDevice]), repede permissão se
 *    preciso, e só então
 * 3. [openIap2UsbSessionAsync] abre o USBMUX no `UsbDevice` **novo**.
 *
 * É o mesmo formato do caminho AOA do Android Auto em
 * [com.leaplink.app.transport.usb.UsbConnectionManager], e pela mesma razão —
 * ali a lição custou caro: a concessão implícita que acompanha o intent de
 * attach chega **depois** da varredura do barramento, e pedir permissão antes
 * dela levanta um diálogo que não era necessário. Quem integrar este host no
 * `UsbConnectionManager` deve reaproveitar aquela carência, não recriá-la.
 *
 * Todas as aberturas rodam no [Executor] que o chamador passa; nada aqui pode
 * rodar na thread principal.
 *
 * Portado do xcertplay (`transport/IphoneUsbHost.kt`, GPL-3.0). As constantes do
 * pedido vendor **não** foram duplicadas: vêm de [CarPlayUsbGadget], que é o
 * catálogo único de identidades e rituais USB do LeapLink.
 */
class IphoneUsbHost(
    context: Context,
    private val usbManager: UsbManager,
    private val matcher: IphoneUsbMatcher = IphoneUsbMatcher.appleVendor(),
    private val permissionAction: String = "${context.packageName}.IPHONE_USB_PERMISSION",
    private val onDiagnostic: (String) -> Unit = {},
) {
    private val appContext = context.applicationContext

    sealed class PermissionRequest {
        data class AlreadyGranted(val device: UsbDevice) : PermissionRequest()
        data class Requested(val device: UsbDevice) : PermissionRequest()
    }

    sealed class PermissionResult {
        data class Granted(val device: UsbDevice) : PermissionResult()
        data class Denied(val device: UsbDevice) : PermissionResult()
    }

    sealed class TransitionResult {
        /** Conexão fechada; espere um attach novo antes de continuar. */
        data object ReenumerationRequested : TransitionResult()

        data class Failed(val error: CarPlayUsbException) : TransitionResult()
    }

    sealed class PipeResult {
        data class Connected(val pipe: UsbMuxBytePipe) : PipeResult()
        data class Failed(val error: CarPlayUsbException) : PipeResult()
    }

    /** Aparelhos Apple no barramento agora. */
    fun discover(): List<UsbDevice> =
        usbManager.deviceList.values.filter { matcher.matches(it.vendorId, it.productId) }

    @Throws(CarPlayUsbException::class)
    fun requestPermission(device: UsbDevice): PermissionRequest {
        requireConfiguredDevice(device)
        if (usbManager.hasPermission(device)) return PermissionRequest.AlreadyGranted(device)
        usbManager.requestPermission(device, permissionPendingIntent())
        return PermissionRequest.Requested(device)
    }

    /** `null` para broadcast alheio, resultado malformado ou aparelho não-Apple. */
    fun parsePermissionResult(intent: Intent): PermissionResult? {
        if (intent.action != permissionAction) return null
        val device = intent.usbDevice() ?: return null
        if (!matcher.matches(device.vendorId, device.productId)) return null
        return if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
            PermissionResult.Granted(device)
        } else {
            PermissionResult.Denied(device)
        }
    }

    /** O aparelho novo depois da reenumeração provocada pelo pedido vendor. */
    fun parseAttachedDevice(intent: Intent): UsbDevice? {
        if (intent.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return null
        val device = intent.usbDevice() ?: return null
        return device.takeIf { matcher.matches(it.vendorId, it.productId) }
    }

    /** Registre uma vez por instância; feche o handle para desregistrar. */
    fun registerPermissionReceiver(onResult: (PermissionResult) -> Unit): Closeable =
        registerReceiver(IntentFilter(permissionAction)) { parsePermissionResult(it)?.let(onResult) }

    /** Registre uma vez por instância; feche o handle para desregistrar. */
    fun registerAttachReceiver(onAttached: (UsbDevice) -> Unit): Closeable =
        registerReceiver(IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED)) {
            parseAttachedDevice(it)?.let(onAttached)
        }

    /**
     * Manda o pedido de fornecedor e fecha a conexão antes da reenumeração.
     *
     * O callback vem do [executor]. Sucesso aqui é
     * [TransitionResult.ReenumerationRequested] — e não "conectado": o que se
     * sabe é que o pedido foi aceito, não que o aparelho voltou.
     */
    fun requestCarPlayReenumerationAsync(
        device: UsbDevice,
        executor: Executor,
        callback: (TransitionResult) -> Unit,
    ) {
        executor.execute {
            callback(runTransition(device) { connection ->
                logMode(connection, "antes")
                val response = ByteArray(CarPlayUsbGadget.VENDOR_RESPONSE_LENGTH)
                val transferred = connection.controlTransfer(
                    CarPlayUsbGadget.USB_VENDOR_DEVICE_IN,
                    CarPlayUsbGadget.VENDOR_REQUEST_CARPLAY,
                    0,
                    CarPlayUsbGadget.VENDOR_INDEX_CARPLAY,
                    response,
                    response.size,
                    CarPlayUsbGadget.CONTROL_TRANSFER_TIMEOUT_MS,
                )
                if (transferred != response.size) {
                    throw CarPlayUsbException.Protocol(
                        "pedido de configuração CarPlay transferiu $transferred de " +
                            "${response.size} bytes",
                    )
                }
                OalLog.i(TAG, "pedido 0x52 aceito: resposta=0x%02x".format(response[0].toInt() and 0xff))
                logMode(connection, "depois")
                TransitionResult.ReenumerationRequested
            })
        }
    }

    /**
     * Abre o pipe bulk do USBMUX no iPhone **já reenumerado**.
     *
     * Repete a seleção da configuração CarPlay na conexão nova e reivindica a
     * interface do multiplexador. Depois de um callback bem-sucedido, **o
     * chamador é dono do [UsbMuxPipe] e tem de fechá-lo**. Se o callback lançar,
     * este método fecha o pipe antes de propagar — um pipe aberto e esquecido
     * segura a interface USB e o próximo connect falha sem explicação.
     */
    fun openIap2UsbSessionAsync(
        device: UsbDevice,
        executor: Executor,
        callback: (PipeResult) -> Unit,
    ) {
        executor.execute {
            val result = try {
                PipeResult.Connected(openUsbMuxPipe(device))
            } catch (error: CarPlayUsbException) {
                PipeResult.Failed(error)
            } catch (error: SecurityException) {
                PipeResult.Failed(
                    CarPlayUsbException.PermissionDenied("permissão USB recusada", error),
                )
            } catch (error: RuntimeException) {
                PipeResult.Failed(
                    CarPlayUsbException.DeviceUnavailable("operação USBMUX falhou", error),
                )
            }
            try {
                callback(result)
            } catch (error: Throwable) {
                if (result is PipeResult.Connected) {
                    try {
                        result.pipe.close()
                    } catch (closeError: Throwable) {
                        error.addSuppressed(closeError)
                    }
                }
                throw error
            }
        }
    }

    /**
     * Registra o modo USB que o iPhone diz estar (GET_MODE, como o `usbmuxd`
     * faz antes de trocar). Falha aqui não muda o fluxo: é só diagnóstico.
     */
    private fun logMode(connection: UsbDeviceConnection, moment: String) {
        val mode = ByteArray(CarPlayUsbGadget.GET_MODE_RESPONSE_LENGTH)
        val got = connection.controlTransfer(
            CarPlayUsbGadget.USB_VENDOR_DEVICE_IN,
            CarPlayUsbGadget.VENDOR_REQUEST_GET_MODE,
            0,
            0,
            mode,
            mode.size,
            CarPlayUsbGadget.CONTROL_TRANSFER_TIMEOUT_MS,
        )
        val text = if (got > 0) mode.take(got).joinToString(":") { (it.toInt() and 0xff).toString() } else "falhou($got)"
        OalLog.i(TAG, "modo USB do iPhone $moment do 0x52: $text")
    }

    private fun runTransition(
        device: UsbDevice,
        operation: (UsbDeviceConnection) -> TransitionResult,
    ): TransitionResult = try {
        requireConfiguredDevice(device)
        if (!usbManager.hasPermission(device)) {
            throw CarPlayUsbException.PermissionDenied("permissão USB não concedida")
        }
        val connection = usbManager.openDevice(device)
            ?: throw CarPlayUsbException.DeviceUnavailable("UsbManager não abriu o iPhone")
        try {
            operation(connection)
        } finally {
            connection.close()
        }
    } catch (error: CarPlayUsbException) {
        TransitionResult.Failed(error)
    } catch (error: SecurityException) {
        TransitionResult.Failed(
            CarPlayUsbException.PermissionDenied("permissão USB recusada", error),
        )
    } catch (error: RuntimeException) {
        TransitionResult.Failed(
            CarPlayUsbException.DeviceUnavailable("operação USB no iPhone falhou", error),
        )
    }

    private fun openUsbMuxPipe(device: UsbDevice): UsbMuxBytePipe {
        requireConfiguredDevice(device)
        if (!usbManager.hasPermission(device)) {
            throw CarPlayUsbException.PermissionDenied("permissão USB não concedida")
        }
        val connection = usbManager.openDevice(device)
            ?: throw CarPlayUsbException.DeviceUnavailable("UsbManager não abriu o iPhone")
        var claimedInterface: UsbInterface? = null
        try {
            val configuration = IphoneCarPlayConfiguration.find(device)
                ?: throw CarPlayUsbException.Protocol(
                    "iPhone reenumerado não expõe configuração CarPlay com USBMUX",
                )
            if (!connection.setConfiguration(configuration)) {
                // Não é fatal: várias centrais reportam falha e a interface
                // reivindica normalmente em seguida. Registrar e seguir.
                OalLog.w(
                    TAG,
                    "setConfiguration ${configuration.id} reportou falha; reivindicando mesmo assim",
                )
            }
            val usbMux = IphoneCarPlayConfiguration.usbMuxInterface(configuration)
                ?: throw CarPlayUsbException.Protocol(
                    "configuração CarPlay não expõe interface USBMUX",
                )
            val endpoints = IphoneCarPlayConfiguration.usbMuxEndpoints(usbMux)
                ?: throw CarPlayUsbException.Protocol(
                    "interface USBMUX não expõe par de endpoints bulk",
                )
            OalLog.i(
                TAG,
                "usbmux config=${configuration.id} iface=${usbMux.id} " +
                    "alt=${usbMux.alternateSetting} " +
                    "class=${usbMux.interfaceClass}/${usbMux.interfaceSubclass}/" +
                    "${usbMux.interfaceProtocol} endpoints=${usbMux.endpointCount} " +
                    "out=${describeUsbEndpoint(endpoints.first)} " +
                    "in=${describeUsbEndpoint(endpoints.second)}",
            )
            if (!connection.claimInterface(usbMux, true)) {
                throw CarPlayUsbException.DeviceUnavailable(
                    "Android não reivindicou a interface USBMUX",
                )
            }
            claimedInterface = usbMux
            // Modo de compatibilidade do AirPlay com fio: o I/O USB da 0.4.1g ([CarPlayUsbCompat]).
            return if (CarPlayUsbCompat.legacyUsbIo) {
                LegacyUsbMuxPipe(connection, endpoints.first, endpoints.second, onDiagnostic)
            } else {
                UsbMuxPipe(connection, endpoints.first, endpoints.second, onDiagnostic)
            }
        } catch (error: Throwable) {
            if (claimedInterface != null) connection.releaseInterface(claimedInterface)
            connection.close()
            throw error
        }
    }

    private fun requireConfiguredDevice(device: UsbDevice) {
        if (!matcher.matches(device.vendorId, device.productId)) {
            throw CarPlayUsbException.DeviceUnavailable(
                "o dispositivo USB não é uma identidade de iPhone aceita",
            )
        }
    }

    private fun permissionPendingIntent(): PendingIntent {
        val intent = Intent(permissionAction).setPackage(appContext.packageName)
        return PendingIntent.getBroadcast(
            appContext,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun registerReceiver(filter: IntentFilter, onReceive: (Intent) -> Unit): Closeable {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = onReceive(intent)
        }
        // Como o UsbConnectionManager: o ContextCompat aplica o NOT_EXPORTED onde existe
        // (Android 13+) e cai no registro simples antes — um caminho só, sem o aviso de lint.
        androidx.core.content.ContextCompat.registerReceiver(
            appContext, receiver, filter, androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        val registered = AtomicBoolean(true)
        return Closeable {
            if (registered.compareAndSet(true, false)) appContext.unregisterReceiver(receiver)
        }
    }

    private fun Intent.usbDevice(): UsbDevice? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }

    companion object {
        private const val TAG = "IphoneUsbHost"
    }
}

/** Descrição de um endpoint para o log. Só descritor, nunca conteúdo. */
internal fun describeUsbEndpoint(endpoint: UsbEndpoint): String =
    "0x${endpoint.address.toString(16)}(direction=${endpoint.direction}," +
        "type=${endpoint.type},maxPacket=${endpoint.maxPacketSize})"
