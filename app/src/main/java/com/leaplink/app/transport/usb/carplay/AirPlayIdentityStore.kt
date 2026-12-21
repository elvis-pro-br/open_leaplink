package com.leaplink.app.transport.usb.carplay

import com.leaplink.app.transport.usb.carplay.airplay.AirPlayCrypto
import com.leaplink.app.transport.usb.carplay.airplay.AirPlayIdentity
import com.leaplink.app.transport.usb.carplay.airplay.PairingStore
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.Base64
import java.util.Properties

/**
 * Guarda a identidade AirPlay do carro e os iPhones já pareados entre uma plugada
 * e outra.
 *
 * ## Por que persistir
 *
 * O pair-setup do AirPlay é o equivalente ao "Confiar neste computador?" do
 * lockdown, mas do outro lado: é o **iPhone** que guarda a nossa chave pública
 * Ed25519 para reconhecer este carro nas próximas vezes. Com uma identidade nova a
 * cada plugada, o celular veria um acessório diferente sempre — pair-setup
 * completo em cada conexão, e o pareamento antigo acumulando lixo do lado dele.
 *
 * São **três** materiais distintos no CarPlay, e confundi-los é a armadilha:
 *
 * | Material | O que libera | Onde mora |
 * |---|---|---|
 * | PairRecord do lockdown | o túnel USBMUX/TLS | [LockdownPairRecordStore] |
 * | Identidade AirPlay (Ed25519) | o pareamento com o telefone | **aqui** |
 * | Identidade MFi (P-256) | o vídeo (`/auth-setup`) | `vmfi/VmfiIdentity` |
 *
 * ## Cuidados
 *
 * O arquivo tem **chave privada**. Então, como no registro de lockdown: diretório
 * fora de backup (`noBackupFilesDir`, escolhido por quem cria a classe), permissão
 * só do dono, gravação atômica (temporário + rename) e nada daqui em log ou
 * telemetria. Arquivo ilegível vale o mesmo que arquivo ausente: gera outra
 * identidade e o telefone pareia de novo — melhor que recusar a sessão.
 *
 * JVM puro: recebe o diretório, não o `Context`, para ter teste.
 */
class AirPlayIdentityStore(private val directory: File) {

    private val identityFile get() = File(directory, IDENTITY_FILE)
    private val pairingsFile get() = File(directory, PAIRINGS_FILE)

    /**
     * A identidade guardada, ou uma nova já gravada.
     *
     * O `pairingId` acompanha a chave: ele é o identificador que o telefone associa
     * ao nosso par, então trocá-lo sem trocar a chave confundiria o iPhone.
     */
    @Synchronized
    fun loadOrCreate(): AirPlayIdentity {
        load()?.let { return it }
        val fresh = AirPlayIdentity.generate()
        save(fresh)
        return fresh
    }

    @Synchronized
    fun load(): AirPlayIdentity? {
        val file = identityFile
        if (!file.isFile) return null
        return try {
            val properties = Properties().apply { file.inputStream().use { load(it) } }
            fun text(key: String) = properties.getProperty(key)?.takeIf { it.isNotBlank() }
                ?: throw IllegalArgumentException("campo $key ausente")
            val privateKey = Base64.getDecoder().decode(text(PRIVATE_KEY))
            val publicKey = Base64.getDecoder().decode(text(PUBLIC_KEY))
            require(privateKey.size == ED25519_KEY_BYTES && publicKey.size == ED25519_KEY_BYTES) {
                "chave Ed25519 tem de ter $ED25519_KEY_BYTES bytes"
            }
            // Comprimento certo não é par certo: um arquivo meio regravado com a pública
            // de outra identidade faria o iPhone recusar o pair-verify sem dizer por quê.
            // Par inconsistente vale como ausente — identidade nova e pareamento de novo.
            require(AirPlayCrypto.ed25519PublicKey(privateKey).contentEquals(publicKey)) {
                "chave pública não deriva da privada"
            }
            AirPlayIdentity(privateKey, publicKey, text(PAIRING_ID))
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    fun save(identity: AirPlayIdentity) {
        val encoder = Base64.getEncoder()
        val properties = Properties().apply {
            setProperty(PRIVATE_KEY, encoder.encodeToString(identity.privateKey))
            setProperty(PUBLIC_KEY, encoder.encodeToString(identity.publicKey))
            setProperty(PAIRING_ID, identity.pairingId)
        }
        writeAtomically(identityFile) { out -> properties.store(out, null) }
    }

    /**
     * Um [PairingStore] que nasce com os pareamentos guardados e grava cada novo.
     *
     * O `PairingStore` é porte fiel do upstream e não tem carga em massa; em vez de
     * divergir dele, os pareamentos guardados entram pelo próprio `save` — que então
     * regrava o mesmo arquivo uma vez. É desperdício barato e mantém a classe portada
     * idêntica à referência.
     */
    @Synchronized
    fun pairingStore(): PairingStore {
        val saved = loadPairings()
        val store = PairingStore { identifier, publicKey -> persistPairing(identifier, publicKey) }
        for ((identifier, publicKey) in saved) store.save(identifier, publicKey)
        return store
    }

    /** Os pareamentos guardados, ignorando linhas ilegíveis em vez de perder as boas. */
    @Synchronized
    fun loadPairings(): Map<String, ByteArray> =
        readPairings().sortedBy { it.order }.associateTo(LinkedHashMap()) { it.identifier to it.publicKey }

    private class SavedPairing(val identifier: String, val publicKey: ByteArray, val order: Long)

    /**
     * Cada linha é `base64(identificador) = <ordem>:<base64(chave)>`. A ordem é um
     * contador crescente gravado junto: o `Properties` não preserva a ordem de
     * inserção, então "o mais antigo" precisa estar **no arquivo**, não na coleção.
     * Linha antiga, sem ordem, vale como a mais velha de todas.
     */
    private fun readPairings(): List<SavedPairing> {
        val file = pairingsFile
        if (!file.isFile) return emptyList()
        val properties = try {
            Properties().apply { file.inputStream().use { load(it) } }
        } catch (_: Exception) {
            return emptyList()
        }
        val decoder = Base64.getDecoder()
        val result = ArrayList<SavedPairing>()
        for (name in properties.stringPropertyNames()) {
            val identifier = runCatching { String(decoder.decode(name), Charsets.UTF_8) }.getOrNull() ?: continue
            val value = properties.getProperty(name)
            val separator = value.indexOf(':')
            val order = if (separator > 0) value.substring(0, separator).toLongOrNull() ?: continue else 0L
            val key = runCatching { decoder.decode(value.substring(separator + 1)) }.getOrNull() ?: continue
            if (identifier.isEmpty() || key.size != ED25519_KEY_BYTES) continue
            result += SavedPairing(identifier, key, order)
        }
        return result
    }

    /**
     * O identificador do telefone vai **codificado em base64** na chave do
     * `Properties`: ele vem do iPhone e pode conter `=`, `:` e espaço, que são
     * separadores do formato — guardá-lo cru partiria o arquivo ao recarregar.
     *
     * Política: **o pareado há mais tempo sai primeiro** (pareado de novo = mais
     * novo). Regravar o mesmo telefone com a mesma chave não mexe em nada — é o que
     * acontece com cada pareamento guardado quando [pairingStore] o recarrega, e
     * isso não pode reordenar o arquivo nem regravá-lo oito vezes.
     */
    @Synchronized
    private fun persistPairing(identifier: String, publicKey: ByteArray) {
        if (identifier.isEmpty() || publicKey.size != ED25519_KEY_BYTES) return
        val saved = readPairings().sortedBy { it.order }.toMutableList()
        val existing = saved.firstOrNull { it.identifier == identifier }
        if (existing != null && existing.publicKey.contentEquals(publicKey)) return
        saved.removeAll { it.identifier == identifier }
        // Teto para o arquivo não crescer sem fim num carro compartilhado; quem sair
        // e voltar simplesmente pareia de novo.
        while (saved.size >= MAX_PAIRINGS) saved.removeAt(0)
        val next = (saved.maxOfOrNull { it.order } ?: 0L) + 1
        saved += SavedPairing(identifier, publicKey, next)

        val encoder = Base64.getEncoder()
        val properties = Properties()
        for (entry in saved) {
            properties.setProperty(
                encoder.encodeToString(entry.identifier.toByteArray(Charsets.UTF_8)),
                "${entry.order}:${encoder.encodeToString(entry.publicKey)}",
            )
        }
        runCatching { writeAtomically(pairingsFile) { out -> properties.store(out, null) } }
    }

    @Synchronized
    fun clear() {
        identityFile.delete()
        pairingsFile.delete()
    }

    private fun writeAtomically(target: File, write: (OutputStream) -> Unit) {
        if (!directory.isDirectory && !directory.mkdirs()) {
            throw IOException("não foi possível criar ${directory.name}")
        }
        restrictToOwner(directory)
        val temporary = File(directory, "${target.name}.tmp")
        temporary.outputStream().use(write)
        restrictToOwner(temporary)
        if (!temporary.renameTo(target)) {
            target.delete()
            if (!temporary.renameTo(target)) throw IOException("não foi possível gravar ${target.name}")
        }
    }

    private fun restrictToOwner(file: File) {
        file.setReadable(false, false); file.setReadable(true, true)
        file.setWritable(false, false); file.setWritable(true, true)
        if (file.isDirectory) { file.setExecutable(false, false); file.setExecutable(true, true) }
    }

    companion object {
        /** Subdiretório de `noBackupFilesDir` onde o app guarda isto. */
        const val DIRECTORY = "carplay-airplay"

        private const val IDENTITY_FILE = "accessory-identity.properties"
        private const val PAIRINGS_FILE = "pairings.properties"

        private const val PRIVATE_KEY = "privateKey"
        private const val PUBLIC_KEY = "publicKey"
        private const val PAIRING_ID = "pairingId"

        private const val ED25519_KEY_BYTES = 32

        /** Quantos telefones o carro lembra. Acima disto, o mais antigo sai. */
        private const val MAX_PAIRINGS = 8
    }
}
