package com.leaplink.app.diagnostics.cluster

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Parcel
import android.os.RemoteException
import android.os.SystemClock

/**
 * Teste C do painel: a mesma sinalização que o navegador Neusoft faz quando o mapa
 * do painel fica pronto. Pelo AutoSDK (`com.leapmotor.autosdk.server`), **uma**
 * transação 6 `setDashboardMapLoadingVisibility(false)`: "tirar o carregamento".
 * `true` ali quer dizer mostrar o carregamento, não "ligar a imagem".
 *
 * Como o Neusoft (`SystemAdapter.notifyIcuRender`), a transação só sai quando as
 * duas coisas aconteceram, em qualquer ordem: serviço conectado e primeiro quadro
 * desenhado. Também registra o callback (transação 1) como ele, mas só conta os
 * eventos: nada de posição, velocidade ou outros dados do carro vai para o log.
 *
 * Nada de 6=true, 46 ou chamadas periódicas, e nenhum "desfazer" ao fim: o estado
 * anterior do painel é desconhecido. Ao fechar, só desregistra o callback e desliga.
 * Retorno sem exceção não prova imagem no painel.
 */
class ClusterAutoSdkLink(
    context: Context,
    private val attemptId: String,
    /** Depois da transação 6, a rota de teste pelo [ClusterNaviProbe] (transações 14 e 15). */
    private val maneuvers: Boolean = false,
    /** Teste D: ao fechar, transação 6=true, devolvendo o carregamento que o teste tirou. */
    private val restoreLoading: Boolean = false,
    /**
     * Só devolver: ao conectar, transação 6=true e desliga. Para quando o app morreu com
     * a área do painel liberada e o painel ficou com o último quadro congelado.
     */
    private val restoreOnConnect: Boolean = false,
    /** Avisado quando a área foi liberada (true) ou devolvida (false) com sucesso. */
    private val onLoadingHidden: ((Boolean) -> Unit)? = null,
) {
    private val app = context.applicationContext
    private val thread = HandlerThread("cluster-autosdk").apply { start() }
    private val worker = Handler(thread.looper)
    @Volatile private var service: IBinder? = null
    private var bound = false
    private var callbackRegistered = false
    private var connected = false
    private var frameDrawn = false
    private var readySent = false
    private var released = false
    private var maneuversStarted = false
    private val callbackCounts = HashMap<Int, Int>()
    private var bindRequestedAt = 0L

    private fun log(detail: String) = ClusterTestLog.event(attemptId, "autosdk", detail)
    private fun state(text: String) = ClusterTestLog.summary(attemptId) { it.copy(autoSdk = text) }

    /** Recebe os eventos do serviço sem decodificar nada; só conta por código. */
    private val callback = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == INTERFACE_TRANSACTION) {
                reply?.writeString(CALLBACK_DESCRIPTOR)
                return true
            }
            if (code !in 1..24) return super.onTransact(code, data, reply, flags)
            data.enforceInterface(CALLBACK_DESCRIPTOR)
            val count = synchronized(callbackCounts) {
                val next = (callbackCounts[code] ?: 0) + 1
                callbackCounts[code] = next
                next
            }
            if (count == 1) log("primeiro evento do callback código=$code (conteúdo não registrado)")
            reply?.writeNoException()
            return true
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            worker.post {
                val descriptor = runCatching { binder.interfaceDescriptor }.getOrElse { "erro ${it.javaClass.simpleName}" }
                log("conectado em ${SystemClock.elapsedRealtime() - bindRequestedAt}ms: componente=${name.flattenToShortString()} " +
                    "descritor=$descriptor vivo=${binder.isBinderAlive}")
                if (released) return@post
                service = binder
                connected = true
                state("conectado")
                ClusterTestLog.summary(attemptId) { it.copy(lastConfirmedStage = "AutoSDK conectado") }
                if (restoreOnConnect) {
                    sendLoadingVisible(binder)
                    release("só devolver o carregamento")
                    return@post
                }
                registerCallback(binder)
                maybeSendReady()
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            worker.post { service = null; connected = false; callbackRegistered = false; log("desconectado ${name.flattenToShortString()}") }
        }

        override fun onBindingDied(name: ComponentName) {
            worker.post { service = null; connected = false; callbackRegistered = false; log("ligação morreu ${name.flattenToShortString()}") }
        }

        override fun onNullBinding(name: ComponentName) {
            worker.post { log("serviço devolveu binder nulo ${name.flattenToShortString()}"); state("binder nulo") }
        }
    }

    fun connect() {
        worker.post {
            val intent = Intent(ClusterOemPackages.AUTOSDK_ACTION).setPackage(ClusterOemPackages.AUTOSDK)
            bindRequestedAt = SystemClock.elapsedRealtime()
            try {
                bound = app.bindService(intent, connection, Context.BIND_AUTO_CREATE)
                log("bind solicitado: action=${ClusterOemPackages.AUTOSDK_ACTION} pacote=${ClusterOemPackages.AUTOSDK} " +
                    "BIND_AUTO_CREATE aceito=$bound")
                state(if (bound) "bind aceito, aguardando conexão" else "bind recusado")
                if (!bound) ClusterTestLog.fail(attemptId, "AutoSDK", "bindService devolveu false")
            } catch (t: Throwable) {
                ClusterTestLog.error(attemptId, "autosdk", t)
                state("bind lançou ${t.javaClass.simpleName}")
                ClusterTestLog.fail(attemptId, "AutoSDK", "bindService lançou ${t.javaClass.simpleName}")
            }
        }
    }

    /** Uma linha no registro da tentativa, pela fila da ligação. */
    fun note(detail: String) {
        worker.post { log(detail) }
    }

    /**
     * Sem imagem para mostrar (o vídeo do painel parou): volta à prévia com 6=true e
     * espera o próximo quadro para liberar a área de novo. Melhor que a tela preta que
     * ficava no painel (teste55, ao engatar P).
     */
    fun showPreviewAgain(reason: String) {
        worker.post {
            val binder = service
            if (!readySent || released || binder == null) return@post
            log("de volta à prévia: $reason")
            sendLoadingVisible(binder)
            readySent = false
            frameDrawn = false
        }
    }

    /** A Activity desenhou o primeiro quadro com a imagem. */
    fun onFrameDrawn() {
        worker.post {
            frameDrawn = true
            log("quadro desenhado recebido; conectado=$connected")
            maybeSendReady()
        }
    }

    private fun maybeSendReady() {
        if (readySent || released || !connected || !frameDrawn) return
        val binder = service ?: return
        readySent = true
        val started = SystemClock.elapsedRealtime()
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(SERVICE_DESCRIPTOR)
            data.writeInt(0) // loading=false: imagem pronta
            log("transação 6 setDashboardMapLoadingVisibility(false) enviada (int 0)")
            val handled = binder.transact(TX_LOADING_VISIBILITY, data, reply, 0)
            if (!handled) {
                log("transação 6 NÃO reconhecida (transact=false) em ${SystemClock.elapsedRealtime() - started}ms")
                state("transação 6 não reconhecida")
                ClusterTestLog.fail(attemptId, "AutoSDK", "transação 6 não reconhecida pelo serviço")
                return
            }
            reply.readException()
            log("transação 6 reconhecida, resposta sem exceção em ${SystemClock.elapsedRealtime() - started}ms " +
                "(não prova imagem no painel)")
            state("transação 6=false aceita sem exceção")
            ClusterTestLog.summary(attemptId) { it.copy(lastConfirmedStage = "AutoSDK: transação 6=false aceita") }
            onLoadingHidden?.invoke(true)
            if (maneuvers) startManeuvers()
        } catch (t: Throwable) {
            ClusterTestLog.error(attemptId, "autosdk", t)
            state("transação 6 falhou: ${t.javaClass.simpleName}")
            ClusterTestLog.fail(attemptId, "AutoSDK", "transação 6 lançou ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    /**
     * Manobra no cartão nativo do painel: transação 14 `setNaviInfo` (JSON) e, se
     * vier, 15 `setLaneInfo`. [reason] não nulo vai para o registro (mudança de
     * manobra); atualizações só de distância não são registradas uma a uma.
     */
    fun sendNavigation(naviJson: String, laneJson: String?, reason: String?) {
        worker.post {
            val binder = service
            if (binder == null || released) {
                if (reason != null) log("manobra não enviada (sem conexão): $reason")
                return@post
            }
            val started = SystemClock.elapsedRealtime()
            val naviOk = transactString(binder, TX_SET_NAVI_INFO, naviJson)
            val laneOk = laneJson?.let { transactString(binder, TX_SET_LANE_INFO, it) }
            navigationSent++
            if (reason != null || !naviOk || laneOk == false) {
                log("transação 14${if (laneJson != null) "+15" else ""}: $reason; ok=$naviOk${laneOk?.let { " faixas=$it" } ?: ""} " +
                    "em ${SystemClock.elapsedRealtime() - started}ms (total enviadas=$navigationSent)")
            }
        }
    }

    private var navigationSent = 0

    private fun transactString(binder: IBinder, code: Int, value: String): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(SERVICE_DESCRIPTOR)
            data.writeString(value)
            if (!binder.transact(code, data, reply, 0)) false else { reply.readException(); true }
        } catch (t: Throwable) {
            ClusterTestLog.error(attemptId, "autosdk", t)
            false
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    /** A rota de teste já existente; cada passo e o fim vão para o registro da tentativa. */
    private fun startManeuvers() {
        if (com.leaplink.app.diagnostics.system.ClusterNaviProbe.running) {
            log("manobras: a rota de teste já estava rodando; não iniciada de novo")
            return
        }
        maneuversStarted = true
        log("manobras: rota de teste iniciada (transações 14 e 15, ~30 s)")
        com.leaplink.app.diagnostics.system.ClusterNaviProbe.start(app) { status -> log("manobras: $status") }
    }

    /** Transação 6=true: devolve o carregamento (a prévia original do painel). */
    private fun sendLoadingVisible(binder: IBinder) {
        val started = SystemClock.elapsedRealtime()
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(SERVICE_DESCRIPTOR)
            data.writeInt(1) // loading=true: devolve o carregamento
            log("transação 6 setDashboardMapLoadingVisibility(true) enviada (int 1): devolver a prévia")
            if (!binder.transact(TX_LOADING_VISIBILITY, data, reply, 0)) {
                log("transação 6=true NÃO reconhecida")
                state("6=true não reconhecida")
                return
            }
            reply.readException()
            log("transação 6=true reconhecida, sem exceção em ${SystemClock.elapsedRealtime() - started}ms")
            state(if (readySent) "6=false e depois 6=true aceitas" else "6=true aceita (só devolver)")
            onLoadingHidden?.invoke(false)
        } catch (t: Throwable) {
            ClusterTestLog.error(attemptId, "autosdk", t)
            state("6=true falhou: ${t.javaClass.simpleName}")
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun registerCallback(binder: IBinder) {
        try {
            sendCallbackTx(binder, TX_REGISTER_CALLBACK)
            callbackRegistered = true
            log("callback registrado (transação 1)")
        } catch (t: Throwable) {
            ClusterTestLog.error(attemptId, "autosdk", t)
            log("registro do callback falhou; o teste segue sem ele")
        }
    }

    private fun sendCallbackTx(binder: IBinder, code: Int) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(SERVICE_DESCRIPTOR)
            data.writeStrongBinder(callback)
            if (!binder.transact(code, data, reply, 0)) throw RemoteException("transação $code não reconhecida")
            reply.readException()
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    /** Fim do teste: desregistra o callback e desliga. Nada de 6=true ou 46. */
    fun release(reason: String) {
        worker.post {
            if (released) return@post
            released = true
            val counts = synchronized(callbackCounts) { callbackCounts.toSortedMap().entries.joinToString { "${it.key}×${it.value}" } }
            log("encerrando ($reason): quadro=$frameDrawn conectado=$connected transação6=$readySent " +
                "eventos do callback=[${counts.ifEmpty { "nenhum" }}]")
            if (maneuversStarted && com.leaplink.app.diagnostics.system.ClusterNaviProbe.running) {
                com.leaplink.app.diagnostics.system.ClusterNaviProbe.stop()
                log("manobras: rota interrompida; o teste limpa a manobra e as faixas ao parar")
            }
            val binder = service
            if (restoreLoading) {
                if (readySent && binder != null) sendLoadingVisible(binder)
                else log("6=true não enviada (esta sessão não tinha tirado o carregamento)")
            }
            if (callbackRegistered && binder != null) {
                try {
                    sendCallbackTx(binder, TX_UNREGISTER_CALLBACK)
                    log("callback desregistrado (transação 2)")
                } catch (t: Throwable) {
                    ClusterTestLog.error(attemptId, "limpeza", t)
                }
            }
            callbackRegistered = false
            service = null
            if (bound) {
                try {
                    app.unbindService(connection)
                    log(if (restoreLoading) "unbind feito" else "unbind feito; nenhum comando de desfazer enviado (estado anterior desconhecido)")
                } catch (t: Throwable) {
                    ClusterTestLog.error(attemptId, "limpeza", t)
                }
                bound = false
            }
            thread.quitSafely()
        }
    }

    companion object {
        private const val SERVICE_DESCRIPTOR = "com.leapmotor.autosdk.server.IAutoSdkService"
        private const val CALLBACK_DESCRIPTOR = "com.leapmotor.autosdk.server.ICallback"
        private const val TX_REGISTER_CALLBACK = 1
        private const val TX_UNREGISTER_CALLBACK = 2
        private const val TX_LOADING_VISIBILITY = 6
        private const val TX_SET_NAVI_INFO = 14
        private const val TX_SET_LANE_INFO = 15
    }
}
