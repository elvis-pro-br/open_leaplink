package com.leaplink.app.diagnostics.carplay

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import com.leaplink.app.BuildConfig
import com.leaplink.app.diagnostics.OalLog
import com.leaplink.app.transport.usb.carplay.network.CarPlayVpnService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Sondagem do caminho de VPN do CarPlay com fio — a resposta a "esta central deixa?".
 *
 * Duas fases, deliberadamente separadas:
 *
 * - **Silenciosa** ([onLoggingStarted]): só leitura — `VpnService.prepare`, se há
 *   atividade de consentimento, se já existe outra VPN ativa. Nada de túnel, nada
 *   de UI, microssegundos, uma vez por processo, fora da thread principal. Vai no
 *   caminho normal de log para gerar telemetria de todo aparelho que ligar os logs.
 * - **Interativa** ([consentIntent] + [runTunnelProbe]): pede o consentimento e
 *   levanta o túnel de verdade por um instante. Só no botão da tela de diagnóstico,
 *   com o app em primeiro plano, e o túnel é fechado na mesma chamada.
 *
 * O túnel da sondagem é escopado ao próprio UID como o da sessão
 * ([CarPlayVpnService.probeTunnel]) e nunca convive com uma sessão viva.
 */
internal object CarPlayVpnProbe {
    private const val TAG = "CarPlayVpnDiag"
    private const val BIND_TIMEOUT_MS = 5_000L

    private val lock = Any()
    private var silentStarted = false
    @Volatile private var silentReport: CarPlayVpnProbeReport? = null

    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "carplay-vpn-probe").apply { isDaemon = true }
    }

    /** Chamado quando os logs são ligados. Repete o resultado em arquivos novos. */
    fun onLoggingStarted(context: Context) {
        synchronized(lock) {
            silentReport?.let { cached ->
                cached.checks.forEach(::logCheck)
                OalLog.i(TAG, cached.logLine())
                return
            }
            if (silentStarted) return
            silentStarted = true
        }
        val app = context.applicationContext
        worker.execute {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            OalLog.i(TAG, "probe_version=1 event=start phase=silent sdk=${Build.VERSION.SDK_INT} " +
                "app=${BuildConfig.VERSION_NAME} package=${app.packageName}")
            val backend = AndroidBackend(app, consentGranted = null, consentDetail = "NOT_REQUESTED")
            val report = try {
                CarPlayVpnProbeRunner.run(backend, CarPlayVpnProbeRunner.SILENT_IDS, ::logCheck)
            } finally {
                backend.close()
            }
            silentReport = report
            OalLog.i(TAG, report.logLine())
        }
    }

    /**
     * A Intent de consentimento, ou null se já concedido. Quem lança é a UI, que tem
     * Activity; lançar é a prova de que a tela existe — resolver é só indício.
     */
    fun consentIntent(context: Context): Intent? = try {
        CarPlayVpnService.prepare(context)
    } catch (failure: Exception) {
        OalLog.w(TAG, "probe_version=1 event=prepare_failed failureClass=${failure.javaClass.simpleName}")
        null
    }

    /**
     * Fase interativa: roda a sequência completa fora da thread principal e entrega o
     * relatório. [consentGranted] é o resultado da tela de consentimento (null quando
     * não precisou ser pedida), e [consentDetail] o código do que aconteceu lá —
     * `GRANTED`, `DENIED` ou [CarPlayVpnProbeReport.ACTIVITY_NOT_FOUND].
     */
    fun runTunnelProbe(
        context: Context,
        consentGranted: Boolean?,
        consentDetail: String,
        onReport: (CarPlayVpnProbeReport) -> Unit,
    ) {
        val app = context.applicationContext
        worker.execute {
            OalLog.i(TAG, "probe_version=1 event=start phase=tunnel consent_detail=" +
                sanitizeProbeDetail(consentDetail))
            val backend = AndroidBackend(app, consentGranted, consentDetail)
            val report = try {
                CarPlayVpnProbeRunner.run(backend, CarPlayVpnProbeRunner.FULL_IDS, ::logCheck)
            } finally {
                backend.close()
            }
            OalLog.i(TAG, report.logLine())
            runCatching { onReport(report) }
        }
    }

    private fun logCheck(check: CarPlayVpnProbeCheck) {
        if (check.status == CarPlayVpnProbeStatus.FAIL) OalLog.w(TAG, check.logLine())
        else OalLog.i(TAG, check.logLine())
    }

    /**
     * A fronteira Android. Só o [CarPlayVpnProbeRunner] e o relatório são testáveis na
     * JVM; aqui mora o que precisa de Context, ConnectivityManager e do serviço ligado.
     */
    private class AndroidBackend(
        private val context: Context,
        private val consentGranted: Boolean?,
        private val consentDetail: String,
    ) : CarPlayVpnProbeBackend {
        private var bound = false
        private val latch = CountDownLatch(1)
        @Volatile private var service: CarPlayVpnService? = null

        private val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                service = (binder as? CarPlayVpnService.LocalBinder)?.service
                latch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                service = null
            }

            override fun onBindingDied(name: ComponentName?) {
                service = null
                latch.countDown()
            }

            override fun onNullBinding(name: ComponentName?) {
                service = null
                latch.countDown()
            }
        }

        override fun check(id: CarPlayVpnProbeId): CarPlayVpnProbeCheck = when (id) {
            CarPlayVpnProbeId.CONSENT_ACTIVITY -> consentActivity()
            CarPlayVpnProbeId.ACTIVE_VPN -> activeVpn()
            CarPlayVpnProbeId.CONSENT_GRANTED -> when (consentGranted) {
                null -> result(id, CarPlayVpnProbeStatus.SKIP, consentDetail)
                true -> result(id, CarPlayVpnProbeStatus.PASS, consentDetail)
                false -> result(id, CarPlayVpnProbeStatus.FAIL, consentDetail)
            }
            CarPlayVpnProbeId.TUN_IPV6_LINK_LOCAL -> tunnel(id, CarPlayVpnService.ProbeShape.CARPLAY_IPV6)
            CarPlayVpnProbeId.TUN_IPV4_FALLBACK -> tunnel(id, CarPlayVpnService.ProbeShape.IPV4_FALLBACK)
        }

        private fun consentActivity(): CarPlayVpnProbeCheck {
            val id = CarPlayVpnProbeId.CONSENT_ACTIVITY
            val intent = CarPlayVpnService.prepare(context)
                ?: return result(id, CarPlayVpnProbeStatus.PASS, "ALREADY_PREPARED")
            val resolved = runCatching {
                context.packageManager.resolveActivity(intent, 0)?.activityInfo?.packageName
            }.getOrNull()
            val declared = intent.component?.packageName
            return when {
                resolved != null -> result(id, CarPlayVpnProbeStatus.PASS, resolved)
                // Em Android 11+ a filtragem de pacotes pode esconder quem atende, então um
                // componente declarado ainda vale como indício — o lançamento decide.
                declared != null -> result(id, CarPlayVpnProbeStatus.PASS, "UNRESOLVED.$declared")
                else -> result(id, CarPlayVpnProbeStatus.FAIL, CarPlayVpnProbeReport.ACTIVITY_NOT_FOUND)
            }
        }

        @Suppress("DEPRECATION") // allNetworks: uma VPN inativa não aparece na rede ativa.
        private fun activeVpn(): CarPlayVpnProbeCheck {
            val id = CarPlayVpnProbeId.ACTIVE_VPN
            val manager = context.getSystemService(ConnectivityManager::class.java)
                ?: return result(id, CarPlayVpnProbeStatus.SKIP, "NO_CONNECTIVITY_SERVICE")
            val count = manager.allNetworks.count { network ->
                manager.getNetworkCapabilities(network)
                    ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }
            return if (count == 0) result(id, CarPlayVpnProbeStatus.PASS, "NONE")
            else result(id, CarPlayVpnProbeStatus.FAIL, "ACTIVE_$count")
        }

        private fun tunnel(
            id: CarPlayVpnProbeId,
            shape: CarPlayVpnService.ProbeShape,
        ): CarPlayVpnProbeCheck {
            if (consentGranted == false) return result(id, CarPlayVpnProbeStatus.SKIP, "NO_CONSENT")
            val vpn = awaitService() ?: return result(id, CarPlayVpnProbeStatus.FAIL, "SERVICE_BIND_FAILED")
            return when (val outcome = vpn.probeTunnel(shape)) {
                CarPlayVpnService.ProbeResult.Established -> result(id, CarPlayVpnProbeStatus.PASS, "ESTABLISHED")
                CarPlayVpnService.ProbeResult.Busy -> result(id, CarPlayVpnProbeStatus.SKIP, "SESSION_ACTIVE")
                is CarPlayVpnService.ProbeResult.Refused -> result(id, CarPlayVpnProbeStatus.FAIL, outcome.failureClass)
            }
        }

        private fun awaitService(): CarPlayVpnService? {
            service?.let { return it }
            if (!bound) {
                bound = try {
                    context.bindService(
                        Intent(context, CarPlayVpnService::class.java),
                        connection,
                        Context.BIND_AUTO_CREATE,
                    )
                } catch (failure: Exception) {
                    OalLog.w(TAG, "probe_version=1 event=bind_failed failureClass=${failure.javaClass.simpleName}")
                    false
                }
                if (!bound) return null
            }
            return try {
                if (latch.await(BIND_TIMEOUT_MS, TimeUnit.MILLISECONDS)) service else null
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                null
            }
        }

        private fun result(id: CarPlayVpnProbeId, status: CarPlayVpnProbeStatus, detail: String) =
            CarPlayVpnProbeCheck(id, status, detail = detail)

        /** Desligar sempre: o serviço só existe enquanto a sondagem precisa dele. */
        fun close() {
            if (!bound) return
            bound = false
            runCatching { context.unbindService(connection) }
            service = null
        }
    }
}
