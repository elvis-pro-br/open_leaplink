package com.leaplink.app.ui.settings

import com.leaplink.app.diagnostics.UploadEndpointPolicy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.HttpURLConnection
import java.net.URL

/** Valores oferecidos na tela; o servidor recusa qualquer outro. */
internal val DONATION_AMOUNTS = listOf(10, 20, 50, 100)

/** Cobrança Pix criada pelo servidor de doações (server/doacao). */
internal data class DonationCharge(
    val id: String,
    val amount: Int,
    val pixCode: String,
    val qrPngBase64: String,
)

internal enum class DonationStatus { PENDING, APPROVED, EXPIRED, FAILED }

/**
 * Cliente do servidor de doações. Nunca fala com o Mercado Pago: a credencial
 * fica no servidor. Chamadas bloqueantes; usar em Dispatchers.IO.
 */
internal class DonationClient(
    private val baseUrl: String,
    private val openConnection: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
) {
    private companion object {
        const val CONNECT_TIMEOUT_MS = 15_000
        const val READ_TIMEOUT_MS = 30_000
    }

    fun create(amount: Int): Result<DonationCharge> = runCatching {
        require(amount in DONATION_AMOUNTS) { "valor fora da lista" }
        val body = request("POST", "/pix", """{"valor":$amount}""")
        parseCharge(body)
    }

    fun status(id: String): Result<DonationStatus> = runCatching {
        // Orders do Mercado Pago: "ORD" seguido de letras e números.
        require(id.length in 4..64 && id.all { it in '0'..'9' || it in 'A'..'Z' }) { "id inválido" }
        parseStatus(request("GET", "/pix/$id", null))
    }

    private fun request(method: String, path: String, payload: String?): String {
        val url = baseUrl.trimEnd('/') + path
        check(UploadEndpointPolicy.isAllowed(url)) { "HTTPS obrigatório" }
        val conn = openConnection(URL(url))
        try {
            conn.requestMethod = method
            conn.instanceFollowRedirects = false
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.setRequestProperty("Accept", "application/json")
            if (payload != null) {
                val bytes = payload.toByteArray(Charsets.UTF_8)
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.outputStream.use { it.write(bytes) }
            }
            val code = conn.responseCode
            if (code !in 200..299) throw DonationHttpException(code)
            return conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        } finally {
            conn.disconnect()
        }
    }
}

internal class DonationHttpException(val code: Int) : Exception("HTTP $code")

internal fun parseCharge(body: String): DonationCharge {
    val obj = Json.parseToJsonElement(body).jsonObject
    val charge = DonationCharge(
        id = obj.text("id"),
        amount = obj["valor"]?.jsonPrimitive?.intOrNull ?: 0,
        pixCode = obj.text("qr_code"),
        qrPngBase64 = obj.text("qr_code_base64"),
    )
    require(charge.id.isNotEmpty() && charge.pixCode.isNotEmpty()) { "cobrança incompleta" }
    return charge
}

internal fun parseStatus(body: String): DonationStatus =
    when (Json.parseToJsonElement(body).jsonObject.text("status")) {
        "aprovado" -> DonationStatus.APPROVED
        "pendente" -> DonationStatus.PENDING
        "expirado" -> DonationStatus.EXPIRED
        else -> DonationStatus.FAILED
    }

private fun JsonObject.text(key: String): String = this[key]?.jsonPrimitive?.contentOrNull.orEmpty()
