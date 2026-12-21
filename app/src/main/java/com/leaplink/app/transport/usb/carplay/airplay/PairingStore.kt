// Portado do núcleo shared do DiPlay/xcertplay (GPL-3.0).
// Origem: airplay/PairingStore.kt; ver docs/PORTING-CARPLAY.md.
package com.leaplink.app.transport.usb.carplay.airplay

/** Store of paired controllers keyed by their long-term Ed25519 public key. */
class PairingStore(private val onSave: ((String, ByteArray) -> Unit)? = null) {
    private val entries = HashMap<String, ByteArray>()

    @Synchronized
    fun save(identifier: String, longTermPublicKey: ByteArray) {
        require(identifier.isNotEmpty() && identifier.toByteArray(Charsets.UTF_8).size <= 1024)
        require(longTermPublicKey.size == 32) { "Ed25519 exige chave pública de 32 bytes" }
        val copy = longTermPublicKey.copyOf()
        onSave?.invoke(identifier, copy.copyOf())
        entries[identifier] = copy
    }

    @Synchronized
    fun get(identifier: String): ByteArray? = entries[identifier]?.copyOf()

    @Synchronized
    fun clear() = entries.clear()
}
