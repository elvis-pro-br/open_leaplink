package com.leaplink.app.transport.usb.carplay

/** O pedacinho de plist que as mensagens do lockdown precisam. */
sealed class LockdownPlistValue {

    data class Dictionary(val entries: Map<String, LockdownPlistValue>) : LockdownPlistValue()

    data class Text(val value: String) : LockdownPlistValue()

    data class Integer(val value: Long) : LockdownPlistValue()

    data class Boolean(val value: kotlin.Boolean) : LockdownPlistValue()

    /**
     * `<data>` — bytes em base64.
     *
     * Não é `data class` de propósito: copia na entrada e na saída, para o
     * chamador não guardar referência ao array interno. Aqui passam
     * certificados e chaves do emparelhamento; um array compartilhado
     * mutável seria a forma mais discreta de vazar ou corromper um deles.
     */
    class Data(bytes: ByteArray) : LockdownPlistValue() {
        private val value = bytes.copyOf()

        val bytes: ByteArray get() = value.copyOf()
    }
}
