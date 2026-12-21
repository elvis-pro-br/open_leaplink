package com.leaplink.app.carlinkit.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * As mensagens que o dongle manda à central, já interpretadas.
 *
 * Só o que a central usa ganha classe própria; o resto vira [Info] (registrado,
 * não tratado) ou [Unknown]. Vídeo e áudio ficam como [Video] e [Audio] com a
 * carga crua — a interpretação deles é da fase de mídia.
 *
 * Portado de `MessageParser` do carlink_native (Unlicense), com o JSON lido por
 * kotlinx.serialization (testável em JVM) e cada leitura limitada ao que a carga
 * realmente tem.
 */
sealed class CarlinkitMessage {
    abstract val type: MessageType

    /** Um celular conectou ao dongle. */
    data class Plugged(val phoneType: PhoneType, val rawPhoneType: Int, val wifi: Int?) : CarlinkitMessage() {
        override val type get() = MessageType.PLUGGED
    }

    /** O celular saiu do dongle. */
    data object Unplugged : CarlinkitMessage() {
        override val type get() = MessageType.UNPLUGGED
    }

    /** Fase da sessão: 0 encerrada, 7 conectando, 8 transmitindo, 13 negociação recusada. */
    data class Phase(val phase: Int) : CarlinkitMessage() {
        override val type get() = MessageType.PHASE
        val label: String
            get() = when (phase) {
                0 -> "terminated"
                7 -> "connecting"
                8 -> "streaming"
                13 -> "negotiation_failed"
                else -> "unknown"
            }
    }

    data class CommandMessage(val command: Command, val rawId: Int) : CarlinkitMessage() {
        override val type get() = MessageType.COMMAND
    }

    data class SoftwareVersion(val version: String) : CarlinkitMessage() {
        override val type get() = MessageType.SOFTWARE_VERSION
    }

    /**
     * Configuração em JSON. Duas formas: a do dongle (com `DevList`, a lista de
     * celulares pareados) e a do celular conectado (com `MDModel`).
     */
    data class BoxSettings(val json: JsonObject) : CarlinkitMessage() {
        override val type get() = MessageType.BOX_SETTINGS
        val isPhoneInfo: Boolean get() = "MDModel" in json
        val devices: List<PairedDevice> get() = CarlinkitParser.pairedDevices(json)
    }

    /** Lista de pareados no formato binário (`MAC` seguido do nome, concatenados). */
    data class PairedList(val devices: List<PairedDevice>) : CarlinkitMessage() {
        override val type get() = MessageType.BLUETOOTH_PAIRED_LIST
    }

    /** MAC Bluetooth do celular que está conectando. */
    data class PeerAddress(override val type: MessageType, val mac: String) : CarlinkitMessage()

    /** Quadro de vídeo: cabeçalho de 20 bytes do dongle seguido do H.264. */
    class Video(val payload: ByteArray, val length: Int) : CarlinkitMessage() {
        override val type get() = MessageType.VIDEO_DATA
    }

    /** Áudio (PCM ou comando de áudio). Interpretado na fase de mídia. */
    class Audio(val payload: ByteArray, val length: Int) : CarlinkitMessage() {
        override val type get() = MessageType.AUDIO_DATA
    }

    /**
     * Mídia e navegação vindas do celular ([MessageType.MEDIA_DATA]): um
     * subtipo e, conforme ele, campos JSON ([fields]) ou uma imagem ([image]).
     * Subtipos: 1 metadados da música, 2 capa do Android Auto (PNG), 3 capa do
     * CarPlay (JPEG), 100 estado da chamada, 200 navegação (JSON), 201 ícone de
     * manobra.
     */
    class Media(
        val subtype: Int,
        val fields: JsonObject?,
        val image: ByteArray?,
        /** O JSON não era válido e [fields] saiu do [CarlinkitParser.looseFields]. */
        val loose: Boolean = false,
    ) : CarlinkitMessage() {
        override val type get() = MessageType.MEDIA_DATA

        companion object {
            const val SONG = 1
            const val COVER_AA = 2
            const val COVER_CARPLAY = 3
            const val CALL_STATUS = 100
            const val NAVI_JSON = 200
            const val NAVI_IMAGE = 201
        }

        override fun toString(): String =
            "Media(subtype=$subtype, keys=${fields?.keys}, image=${image?.size}, loose=$loose)"
    }

    /** Mensagem conhecida que só é registrada. */
    data class Info(override val type: MessageType, val value: String) : CarlinkitMessage()

    /** Tipo que este app não conhece. */
    class Unknown(val rawType: Int, val length: Int) : CarlinkitMessage() {
        override val type get() = MessageType.UNKNOWN
    }
}

/** Um celular pareado com o dongle. */
data class PairedDevice(
    val mac: String,
    val name: String,
    /** "CarPlay", "AndroidAuto" ou "HiCar", quando o dongle informa. */
    val kind: String? = null,
    /** Última conexão como o dongle escreve ("2026-01-19 11:54:58"), quando informa. */
    val lastConnected: String? = null,
)

object CarlinkitParser {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val macPattern = Regex("[0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5}")
    private val controlChars = Regex("[\\x00-\\x1F\\x7F]+")

    /**
     * Interpreta uma mensagem. [payload] pode ser maior que [length] (buffer
     * reaproveitado); só os primeiros [length] bytes contam.
     */
    fun parse(rawType: Int, payload: ByteArray, length: Int = payload.size): CarlinkitMessage {
        val len = length.coerceIn(0, payload.size)
        val type = MessageType.fromId(rawType)
        return when (type) {
            MessageType.PLUGGED -> plugged(payload, len)
            MessageType.UNPLUGGED -> CarlinkitMessage.Unplugged
            MessageType.PHASE -> CarlinkitMessage.Phase(int(payload, len, 0) ?: -1)
            MessageType.COMMAND -> {
                val id = int(payload, len, 0) ?: -1
                CarlinkitMessage.CommandMessage(Command.fromId(id), id)
            }
            MessageType.SOFTWARE_VERSION -> CarlinkitMessage.SoftwareVersion(text(payload, len))
            MessageType.BOX_SETTINGS -> boxSettings(payload, len)
            MessageType.BLUETOOTH_PAIRED_LIST -> CarlinkitMessage.PairedList(pairedList(payload, len))
            MessageType.PEER_BLUETOOTH_ADDRESS, MessageType.PEER_BLUETOOTH_ADDRESS_ALT ->
                macPattern.find(text(payload, len))?.let { CarlinkitMessage.PeerAddress(type, it.value) }
                    ?: CarlinkitMessage.Info(type, "${len}B")
            MessageType.VIDEO_DATA -> CarlinkitMessage.Video(payload, len)
            MessageType.MEDIA_DATA -> media(payload, len)
            MessageType.AUDIO_DATA -> CarlinkitMessage.Audio(payload, len)
            MessageType.BLUETOOTH_DEVICE_NAME, MessageType.WIFI_DEVICE_NAME,
            MessageType.BLUETOOTH_ADDRESS, MessageType.BLUETOOTH_PIN,
            MessageType.MANUFACTURER_INFO, MessageType.EXTENDED_MFG_INFO,
            MessageType.HI_CAR_LINK, MessageType.DISK_INFO, MessageType.FORGET_BLUETOOTH_ADDR ->
                CarlinkitMessage.Info(type, text(payload, len))
            MessageType.OPEN -> {
                val w = int(payload, len, 0)
                val h = int(payload, len, 4)
                CarlinkitMessage.Info(type, if (w != null && h != null) "${w}x$h" else "${len}B")
            }
            MessageType.STATUS_VALUE, MessageType.LOGO_TYPE, MessageType.UPDATE_PROGRESS ->
                CarlinkitMessage.Info(type, int(payload, len, 0)?.toString() ?: "${len}B")
            MessageType.UNKNOWN -> CarlinkitMessage.Unknown(rawType, len)
            else -> CarlinkitMessage.Info(type, hex(payload, len))
        }
    }

    private fun plugged(payload: ByteArray, len: Int): CarlinkitMessage {
        val raw = int(payload, len, 0) ?: return CarlinkitMessage.Plugged(PhoneType.UNKNOWN, -1, null)
        return CarlinkitMessage.Plugged(PhoneType.fromId(raw), raw, int(payload, len, 4))
    }

    private fun media(payload: ByteArray, len: Int): CarlinkitMessage {
        val subtype = int(payload, len, 0) ?: return CarlinkitMessage.Info(MessageType.MEDIA_DATA, "${len}B")
        val body = len - 4
        return when (subtype) {
            CarlinkitMessage.Media.COVER_AA, CarlinkitMessage.Media.COVER_CARPLAY, CarlinkitMessage.Media.NAVI_IMAGE ->
                CarlinkitMessage.Media(subtype, null, if (body > 0) payload.copyOfRange(4, len) else null)
            else -> {
                val text = mediaText(String(payload, 4, body.coerceAtLeast(0), Charsets.UTF_8))
                runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
                    ?.let { CarlinkitMessage.Media(subtype, it, null) }
                    ?: CarlinkitMessage.Media(subtype, looseFields(text), null, loose = true)
            }
        }
    }

    /**
     * O JSON de mídia do dongle, até o primeiro NUL: o fim vem com zero ou mais
     * NULs, às vezes com restos do buffer depois deles. Quando nem assim é JSON
     * válido (o dongle não escapa aspas nem barras dos nomes: `12" Mix`,
     * `AC\DC`), o [looseFields] lê os campos. Rejeitado inteiro, o pacote levaria
     * título e álbum juntos — e no carro (16/10 08:58) metade das músicas pelo
     * CarPlay do dongle ficou só com o artista, sem título nem álbum.
     */
    internal fun mediaText(raw: String): String = raw.substringBefore('\u0000').trim()

    /**
     * Lê `"Chave":valor` sem exigir JSON válido: um texto vai até a aspa que
     * fecha antes de `,"Chave":` ou do `}` final.
     */
    internal fun looseFields(text: String): JsonObject? {
        if (!text.startsWith("{")) return null
        val keys = looseKey.findAll(text).toList()
        if (keys.isEmpty()) return null
        val fields = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>()
        keys.forEachIndexed { i, key ->
            val end = if (i + 1 < keys.size) keys[i + 1].range.first else text.lastIndexOf('}').coerceAtLeast(key.range.last + 1)
            val value = text.substring(key.range.last + 1, end).trim().removeSuffix(",").trim()
            fields[key.groupValues[1]] = when {
                value.length >= 2 && value.startsWith('"') && value.endsWith('"') ->
                    JsonPrimitive(value.substring(1, value.length - 1).replace("\\\"", "\"").replace("\\/", "/"))
                value.toLongOrNull() != null -> JsonPrimitive(value.toLong())
                value.toDoubleOrNull() != null -> JsonPrimitive(value.toDouble())
                else -> JsonPrimitive(value)
            }
        }
        return JsonObject(fields)
    }

    /** Uma chave no início do objeto ou depois de uma vírgula: `{"Chave":` ou `,"Chave":`. */
    private val looseKey = Regex("""[{,]\s*"([A-Za-z][A-Za-z0-9_]*)"\s*:""")

    private fun boxSettings(payload: ByteArray, len: Int): CarlinkitMessage {
        val body = text(payload, len)
        val obj = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
            ?: return CarlinkitMessage.Info(MessageType.BOX_SETTINGS, "unparsed ${len}B")
        return CarlinkitMessage.BoxSettings(obj)
    }

    /** `DevList` do JSON do dongle: `[{"id": MAC, "name", "type", "time", ...}]`. */
    internal fun pairedDevices(obj: JsonObject): List<PairedDevice> {
        val list = obj["DevList"] as? JsonArray ?: return emptyList()
        return list.mapNotNull { item ->
            val entry = item as? JsonObject ?: return@mapNotNull null
            val mac = (entry["id"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            if (!macPattern.matches(mac)) return@mapNotNull null
            val name = (entry["name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            PairedDevice(
                mac = mac,
                name = name.ifEmpty { mac },
                kind = (entry["type"] as? JsonPrimitive)?.contentOrNull?.ifEmpty { null },
                lastConnected = (entry["time"] as? JsonPrimitive)?.contentOrNull?.ifEmpty { null },
            )
        }
    }

    /**
     * Lista binária: o MAC (`XX:XX:XX:XX:XX:XX`) marca o início de cada aparelho
     * e o nome vai até o próximo MAC — com ou sem separador entre eles, como os
     * dongles reais mandam.
     */
    internal fun pairedList(payload: ByteArray, len: Int): List<PairedDevice> {
        val raw = String(payload, 0, len, Charsets.UTF_8).replace(controlChars, "")
        val macs = macPattern.findAll(raw).toList()
        return macs.mapIndexed { i, match ->
            val end = if (i + 1 < macs.size) macs[i + 1].range.first else raw.length
            val name = raw.substring(match.range.last + 1, end).trim()
            PairedDevice(match.value, name.ifEmpty { match.value })
        }
    }

    private fun int(payload: ByteArray, len: Int, offset: Int): Int? =
        if (len >= offset + 4) {
            ByteBuffer.wrap(payload, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int
        } else {
            null
        }

    private fun text(payload: ByteArray, len: Int): String =
        String(payload, 0, len, Charsets.UTF_8).trim('\u0000').trim()

    private fun hex(payload: ByteArray, len: Int): String {
        val shown = len.coerceAtMost(32)
        val bytes = (0 until shown).joinToString(" ") { "%02X".format(payload[it]) }
        return if (len > shown) "$bytes… (${len}B)" else bytes
    }

    /** Lê um inteiro de um campo JSON que o firmware às vezes manda como texto. */
    internal fun JsonObject.intField(key: String): Int? = (this[key] as? JsonPrimitive)?.let {
        it.intOrNull ?: it.contentOrNull?.toIntOrNull()
    }
}
