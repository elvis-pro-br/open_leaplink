package com.leaplink.app.transport.usb.carplay

import com.leaplink.app.transport.usb.carplay.iap2.Iap2IdentificationClient
import com.leaplink.app.transport.usb.carplay.iap2.Iap2IdentificationConfig
import com.leaplink.app.transport.usb.carplay.iap2.Iap2MfiAuthenticationClient
import com.leaplink.app.transport.usb.carplay.iap2.Iap2MfiAuthenticationException
import com.leaplink.app.transport.usb.carplay.iap2.Iap2Session
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.security.Security
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Bancada: o caminho do CarPlay com fio contra um **iPhone de verdade**, sem
 * carro e sem Android.
 *
 * O iPhone fica no PC com um driver que permite escolher a configuração USB
 * (libusb-win32), e uma ponte expõe o par bulk do USBMUX por TCP: cada
 * transferência USB vira `u32 big-endian (tamanho) + bytes`, nos dois sentidos.
 * Os limites das transferências importam — o [UsbMuxFrameBuffer] trata o padding
 * opcional de 4 bytes olhando o tamanho de cada leitura USB.
 *
 * Daqui para cima é o código do app, sem dublê: [UsbMuxHost], lockdown
 * (emparelhamento com o "Confiar neste computador?" no iPhone), carkit, iAP2,
 * identificação e prova MFi com a identidade sintética. O fim esperado é o
 * iPhone recusar a prova MFi (`0xAA04`).
 *
 * Só roda quando existe `/var/tmp/leaplink-bench/target` com `host:porta` da
 * ponte. Nos testes normais é pulado.
 */
class CarPlayBenchTest {

    @Test
    fun `iPhone de verdade pela ponte de bancada`() {
        val targetFile = File(BENCH_DIR, "target")
        assumeTrue("sem bancada configurada", targetFile.isFile)
        val (host, port) = targetFile.readText().trim().split(":").let { it[0] to it[1].toInt() }
        val log = { line: String -> println("[bancada] $line") }
        // O CertificateFactory do JDK recusa o emissor vazio dos certificados
        // do lockdown (que o iOS exige e o Android aceita); o do BouncyCastle
        // aceita. Só nesta bancada, e removido no fim.
        Security.insertProviderAt(BouncyCastleProvider(), 1)
        // O certificado do iPhone no lockdown usa algoritmos que o JDK 17 bloqueia
        // por padrão no TLS (SHA-1/RSA curto). O Android aceita; aqui a bancada
        // relaxa as restrições, antes de o JSSE ler as propriedades.
        Security.setProperty("jdk.tls.disabledAlgorithms", "")
        Security.setProperty("jdk.certpath.disabledAlgorithms", "")
        try {
            run(host, port, log)
        } finally {
            Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME)
        }
    }

    private fun run(host: String, port: Int, log: (String) -> Unit) {
        SocketUsbMuxPipe(host, port).use { pipe ->
            val mux = UsbMuxHost.open(pipe, onDiagnostic = log)
            log("USBMUX aberto")
            try {
                val store = LockdownPairRecordStore(File(BENCH_DIR, "lockdown"))
                val pairing = LockdownPairingClient(mux)
                fun pairNew(): LockdownPairRecord {
                    log("pedindo \"Confiar neste computador?\" no iPhone")
                    return pairing.pair(
                        label = "LeapLink",
                        hostId = UUID.randomUUID().toString().uppercase(),
                        systemBuid = UUID.randomUUID().toString().uppercase(),
                        totalTimeoutMillis = 120_000,
                    ).pairRecord.also(store::save)
                }
                val saved = store.load()
                var record = saved ?: pairNew()
                log("lockdown pareado (${if (saved != null) "registro guardado" else "agora"})")

                val carKit = LockdownCarKitClient(mux)
                val stream = try {
                    carKit.open(record, "LeapLink")
                } catch (error: Exception) {
                    log("carkit recusou o registro: ${error.message}; emparelhando de novo")
                    store.clear()
                    record = pairNew()
                    carKit.open(record, "LeapLink")
                }
                log("carkit aberto")

                Iap2Session.open(stream, onTrace = log).use { session ->
                    Iap2IdentificationClient(session).identify(
                        Iap2IdentificationConfig(
                            name = "LeapLink",
                            modelIdentifier = "LeapLink",
                            manufacturer = "LeapLink",
                            serialNumber = store.accessorySerial(),
                            firmwareVersion = "bancada",
                            hardwareVersion = "1",
                            carPlayUsbInterfaceNumber = 3,
                            language = "pt",
                        ),
                        30_000,
                    )
                    log("iAP2 identificado")
                    try {
                        Iap2MfiAuthenticationClient(CarPlayAuthIdentity.Synthetic.generate())
                            .run(session, 30_000, log)
                        log("prova MFi ACEITA")
                    } catch (error: Iap2MfiAuthenticationException) {
                        log("prova MFi: ${error.message}")
                    }
                }
            } finally {
                mux.close()
            }
        }
    }

    /** O par bulk do USBMUX, do outro lado de um soquete da ponte de bancada. */
    private class SocketUsbMuxPipe(host: String, port: Int) : UsbMuxBytePipe {
        private val socket = Socket().apply {
            tcpNoDelay = true
            connect(InetSocketAddress(host, port), 5_000)
        }
        private val input = DataInputStream(socket.getInputStream().buffered())
        private val output = DataOutputStream(socket.getOutputStream().buffered())
        private val received = LinkedBlockingQueue<ByteArray>()
        @Volatile private var ended = false

        init {
            Thread({
                try {
                    while (true) {
                        val size = input.readInt()
                        val data = ByteArray(size).also { input.readFully(it) }
                        received.put(data)
                    }
                } catch (_: EOFException) {
                } catch (_: Exception) {
                } finally {
                    ended = true
                    received.put(END)
                }
            }, "bancada-usbmux-rx").apply { isDaemon = true; start() }
        }

        override fun write(data: ByteArray, timeoutMillis: Int) {
            if (ended) throw CarPlayUsbException.DeviceUnavailable("ponte fechada")
            synchronized(output) {
                output.writeInt(data.size)
                output.write(data)
                output.flush()
            }
        }

        override fun read(timeoutMillis: Long): ByteArray? {
            val data = received.poll(timeoutMillis, TimeUnit.MILLISECONDS) ?: return null
            if (data === END) {
                received.put(END)
                throw CarPlayUsbException.DeviceUnavailable("ponte fechada")
            }
            return data
        }

        override fun close() {
            ended = true
            socket.close()
        }

        private companion object {
            val END = ByteArray(0)
        }
    }

    private companion object {
        val BENCH_DIR = File("/var/tmp/leaplink-bench")
    }
}
