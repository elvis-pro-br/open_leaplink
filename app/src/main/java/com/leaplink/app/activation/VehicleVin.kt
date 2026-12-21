package com.leaplink.app.activation

import android.content.Context
import com.leaplink.app.diagnostics.OalLog
import com.leaplink.app.diagnostics.system.DiagnosticCommand
import java.io.File
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

/**
 * Lê o VIN do veículo das fontes da LeapOS. É o mesmo material que o portão de
 * acesso usava antes ([com.leaplink.app.access.VinAccess]); agora ele só serve
 * para dizer ao servidor **qual carro** está pedindo a ativação — a decisão de
 * permitir é do servidor, não mais de uma lista embutida.
 */
object VehicleVin {
    private const val TAG = "VehicleVin"
    private val VIN = Regex("[A-HJ-NPR-Z0-9]{17}")

    fun normalize(raw: String): String? =
        raw.trim().uppercase(Locale.ROOT).replace(" ", "").replace("-", "").takeIf { VIN.matches(it) }

    /** VIN único e normalizado, ou `null` se nenhuma fonte deu um, ou se divergem. */
    fun observed(context: Context): String? {
        val values = readRaw(context).mapNotNull(::normalize).distinct()
        return values.singleOrNull()
    }

    private fun readRaw(context: Context): List<String> {
        val values = mutableListOf<String>()
        runCatching {
            val read = DiagnosticCommand().capture(listOf("getprop", "persist.sys.lp.vin"), 750, 1024)
            if (read["status"]?.jsonPrimitive?.content == "read")
                values += read["output"]?.jsonPrimitive?.content.orEmpty()
        }.onFailure { OalLog.w(TAG, "getprop VIN falhou=${it.javaClass.simpleName}") }
        runCatching {
            val source = File("/persist/leapmotor/VinInfo")
            if (source.isFile && source.canRead()) {
                val bytes = source.inputStream().use { it.readNBytes(1024) }
                val contents = bytes.toString(Charsets.UTF_8).trim()
                val json = runCatching { Json.parseToJsonElement(contents) }.getOrNull()
                values += when (json) {
                    is JsonPrimitive -> json.content
                    is JsonObject -> (json["vin"] ?: json["VIN"])?.jsonPrimitive?.content.orEmpty()
                    else -> contents
                }
            }
        }.onFailure { OalLog.w(TAG, "arquivo VIN falhou=${it.javaClass.simpleName}") }
        return values
    }
}
