package com.leaplink.app.transport.usb.carplay

/**
 * Quem está no cabo: o nome que o usuário deu ao telefone, o modelo e a versão
 * do iOS, lidos do lockdown **antes** do "Confiar neste computador?".
 *
 * ## Nome é dado pessoal; modelo e iOS não
 *
 * "iPhone de Elvis" identifica uma pessoa; `iPhone17,1` e `18.4` identificam uma
 * combinação de hardware e software. Por isso [uiLabel] — que vai para a tela do
 * carro, onde a informação útil é "é o meu telefone?" — leva o nome, e [logLine]
 * — que vai para a telemetria, com IP de origem arquivado — **não leva**: só o
 * tamanho dele, que é o bastante para saber se a leitura funcionou.
 *
 * Modelo e iOS no log são o que correlaciona defeito de verdade ("só quebra em
 * iPhone 15 com iOS 18"), e não dizem nada sobre a pessoa.
 *
 * ## A tabela de nomes comerciais é dado, não verdade
 *
 * O `ProductType` é um identificador de hardware; "iPhone 16 Pro" é tradução, e
 * a tradução é uma tabela mantida à mão. Duas regras que vêm disso:
 *
 * 1. o que não está na tabela aparece **cru** ([modelName] devolve o próprio
 *    identificador) — um rótulo chutado na tela do carro parece defeito do app;
 * 2. o **log sempre carrega o identificador cru**, nunca o nome traduzido, para
 *    que uma linha errada na tabela não possa corromper a telemetria. É a
 *    telemetria que corrige a tabela, com `ProductType` de aparelho real.
 */
data class IphoneDeviceInfo(
    val deviceName: String? = null,
    val productType: String? = null,
    val productVersion: String? = null,
    /** Classe da exceção, quando a leitura falhou. Nunca a mensagem. */
    val failureClass: String? = null,
) {
    val isEmpty: Boolean
        get() = deviceName == null && productType == null && productVersion == null

    /** O nome comercial quando conhecido; senão o próprio `ProductType`. */
    val modelName: String?
        get() = productType?.let { MARKETING_NAMES[it] ?: it }

    /** Para a tela do carro. Leva o nome do telefone. */
    fun uiLabel(): String {
        val parts = listOfNotNull(
            deviceName,
            modelName,
            productVersion?.let { "iOS $it" },
        )
        return if (parts.isEmpty()) "iPhone" else parts.joinToString(" • ")
    }

    /** Para a telemetria. Nunca leva o nome do telefone. */
    fun logLine(): String {
        if (isEmpty) return "iphone identification_failed failureClass=${code(failureClass) ?: "Unknown"}"
        return "iphone model=${code(productType) ?: "?"} ios=${code(productVersion) ?: "?"} " +
            "name_chars=${deviceName?.length ?: 0}" +
            (failureClass?.let { " partial failureClass=${code(it)}" } ?: "")
    }

    /** Um token por valor: o log é `key=value` separado por espaço. */
    private fun code(value: String?): String? =
        value?.replace(Regex("[^A-Za-z0-9_.,-]"), "_")?.take(32)

    companion object {
        /**
         * `ProductType` → nome comercial. Incompleta de propósito: só entra o que
         * está confirmado. A família do iPhone 17 (`iPhone18,x`) **não** está aqui
         * porque os identificadores não foram confirmados — ela aparece crua até
         * algum log trazer o valor real de um aparelho.
         */
        val MARKETING_NAMES: Map<String, String> = mapOf(
            "iPhone10,1" to "iPhone 8", "iPhone10,4" to "iPhone 8",
            "iPhone10,2" to "iPhone 8 Plus", "iPhone10,5" to "iPhone 8 Plus",
            "iPhone10,3" to "iPhone X", "iPhone10,6" to "iPhone X",
            "iPhone11,2" to "iPhone XS",
            "iPhone11,4" to "iPhone XS Max", "iPhone11,6" to "iPhone XS Max",
            "iPhone11,8" to "iPhone XR",
            "iPhone12,1" to "iPhone 11",
            "iPhone12,3" to "iPhone 11 Pro",
            "iPhone12,5" to "iPhone 11 Pro Max",
            "iPhone12,8" to "iPhone SE (2ª geração)",
            "iPhone13,1" to "iPhone 12 mini",
            "iPhone13,2" to "iPhone 12",
            "iPhone13,3" to "iPhone 12 Pro",
            "iPhone13,4" to "iPhone 12 Pro Max",
            "iPhone14,2" to "iPhone 13 Pro",
            "iPhone14,3" to "iPhone 13 Pro Max",
            "iPhone14,4" to "iPhone 13 mini",
            "iPhone14,5" to "iPhone 13",
            "iPhone14,6" to "iPhone SE (3ª geração)",
            "iPhone14,7" to "iPhone 14",
            "iPhone14,8" to "iPhone 14 Plus",
            "iPhone15,2" to "iPhone 14 Pro",
            "iPhone15,3" to "iPhone 14 Pro Max",
            "iPhone15,4" to "iPhone 15",
            "iPhone15,5" to "iPhone 15 Plus",
            "iPhone16,1" to "iPhone 15 Pro",
            "iPhone16,2" to "iPhone 15 Pro Max",
            "iPhone17,1" to "iPhone 16 Pro",
            "iPhone17,2" to "iPhone 16 Pro Max",
            "iPhone17,3" to "iPhone 16",
            "iPhone17,4" to "iPhone 16 Plus",
            "iPhone17,5" to "iPhone 16e",
        )
    }
}
