package com.leaplink.app.transport.usb.carplay

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import com.leaplink.app.BuildConfig
import com.leaplink.app.diagnostics.OalLog
import com.leaplink.app.transport.usb.carplay.CarPlayHandshake.Outcome
import com.leaplink.app.transport.usb.carplay.CarPlayHandshake.Stage
import com.leaplink.app.transport.usb.carplay.iap2.Iap2IdentificationClient
import com.leaplink.app.transport.usb.carplay.iap2.Iap2IdentificationConfig
import com.leaplink.app.transport.usb.carplay.iap2.Iap2MfiAuthenticationClient
import com.leaplink.app.transport.usb.carplay.iap2.Iap2MfiAuthenticationException
import com.leaplink.app.transport.usb.carplay.iap2.Iap2Session
import com.leaplink.app.transport.usb.carplay.vmfi.VmfiInstaller
import java.io.File
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Sondagem do CarPlay com fio: leva o iPhone o mais longe que der e diz, na
 * telemetria, **até onde ele foi**. Não projeta.
 *
 * É o primeiro uso de verdade das Fases 1, 2 e 3a, no mesmo espírito do
 * diagnóstico sem fio da 0.3.6: medir no carro antes de ligar o protocolo. Com
 * a identidade sintética o fim esperado é o iPhone recusar a prova MFi do iAP2
 * (`IAP2_AUTH_SENT` com `REJECTED_AS_EXPECTED`) — e chegar lá prova USB,
 * USBMUX, lockdown, TLS, carkit e iAP2 de uma vez.
 *
 * ## A sequência
 *
 * 1. Permissão USB. Primeiro espera a concessão implícita que acompanha o
 *    attach ([implicitPermissionGraceMs], a mesma carência do Android Auto),
 *    e só então pede com diálogo.
 * 2. Se o iPhone ainda não expõe a configuração CarPlay, manda o pedido `0x52`
 *    e espera ele voltar ao barramento (ver [IphoneCarPlayBringUp]). O
 *    aparelho que volta é **outro** `UsbDevice`, e pede permissão de novo —
 *    é exatamente onde a carência evita um diálogo a cada plugada.
 * 3. Reivindica o USBMUX e abre o NCM (o NCM só para registrar que subiu; sem
 *    `VpnService` não há para onde levar os quadros — Fase 3b).
 * 4. Lockdown: usa o registro de emparelhamento guardado ou pede o "Confiar
 *    neste computador?" no iPhone. Registro recusado → apaga e emparelha de novo.
 * 5. Abre o `com.apple.carkit.service`, sobe o iAP2, identifica e faz a prova MFi.
 *
 * Para aí. Não manda o `0x4301`: anunciar um servidor AirPlay que não existe
 * só faria o iPhone tentar conectar e falhar.
 *
 * ## Uma de cada vez
 *
 * [start] devolve `false` se já há sondagem rodando. Quem chama (o
 * `UsbConnectionManager`) decide quando: o pedido `0x52` reenumera o iPhone, e
 * o aparelho que volta não pode disparar uma segunda sondagem por cima.
 */
class CarPlayHandshakeProbe(
    context: Context,
    private val usbManager: UsbManager,
    private val implicitPermissionGraceMs: Long,
    private val onStatus: (String) -> Unit = {},
    private val onFinished: () -> Unit = {},
) {
    private val appContext = context.applicationContext
    private val host = IphoneUsbHost(appContext, usbManager, onDiagnostic = ::diagnostic)
    private val store = LockdownPairRecordStore(
        File(appContext.noBackupFilesDir, LockdownPairRecordStore.DIRECTORY),
    )
    private val running = AtomicBoolean(false)
    private val cancelled = AtomicBoolean(false)
    private val worker: Executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "leaplink-carplay-probe").apply { isDaemon = true }
    }

    private val bringUp = IphoneCarPlayBringUp(
        usbManager = usbManager,
        host = host,
        implicitPermissionGraceMs = implicitPermissionGraceMs,
        isCancelled = cancelled::get,
        onStatus = onStatus,
    )

    /** Executor que roda na hora: o worker já é a thread de trabalho. */
    private val inline = Executor { it.run() }

    val isRunning: Boolean get() = running.get()

    /** Começa a sondagem em [device]. `false` se já há uma rodando. */
    fun start(device: UsbDevice): Boolean {
        if (!running.compareAndSet(false, true)) return false
        cancelled.set(false)
        worker.execute {
            try {
                probe(device)
            } catch (error: Throwable) {
                OalLog.e(TAG, "sondagem CarPlay terminou com erro: ${error.javaClass.simpleName}: ${error.message}")
            } finally {
                running.set(false)
                onFinished()
            }
        }
        return true
    }

    /** Pede para parar; as esperas checam isto entre um passo e outro. */
    fun cancel() {
        cancelled.set(true)
    }

    private fun probe(initial: UsbDevice) {
        val recorder = CarPlayHandshake.Recorder()
        var reached = Stage.ENUMERATED
        val opened = ArrayList<AutoCloseable>()
        fun ok(stage: Stage, detail: String? = null) {
            recorder.record(stage, Outcome.OK, detail)
            reached = stage
        }
        fun fail(stage: Stage, detail: String) {
            recorder.record(stage, Outcome.FAILED, detail)
            onStatus("CarPlay: parou em ${stage.name} — $detail")
        }

        onStatus("CarPlay: testando o iPhone…")
        ok(Stage.ENUMERATED, "pid=%04X".format(initial.productId))
        try {
            if (!bringUp.ensurePermission(initial)) {
                fail(Stage.ENUMERATED, "sem permissão USB")
                return
            }

            // ── 2. configuração CarPlay ───────────────────────────────────
            // A carência de permissão implícita e o laço de reenumeração vivem no
            // [IphoneCarPlayBringUp]: a sessão de verdade usa os mesmos, e duas
            // cópias divergiriam justamente neles.
            val ready = bringUp.awaitCarPlayConfiguration(initial, ::ok, ::fail) ?: return
            val device = ready.device
            val configuration = ready.configuration

            // ── 3. USBMUX e NCM ───────────────────────────────────────────
            var pipeResult: IphoneUsbHost.PipeResult? = null
            host.openIap2UsbSessionAsync(device, inline) { pipeResult = it }
            val pipe = when (val r = pipeResult) {
                is IphoneUsbHost.PipeResult.Connected -> r.pipe
                is IphoneUsbHost.PipeResult.Failed -> {
                    fail(Stage.USBMUX_CLAIMED, r.error.message ?: "USBMUX não abriu")
                    return
                }
                null -> {
                    fail(Stage.USBMUX_CLAIMED, "USBMUX sem resposta")
                    return
                }
            }
            opened += pipe
            ok(Stage.USBMUX_CLAIMED, "config=${configuration.id}")

            val ncmFunction = NcmFunctionDiscovery.find(configuration)
            val ncmConnection = ncmFunction?.let { usbManager.openDevice(device) }
            if (ncmFunction == null || ncmConnection == null) {
                // Não impede o iAP2; só fica registrado que o link IP não subiria.
                recorder.record(Stage.NCM_LINK_UP, Outcome.FAILED, "função NCM indisponível")
            } else {
                try {
                    opened += NcmUsbBridge.open(ncmConnection, ncmFunction, ::diagnostic)
                    ok(Stage.NCM_LINK_UP, "iface=${ncmFunction.data.id}")
                } catch (error: Exception) {
                    recorder.record(Stage.NCM_LINK_UP, Outcome.FAILED, error.javaClass.simpleName)
                }
            }

            val mux = UsbMuxHost.open(pipe, onDiagnostic = ::diagnostic)
            opened += mux

            // ── 4. lockdown ───────────────────────────────────────────────
            val pairing = LockdownPairingClient(mux)

            // Quem está no cabo, antes do "Confiar neste computador?": nome e modelo
            // aparecem mesmo que a confiança seja recusada depois. O nome vai para a
            // tela; o log leva só modelo e iOS (ver IphoneDeviceInfo).
            val phone = pairing.readDeviceInfo(LABEL)
            OalLog.i(TAG, phone.logLine())
            if (!phone.isEmpty) onStatus("CarPlay: " + phone.uiLabel())
            val saved = store.load()
            var record = saved ?: pairNew(pairing) ?: run {
                fail(Stage.LOCKDOWN_PAIRED, "o iPhone não confiou na central")
                return
            }
            ok(Stage.LOCKDOWN_PAIRED, if (saved != null) "registro guardado" else "emparelhado agora")

            val carKit = LockdownCarKitClient(mux)
            val carkitStream = try {
                carKit.open(record, LABEL)
            } catch (error: Exception) {
                if (saved == null || !isStalePairRecord(error)) throw error
                // Outro iPhone, ou a confiança foi revogada: começa de novo.
                OalLog.i(TAG, "registro de emparelhamento recusado; emparelhando de novo")
                store.clear()
                record = pairNew(pairing) ?: run {
                    fail(Stage.LOCKDOWN_PAIRED, "o iPhone não confiou na central")
                    return
                }
                carKit.open(record, LABEL)
            }
            opened += carkitStream

            // ── 5. iAP2 ───────────────────────────────────────────────────
            val session = Iap2Session.open(
                carkitStream,
                onTrace = { OalLog.i(TAG, it) },
            )
            opened += session
            Iap2IdentificationClient(session).identify(identification(), STEP_TIMEOUT_MS)
            ok(Stage.IAP2_IDENTIFIED)

            val identity = VmfiInstaller.provider(appContext).identity()
            try {
                Iap2MfiAuthenticationClient(identity).run(session, STEP_TIMEOUT_MS) { OalLog.i(TAG, it) }
                ok(Stage.IAP2_AUTH_ACCEPTED, "identidade=${identity.label}")
                onStatus("CarPlay: o iPhone aceitou a identidade")
            } catch (error: Iap2MfiAuthenticationException) {
                val refused = error.message.orEmpty().contains("AuthenticationFailed")
                if (refused && !identity.isAuthorized) {
                    recorder.record(Stage.IAP2_AUTH_SENT, Outcome.REJECTED_AS_EXPECTED, "rx=0xaa04")
                    reached = Stage.IAP2_AUTH_SENT
                    onStatus("CarPlay: o iPhone respondeu até a autenticação (identidade de teste recusada)")
                } else {
                    fail(Stage.IAP2_AUTH_SENT, error.message ?: "MFi falhou")
                }
            }
        } catch (error: Exception) {
            // Cabo puxado no meio chega aqui como IOException do link: é o fim
            // do teste, não um defeito — o resumo diz até onde foi.
            recorder.record(reached, Outcome.FAILED, "${error.javaClass.simpleName}: ${error.message}")
            onStatus("CarPlay: interrompido depois de ${reached.name}")
        } finally {
            for (resource in opened.asReversed()) {
                try { resource.close() } catch (_: Exception) { }
            }
            recorder.finish(reached)
        }
    }

    /** Pede o "Confiar neste computador?"; `null` se o usuário recusou ou não respondeu. */
    private fun pairNew(client: LockdownPairingClient): LockdownPairRecord? {
        onStatus("CarPlay: toque em \"Confiar\" no iPhone")
        return try {
            client.pair(
                label = LABEL,
                hostId = UUID.randomUUID().toString().uppercase(),
                systemBuid = UUID.randomUUID().toString().uppercase(),
                totalTimeoutMillis = PAIR_TIMEOUT_MS,
                isCancelled = { cancelled.get() },
            ).pairRecord.also(store::save)
        } catch (error: LockdownPairingException) {
            OalLog.w(TAG, "emparelhamento não concluído: ${error.message}")
            null
        }
    }

    /** A identidade do acessório mora no [CarPlayAccessory]: um nome, três canais. */
    private fun identification() = CarPlayAccessory.identification(store.accessorySerial())

    private fun diagnostic(line: String) = OalLog.i(TAG, line)

    companion object {
        private const val TAG = "CarPlayProbe"

        /** Nome que o iPhone mostra para a central. Definido no [CarPlayAccessory]. */
        const val LABEL = CarPlayAccessory.LABEL

        private const val PAIR_TIMEOUT_MS = 90_000L
        private const val STEP_TIMEOUT_MS = 30_000L
    }
}
