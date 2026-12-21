package com.leaplink.app.access

import android.content.Context

/**
 * Termo de uso e isenção de responsabilidade, mostrado pelo [VinGateActivity] antes
 * do Bem-vindo e da ativação. O aceite é tácito: tocar em Continuar já aceita, sem
 * caixa de marcar. Quem já usava o app vê o termo uma vez depois de atualizar.
 *
 * Mudou o texto de um jeito que pede novo aceite? Aumente [VERSION].
 */
internal object TermsOfUse {
    const val VERSION = 1
    private const val PREFS = "termos_de_uso"
    private const val KEY_VERSION = "versao_aceita"
    private const val KEY_AT = "aceito_em"

    const val TITLE = "Termo de uso e isenção de responsabilidade"

    val ITEMS = listOf(
        "O LeapLink é gratuito, independente e não oficial. Não tem vínculo com a Leapmotor, o Google ou a Apple.",
        "As doações são voluntárias e servem só para apoiar o desenvolvimento do projeto. Não são pagamento " +
            "pelo app, não contratam serviço e não garantem suporte, prioridade nem qualquer benefício.",
        "Não há obrigação de suporte técnico, manutenção, correções ou atualizações. O app pode mudar ou " +
            "deixar de funcionar a qualquer momento.",
        "Por ser uma solução não oficial, o LeapLink pode falhar ou interferir no funcionamento da central " +
            "multimídia. O uso é por sua conta e risco, e os desenvolvedores não respondem por danos, perdas " +
            "ou custos decorrentes dele.",
        "Ao dirigir, a atenção ao trânsito é sua. Use o espelhamento com segurança e respeite a legislação.",
        "Para validar a licença e diagnosticar falhas, o app envia ao servidor do projeto o VIN do veículo " +
            "e registros técnicos de funcionamento.",
    )

    const val TACIT = "Ao tocar em Continuar ou seguir usando o LeapLink, você declara que leu e concorda com este termo."

    fun accepted(context: Context): Boolean =
        prefs(context).getInt(KEY_VERSION, 0) >= VERSION

    fun accept(context: Context) {
        prefs(context).edit()
            .putInt(KEY_VERSION, VERSION)
            .putLong(KEY_AT, System.currentTimeMillis())
            .apply()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
