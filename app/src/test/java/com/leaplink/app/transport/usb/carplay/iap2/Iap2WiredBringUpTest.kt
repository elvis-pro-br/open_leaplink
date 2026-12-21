package com.leaplink.app.transport.usb.carplay.iap2

import com.leaplink.app.transport.usb.carplay.BlockingDuplexByteStream
import com.leaplink.app.transport.usb.carplay.CarPlayAuthIdentity
import java.io.IOException
import java.math.BigInteger
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * O bring-up de controle com fio inteiro, sem iPhone: identificação, MFi,
 * energia, assinaturas e a resposta `0x4301` ao aviso de disponibilidade.
 *
 * O upstream só testa as peças soltas (codecs, enquadramento). Aqui as duas
 * pontas são o código de verdade: a central abre o link como iniciadora (como
 * no carkit), e o "iPhone" é outro [Iap2LinkChannel], não iniciador, ligado
 * por um cano em memória. O link negocia de verdade — marcador, sincronização,
 * ACK — e por cima corre o CSM.
 *
 * É a mesma ideia do `UsbMuxBytePipe` da Fase 1: o marco de campo da Fase 3a
 * (iPhone recusando no `0xAA04` com a identidade sintética) fica provado em
 * teste antes de existir um iPhone plugado no C10.
 */
class Iap2WiredBringUpTest {

    private val executor = Executors.newSingleThreadExecutor()
    private val pipe = MemoryPipe()
    private val accessory = Iap2Session.open(pipe.accessoryEnd)
    private val phone = Iap2Session.openWireless(pipe.phoneEnd)
    private val identity = CarPlayAuthIdentity.Synthetic.generate()

    @After
    fun tearDown() {
        executor.shutdownNow()
        runCatching { accessory.close() }
        runCatching { phone.close() }
    }

    @Test
    fun `identidade sintetica chega ao desafio e o iPhone recusa no AA04`() {
        val signed = executor.submit(Callable {
            assertTrue(phone.awaitReady(TIMEOUT))
            identifyAsPhone()
            phone.send(Iap2Frame(0xaa00, ByteArray(0)), TIMEOUT)
            val certificate = Iap2Messages.reader(expect(0xaa01)).bytes(0)
            val challenge = ByteArray(32) { it.toByte() }
            phone.send(Iap2Messages.buildRaw(0xaa02) { bytes(0, challenge) }, TIMEOUT)
            val signature = Iap2Messages.reader(expect(0xaa03)).bytes(0)
            // O que o iPhone faz antes de olhar a cadeia da Apple: a assinatura
            // fecha com o certificado? Com a sintética, fecha — e mesmo assim
            // ele recusa, porque o certificado não é da Apple.
            val verified = verifiesRaw(certificate, challenge, signature)
            phone.send(Iap2Frame(0xaa04, ByteArray(0)), TIMEOUT)
            verified
        })

        Iap2IdentificationClient(accessory).identify(config(), TIMEOUT)
        try {
            Iap2MfiAuthenticationClient(identity).run(accessory, TIMEOUT)
            fail("a identidade sintética não pode ser aceita")
        } catch (expected: Iap2MfiAuthenticationException) {
            assertTrue(expected.message!!.contains("AuthenticationFailed"))
        }
        assertTrue("a assinatura tem de fechar com o certificado enviado", signed.get(TIMEOUT, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `aceito o MFi a central assina e responde ao 4300 com o 4301`() {
        val seen = executor.submit(Callable {
            assertTrue(phone.awaitReady(TIMEOUT))
            identifyAsPhone()
            phone.send(Iap2Frame(0xaa00, ByteArray(0)), TIMEOUT)
            expect(0xaa01)
            phone.send(Iap2Messages.buildRaw(0xaa02) { bytes(0, ByteArray(32)) }, TIMEOUT)
            expect(0xaa03)
            phone.send(Iap2Frame(0xaa05, ByteArray(0)), TIMEOUT)

            val afterAuth = List(6) { phone.recv(TIMEOUT) ?: error("faltou mensagem depois do MFi") }
            phone.send(
                Iap2Messages.buildRaw(0x4300) { group(0) { u8(0, 1); string(1, "usb") } },
                TIMEOUT,
            )
            val start = expect(0x4301)
            // Quem encerra é a central. Se fosse o iPhone (cabo puxado), o `run`
            // lançaria IOException("o link iAP2 terminou") em vez de devolver
            // CHANNEL_CLOSED — é assim no upstream, e a orquestração tem de
            // tratar essa exceção como desconexão, não como defeito.
            accessory.close()
            afterAuth.map { it.messageId } to start
        })

        val result = Iap2WiredControlClient(accessory, Iap2MfiAuthenticationClient(identity)).run(
            identification = config(),
            endpoint = Iap2WiredCarPlayEndpoint(
                ipv6Addresses = listOf("fe80::2"),
                airPlayPort = 7000,
                publicKey = "abcd",
                sourceVersion = "1.0",
            ),
            availableCurrentMilliAmps = 1000,
            timeoutMillis = TIMEOUT,
        )

        val (afterAuth, start) = seen.get(TIMEOUT, TimeUnit.MILLISECONDS)
        // Energia primeiro, depois as cinco assinaturas, na ordem da referência.
        assertEquals(listOf(0xae03, 0x5000, 0x5200, 0xae00, 0x4157, 0x4154), afterAuth)
        assertNotNull(Iap2BodyReader.of(start).group(0))
        assertEquals(7000L, Iap2BodyReader.of(start).u32(2))
        assertEquals(Iap2WiredControlTerminal.CHANNEL_CLOSED, result.terminal)
        assertEquals(Iap2WiredControlStage.CARPLAY_START_SENT, result.stage)
        assertEquals(1, result.carPlayStartSessionsSent)
    }

    @Test
    fun `a identificacao declara o protocolo EA do LeapLink e a interface do CarPlay`() {
        val information = Iap2IdentificationClient.identificationInformation(config())
        val body = Iap2BodyReader.of(information)
        assertEquals("com.leaplink.app", body.group(10).string(1))
        assertEquals(INTERFACE, body.group(16).u8(3))
    }

    @Test
    fun `o controle remoto de midia entra na identificacao so quando pedido`() {
        val plain = Iap2BodyReader.of(Iap2IdentificationClient.identificationInformation(config()))
        assertTrue(!plain.has(Iap2MediaRemote.IDENTIFICATION_PARAMETER))
        assertTrue(Iap2MediaRemote.START_HID !in plain.u16List(6))

        val remote = Iap2BodyReader.of(Iap2IdentificationClient.identificationInformation(config().copy(hidMediaRemote = true)))
        val component = remote.group(Iap2MediaRemote.IDENTIFICATION_PARAMETER)
        assertEquals(Iap2MediaRemote.COMPONENT_ID, component.u16(0))
        assertEquals(Iap2MediaRemote.FUNCTION_MEDIA_PLAYBACK_REMOTE, component.u8(2))
        assertTrue(remote.u16List(6).containsAll(Iap2MediaRemote.MESSAGES_SENT.toList()))
        // Teste106: sem o DeviceHIDReport entre as recebidas, o iPhone recusou o parâmetro 7.
        assertTrue(remote.u16List(7).contains(Iap2MediaRemote.DEVICE_HID_REPORT))
        assertTrue(Iap2MediaRemote.DEVICE_HID_REPORT !in plain.u16List(7))
    }

    @Test
    fun `iPhone que recusa o controle remoto recebe a identificacao de novo sem ele`() {
        val client = Iap2IdentificationClient(accessory)
        val phoneSide = executor.submit(Callable {
            assertTrue(phone.awaitReady(TIMEOUT))
            phone.send(Iap2Frame(0x1d00, ByteArray(0)), TIMEOUT)
            assertTrue(Iap2BodyReader.of(expect(0x1d01)).has(Iap2MediaRemote.IDENTIFICATION_PARAMETER))
            phone.send(Iap2Messages.buildRaw(0x1d03) { void(Iap2MediaRemote.IDENTIFICATION_PARAMETER) }, TIMEOUT)
            assertTrue(!Iap2BodyReader.of(expect(0x1d01)).has(Iap2MediaRemote.IDENTIFICATION_PARAMETER))
            phone.send(Iap2Frame(0x1d02, ByteArray(0)), TIMEOUT)
        })
        client.identify(config().copy(hidMediaRemote = true), TIMEOUT)
        phoneSide.get(TIMEOUT, TimeUnit.MILLISECONDS)
        assertTrue(!client.hidMediaRemoteAccepted)
        assertEquals(setOf(Iap2MediaRemote.IDENTIFICATION_PARAMETER), client.hidMediaRemoteRejection)
    }

    @Test
    fun `iPhone que aceita o controle remoto deixa abrir o HID`() {
        val client = Iap2IdentificationClient(accessory)
        val phoneSide = executor.submit(Callable {
            assertTrue(phone.awaitReady(TIMEOUT))
            identifyAsPhone()
        })
        client.identify(config().copy(hidMediaRemote = true), TIMEOUT)
        phoneSide.get(TIMEOUT, TimeUnit.MILLISECONDS)
        assertTrue(client.hidMediaRemoteAccepted)

        val start = Iap2BodyReader.of(Iap2MediaRemote.startHid())
        assertEquals(Iap2MediaRemote.COMPONENT_ID, start.u16(0))
        assertArrayEquals(Iap2MediaRemote.REPORT_DESCRIPTOR, start.bytes(4))
        val play = Iap2BodyReader.of(Iap2MediaRemote.report(Iap2MediaRemote.PLAY))
        assertArrayEquals(byteArrayOf(Iap2MediaRemote.PLAY.toByte()), play.bytes(1))
    }

    private fun identifyAsPhone() {
        phone.send(Iap2Frame(0x1d00, ByteArray(0)), TIMEOUT)
        expect(0x1d01)
        phone.send(Iap2Frame(0x1d02, ByteArray(0)), TIMEOUT)
    }

    private fun expect(messageId: Int): Iap2Frame {
        val frame = phone.recv(TIMEOUT) ?: error("o iPhone de teste não recebeu 0x${messageId.toString(16)}")
        assertEquals(messageId, frame.messageId)
        return frame
    }

    private fun config() = Iap2IdentificationConfig(
        name = "LeapLink",
        modelIdentifier = "C10",
        manufacturer = "LeapLink",
        serialNumber = "0001",
        firmwareVersion = "0.3.8",
        hardwareVersion = "1",
        carPlayUsbInterfaceNumber = INTERFACE,
    )

    /** Verifica a assinatura crua r‖s de 64 bytes contra a chave do certificado. */
    private fun verifiesRaw(certificate: ByteArray, challenge: ByteArray, raw: ByteArray): Boolean {
        val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(certificate))
        fun integer(bytes: ByteArray): ByteArray {
            val value = BigInteger(1, bytes).toByteArray()
            return byteArrayOf(0x02, value.size.toByte()) + value
        }
        val sequence = integer(raw.copyOfRange(0, 32)) + integer(raw.copyOfRange(32, 64))
        val der = byteArrayOf(0x30, sequence.size.toByte()) + sequence
        return Signature.getInstance("NONEwithECDSA").run {
            initVerify(key)
            update(challenge)
            verify(der)
        }
    }

    /** Dois fluxos ligados de ponta a ponta, com o contrato de [BlockingDuplexByteStream]. */
    private class MemoryPipe {
        private val toPhone = LinkedBlockingQueue<ByteArray>()
        private val toAccessory = LinkedBlockingQueue<ByteArray>()
        val accessoryEnd: BlockingDuplexByteStream = End(incoming = toAccessory, outgoing = toPhone)
        val phoneEnd: BlockingDuplexByteStream = End(incoming = toPhone, outgoing = toAccessory)

        private class End(
            private val incoming: LinkedBlockingQueue<ByteArray>,
            private val outgoing: LinkedBlockingQueue<ByteArray>,
        ) : BlockingDuplexByteStream {
            @Volatile private var closed = false
            private var pending = ByteArray(0)

            override fun send(data: ByteArray) {
                if (closed) throw IOException("cano fechado")
                outgoing.put(data.copyOf())
            }

            override fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray? {
                if (pending.isEmpty()) {
                    val next = incoming.poll(timeoutMillis, TimeUnit.MILLISECONDS) ?: return null
                    if (next === EOF) {
                        incoming.put(EOF) // FIN é definitivo: toda leitura seguinte também vê.
                        return ByteArray(0)
                    }
                    pending = next
                }
                val chunk = pending.copyOf(minOf(maxBytes, pending.size))
                pending = pending.copyOfRange(chunk.size, pending.size)
                return chunk
            }

            override fun close() {
                if (closed) return
                closed = true
                outgoing.put(EOF)
                incoming.put(EOF)
            }
        }

        companion object {
            private val EOF = ByteArray(0)
        }
    }

    private companion object {
        const val TIMEOUT = 10_000L
        const val INTERFACE = 2
    }
}
