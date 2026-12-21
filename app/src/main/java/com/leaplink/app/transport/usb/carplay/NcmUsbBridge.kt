package com.leaplink.app.transport.usb.carplay

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbRequest
import android.os.Build
import com.leaplink.app.diagnostics.OalLog
import java.io.Closeable
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * O **link de dados do NCM**: move quadros Ethernet como blocos NTB16 sobre os
 * endpoints bulk. É o degrau que, de fato, sobe o IP sobre o cabo.
 *
 * O chamador abre a conexão USB com a configuração CarPlay já ativa; esta ponte
 * reivindica **só** as interfaces de controle/dados do NCM e, a partir daí, é
 * dona da conexão. Tudo aqui bloqueia e tem de rodar fora da thread principal.
 *
 * ## Por que a leitura usa request assíncrono e não `bulkTransfer`
 *
 * Este é o achado mais valioso do arquivo, e custou caro ao upstream medir.
 * `bulkTransfer()` fixa o `byte[]` numa **seção crítica do JNI** durante toda a
 * espera. Isso bloqueia o *thread flip* do GC da ART e, com ele, **todas as
 * outras transferências USB** — observado como travadas de ~0,8 s no vídeo e no
 * áudio. Por isso o bulk IN usa **um** `UsbRequest` assíncrono persistente, com
 * buffer direto. Um request que expirou **continua enfileirado**, então nada se
 * perde entre chamadas.
 *
 * Desde 28/10/2026 o bulk OUT ([UsbBulkOut]) e o endpoint de status também são
 * requests assíncronos, e o único `requestWait()` da conexão é o do
 * [UsbCompletionHub]: no C10 a escrita e o status no `bulkTransfer` ainda seguravam
 * a coleta de lixo por até ~430 ms.
 *
 * Trocar isto de volta por `bulkTransfer` "para simplificar" reintroduz a
 * travada, e ela aparece longe daqui — como gagueira de áudio e vídeo.
 *
 * ## O bulk OUT silencioso antes da sessão
 *
 * Antes do `StartCarPlaySession`, o iPhone mantém o caminho de dados do NCM em
 * NAK. O Android reporta isso como timeout (`-1`). **Não é desconexão**, e a
 * ponte não pode falhar: [send] registra uma vez e volta, deixando o pacote
 * seguinte tentar. Tratar isso como erro mataria o link exatamente na janela em
 * que ele está subindo.
 *
 * ## Entrada: ressincroniza em vez de falhar
 *
 * A remontagem dos blocos é do [NcmBlockAssembler]. Até 15/10 ela era estrita
 * (buffer sem cabeçalho NTH16 = sessão caída) e tratava o pad de pacote curto
 * como obrigatório; com o iOS 27 isso derrubava toda sessão com fio no primeiro
 * bloco alinhado. Ver o KDoc dele.
 *
 * Portado do xcertplay (`transport/NcmUsbBridge.kt`, GPL-3.0).
 */
class NcmUsbBridge internal constructor(
    private val connection: UsbDeviceConnection,
    private val outEndpoint: UsbEndpoint,
    private val inEndpoint: UsbEndpoint,
    private val statusEndpoint: UsbEndpoint?,
    private val claimedInterfaces: List<UsbInterface>,
    descriptorHostMac: ByteArray?,
    private val onDiagnostic: (String) -> Unit = {},
) : Closeable {

    private val descriptorMac = descriptorHostMac?.copyOf()

    /** MAC do host lido do descritor CDC-Ethernet, se o aparelho o expôs. */
    val hostMac: ByteArray? get() = descriptorMac?.copyOf()

    private val stateLock = Any()
    private val readLock = Any()
    private val writeLock = Any()
    private var closed = false
    private var failure: CarPlayUsbException? = null
    private var sequence = 0
    private var loggedWriteTimeout = false
    private var bulkOutAccepted = false
    private var notReadyFrames = 0
    private val frames = ArrayDeque<ByteArray>()
    private var queuedBytes = 0
    // Remonta os NTB16 do bulk IN; tolera o pad opcional e bloco danificado (DiPlay 0.2.20).
    private val blocks = NcmBlockAssembler(
        usbPacketSize = inEndpoint.maxPacketSize.takeIf { it > 0 } ?: USB_PACKET_SIZE,
        onDiagnostic = { runCatching { onDiagnostic(it) } },
        failSession = { failSession(it) },
        onNtb32 = { ntb32Format = it },
    )

    /** O iPhone fala NTB32 (o pedido de NTB16 não pegou): a saída segue o mesmo formato. */
    @Volatile private var ntb32Format: Ntb32Codec.Format? = null
    private val readBuffer = ByteArray(READ_CHUNK_BYTES)

    // Ver "por que a leitura usa request assíncrono" no KDoc da classe.
    private val directReadBuffer = ByteBuffer.allocateDirect(READ_CHUNK_BYTES)
    private var readRequest: UsbRequest? = null
    /** Leitura enfileirada ainda não colhida (guardada por `readLock`); expira e segue na fila. */
    private var readCompletion: UsbCompletionHub.Completion? = null
    private val readQueuePolicy = UsbReadQueuePolicy()
    /**
     * Modo de compatibilidade do AirPlay com fio ([CarPlayUsbCompat], 29/10/2026): o I/O da
     * 0.4.1g — escrita e status por `bulkTransfer`, leitura colhida pela [UsbRequestQueue] — e
     * **nenhum** [UsbCompletionHub], porque dois `requestWait` na conexão roubariam conclusões.
     */
    private val legacyIo = CarPlayUsbCompat.legacyUsbIo
    // O único `requestWait` desta conexão: leitura, escrita e status passam por ele.
    private val hub = if (legacyIo) null else UsbCompletionHub.forConnection(connection, "carplay-ncm-usb-reaper") {
        runCatching { onDiagnostic(it) }
    }
    private val bulkOut = hub?.let { UsbBulkOut(connection, outEndpoint, it) }
    private val legacyReads = if (legacyIo) UsbRequestQueue(connection) else null
    /** Só no modo de compatibilidade: a leitura enfileirada na [legacyReads] (guardado por `readLock`). */
    private var legacyReadQueued = false
    @Volatile private var statusRequest: UsbRequest? = null

    // Antes da thread de status: ela usa os dois assim que nasce.
    private val networkLock = ReentrantLock()
    private val networkChanged = networkLock.newCondition()
    private var networkConnected = false // guardado por `networkLock`
    /** O iPhone já trocou quadros conosco (um envio aceito ou um quadro recebido). */
    private var dataPathLive = false // guardado por `networkLock`

    private val trace = NcmFrameTrace(TAG)

    private val statusRunning = AtomicBoolean(statusEndpoint != null)
    private val statusThread = statusEndpoint?.let { endpoint ->
        Thread({ drainStatus(endpoint) }, "carplay-ncm-status-in").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * Bloco de saída reaproveitado (guardado por `writeLock`): cabeçalho NTB, quadro e pad são
     * montados aqui e saem pelo [bulkOut] sem nenhum array novo por pacote (28/10/2026).
     */
    private var txBlock = ByteArray(TX_INITIAL_BYTES)

    /** Empacota um quadro Ethernet num bloco NTB16 (ou NTB32) e escreve no bulk OUT. */
    fun send(frame: ByteArray, timeoutMillis: Int) = synchronized(writeLock) {
        val format = ntb32Format
        val index = datagramIndex(format)
        ensureTx(index + frame.size)
        frame.copyInto(txBlock, index)
        deliver(format, frame.size, timeoutMillis)
    }

    /**
     * Monta o quadro Ethernet IPv6 ([destinationMac], [sourceMac], [ipv6] de [offset] a
     * [offset]+[length]) direto no bloco de saída: o caminho de cada pacote do túnel, sem as
     * cópias de `copyOf` + `EthernetIpv6Codec.build` + `Ntb16Codec.build`.
     */
    fun sendIpv6(
        destinationMac: ByteArray,
        sourceMac: ByteArray,
        ipv6: ByteArray,
        offset: Int,
        length: Int,
        timeoutMillis: Int,
    ) = synchronized(writeLock) {
        require(destinationMac.size == ETHERNET_MAC_BYTES && sourceMac.size == ETHERNET_MAC_BYTES)
        val format = ntb32Format
        val index = datagramIndex(format)
        ensureTx(index + ETHERNET_HEADER_BYTES + length)
        destinationMac.copyInto(txBlock, index)
        sourceMac.copyInto(txBlock, index + ETHERNET_MAC_BYTES)
        txBlock[index + 12] = 0x86.toByte()
        txBlock[index + 13] = 0xDD.toByte()
        ipv6.copyInto(txBlock, index + ETHERNET_HEADER_BYTES, offset, offset + length)
        deliver(format, ETHERNET_HEADER_BYTES + length, timeoutMillis)
    }

    private fun datagramIndex(format: Ntb32Codec.Format?) =
        if (format != null) Ntb32Codec.DATAGRAM_INDEX else Ntb16Codec.DATAGRAM_INDEX

    /** Chamar com `writeLock`. Cabe o bloco e o byte de pad. */
    private fun ensureTx(blockBytes: Int) {
        if (txBlock.size < blockBytes + 1) txBlock = ByteArray(maxOf(blockBytes + 1, txBlock.size * 2))
    }

    /** Chamar com `writeLock`, com o quadro já em `txBlock` a partir do índice de [format]. */
    private fun deliver(format: Ntb32Codec.Format?, frameLength: Int, timeoutMillis: Int) {
        checkOpen()
        require(timeoutMillis > 0) { "timeoutMillis tem de ser positivo" }
        val sequence = synchronized(stateLock) {
            checkOpenLocked()
            this.sequence.also { this.sequence = (this.sequence + 1) and 0xFFFF }
        }
        var blockLength = if (format != null) Ntb32Codec.encodeHeader(txBlock, frameLength, sequence, format)
            else Ntb16Codec.encodeHeader(txBlock, frameLength, sequence)
        // Ver o detalhe 2 do Ntb16Codec: múltiplo exato do pacote USB viraria pacote curto.
        if (blockLength % USB_PACKET_SIZE == 0) txBlock[blockLength++] = 0
        // DiPlay 817ff3fa (#634): até o iPhone aceitar o 1º quadro, ele recusa (NAK) o
        // bulk OUT; esperar o prazo inteiro em cada quadro atrasava cada passo do iAP2.
        // Até lá, o que não sai na hora cai após NOT_READY_WRITE_TIMEOUT_MILLIS.
        val writeTimeout = if (bulkOutAccepted) timeoutMillis else minOf(timeoutMillis, NOT_READY_WRITE_TIMEOUT_MILLIS)
        val transferred = try {
            bulkOut?.write(txBlock, 0, blockLength, writeTimeout)
                // Modo de compatibilidade: o bulkTransfer da 0.4.1g.
                ?: connection.bulkTransfer(outEndpoint, txBlock, 0, blockLength, writeTimeout)
        } catch (error: CarPlayUsbException) {
            throw failSession("escrita NCM falhou: ${error.message}", error)
        }
        trace.onTx(txBlock, datagramIndex(format), frameLength, delivered = transferred > 0)
        // Ver "o bulk OUT silencioso" no KDoc: NAK antes da sessão, não detach.
        if (transferred <= 0) {
            if (!bulkOutAccepted) notReadyFrames++
            if (!loggedWriteTimeout) {
                loggedWriteTimeout = true
                OalLog.i(TAG, "ncm bulk-out ainda não pronto; mantendo a ponte para retentar")
            }
            return
        }
        if (transferred != blockLength) {
            throw CarPlayUsbException.DeviceUnavailable(
                "escrita NCM transferiu $transferred de $blockLength bytes",
            )
        }
        if (loggedWriteTimeout) {
            loggedWriteTimeout = false
            OalLog.i(TAG, "ncm bulk-out ficou pronto")
        }
        if (!bulkOutAccepted) {
            bulkOutAccepted = true
            OalLog.i(TAG, "ncm bulk-out pronto após $notReadyFrames quadros descartados")
        }
        markDataPathLive("tx")
    }

    /** Um pacote do túnel não virou quadro (sem MAC do iPhone para unicast). Só registro. */
    fun onTunPacketDropped(ipv6: ByteArray) = trace.onTxNoPeer(ipv6)

    /**
     * Espera o caminho de dados do NCM estar **vivo**: um envio nosso aceito pelo
     * bulk OUT ou um quadro recebido do iPhone. Mantida como utilitário de diagnóstico;
     * **não** está no caminho do `0x4301`, que é enviado assim que o iPhone anuncia
     * disponibilidade (`0x4300`), como no DiPlay — ver [awaitNetworkConnected].
     */
    fun awaitDataPath(timeoutMillis: Long): Boolean {
        val deadline = System.nanoTime() + timeoutMillis * NANOS_PER_MILLISECOND
        networkLock.withLock {
            while (!dataPathLive) {
                val remainingNanos = deadline - System.nanoTime()
                if (remainingNanos <= 0 || closedForWaiters()) return false
                // Fatias de 100 ms: o close() não sinaliza esta condição.
                try {
                    networkChanged.awaitNanos(minOf(remainingNanos, DATA_PATH_POLL_NANOS))
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
            return true
        }
    }

    private fun closedForWaiters(): Boolean = synchronized(stateLock) { closed }

    /** Cópia sem trava de `dataPathLive`: depois do primeiro quadro, nenhum pacote toma o lock. */
    @Volatile private var dataPathLiveSeen = false

    private fun markDataPathLive(source: String) {
        if (dataPathLiveSeen) return
        dataPathLiveSeen = true
        val first = networkLock.withLock {
            (!dataPathLive).also {
                dataPathLive = true
                networkChanged.signalAll()
            }
        }
        if (first) OalLog.i(TAG, "ncm data path live source=$source")
    }

    /**
     * O próximo quadro Ethernet completo, ou `null` se [timeoutMillis] passar
     * sem nenhum.
     *
     * As leituras USB podem partir ou juntar blocos NTB; o remontar é interno.
     */
    /**
     * Entrega a [onFrame] os quadros Ethernet que chegarem em até [timeoutMillis], **sem
     * copiá-los**: (buffer, início, tamanho) apontam para o buffer de remontagem e só valem
     * durante a chamada. Devolve quantos entregou (0 = o prazo passou). É o caminho do
     * [com.leaplink.app.transport.usb.carplay.network.Ipv6NcmBridge] desde 28/10/2026: do USB
     * direto para o túnel, sem array por pacote. Não misturar com [recv] na mesma ponte.
     */
    fun receive(timeoutMillis: Long, onFrame: (ByteArray, Int, Int) -> Unit): Int {
        require(timeoutMillis > 0) { "timeoutMillis tem de ser positivo" }
        synchronized(readLock) {
            checkOpen()
            var delivered = 0
            while (frames.isNotEmpty()) {
                val frame = pollFrame()
                onFrame(frame, 0, frame.size)
                delivered++
            }
            if (delivered > 0) return delivered
            val deadline = System.nanoTime() + timeoutMillis * NANOS_PER_MILLISECOND
            while (true) {
                blocks.drainInPlace { buffer, start, length ->
                    trace.onRx(buffer, start, length)
                    markDataPathLive("rx")
                    onFrame(buffer, start, length)
                    delivered++
                }
                if (delivered > 0) return delivered
                val remainingNanos = deadline - System.nanoTime()
                if (remainingNanos <= 0) return 0
                val chunkLength = readChunk(
                    (remainingNanos + NANOS_PER_MILLISECOND - 1) / NANOS_PER_MILLISECOND,
                ) ?: continue
                blocks.append(readBuffer, chunkLength)
            }
        }
    }

    fun recv(timeoutMillis: Long): ByteArray? {
        require(timeoutMillis > 0) { "timeoutMillis tem de ser positivo" }
        synchronized(readLock) {
            checkOpen()
            if (frames.isNotEmpty()) return pollFrame()

            val deadline = System.nanoTime() + timeoutMillis * NANOS_PER_MILLISECOND
            while (true) {
                blocks.drain(::enqueueFrame)
                if (frames.isNotEmpty()) return pollFrame()
                val remainingNanos = deadline - System.nanoTime()
                if (remainingNanos <= 0) return null
                val chunkLength = readChunk(
                    (remainingNanos + NANOS_PER_MILLISECOND - 1) / NANOS_PER_MILLISECOND,
                ) ?: continue
                blocks.append(readBuffer, chunkLength)
            }
        }
    }

    override fun close() {
        if (!closedForWaiters()) trace.summary("close")
        statusRunning.set(false)
        val requestToClose = synchronized(stateLock) {
            if (closed) return
            closed = true
            readRequest
        }
        // Cancela a leitura e o status pendentes; as conclusões chegam pelo coletor.
        runCatching { requestToClose?.cancel() }
        runCatching { statusRequest?.cancel() }
        statusThread?.let { thread ->
            thread.interrupt()
            try {
                thread.join(STATUS_WAIT_MILLIS + 250L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        for (usbInterface in claimedInterfaces.asReversed()) {
            try {
                connection.releaseInterface(usbInterface)
            } catch (_: RuntimeException) {
                // Melhor-esforço; o close da conexão abaixo é o que vale.
            }
        }
        // O coletor para antes da conexão: ninguém fica em requestWait numa conexão fechada.
        hub?.close()
        runCatching { synchronized(writeLock) { bulkOut?.close() } }
        legacyReads?.close()
        connection.close()
        runCatching { requestToClose?.close() }
        runCatching { statusRequest?.close() }
    }

    /**
     * Espera o iPhone declarar o link de rede do NCM **conectado**
     * (`NETWORK_CONNECTION`, wValue=1, no endpoint de status).
     *
     * Teste de campo de 10/10: com o pareamento já guardado (sem "Confiar"), o
     * `0x4301` saiu 1,8 s antes dessa notificação e o iPhone nunca abriu o
     * AirPlay — 17 min parado em CONTROL_ONLY. Nas duas sessões que projetaram
     * ela tinha chegado 7–13 s antes do `0x4301`. Sem endpoint de status não há
     * como saber: volta `true` na hora, como antes.
     */
    fun awaitNetworkConnected(timeoutMillis: Long): Boolean {
        if (statusEndpoint == null) return true
        var remainingNanos = timeoutMillis * NANOS_PER_MILLISECOND
        networkLock.withLock {
            while (!networkConnected) {
                if (remainingNanos <= 0 || !statusRunning.get()) return false
                remainingNanos = try {
                    networkChanged.awaitNanos(remainingNanos)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
            return true
        }
    }

    /**
     * Drena o endpoint de status (interrupt IN).
     *
     * As notificações são raras e pequenas. A de `NETWORK_CONNECTION` alimenta
     * [awaitNetworkConnected] e é registrada a cada mudança; as outras, só a
     * primeira. Até 28/10/2026 era um `bulkTransfer` de 20 ms em laço — dezenas de seções
     * críticas do JNI por segundo, cada uma segurando a coleta de lixo do app inteiro (ver
     * [UsbCompletionHub]). Agora é um request assíncrono persistente: a notificação chega na
     * hora, sem polling.
     */
    private fun drainStatus(endpoint: UsbEndpoint) {
        val statusHub = hub ?: return legacyDrainStatus(endpoint)
        val size = endpoint.maxPacketSize.coerceAtLeast(64)
        val direct = ByteBuffer.allocateDirect(size)
        val buffer = ByteArray(size)
        var notificationsLogged = 0
        var completion: UsbCompletionHub.Completion? = null
        try {
            val request = UsbRequest()
            if (!request.initialize(connection, endpoint)) {
                request.close()
                OalLog.i(TAG, "ncm status: Android não inicializou o request; sem notificações")
                return
            }
            statusRequest = request
            while (statusRunning.get()) {
                val pending = completion ?: run {
                    direct.clear()
                    try {
                        statusHub.submit(request) { request.queue(direct) }
                    } catch (_: RuntimeException) {
                        null
                    }
                } ?: return
                completion = pending
                val done = try {
                    pending.await(STATUS_WAIT_MILLIS)
                } catch (_: InterruptedException) {
                    return
                }
                if (!done) continue
                if (pending.failed) return
                completion = null
                val transferred = direct.position()
                if (transferred <= 0) continue
                direct.flip()
                direct.get(buffer, 0, transferred)
                notificationsLogged = onStatusNotification(buffer, transferred, notificationsLogged)
            }
        } finally {
            // Quem espera o link não fica preso numa ponte que parou de drenar.
            networkLock.withLock { networkChanged.signalAll() }
        }
    }

    /** O status da 0.4.1g: `bulkTransfer` curto em laço. Só no modo de compatibilidade. */
    private fun legacyDrainStatus(endpoint: UsbEndpoint) {
        val buffer = ByteArray(endpoint.maxPacketSize.coerceAtLeast(64))
        var notificationsLogged = 0
        try {
            while (statusRunning.get()) {
                val transferred = try {
                    connection.bulkTransfer(endpoint, buffer, buffer.size, LEGACY_STATUS_POLL_TIMEOUT_MILLIS)
                } catch (_: RuntimeException) {
                    return
                }
                if (transferred <= 0) {
                    // Mais apertado enquanto o link não sobe: alguém pode estar esperando.
                    val interval = if (networkLock.withLock { networkConnected }) {
                        LEGACY_STATUS_POLL_INTERVAL_MILLIS
                    } else {
                        LEGACY_STATUS_POLL_LINK_DOWN_MILLIS
                    }
                    try {
                        Thread.sleep(interval)
                    } catch (_: InterruptedException) {
                        return
                    }
                    continue
                }
                notificationsLogged = onStatusNotification(buffer, transferred, notificationsLogged)
            }
        } finally {
            networkLock.withLock { networkChanged.signalAll() }
        }
    }

    /** Aplica e registra uma notificação de status; devolve quantas já foram registradas. */
    private fun onStatusNotification(buffer: ByteArray, transferred: Int, notificationsLogged: Int): Int {
        val connected = parseNetworkConnection(buffer, transferred)
        if (connected != null) {
            val changed = networkLock.withLock {
                (networkConnected != connected).also {
                    networkConnected = connected
                    networkChanged.signalAll()
                }
            }
            if (changed) OalLog.i(TAG, "ncm network connection=${if (connected) "up" else "down"}")
        }
        // Todas, com teto: em 15/10 só a primeira aparecia (2 bytes, "0000"), e
        // não dava para saber se o link chegou a anunciar algo depois.
        if (notificationsLogged >= MAX_LOGGED_NOTIFICATIONS) return notificationsLogged
        OalLog.i(
            TAG,
            "ncm status notification bytes=$transferred " +
                "data=${buffer.copyOf(transferred).hex(32)}",
        )
        return notificationsLogged + 1
    }

    private fun ByteArray.hex(limit: Int): String =
        take(limit).joinToString("") { byte -> "%02x".format(byte.toInt() and 0xFF) }

    /** Fila com teto duplo: por quadros e por bytes. */
    private fun enqueueFrame(frame: ByteArray) {
        if (frames.size >= MAX_QUEUED_FRAMES || queuedBytes + frame.size > MAX_QUEUED_BYTES) {
            throw failSession("a fila de quadros NCM passou dos limites")
        }
        frames.addLast(frame)
        queuedBytes += frame.size
        trace.onRx(frame)
        markDataPathLive("rx")
    }

    private fun pollFrame(): ByteArray {
        val frame = frames.removeFirst()
        queuedBytes -= frame.size
        return frame
    }

    private fun readChunk(timeoutMillis: Long): Int? {
        checkOpen()
        var acceptedFallback: UsbReadQueueResult? = null
        try {
            // Publicar e enfileirar atomicamente com close(), para o fechamento
            // não perder um request recém-criado.
            synchronized(stateLock) {
                checkOpenLocked()
                val current = readRequest ?: UsbRequest().also {
                    if (!it.initialize(connection, inEndpoint)) {
                        it.close()
                        throw failSession("Android não inicializou o request de leitura NCM")
                    }
                    readRequest = it
                }
                if (readCompletion == null && !legacyReadQueued) {
                    directReadBuffer.clear()
                    val queued = readQueuePolicy.queue(directReadBuffer, ::checkOpenLocked) { buffer ->
                        if (legacyReads != null) {
                            legacyReads.queue(current, buffer).also { legacyReadQueued = it }
                        } else {
                            checkNotNull(hub).submit(current) { current.queue(buffer) }
                                ?.also { readCompletion = it } != null
                        }
                    }
                    if (!queued.queued) {
                        throw failSession(
                            "Android não enfileirou o request de leitura NCM " +
                                "(api=${Build.VERSION.SDK_INT} " +
                                "endpoint=${describeUsbEndpoint(inEndpoint)} " +
                                "firstBytes=${queued.firstBytes} " +
                                "fallbackBytes=${queued.fallbackBytes ?: "not_attempted"})",
                        )
                    }
                    if (queued.fallbackBytes != null) acceptedFallback = queued
                }
                current
            }
        } catch (error: RuntimeException) {
            throw failSession("leitura NCM falhou", error)
        }
        // Emitido FORA do stateLock: callback de diagnóstico não pode influir na
        // fila nem no fechamento.
        acceptedFallback?.let { queued ->
            runCatching {
                onDiagnostic(
                    "NCM read queue compatibility fallback api=${Build.VERSION.SDK_INT} " +
                        "endpoint=${describeUsbEndpoint(inEndpoint)} " +
                        "firstBytes=${queued.firstBytes} fallbackBytes=${queued.fallbackBytes}",
                )
            }
        }
        try {
            if (legacyReads != null) {
                // Modo de compatibilidade: colhe como na 0.4.1g.
                val completed = try {
                    legacyReads.await(timeoutMillis.coerceAtLeast(1))
                } catch (_: TimeoutException) {
                    return null
                } ?: throw failSession("Android não devolveu o request de leitura NCM")
                if (completed !== readRequest) throw failSession("Android concluiu um request NCM inesperado")
                legacyReadQueued = false
            } else {
                val completion = checkNotNull(readCompletion)
                if (!completion.await(timeoutMillis.coerceAtLeast(1))) {
                    // Nada chegou ainda; o request segue enfileirado para a próxima
                    // chamada. Quem detecta detach/falha de verdade é o USBMUX.
                    return null
                }
                readCompletion = null
                if (completion.failed) {
                    throw failSession("Android não devolveu o request de leitura NCM (${hub?.failure})")
                }
            }
            val transferred = directReadBuffer.position()
            if (transferred <= 0) return null
            directReadBuffer.flip()
            directReadBuffer.get(readBuffer, 0, transferred)
            return transferred
        } catch (error: CarPlayUsbException) {
            throw error
        } catch (error: RuntimeException) {
            throw failSession("leitura NCM falhou", error)
        }
    }

    private fun failSession(
        message: String,
        cause: Throwable? = null,
    ): CarPlayUsbException.DeviceUnavailable {
        val error = CarPlayUsbException.DeviceUnavailable(message, cause)
        synchronized(stateLock) {
            if (failure == null) failure = error
        }
        return error
    }

    private fun checkOpen() {
        synchronized(stateLock) { checkOpenLocked() }
    }

    private fun checkOpenLocked() {
        failure?.let { throw it }
        if (closed) throw CarPlayUsbException.DeviceUnavailable("a ponte NCM está fechada")
    }

    companion object {
        private const val TAG = "NcmUsbBridge"
        // Requisições de classe do CDC NCM (bmRequestType: classe, interface).
        private const val REQUEST_TYPE_CLASS_IN = 0xA1
        private const val REQUEST_TYPE_CLASS_OUT = 0x21
        private const val GET_NTB_PARAMETERS = 0x80
        private const val SET_NTB_FORMAT = 0x84
        private const val NTB16_FORMAT = 0x0000
        private const val NTB32_SUPPORTED = 0x0002
        private const val NTB_PARAMETERS_LENGTH = 28
        private const val CONTROL_TIMEOUT_MILLIS = 1_000
        private const val READ_CHUNK_BYTES = 32 * 1024
        private const val USB_PACKET_SIZE = 512
        private const val ETHERNET_MAC_BYTES = 6
        private const val ETHERNET_HEADER_BYTES = 14
        private const val TX_INITIAL_BYTES = 2048
        /** Fatia de espera do status; também o atraso máximo para ele ver o fechamento. */
        private const val STATUS_WAIT_MILLIS = 250L
        private const val NOT_READY_WRITE_TIMEOUT_MILLIS = 20
        // Status da 0.4.1g ([legacyDrainStatus]), só no modo de compatibilidade.
        private const val LEGACY_STATUS_POLL_TIMEOUT_MILLIS = 20
        private const val LEGACY_STATUS_POLL_INTERVAL_MILLIS = 500L
        private const val LEGACY_STATUS_POLL_LINK_DOWN_MILLIS = 50L
        private const val MAX_LOGGED_NOTIFICATIONS = 20
        private const val DATA_PATH_POLL_NANOS = 100L * 1_000_000L
        private const val MAX_QUEUED_FRAMES = 256

        /**
         * `NETWORK_CONNECTION` do CDC (bmRequestType 0xA1, bNotification 0x00):
         * wValue 1 = conectado, 0 = desconectado. Qualquer outra notificação → `null`.
         */
        internal fun parseNetworkConnection(data: ByteArray, length: Int): Boolean? {
            if (length < 8) return null
            if ((data[0].toInt() and 0xFF) != 0xA1 || data[1].toInt() != 0x00) return null
            return ((data[2].toInt() and 0xFF) or ((data[3].toInt() and 0xFF) shl 8)) != 0
        }
        private const val MAX_QUEUED_BYTES = 1 shl 20
        private const val NANOS_PER_MILLISECOND = 1_000_000L

        /**
         * Reivindica e ativa as interfaces do NCM; em caso de sucesso, **assume a
         * posse da conexão**. Em caso de falha, libera tudo e fecha.
         */
        fun open(
            connection: UsbDeviceConnection,
            function: NcmFunctionDiscovery.NcmFunction,
            onDiagnostic: (String) -> Unit = {},
        ): NcmUsbBridge {
            val claimed = ArrayList<UsbInterface>(2)
            try {
                val descriptorHostMac = readNcmHostMac(connection, function.control.id)
                OalLog.i(
                    TAG,
                    "ncm descriptor hostMac=${descriptorHostMac?.macString() ?: "unavailable"}",
                )
                // A função Ethernet da Apple expõe controle e dados como
                // alternate settings do MESMO id de interface. Então ela é
                // reivindicada uma vez e trocada com setInterface — reivindicar
                // duas vezes o mesmo id falharia.
                val sameInterface = function.control.id == function.data.id
                val first = if (sameInterface) function.data else function.control
                val firstClaimed = connection.claimInterface(first, true)
                OalLog.i(
                    TAG,
                    "claim iface=${first.id}/${first.alternateSetting} " +
                        "class=${first.interfaceClass} subclass=${first.interfaceSubclass} " +
                        "proto=${first.interfaceProtocol} ok=$firstClaimed",
                )
                if (!firstClaimed) {
                    throw CarPlayUsbException.DeviceUnavailable(
                        "Android não reivindicou a interface NCM ${first.id}",
                    )
                }
                claimed.add(first)
                if (!sameInterface) {
                    val dataClaimed = connection.claimInterface(function.data, true)
                    OalLog.i(
                        TAG,
                        "claim iface=${function.data.id}/${function.data.alternateSetting} " +
                            "class=${function.data.interfaceClass} ok=$dataClaimed",
                    )
                    if (!dataClaimed) {
                        throw CarPlayUsbException.DeviceUnavailable(
                            "Android não reivindicou a interface de dados NCM ${function.data.id}",
                        )
                    }
                    claimed.add(function.data)
                }
                // O formato do NTB só pode ser escolhido com os dados ainda no alternate 0.
                requestNtb16(connection, function.control.id)
                val altSelected = connection.setInterface(function.data)
                OalLog.i(
                    TAG,
                    "setInterface iface=${function.data.id}/" +
                        "${function.data.alternateSetting} ok=$altSelected",
                )
                if (!altSelected) {
                    throw CarPlayUsbException.DeviceUnavailable(
                        "Android não selecionou o alternate setting de dados do NCM",
                    )
                }
                OalLog.i(
                    TAG,
                    "ncm status endpoint=" +
                        (function.statusIn?.address?.let { "0x${it.toString(16)}" } ?: "none"),
                )
                return NcmUsbBridge(
                    connection,
                    function.bulkOut,
                    function.bulkIn,
                    function.statusIn,
                    claimed,
                    descriptorHostMac,
                    onDiagnostic,
                )
            } catch (error: Throwable) {
                for (usbInterface in claimed.asReversed()) {
                    try {
                        connection.releaseInterface(usbInterface)
                    } catch (_: RuntimeException) {
                        // O close abaixo é o que vale.
                    }
                }
                connection.close()
                if (error is CarPlayUsbException) throw error
                throw CarPlayUsbException.DeviceUnavailable("abertura do NCM falhou", error)
            }
        }

        /**
         * Pede ao iPhone blocos NTB16, como o `cdc_ncm` do Linux faz quando o aparelho
         * também suporta NTB32. Sem o pedido, o iOS 27 mandou NTB32 ("ncmx") no C10
         * em 15/10 e nada do que ele enviou era lido. Melhor-esforço: o resultado vai
         * ao log, e o [NcmBlockAssembler] entende NTB32 se o pedido não pegar.
         */
        private fun requestNtb16(connection: UsbDeviceConnection, controlInterfaceId: Int) {
            val params = ByteArray(NTB_PARAMETERS_LENGTH)
            val read = connection.controlTransfer(
                REQUEST_TYPE_CLASS_IN, GET_NTB_PARAMETERS, 0, controlInterfaceId,
                params, params.size, CONTROL_TIMEOUT_MILLIS,
            )
            val formats = if (read >= 4) {
                (params[2].toInt() and 0xFF) or ((params[3].toInt() and 0xFF) shl 8)
            } else {
                -1
            }
            val result = if (formats == -1 || formats and NTB32_SUPPORTED != 0) {
                connection.controlTransfer(
                    REQUEST_TYPE_CLASS_OUT, SET_NTB_FORMAT, NTB16_FORMAT, controlInterfaceId,
                    null, 0, CONTROL_TIMEOUT_MILLIS,
                )
            } else {
                null
            }
            OalLog.i(
                TAG,
                "ncm GET_NTB_PARAMETERS bytes=$read formatos=" +
                    (if (formats < 0) "?" else "0x${formats.toString(16)}") +
                    " SET_NTB_FORMAT(16)=" + (result?.toString() ?: "não enviado (só NTB16)"),
            )
        }

        /**
         * Lê o MAC do host na string do descritor funcional CDC-Ethernet.
         *
         * É de onde sai o MAC que [EthernetIpv6Codec.addNeighborAdvertisementTargetMac]
         * precisa anunciar. Devolve `null` quando o aparelho não expõe — e nesse
         * caso o chamador tem de inventar um MAC local.
         */
        private fun readNcmHostMac(
            connection: UsbDeviceConnection,
            controlInterfaceId: Int,
        ): ByteArray? {
            val index = ethernetMacStringIndex(connection.rawDescriptors, controlInterfaceId)
                ?: return null
            val buffer = ByteArray(256)
            val length = connection.controlTransfer(
                UsbConstants.USB_DIR_IN or UsbConstants.USB_TYPE_STANDARD,
                USB_REQUEST_GET_DESCRIPTOR,
                (USB_STRING_DESCRIPTOR_TYPE shl 8) or index,
                USB_ENGLISH_US,
                buffer,
                buffer.size,
                USB_CONTROL_TIMEOUT_MILLIS,
            )
            if (length < 4 || (buffer[1].toInt() and 0xFF) != USB_STRING_DESCRIPTOR_TYPE) {
                return null
            }
            val descriptorLength = (buffer[0].toInt() and 0xFF).coerceAtMost(length)
            if (descriptorLength < 4) return null
            val value = buffer.copyOfRange(2, descriptorLength).toString(Charsets.UTF_16LE)
            val hex = value.filter { it.digitToIntOrNull(16) != null }
            if (hex.length != 12) return null
            return ByteArray(6) { offset ->
                hex.substring(offset * 2, offset * 2 + 2).toInt(16).toByte()
            }
        }

        /** Varre os descritores crus procurando o subtipo Ethernet do CDC. */
        private fun ethernetMacStringIndex(raw: ByteArray, controlInterfaceId: Int): Int? {
            var offset = 0
            var currentInterface = -1
            while (offset + 2 <= raw.size) {
                val length = raw[offset].toInt() and 0xFF
                val type = raw[offset + 1].toInt() and 0xFF
                if (length < 2 || offset + length > raw.size) return null
                if (type == USB_INTERFACE_DESCRIPTOR_TYPE && length >= 9) {
                    currentInterface = raw[offset + 2].toInt() and 0xFF
                } else if (
                    type == CDC_FUNCTIONAL_DESCRIPTOR_TYPE &&
                    length >= 4 &&
                    currentInterface == controlInterfaceId &&
                    (raw[offset + 2].toInt() and 0xFF) == CDC_ETHERNET_SUBTYPE
                ) {
                    return (raw[offset + 3].toInt() and 0xFF).takeIf { it != 0 }
                }
                offset += length
            }
            return null
        }

        private fun ByteArray.macString(): String =
            joinToString(":") { byte -> "%02x".format(byte.toInt() and 0xFF) }

        private const val USB_INTERFACE_DESCRIPTOR_TYPE = 0x04
        private const val USB_REQUEST_GET_DESCRIPTOR = 0x06
        private const val USB_STRING_DESCRIPTOR_TYPE = 0x03
        private const val CDC_FUNCTIONAL_DESCRIPTOR_TYPE = 0x24
        private const val CDC_ETHERNET_SUBTYPE = 0x0F
        private const val USB_ENGLISH_US = 0x0409
        private const val USB_CONTROL_TIMEOUT_MILLIS = 1_000
    }
}
