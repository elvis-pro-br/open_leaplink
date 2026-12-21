package com.leaplink.app.data

import com.leaplink.app.diagnostics.OalLog
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject

/**
 * Aparelho que já fechou uma sessão de projeção pelo cabo.
 *
 * Uma lista só para os três: celular Android, iPhone e adaptador. É o
 * histórico do que projetou nesta central, ordenado pela última conexão —
 * não três listas por protocolo. Quem pluga o cabo quer o aparelho de ontem
 * no topo, e não saber em qual aba ele foi guardado.
 *
 * [phoneId] vem do número de série USB (o mesmo antes e depois da troca para
 * modo acessório). Sem série legível, cai para fabricante+modelo.
 */
data class KnownUsbPhone(
    val phoneId: String,
    val friendlyName: String,
    val lastConnectedMs: Long,
    /**
     * VID/PID do celular em modo normal — antes da troca para acessório.
     *
     * [phoneId] depende do número de série, e a série só é legível com a
     * permissão USB já concedida. Para reconhecer um celular memorizado assim
     * que ele é plugado, e decidir conectar sozinho, basta o par VID/PID, que
     * vem do descritor e é legível sem permissão. 0 nas entradas gravadas
     * antes desta versão.
     */
    val vendorId: Int = 0,
    val productId: Int = 0,
    /**
     * Segunda linha na lista: o modelo informado pelo Android Auto, já
     * traduzido por [PhoneModelNames]. Vazio até a primeira sessão que o traga.
     */
    val modelLabel: String = "",
    /**
     * Por qual protocolo este aparelho projetou.
     *
     * Grava o nome do enum, não o índice: reordenar
     * [com.leaplink.app.protocol.ProtocolKind] não pode reetiquetar o que já
     * está no disco. As entradas gravadas antes desta versão não têm o campo
     * e voltam como `ANDROID_AUTO`, que é o único que existia.
     */
    val protocol: com.leaplink.app.protocol.ProtocolKind =
        com.leaplink.app.protocol.ProtocolKind.ANDROID_AUTO,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("phone_id", phoneId)
        put("friendly_name", friendlyName)
        put("last_connected_ms", lastConnectedMs)
        put("vendor_id", vendorId)
        put("product_id", productId)
        if (modelLabel.isNotBlank()) put("model_label", modelLabel)
        put("protocol", protocol.name)
    }

    /** True quando este celular memorizado é o dispositivo descrito. */
    fun matches(vendorId: Int, productId: Int, phoneId: String?): Boolean {
        if (phoneId != null && phoneId == this.phoneId) return true
        return this.vendorId != 0 && this.vendorId == vendorId && this.productId == productId
    }

    companion object {
        fun fromJson(obj: JSONObject): KnownUsbPhone? {
            val id = obj.optString("phone_id", "").takeIf { it.isNotBlank() } ?: return null
            val name = obj.optString("friendly_name", "").takeIf { it.isNotBlank() } ?: "Celular"
            return KnownUsbPhone(
                phoneId = id,
                friendlyName = name,
                lastConnectedMs = obj.optLong("last_connected_ms", 0L),
                vendorId = obj.optInt("vendor_id", 0),
                productId = obj.optInt("product_id", 0),
                modelLabel = obj.optString("model_label", ""),
                // Ausente nas entradas antigas, e um nome desconhecido (de
                // uma versão mais nova que esta) também cai no padrão em vez
                // de descartar a memória inteira.
                protocol = com.leaplink.app.protocol.ProtocolKind
                    .fromStoredName(obj.optString("protocol", "")),
            )
        }

        /** Identidade estável a partir dos descritores USB; null se nada for legível. */
        fun idFor(serial: String?, manufacturer: String?, product: String?): String? {
            serial?.trim()?.takeIf { it.isNotEmpty() }?.let { return "usb:$it" }
            val model = listOfNotNull(manufacturer?.trim(), product?.trim())
                .filter { it.isNotEmpty() }
                .joinToString(" ")
            return model.takeIf { it.isNotEmpty() }?.let { "usb-model:$it" }
        }
    }
}

/**
 * Lista persistente dos celulares memorizados, mostrada na tela inicial.
 * Mais recente primeiro. Mesmo modelo de concorrência do [KnownPhonesStore].
 */
class KnownUsbPhonesStore(private val preferences: AppPreferences) {

    companion object {
        private const val TAG = "KnownUsbPhonesStore"
        private const val MAX_PHONES = 10
    }

    val phones: Flow<List<KnownUsbPhone>> = preferences.knownUsbPhonesJson.map { parse(it) }

    /**
     * Registra uma conexão bem-sucedida.
     *
     * Só é chamado quando a sessão de projeção realmente abriu, nunca na
     * detecção: a lista é o histórico do que projetou, não do que apareceu no
     * barramento.
     *
     * A entrada vai para a frente da lista, que é o que mantém a ordem por
     * última conexão sem precisar reordenar na leitura.
     */
    suspend fun recordConnection(
        phoneId: String,
        friendlyName: String,
        vendorId: Int = 0,
        productId: Int = 0,
        modelLabel: String = "",
        protocol: com.leaplink.app.protocol.ProtocolKind =
            com.leaplink.app.protocol.ProtocolKind.ANDROID_AUTO,
    ) {
        val current = parse(preferences.knownUsbPhonesJson.first())
        val previous = current.firstOrNull { it.phoneId == phoneId }
        val updated = listOf(
            KnownUsbPhone(
                phoneId = phoneId,
                friendlyName = friendlyName.ifBlank { previous?.friendlyName ?: "Celular" },
                lastConnectedMs = System.currentTimeMillis(),
                // Mantém o VID/PID já conhecido quando esta conexão não trouxe
                // um (reconexão direto em modo acessório, por exemplo).
                vendorId = vendorId.takeIf { it != 0 } ?: previous?.vendorId ?: 0,
                productId = vendorId.takeIf { it != 0 }?.let { productId } ?: previous?.productId ?: 0,
                modelLabel = modelLabel.ifBlank { previous?.modelLabel.orEmpty() },
                protocol = protocol,
            )
        ) + current.filter { it.phoneId != phoneId }
        preferences.setKnownUsbPhonesJson(serialize(updated.take(MAX_PHONES)))
    }

    suspend fun forget(phoneId: String) {
        val current = parse(preferences.knownUsbPhonesJson.first())
        preferences.setKnownUsbPhonesJson(serialize(current.filter { it.phoneId != phoneId }))
    }

    private fun serialize(phones: List<KnownUsbPhone>): String {
        val arr = JSONArray()
        phones.forEach { arr.put(it.toJson()) }
        return arr.toString()
    }

    private fun parse(json: String): List<KnownUsbPhone> {
        return try {
            val arr = JSONArray(json)
            (0 until arr.length()).mapNotNull { i ->
                runCatching { KnownUsbPhone.fromJson(arr.getJSONObject(i)) }.getOrNull()
            }.sortedByDescending { it.lastConnectedMs }
        } catch (e: Exception) {
            OalLog.w(TAG, "Failed to parse known USB phones; returning empty: ${e.message}")
            emptyList()
        }
    }
}
