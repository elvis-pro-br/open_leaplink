package com.leaplink.app.activation

import com.leaplink.app.diagnostics.OalLog
import com.leaplink.app.transport.usb.carplay.CarPlayAuthIdentity
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicLong

/**
 * A identidade MFi do CarPlay servida pela ativação: a chave vive no Keystore
 * ([ActivationKeystore.ACCESSORY_ALIAS], importada do servidor) e o certificado
 * é o X.509 do acessório, do qual se remonta o container PKCS#7 que o iPhone
 * espera ([ActivationProtocol.reconstructPkcs7]).
 *
 * Substitui a antiga identidade por arquivo embutido no APK: aqui não há nenhum
 * `offline-mfi` — nada de chave no pacote.
 */
class ActivatedVmfiIdentity(private val accessoryCertDer: ByteArray) : CarPlayAuthIdentity {

    private val cert: X509Certificate = ActivationProtocol.parseX509(accessoryCertDer)
    private val pkcs7: ByteArray = ActivationProtocol.reconstructPkcs7(accessoryCertDer)

    override val label: String = "VMFI.LeapLink (Android Keystore, ativado)"
    override val isAuthorized: Boolean = true

    override fun signChallenge(challenge: ByteArray): ByteArray {
        require(challenge.size == CarPlayAuthIdentity.CHALLENGE_BYTES) {
            "o desafio do CarPlay é um digest de ${CarPlayAuthIdentity.CHALLENGE_BYTES} bytes"
        }
        val der = ActivationKeystore.signAccessory(challenge)
        OalLog.i(TAG, "${ActivationKeystore.MARK} USO #${uses.incrementAndGet()}: desafio MFi assinado pelo Keystore")
        return CarPlayAuthIdentity.derToRawP256(der)
    }

    /** O container PKCS#7 completo, como o iPhone espera no `/auth-setup`. */
    override fun certificate(): ByteArray = pkcs7.copyOf()

    override fun publicKeyInfo(): ByteArray = cert.publicKey.encoded

    private companion object {
        const val TAG = "ActivationKeystore"
        val uses = AtomicLong()
    }
}
