package com.leaplink.app.transport.usb.carplay

import com.leaplink.app.diagnostics.OalLog
import com.leaplink.app.input.TouchForwarder
import com.leaplink.app.transport.usb.carplay.CarPlayHandshake.Outcome
import com.leaplink.app.transport.usb.carplay.CarPlayHandshake.Stage
import java.io.Closeable
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.CountDownLatch

/**
 * O que o coordenador precisa que alguém faça por ele.
 *
 * A implementação real é USB e Android puro (ver `CarPlayUsbWiredStack`), e por
 * isso não é testável na JVM. O que **é** testável — e é onde os defeitos de campo
 * moram — é a **ordem**: o que precede o quê, o que bloqueia, e o que é desmontado
 * em qual sequência quando o cabo é puxado no meio. Essa parte fica no
 * [CarPlaySessionCoordinator], contra esta costura.
 */
interface CarPlayWiredStack {
    /**
     * O consentimento de VPN já foi concedido? Sem ele o `establish()` devolve null
     * e a sessão morreria no meio da montagem, depois de já ter reenumerado o
     * iPhone — por isso a pergunta vem **antes** de tocar no cabo.
     */
    fun hasVpnConsent(): Boolean

    /** O Android Auto está em sessão? Então o CarPlay não entra. Um cabo, um protocolo. */
    fun isAndroidAutoActive(): Boolean

    /**
     * Passos 1 a 5: permissão USB (com a carência implícita), configuração CarPlay,
     * USBMUX, NCM, lockdown e o `com.apple.carkit.service` com o iAP2 em pé.
     *
     * Lança em qualquer falha. Cada degrau vencido é anunciado por [onStage], que é
     * o que mantém a telemetria da sessão **com a mesma forma** da telemetria da
     * sondagem (`CarPlayHandshake.Stage`) — um log, duas origens.
     *
     * Pode bloquear por dezenas de segundos: o "Confiar neste computador?" é humano.
     */
    fun bringUp(isCancelled: () -> Boolean, onStage: (Stage, String?) -> Unit): Session

    /** O link vivo. Fechar desmonta tudo o que [bringUp] abriu, na ordem inversa. */
    interface Session : Closeable {
        /**
         * Para onde o toque da tela vai enquanto esta sessão vive, ou `null` antes de a
         * mídia subir. É o mesmo [TouchForwarder] que o Android Auto usa, de propósito:
         * a tela de projeção não precisa saber qual protocolo está ativo.
         */
        fun touchForwarder(): TouchForwarder? = null

        /**
         * Modo noturno da central (o mesmo sinal da LeapOS que vai ao AA). Guardado
         * e reaplicado a cada sessão de mídia nova: o aviso pode chegar antes de o
         * iPhone abrir o AirPlay.
         */
        fun setNightMode(night: Boolean) {}

        /** Troca a área de visualização do CarPlay (tela cheia ou com barras). Escreve no socket. */
        fun updateViewArea(index: Int, count: Int) {}

        /** Tecla de mídia (índice do HID de mídia, ver `CarPlayKeys`). Escreve no socket. */
        fun sendMediaKey(index: Int) {}

        /** Abre a Siri, como a tecla de voz do volante. Escreve no socket. */
        fun invokeSiri() {}

        /**
         * Sobe o túnel e o listener AirPlay no [linkLocal], e devolve a **porta real**
         * que o listener conseguiu. Pode não ser a 7000: se ela estiver ocupada, o
         * seletor pega outra — e é por isso que esta porta precisa chegar ao `0x4301`
         * em vez de ser presumida.
         */
        fun attachAirPlay(linkLocal: String): Int

        /**
         * Identificação, prova MFi, assinaturas e o `0x4301` com a porta real; depois
         * **bloqueia**, sendo o único leitor do iAP2, até o cabo cair ou
         * [Session.close] ser chamado.
         *
         * [onStage] recebe os degraus de dentro da sessão, inclusive os do AirPlay
         * (`AIRPLAY_PAIRED`, `AUTH_SETUP_SENT`, `VIDEO_FIRST_FRAME`): é o
         * `CARPLAY_START_SENT` vindo por aqui que faz o coordenador publicar
         * [CarPlaySessionState.Active], e não o retorno desta chamada — que só
         * acontece quando a sessão termina. [onMedia] diz em que ponto a mídia está,
         * **nos dois sentidos**: ela avança e também volta (a tela caiu e o iPhone
         * ainda não reabriu). Os dois podem chegar de qualquer thread.
         *
         * Se o transporte ou a mídia se perdem com o iAP2 ainda vivo, a pilha encerra
         * o controle e esta chamada **lança** a causa — é isso que impede o
         * coordenador de manter `Active` sobre um túnel que já caiu.
         */
        fun runControl(
            linkLocal: String,
            airPlayPort: Int,
            onStage: (Stage, String?) -> Unit,
            onMedia: (CarPlayMediaProgress) -> Unit,
        )
    }
}


/**
 * Até onde a mídia chegou, com o controle já de pé. A ordem é a do caminho até a
 * tela; a pilha pode **voltar** (a tela caiu e o iPhone ainda não reabriu), e a UI
 * precisa ver isso para não mostrar uma projeção que não existe.
 */
enum class CarPlayMediaProgress {
    /** `0x4301` enviado; o iPhone ainda não abriu o AirPlay. */
    CONTROL_ONLY,

    /** Pair-verify concluído: o canal AirPlay cifrado está de pé. */
    AIRPLAY_PAIRED,

    /** `RECORD` recebido: fluxos negociados, mídia a caminho. */
    MEDIA_NEGOTIATED,

    /** Primeiro quadro **desenhado** na tela — não decifrado, não entregue: desenhado. */
    PROJECTING,

    /** Wireless media stopped; the active-session recovery window is still open. */
    RECONNECTING,
}

sealed interface CarPlaySessionState {
    data object Idle : CarPlaySessionState
    data object Starting : CarPlaySessionState

    /** Falta o consentimento de VPN. A UI tem de pedi-lo; o coordenador não tem Activity. */
    data object AwaitingVpnConsent : CarPlaySessionState

    /** Não é falha: é uma condição do carro (Android Auto em sessão, por exemplo). */
    data class Blocked(val reason: String) : CarPlaySessionState

    /**
     * Montado: o iPhone sabe a porta do AirPlay e o controle está vivo. **Não**
     * significa vídeo: isso é [media] = [CarPlayMediaProgress.PROJECTING].
     */
    data class Active(
        val airPlayPort: Int,
        val media: CarPlayMediaProgress = CarPlayMediaProgress.CONTROL_ONLY,
    ) : CarPlaySessionState

    /** Parou em [stage]; [failureClass] é a classe da exceção, nunca a mensagem. */
    data class Failed(val stage: Stage, val failureClass: String) : CarPlaySessionState

    /** Terminou de propósito (cabo removido, `stop()`, ou o controle encerrou). */
    data object Stopped : CarPlaySessionState
}

/**
 * O coordenador da sessão CarPlay com fio — a fase 6.
 *
 * É ele que transforma as peças das fases 1 a 5 em sessão: pergunta o que precisa
 * ser perguntado **antes** de mexer no cabo, monta na ordem certa, informa a porta
 * real ao iPhone, e desmonta em ordem inversa quando acaba.
 *
 * ## As regras que ele existe para garantir
 *
 * 1. **Uma por vez.** O pedido `0x52` reenumera o iPhone: o aparelho que volta ao
 *    barramento não pode disparar uma segunda montagem por cima da primeira.
 *    [start] devolve `false` se já há uma rodando — **antes** de qualquer pergunta,
 *    para um `start()` repetido não publicar `Blocked` sobre a sessão viva.
 * 2. **Perguntar antes de reenumerar.** Consentimento de VPN e Android Auto ativo
 *    são checados com o cabo ainda intocado.
 * 3. **A porta é descoberta, não presumida.** O `0x4301` leva a porta real.
 * 4. **Um só dono do desmonte.** A sessão é fechada uma vez, por quem chegar
 *    primeiro (o worker no fim, ou o fechador disparado pelo [stop]); quem chega
 *    depois **espera** o fechamento terminar. O worker só libera a próxima sessão
 *    depois disso — nada de duas desmontagens intercaladas, nem montagem nova com o
 *    USB ainda preso pela velha.
 * 5. **Nenhum degrau depois do cancelamento.** A geração é conferida sob a mesma
 *    trava que publica a sessão, e de novo antes do `attachAirPlay` e do
 *    `runControl`: um `stop()` que chega entre dois degraus nunca deixa o seguinte
 *    abrir recurso.
 *
 * ## `stop()` não bloqueia
 *
 * O fechamento real pode esperar threads e codec por segundos. O [stop] publica
 * `Stopped`, cancela, e entrega o fechamento a [closer] — nunca na thread de quem
 * chamou, que pode ser a principal.
 *
 * ## Geração
 *
 * Todo callback carrega a geração em que nasceu. O que uma geração velha ainda
 * vier a publicar é descartado.
 *
 * Nada aqui toca a UI nem o `SessionManager`: o coordenador publica estado por
 * [onState] e quem integra decide o que fazer com ele.
 */
class CarPlaySessionCoordinator(
    private val stack: CarPlayWiredStack,
    private val linkLocal: String = DEFAULT_LINK_LOCAL,
    private val onState: (CarPlaySessionState) -> Unit = {},
    private val onDiagnostic: (String) -> Unit = {},
    private val newRecorder: () -> CarPlayHandshake.Recorder = { CarPlayHandshake.Recorder() },
    private val executor: Executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "leaplink-carplay-session").apply { isDaemon = true }
    },
    /** Onde o fechamento pedido por [stop] roda. Nunca a thread de quem chamou o stop. */
    private val closer: Executor = Executor { task ->
        Thread(task, "leaplink-carplay-teardown").apply { isDaemon = true }.start()
    },
    /**
     * A sessão terminou **e** o desmonte acabou: o USB, o túnel e o sink foram
     * soltos. É aqui que quem reservou recursos compartilhados os libera.
     */
    private val onFinished: () -> Unit = {},
) {
    private val lock = Any()

    /**
     * Estados publicados e ainda não entregues a [onState], em ordem.
     *
     * A entrega acontece **fora** de [lock] (R2-01): chamar o consumidor com o
     * monitor tomado criava um ciclo com o monitor de quem consulta [isRunning]
     * enquanto segura o próprio — o `CarPlayController` fazia exatamente isso. A
     * fila preserva a ordem (FIFO, um entregador por vez), então um estado velho
     * nunca chega depois do `Stopped` que o sucedeu.
     */
    private val notifyLock = Any()
    private val pendingNotifications = ArrayDeque<CarPlaySessionState>()
    private var delivering = false

    // Os três abaixo são guardados por `lock`.
    private var running = false
    private var generation = 0
    private var live: ClosingOnce? = null

    @Volatile var state: CarPlaySessionState = CarPlaySessionState.Idle
        private set

    val isRunning: Boolean get() = synchronized(lock) { running }

    /**
     * Espera a sessão terminar **e** o desmonte acabar. `true` se acabou dentro de
     * [timeoutMs]. É a parada com conclusão observável que o encerramento global
     * precisa antes de soltar decoder e áudio compartilhados (R2-02).
     */
    fun awaitStopped(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        synchronized(lock) {
            while (running) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) return false
                try {
                    (lock as Object).wait(remaining)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return !running
                }
            }
            return true
        }
    }

    /**
     * Monta a sessão. `false` se já há uma rodando — e nesse caso nada é tocado nem
     * publicado. Os bloqueios (consentimento, Android Auto) publicam estado e **não**
     * contam como sessão rodando: a próxima plugada pode tentar de novo.
     */
    fun start(): Boolean {
        var started = false
        val owner = synchronized(lock) {
            if (running) return false
            when {
                stack.isAndroidAutoActive() -> publish(CarPlaySessionState.Blocked(BLOCKED_ANDROID_AUTO))
                !stack.hasVpnConsent() -> publish(CarPlaySessionState.AwaitingVpnConsent)
                else -> {
                    running = true
                    started = true
                    publish(CarPlaySessionState.Starting)
                }
            }
            ++generation
        }
        deliverNotifications()
        if (!started) return false
        try {
            executor.execute { run(owner) }
        } catch (error: Exception) {
            // Executor recusou (desligado): não há worker, então não há sessão.
            publishIfCurrent(owner, CarPlaySessionState.Failed(Stage.ENUMERATED, error.javaClass.simpleName))
            finishRun()
            return false
        }
        return true
    }

    /**
     * Pede o fim da sessão. Idempotente; seguro de chamar de qualquer thread,
     * inclusive a principal: o fechamento vai para [closer].
     *
     * Publica `Stopped` aqui, e não no worker: a geração já mudou, então o que a
     * sessão antiga ainda vier a publicar é descartado.
     */
    fun stop() {
        val toClose = synchronized(lock) {
            if (!running) return
            // Quem pediu: no carro (17/10 00:08:20) uma sessão sem fio recém-aberta
            // foi encerrada da thread principal sem nada no log que dissesse por quê.
            onDiagnostic("carplay stop pedido thread=${Thread.currentThread().name} por=${stopCaller()}")
            ++generation
            val current = state
            if (current is CarPlaySessionState.Starting || current is CarPlaySessionState.Active) {
                publish(CarPlaySessionState.Stopped)
            }
            live.also { live = null }
        }
        deliverNotifications()
        if (toClose != null) {
            try {
                closer.execute { toClose.close() }
            } catch (_: Exception) {
                // Sem fechador, o worker fecha no fim — o controle termina quando o
                // cabo ou o iPhone encerrarem.
            }
        }
    }

    /**
     * Quem chamou, pela pilha: os pontos fora do Java, Kotlin e Android, sem este
     * método e [stop]. No APK do carro os nomes saem ofuscados; o mapping.txt do
     * build os traduz.
     */
    private fun stopCaller(): String = Throwable().stackTrace
        .drop(2)
        .filterNot { frame -> SYSTEM_FRAMES.any { frame.className.startsWith(it) } }
        .take(6)
        .joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
        .ifEmpty { "-" }
    /**
     * Uma partida que não chegou a montar (bloqueio, consentimento) não tem worker
     * para chamar [onFinished]: quem a pediu chama isto para soltar o que reservou.
     */
    fun releaseIfIdle() {
        if (!isRunning) runCatching { onFinished() }
    }

    private fun isCurrent(owner: Int) = synchronized(lock) { generation == owner }

    private fun run(owner: Int) {
        val recorder = newRecorder()
        val recordLock = Any()
        var reached = Stage.ENUMERATED
        var mine: ClosingOnce? = null
        fun record(stage: Stage, detail: String?) = synchronized(recordLock) {
            recorder.record(stage, Outcome.OK, detail)
            // Os degraus do AirPlay chegam de outras threads e fora de ordem com os do
            // controle: "alcançado" é o mais avançado, não o último a chegar.
            if (stage.ordinal > reached.ordinal) reached = stage
        }
        try {
            val session = stack.bringUp(
                isCancelled = { !isCurrent(owner) },
                onStage = ::record,
            )
            val wrapped = ClosingOnce(session)
            mine = wrapped
            // Publicar a sessão e conferir a geração são um passo só: um stop() que
            // chegue depois disto a encontra; um que chegou antes a deixa órfã — e
            // quem a fecha é o finally.
            val published = synchronized(lock) {
                if (generation == owner) {
                    live = wrapped
                    true
                } else {
                    false
                }
            }
            if (!published) return

            val port = session.attachAirPlay(linkLocal)
            onDiagnostic("carplay airplay listener up port=$port linkLocal=$linkLocal")
            if (!isCurrent(owner)) return

            // Só agora o iPhone pode saber onde conectar: antes disto não havia porta.
            // O 0x4301 chega como estágio de dentro do runControl, que fica bloqueado
            // até o fim da sessão — então é ele que publica Active, não o retorno.
            session.runControl(
                linkLocal,
                port,
                onStage = { stage, detail ->
                    record(stage, detail)
                    if (stage == Stage.CARPLAY_START_SENT) {
                        publishIfCurrent(owner, CarPlaySessionState.Active(port))
                    }
                },
                onMedia = { progress ->
                    synchronized(lock) {
                        val current = state
                        if (generation == owner && current is CarPlaySessionState.Active && current.media != progress) {
                            publish(current.copy(media = progress))
                        }
                    }
                    deliverNotifications()
                },
            )

            // runControl voltou sem lançar: o controle acabou em ordem — cabo fora, ou stop().
            publishIfCurrent(owner, CarPlaySessionState.Stopped)
        } catch (error: Throwable) {
            val failureClass = error.javaClass.simpleName
            val stage = synchronized(recordLock) {
                recorder.record(reached, Outcome.FAILED, failureClass)
                reached
            }
            OalLog.w(TAG, "carplay session stopped stage=${stage.name} failureClass=$failureClass")
            // Cabo puxado / iPhone suspenso: a leitura do transporte morre como
            // DeviceUnavailable ou TransportLost. Já tendo projetado, isso é fim
            // normal de sessão, não defeito — e não deve bloquear a retentativa como
            // um Failed faria. Só vale depois do vídeo: antes dele, device unavailable
            // é falha de montagem de verdade. Erro de decoder e afins seguem Failed
            // (R3-09), que o controlador pode recuperar. A classe fica no log acima.
            val endedByCableOrTransport = reached.ordinal >= Stage.VIDEO_FIRST_FRAME.ordinal &&
                (error is CarPlayUsbException.DeviceUnavailable || error is CarPlayTransportLostException)
            if (endedByCableOrTransport) {
                publishIfCurrent(owner, CarPlaySessionState.Stopped)
            } else {
                publishIfCurrent(owner, CarPlaySessionState.Failed(stage, failureClass))
            }
        } finally {
            synchronized(lock) { if (live === mine) live = null }
            // Fecha, ou espera quem já está fechando terminar: só então a próxima
            // sessão pode montar.
            mine?.close()
            synchronized(recordLock) { recorder.finish(reached) }
            finishRun()
        }
    }

    /** Fim de verdade: desmonte acabado. Acorda [awaitStopped] e avisa [onFinished]. */
    private fun finishRun() {
        synchronized(lock) {
            running = false
            (lock as Object).notifyAll()
        }
        runCatching { onFinished() }
        // Um coordenador é de sessão única (o controlador cria outro a cada tentativa):
        // desligar o executor aqui evita acumular a thread leaplink-carplay-session a
        // cada reconexão/falha (R3-06). shutdown() não interrompe esta tarefa; a thread
        // sai quando run() retorna. Um start() posterior neste mesmo objeto é recusado.
        (executor as? java.util.concurrent.ExecutorService)?.let { runCatching { it.shutdown() } }
    }

    /**
     * Registra o estado e o enfileira para [onState]. Chamado sempre com `lock`
     * tomado — e por isso **não** chama o consumidor: quem publica chama
     * [deliverNotifications] depois de soltar o monitor.
     */
    private fun publish(next: CarPlaySessionState) {
        state = next
        onDiagnostic("carplay session state=${describe(next)}")
        synchronized(notifyLock) { pendingNotifications.addLast(next) }
    }

    private fun publishIfCurrent(owner: Int, next: CarPlaySessionState) {
        synchronized(lock) { if (generation == owner) publish(next) }
        deliverNotifications()
    }

    /**
     * Entrega o que estiver pendente, em ordem, sem nenhum monitor deste objeto
     * tomado durante a chamada a [onState]. Um entregador por vez: quem chega com
     * outro já entregando só volta — o que ele enfileirou sai na vez certa.
     */
    private fun deliverNotifications() {
        while (true) {
            val next = synchronized(notifyLock) {
                if (delivering) return
                val item = pendingNotifications.removeFirstOrNull() ?: return
                delivering = true
                item
            }
            try {
                runCatching { onState(next) }
            } finally {
                synchronized(notifyLock) { delivering = false }
            }
        }
    }

    /** Só códigos: nada de endereço do telefone, porta de origem ou mensagem de exceção. */
    private fun describe(state: CarPlaySessionState): String = when (state) {
        is CarPlaySessionState.Active -> "Active(port=${state.airPlayPort},media=${state.media})"
        is CarPlaySessionState.Blocked -> "Blocked(${state.reason})"
        is CarPlaySessionState.Failed -> "Failed(${state.stage.name},${state.failureClass})"
        else -> state::class.java.simpleName
    }

    /**
     * Fecha a sessão uma vez só, e faz quem chegar depois **esperar** o fechamento
     * de quem chegou antes — o fecho atômico que a pilha sozinha não garantia.
     */
    private class ClosingOnce(private val session: CarPlayWiredStack.Session) {
        private val started = AtomicBoolean(false)
        private val done = CountDownLatch(1)

        fun close() {
            if (started.compareAndSet(false, true)) {
                try {
                    runCatching { session.close() }
                } finally {
                    done.countDown()
                }
                return
            }
            var interrupted = false
            while (true) {
                try {
                    done.await()
                    break
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    companion object {
        private const val TAG = "CarPlaySession"
        private val SYSTEM_FRAMES = listOf("java.", "kotlin.", "kotlinx.", "android.", "androidx.", "dalvik.", "com.android.")

        /**
         * O endereço do nosso lado do túnel. É um TUN só nosso, então o valor é
         * escolhido por nós (o upstream usa o mesmo `fe80::2`) e chega ao iPhone pelo
         * `0x4301` — não é descoberto nem negociado.
         */
        const val DEFAULT_LINK_LOCAL = "fe80::2"

        const val BLOCKED_ANDROID_AUTO = "ANDROID_AUTO_ACTIVE"
    }
}
