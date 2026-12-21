package com.leaplink.app.activation

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import org.json.JSONObject

/**
 * Cliente HTTP da ativação. Só HTTPS (como a telemetria, recusa o resto). O
 * `User-Agent` padrão do `HttpURLConnection` do Android (`Dalvik/…`) passa pelo
 * Cloudflare — ver [[leaplog-endpoint]]; não trocar por `urllib`/script.
 */
internal object ActivationHttp {

    data class Response(val code: Int, val body: JSONObject)

    class NetworkError(message: String) : IOException(message)

    fun post(path: String, body: JSONObject, seal: String? = null): Response {
        val url = URL(ActivationConfig.endpoint + path)
        if (!url.protocol.equals("https", true)) throw NetworkError("endpoint não é HTTPS")
        val conn = (url.openConnection() as HttpsURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 10_000
            readTimeout = 15_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "application/json")
            seal?.let { setRequestProperty("X-Ativa-Selo", it) }
        }
        return try {
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val text = stream.use { it.readBytes().toString(Charsets.UTF_8) }
            Response(code, runCatching { JSONObject(text) }.getOrDefault(JSONObject()))
        } catch (e: Exception) {
            throw NetworkError(e.javaClass.simpleName)
        } finally {
            conn.disconnect()
        }
    }
}
