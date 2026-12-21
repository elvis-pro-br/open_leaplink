package com.leaplink.app.transport.usb.carplay.airplay

import com.leaplink.app.transport.usb.carplay.CarPlayAuthIdentity
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.Socket
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

class AirPlayControlSessionTest {
    private val address = InetAddress.getByName("127.0.0.1")
    private val config = AirPlayConfig("LeapLink", "02:00:00:00:00:02", "02:00:00:00:00:03", "366.0",
        AirPlayDisplayConfig(2560, 1440), port = 0)

    @Test fun allAdvertisedAddressFamiliesServeInfoOnTheSamePortAndCloseTogether() {
        val ipv6 = InetAddress.getByName("::1")
        AirPlayControlServer(address, config, AirPlayIdentity.generate(), PairingStore(),
            CarPlayAuthIdentity.Synthetic.generate(), additionalAddresses = listOf(ipv6)).use { server ->
            Socket(address, server.boundPort).use { v4 ->
                Socket(ipv6, server.boundPort).use { v6 ->
                    for (socket in listOf(v4, v6)) {
                        socket.soTimeout = 3000
                        send(socket, "/info", ByteArray(0), method = "GET")
                        val answer = readPlainResponse(socket)
                        assertTrue(answer.first.startsWith("RTSP/1.0 200"))
                        assertTrue(BplistCodec.decode(answer.second) is Map<*, *>)
                    }
                    server.close()
                    assertEquals(-1, v4.getInputStream().read())
                    assertEquals(-1, v6.getInputStream().read())
                }
            }
        }
    }

    @Test fun tcpVerifySwitchesCipherAfterM4AndAuthSetupDoesNotClaimAcceptance() {
        val accessory = AirPlayIdentity.generate()
        val controller = AirPlayCrypto.ed25519Generate()
        val id = "test-phone-private"
        val store = PairingStore().apply { save(id, controller.publicKey) }
        val logs = Collections.synchronizedList(mutableListOf<String>())
        val paired = AtomicInteger(); val authSent = AtomicInteger()
        AirPlayControlServer(address, config, accessory, store, CarPlayAuthIdentity.Synthetic.generate(),
            onDiagnostic = logs::add, onPaired = { paired.incrementAndGet() },
            onAuthSetupSent = { authSent.incrementAndGet() }).use { server ->
            Socket(address, server.boundPort).use { socket ->
                socket.soTimeout = 3000
                val client = VerifyClient(accessory, controller, id)
                send(socket, "/pair-verify", client.first())
                val m2 = decode(readPlainResponse(socket).second)
                send(socket, "/pair-verify", client.finish(m2))
                assertEquals(4, decode(readPlainResponse(socket).second).getValue(6)[0].toInt())
                val phone = ControlCipher(client.readKey, client.writeKey)
                val ephemeral = AirPlayCrypto.x25519Generate()
                socket.getOutputStream().write(phone.encrypt(request("/auth-setup", byteArrayOf(1) + ephemeral.publicKey)))
                val response = readEncryptedResponse(socket, phone)
                assertTrue(response.first.startsWith("RTSP/1.0 200"))
                assertTrue(response.second.size > 40)
                socket.getOutputStream().write(phone.encrypt(request("/stream", ByteArray(0), method = "SETUP")))
                assertTrue(readEncryptedResponse(socket, phone).first.startsWith("RTSP/1.0 501"))
                assertEquals(1, paired.get())
                assertEquals(1, authSent.get())
            }
        }
        assertFalse(logs.any { it.contains(id) || it.contains("AUTH_ACCEPTED") || it.contains("bodyHex") })
    }

    /**
     * O iPhone pode pedir o `/auth-setup` em texto, antes de qualquer pareamento, e o
     * upstream responde. Um 403 nosso aqui encerraria a máquina de estados dele; o que
     * ainda não existe (fase 5) responde 501, e o que não se reconhece responde 200.
     */
    @Test fun plaintextAuthSetupReachesTheIdentityAndUnknownRequestsAreNotRefused() {
        val authSent = AtomicInteger()
        AirPlayControlServer(address, config, AirPlayIdentity.generate(), PairingStore(),
            CarPlayAuthIdentity.Synthetic.generate(),
            onAuthSetupSent = { authSent.incrementAndGet() }).use { server ->
            Socket(address, server.boundPort).use { socket ->
                socket.soTimeout = 3000
                val ephemeral = AirPlayCrypto.x25519Generate()
                send(socket, "/auth-setup", byteArrayOf(1) + ephemeral.publicKey)
                val proof = readPlainResponse(socket)
                assertTrue(proof.first.startsWith("RTSP/1.0 200"))
                assertTrue(proof.second.size > 40)
                assertEquals(1, authSent.get())

                send(socket, "/fp-setup", byteArrayOf(0))
                assertTrue(readPlainResponse(socket).first.startsWith("RTSP/1.0 200"))

                send(socket, "/feedback", ByteArray(0))
                assertTrue(readPlainResponse(socket).first.startsWith("RTSP/1.0 501"))

                send(socket, "/info", ByteArray(0), method = "GET")
                val info = readPlainResponse(socket)
                assertTrue(info.first.startsWith("RTSP/1.0 200"))
                assertTrue(BplistCodec.decode(info.second) is Map<*, *>)

                server.close()
                assertEquals(-1, socket.getInputStream().read())
                server.close()
            }
        }
    }

    @Test fun malformedAuthSetupAnswers400WithoutTouchingTheIdentity() {
        val forbidden = object : CarPlayAuthIdentity {
            override val label = "test"; override val isAuthorized = false
            override fun publicKeyInfo(): ByteArray = error("must not read")
            override fun signChallenge(challenge: ByteArray): ByteArray = error("must not sign")
        }
        AirPlayControlServer(address, config, AirPlayIdentity.generate(), PairingStore(), forbidden).use { server ->
            Socket(address, server.boundPort).use { socket ->
                socket.soTimeout = 3000
                send(socket, "/auth-setup", ByteArray(33))
                assertTrue(readPlainResponse(socket).first.startsWith("RTSP/1.0 400"))
                send(socket, "/info", ByteArray(0), method = "GET")
                assertTrue(readPlainResponse(socket).first.startsWith("RTSP/1.0 200"))
            }
        }
    }

    /** Falha de um pedido não derruba a conexão: 500 e a sessão continua respondendo. */
    @Test fun handlerFailureAnswers500AndKeepsTheSession() {
        val failing = object : CarPlayAuthIdentity {
            override val label = "test"; override val isAuthorized = false
            override fun publicKeyInfo(): ByteArray = ByteArray(16)
            override fun signChallenge(challenge: ByteArray): ByteArray = error("coprocessador ausente")
        }
        val logs = Collections.synchronizedList(mutableListOf<String>())
        AirPlayControlServer(address, config, AirPlayIdentity.generate(), PairingStore(), failing,
            onDiagnostic = logs::add).use { server ->
            Socket(address, server.boundPort).use { socket ->
                socket.soTimeout = 3000
                val ephemeral = AirPlayCrypto.x25519Generate()
                send(socket, "/auth-setup", byteArrayOf(1) + ephemeral.publicKey)
                assertTrue(readPlainResponse(socket).first.startsWith("RTSP/1.0 500"))
                send(socket, "/info", ByteArray(0), method = "GET")
                assertTrue(readPlainResponse(socket).first.startsWith("RTSP/1.0 200"))
            }
        }
        assertTrue(logs.any { it.startsWith("control handler failed method=POST path=/auth-setup") })
        assertFalse(logs.any { it.contains("coprocessador ausente") })
    }

    private fun request(path: String, body: ByteArray, method: String = "POST") =
        "$method $path RTSP/1.0\r\nCSeq: 1\r\nContent-Length: ${body.size}\r\n\r\n".toByteArray() + body
    private fun send(socket: Socket, path: String, body: ByteArray, method: String = "POST") {
        socket.getOutputStream().write(request(path, body, method))
    }
    private fun splitResponse(bytes: ByteArray): Pair<String, ByteArray>? {
        val end = bytes.toString(Charsets.ISO_8859_1).indexOf("\r\n\r\n")
        if (end < 0) return null
        val header = bytes.copyOf(end + 4).toString(Charsets.US_ASCII)
        val length = Regex("Content-Length: (\\d+)", RegexOption.IGNORE_CASE).find(header)!!.groupValues[1].toInt()
        if (bytes.size < end + 4 + length) return null
        return header to bytes.copyOfRange(end + 4, end + 4 + length)
    }
    private fun readPlainResponse(socket: Socket): Pair<String, ByteArray> {
        val bytes = ByteArrayOutputStream()
        while (true) {
            val value = socket.getInputStream().read(); check(value >= 0)
            bytes.write(value)
            splitResponse(bytes.toByteArray())?.let { return it }
        }
    }
    private fun readEncryptedResponse(socket: Socket, cipher: ControlCipher): Pair<String, ByteArray> {
        var pending = ByteArray(0); var plain = ByteArray(0)
        val buffer = ByteArray(4096)
        while (true) {
            val count = socket.getInputStream().read(buffer); check(count > 0)
            val decoded = cipher.decrypt(pending + buffer.copyOf(count))
            pending = decoded.rest; plain += decoded.data
            splitResponse(plain)?.let { return it }
        }
    }
}
