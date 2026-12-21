package com.leaplink.app.transport.usb.carplay.airplay

import com.leaplink.app.transport.usb.carplay.CarPlayAuthIdentity
import com.leaplink.app.transport.usb.carplay.network.TcpLiveness
import java.io.Closeable
import java.net.Socket
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Núcleo de controle das fases 3b/3c, adaptado do AirPlaySession do DiPlay (GPL-3.0).
 * A resposta M4 de pair-verify ainda é texto; o próximo pedido já é cifrado.
 * A metade de mídia entra pela mediaFactory (AirPlayMediaSession); sem ela, SETUP recebe 501.
 * Nenhum corpo, certificado, identificador do telefone ou cabeçalho entra no diagnóstico.
 *
 * ## Por que esta sessão quase nunca recusa
 *
 * O upstream responde **200** a todo pedido que não reconhece, e não condiciona
 * `/pair-setup`, `/pair-verify` nem `/auth-setup` ao estado da cifra — o
 * `/auth-setup` (MFiSAP) em texto, antes do pareamento, é uma ordem que o iPhone
 * usa. Devolver 403 a um desses casos encerra a máquina de estados do telefone
 * num ponto em que o dongle real segue adiante, e o sintoma no carro é "o
 * CarPlay não abre", sem nada no log que aponte para a causa. Então aqui não há
 * recusa inventada: 400 em corpo malformado, 501 no que a fase 5 ainda não
 * responde, 500 em falha do próprio handler, e 200 no resto.
 *
 * O preço dessa fidelidade é que o `/auth-setup` assina com a identidade MFi
 * antes de qualquer pareamento — ver `docs/PORTING-CARPLAY.md`, seção 8. O que
 * limita a exposição não é o status HTTP: é o listener existir só enquanto há
 * sessão com fio, no endereço link-local do túnel (ver `CarPlayVpnService`).
 */
class AirPlayControlSession(
    private val socket: Socket,
    private val config: AirPlayConfig,
    identity: AirPlayIdentity,
    pairings: PairingStore,
    private val mfi: CarPlayAuthIdentity,
    private val onDiagnostic: (String) -> Unit = {},
    private val onPaired: () -> Unit = {},
    private val onAuthSetupSent: () -> Unit = {},
    private val onClosed: () -> Unit = {},
    private val onAuthenticatedRequest: (RtspMessage.Request) -> RtspMessage.Response = {
        RtspMessage.Response(status = 501, statusText = "Not Implemented")
    },
    /**
     * Fábrica da metade de mídia (fases 5/6). Recebe o segredo do pair-verify e o
     * endereço do telefone, e nasce **no instante da troca de cifra** — antes disso
     * não há segredo, e depois a primeira `SETUP` já pode chegar. Sem fábrica, o que
     * é de mídia cai no 501 de [onAuthenticatedRequest].
     */
    private val mediaFactory: ((sharedSecret: ByteArray, peer: java.net.InetAddress?) -> AirPlayMediaSession)? = null,
) : Closeable {
    private val pairSetup = PairSetup(identity, pairings)
    private val pairVerify = PairVerify(identity, pairings)
    private val closed = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private var cipher: ControlCipher? = null
    private var authSetupSent = false
    @Volatile private var media: AirPlayMediaSession? = null

    fun start() {
        check(started.compareAndSet(false, true)) { "sessão já iniciada" }
        Thread(::run, "leaplink-airplay-control").apply { isDaemon = true; start() }
    }

    private fun run() {
        val wireBuffer = GrowableBuffer()
        val plainBuffer = GrowableBuffer()
        val readBuffer = ByteArray(16 * 1024)
        try {
            socket.tcpNoDelay = true
            // Sem soTimeout: uma tela de CarPlay legitimamente parada não é falha. Quem
            // detecta o telefone que sumiu é a saúde do TCP (keepalive curto e
            // TCP_USER_TIMEOUT, como o upstream), e quem desbloqueia a leitura é o close().
            TcpLiveness.configure(socket, "control", onDiagnostic)
            val input = socket.getInputStream()
            val output = socket.getOutputStream()
            while (!closed.get()) {
                val count = input.read(readBuffer)
                if (count < 0) break
                if (count == 0) continue
                wireBuffer.append(readBuffer, count)
                check(wireBuffer.size <= MAX_BUFFER_BYTES) { "buffer cifrado excedeu limite" }
                val activeCipher = cipher
                if (activeCipher == null) {
                    val wire = wireBuffer.toByteArray()
                    plainBuffer.append(wire, wire.size)
                    wireBuffer.replaceWith(ByteArray(0))
                } else {
                    val decoded = activeCipher.decrypt(wireBuffer.toByteArray())
                    plainBuffer.append(decoded.data, decoded.data.size)
                    wireBuffer.replaceWith(decoded.rest)
                }
                check(plainBuffer.size <= MAX_BUFFER_BYTES) { "buffer de controle excedeu limite" }
                val parsed = RtspMessage.parseMessages(plainBuffer.toByteArray())
                plainBuffer.replaceWith(parsed.rest)
                for ((index, request) in parsed.messages.withIndex()) {
                    val path = normalizedPath(request)
                    val response = try {
                        handle(request, path)
                    } catch (error: Exception) {
                        // Falha de um pedido não é falha da conexão: o upstream devolve 500 e
                        // continua. Derrubar o TCP aqui custaria a sessão inteira por um plist
                        // ou um TLV que o telefone sabe repetir.
                        onDiagnostic(
                            "control handler failed method=${request.method} path=$path " +
                                "failureClass=${error.javaClass.simpleName}",
                        )
                        RtspMessage.Response(status = 500)
                    }
                    val bytes = RtspMessage.buildResponse(request, response)
                    output.write(cipher?.encrypt(bytes) ?: bytes)
                    output.flush()
                    if (path.endsWith("/auth-setup") && response.status == null && authSetupSent) {
                        onAuthSetupSent()
                    }
                    onDiagnostic("control response status=${response.status ?: 200} bytes=${response.body.size}")
                    if (cipher == null && pairVerify.isVerified) {
                        val keys = requireNotNull(pairVerify.controlKeys)
                        cipher = ControlCipher(keys.readKey, keys.writeKey)
                        onDiagnostic("control encryption enabled")
                        onPaired()
                        mediaFactory?.let { factory ->
                            val shared = requireNotNull(pairVerify.shared) { "pair-verify sem segredo" }
                            media = factory(shared, socket.inetAddress).also { created ->
                                // A mídia acabou (tela caiu, canal de eventos caiu, outra
                                // sessão tomou o sink): o controle fecha junto.
                                created.addCloseListener { close() }
                            }
                            onDiagnostic("media session attached")
                        }
                        // O cliente lê o M4 em texto antes de abrir o canal cifrado, então não
                        // deveria haver pipelining atravessando a troca. Se houver, estes bytes
                        // seriam lidos como ciframento e a decifra falharia sozinha: registrar é
                        // o que permite reconhecer isso no log — abortar por conta, não.
                        val pipelined = parsed.messages.lastIndex - index
                        if (pipelined > 0 || plainBuffer.size > 0) {
                            onDiagnostic(
                                "control pipelining across cipher switch requests=$pipelined " +
                                    "bytes=${plainBuffer.size}",
                            )
                        }
                    }
                }
            }
        } catch (error: Exception) {
            if (!closed.get()) onDiagnostic("control stopped failureClass=${error.javaClass.simpleName}")
        } finally {
            close()
        }
    }

    private fun normalizedPath(request: RtspMessage.Request): String =
        request.path.substringBefore('?').lowercase(Locale.ROOT)

    private fun handle(request: RtspMessage.Request, path: String): RtspMessage.Response {
        val pairing = mapOf("Content-Type" to "application/pairing+tlv8")
        return when {
            path.endsWith("/pair-setup") && request.method == "POST" ->
                RtspMessage.Response(headers = pairing, body = pairSetup.handle(request.body))
            path.endsWith("/pair-verify") && request.method == "POST" ->
                RtspMessage.Response(headers = pairing, body = pairVerify.handle(request.body))
            path.endsWith("/auth-setup") && request.method == "POST" -> {
                val body = MfiSapAuthSetup.handle(request.body, mfi)
                    ?: return RtspMessage.Response(status = 400)
                authSetupSent = true
                // Isto prova somente envio. AUTH_ACCEPTED exige comportamento posterior do iPhone.
                RtspMessage.Response(headers = mapOf("Content-Type" to "application/octet-stream"), body = body)
            }
            path.endsWith("/info") -> {
                logOfferedClusterUrls(request)
                RtspMessage.Response(
                    headers = mapOf("Content-Type" to "application/x-apple-binary-plist"),
                    body = BplistCodec.encode(AirPlayInfoPlist.build(config)),
                )
            }
            isSessionRequest(request, path) -> media?.handle(request) ?: onAuthenticatedRequest(request)
            // Como no upstream: o que não se reconhece vira 200 vazio, nunca uma recusa.
            else -> RtspMessage.Response()
        }
    }

    /** O que o iPhone oferece para a segunda tela (`altScreenURLs` no pedido do `/info`). */
    private fun logOfferedClusterUrls(request: RtspMessage.Request) {
        if (request.body.isEmpty()) return
        val urls = runCatching { (BplistCodec.decode(request.body) as? Map<*, *>)?.get("altScreenURLs") }.getOrNull()
        if (urls != null) onDiagnostic("carplay cluster probe altScreenURLs=$urls")
    }

    /** O que a sessão de mídia (fase 5) vai responder; até ela existir, cai no 501 do padrão. */
    private fun isSessionRequest(request: RtspMessage.Request, path: String): Boolean =
        request.method in SESSION_METHODS ||
            (request.method == "POST" && (path.endsWith("/command") || path.endsWith("/feedback")))

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { media?.close() }
        media = null
        runCatching { socket.close() }
        runCatching { onClosed() }
    }

    private companion object {
        const val MAX_BUFFER_BYTES = RtspMessage.MAX_BODY_BYTES + 64 * 1024

        /** Métodos que abrem, alimentam ou fecham fluxos de mídia — todos da fase 5. */
        val SESSION_METHODS = setOf(
            "SETUP", "RECORD", "TEARDOWN", "FLUSH", "GETANCHOR", "GET_PARAMETER", "SET_PARAMETER",
            "SETRATE", "SETRATEANCHORTIME", "FLUSHBUFFERED",
        )
    }
}
