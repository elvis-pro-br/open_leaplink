package com.leaplink.app.data

/**
 * Segunda linha do celular na lista: o modelo que o próprio Android Auto
 * informa no `device_name` da descoberta de serviços.
 *
 * O protocolo manda fabricante + código de fábrica (`samsung SM-A546E`), não o
 * nome comercial que o usuário reconhece ("Galaxy A54 5G" é desenhado pelo
 * Android Auto com o nome interno do aparelho e não atravessa o cabo). Daí a
 * tabela [MODELS], que traduz o código; ela cresce a cada build conforme
 * aparecem aparelhos novos na telemetria.
 *
 * Sem tradução, mostra o código — e só repete o fabricante quando a primeira
 * linha (o nome do descritor USB, ex. `SAMSUNG_Android`) ainda não o diz.
 */
object PhoneModelNames {

    /** Prefixo do código de fábrica (sem a letra de região) → nome comercial. */
    private data class Model(val codePrefix: String, val name: String)

    /**
     * Ordem não importa: vence o prefixo mais longo. Acrescentar aqui o que a
     * telemetria trouxer (linha `device_name:` do log nativo).
     */
    private val MODELS = listOf(
        // Galaxy A54 5G — SM-A546B/E/V/U/U1/W, SM-A5460. Aparelho de teste
        // (log do carro, 07/10/2026: "samsung SM-A546E").
        Model("SM-A546", "Galaxy A54 5G"),
    )

    /**
     * @param aaDeviceName `device_name` do Android Auto, ex. "samsung SM-A546E".
     * @param usbName nome mostrado na primeira linha, ex. "SAMSUNG_Android".
     * @return texto da segunda linha, ou null quando não há nada útil.
     */
    fun modelLabel(aaDeviceName: String?, usbName: String?): String? {
        val raw = aaDeviceName?.trim()?.replace(Regex("\\s+"), " ").orEmpty()
        if (raw.isEmpty()) return null

        val parts = raw.split(' ', limit = 2)
        val maker = if (parts.size == 2) parts[0] else ""
        val model = if (parts.size == 2) parts[1] else parts[0]

        commercialName(model)?.let { return it }

        if (maker.isEmpty()) return model
        val makerAlreadyShown = normalized(usbName).contains(normalized(maker)) ||
            normalized(model).startsWith(normalized(maker))
        return if (makerAlreadyShown) model else "${capitalized(maker)} $model"
    }

    /** Nome comercial do código de fábrica, se a tabela o conhece. */
    fun commercialName(modelCode: String): String? {
        val code = modelCode.trim().uppercase()
        return MODELS
            .filter { code.startsWith(it.codePrefix.uppercase()) }
            .maxByOrNull { it.codePrefix.length }
            ?.name
    }

    private fun normalized(text: String?): String =
        text.orEmpty().lowercase().filter { it.isLetterOrDigit() }

    private fun capitalized(word: String): String =
        word.lowercase().replaceFirstChar { it.titlecase() }
}
