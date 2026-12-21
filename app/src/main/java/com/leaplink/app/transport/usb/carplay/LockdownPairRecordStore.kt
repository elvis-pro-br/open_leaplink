package com.leaplink.app.transport.usb.carplay

import java.io.File
import java.util.Base64
import java.util.Properties
import java.util.UUID

/**
 * Guarda o [LockdownPairRecord] entre uma plugada e outra.
 *
 * Sem isto, o iPhone perguntaria "Confiar neste computador?" **a cada** plugada:
 * o registro é a prova de que este carro já foi aceito por aquele celular. O
 * upstream guarda um registro só (o do último iPhone emparelhado) e, quando o
 * lockdown o recusa (`InvalidPairRecord`/`InvalidHostID` — outro iPhone, ou o
 * usuário revogou a confiança), apaga e emparelha de novo. Aqui é igual.
 *
 * O registro tem **chave privada** (a do "host" e a da CA local). Por isso:
 * - mora num diretório fora de backup (`noBackupFilesDir`, escolhido por quem
 *   cria a classe), com permissão só do dono;
 * - nada daqui vai para registro ou telemetria;
 * - a gravação é atômica (arquivo temporário + rename): um registro pela metade
 *   faria o lockdown recusar e o usuário ver o diálogo de novo sem motivo.
 *
 * Também guarda o número de série que a central declara na identificação iAP2,
 * para ele não mudar a cada plugada (o iPhone listaria um acessório novo por vez).
 *
 * JVM puro: recebe o diretório, não o `Context`, para ter teste.
 */
class LockdownPairRecordStore(private val directory: File) {

    private val recordFile get() = File(directory, RECORD_FILE)
    private val serialFile get() = File(directory, SERIAL_FILE)
    private val escrowFile get() = File(directory, ESCROW_FILE)

    /** O registro guardado, ou `null` se não há ou se ele não fecha (arquivo corrompido). */
    @Synchronized
    fun load(): LockdownPairRecord? {
        val file = recordFile
        if (!file.isFile) return null
        return try {
            val p = Properties().apply { file.inputStream().use { load(it) } }
            fun text(key: String) = p.getProperty(key)?.takeIf { it.isNotBlank() }
                ?: throw IllegalArgumentException("campo $key ausente")
            fun pem(key: String) = Base64.getDecoder().decode(text(key))
            LockdownPairRecord.restore(
                hostId = text(HOST_ID),
                systemBuid = text(SYSTEM_BUID),
                wifiMacAddress = text(WIFI_MAC),
                devicePublicKeyPem = pem(DEVICE_PUBLIC),
                deviceCertificatePem = pem(DEVICE_CERT),
                hostPrivateKeyPem = pem(HOST_PRIVATE),
                hostCertificatePem = pem(HOST_CERT),
                rootPrivateKeyPem = pem(ROOT_PRIVATE),
                rootCertificatePem = pem(ROOT_CERT),
            )
        } catch (_: Exception) {
            // Registro ilegível vale o mesmo que nenhum: emparelha de novo. Não
            // apaga aqui — quem decide descartar é quem viu o lockdown recusar.
            null
        }
    }

    @Synchronized
    fun save(record: LockdownPairRecord) {
        val encoder = Base64.getEncoder()
        val p = Properties().apply {
            setProperty(HOST_ID, record.hostId)
            setProperty(SYSTEM_BUID, record.systemBuid)
            setProperty(WIFI_MAC, record.wifiMacAddress)
            setProperty(DEVICE_PUBLIC, encoder.encodeToString(record.devicePublicKeyPem))
            setProperty(DEVICE_CERT, encoder.encodeToString(record.deviceCertificatePem))
            setProperty(HOST_PRIVATE, encoder.encodeToString(record.hostPrivateKeyPem))
            setProperty(HOST_CERT, encoder.encodeToString(record.hostCertificatePem))
            setProperty(ROOT_PRIVATE, encoder.encodeToString(record.rootPrivateKeyPem))
            setProperty(ROOT_CERT, encoder.encodeToString(record.rootCertificatePem))
        }
        writeAtomically(recordFile) { out -> p.store(out, null) }
    }

    /**
     * O EscrowBag devolvido pelo iPhone no pareamento. E ele que faz o iPhone NAO
     * repetir "Confiar neste computador" nas proximas conexoes: vai no StartSession
     * e destrava o pareamento sem novo toque. Guardado cru, so do dono, fora de
     * backup (e segredo: destrava o telefone pareado).
     */
    @Synchronized
    fun saveEscrow(bag: ByteArray?) {
        if (bag == null || bag.isEmpty()) {
            escrowFile.delete()
            return
        }
        writeAtomically(escrowFile) { it.write(bag) }
    }

    @Synchronized
    fun loadEscrow(): ByteArray? = escrowFile.takeIf { it.isFile }
        ?.let { runCatching { it.readBytes() }.getOrNull() }
        ?.takeIf { it.isNotEmpty() }

    @Synchronized
    fun clear() {
        recordFile.delete()
        escrowFile.delete()
    }

    /** Número de série estável da central para a identificação iAP2. */
    @Synchronized
    fun accessorySerial(): String {
        serialFile.takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        val serial = UUID.randomUUID().toString().uppercase()
        writeAtomically(serialFile) { it.write(serial.toByteArray()) }
        return serial
    }

    private fun writeAtomically(target: File, write: (java.io.OutputStream) -> Unit) {
        if (!directory.isDirectory && !directory.mkdirs()) {
            throw java.io.IOException("não foi possível criar ${directory.name}")
        }
        restrictToOwner(directory)
        val temporary = File(directory, "${target.name}.tmp")
        temporary.outputStream().use(write)
        restrictToOwner(temporary)
        if (!temporary.renameTo(target)) {
            target.delete()
            if (!temporary.renameTo(target)) throw java.io.IOException("não foi possível gravar ${target.name}")
        }
    }

    private fun restrictToOwner(file: File) {
        file.setReadable(false, false); file.setReadable(true, true)
        file.setWritable(false, false); file.setWritable(true, true)
        if (file.isDirectory) { file.setExecutable(false, false); file.setExecutable(true, true) }
    }

    companion object {
        /** Subdiretório de `noBackupFilesDir` onde o app guarda isto. */
        const val DIRECTORY = "carplay-lockdown"

        private const val RECORD_FILE = "pair-record.properties"
        private const val ESCROW_FILE = "escrow.bin"
        private const val SERIAL_FILE = "accessory-serial"

        private const val HOST_ID = "hostId"
        private const val SYSTEM_BUID = "systemBuid"
        private const val WIFI_MAC = "wifiMac"
        private const val DEVICE_PUBLIC = "devicePublicKey"
        private const val DEVICE_CERT = "deviceCertificate"
        private const val HOST_PRIVATE = "hostPrivateKey"
        private const val HOST_CERT = "hostCertificate"
        private const val ROOT_PRIVATE = "rootPrivateKey"
        private const val ROOT_CERT = "rootCertificate"
    }
}

/**
 * O erro do lockdown diz que o registro guardado não vale mais?
 *
 * É o caso de "outro iPhone no mesmo cabo" e de "o usuário revogou a confiança":
 * o iPhone responde `InvalidPairRecord`/`InvalidHostID` e o certo é apagar o
 * registro e emparelhar de novo, não insistir. A mensagem pode vir embrulhada em
 * algumas camadas de exceção, por isso a busca desce pela cadeia de causas.
 *
 * Mora aqui, com o dono do registro, porque a sondagem e a sessão de verdade
 * precisam reagir igual — e duas leituras diferentes do mesmo erro dariam um
 * caminho que reemparelha e outro que desiste.
 */
internal fun isStalePairRecord(error: Throwable): Boolean {
    var cause: Throwable? = error
    while (cause != null) {
        val message = cause.message.orEmpty()
        if (message.contains("InvalidPairRecord", ignoreCase = true) ||
            message.contains("InvalidHostID", ignoreCase = true)
        ) return true
        cause = cause.cause
    }
    return false
}
