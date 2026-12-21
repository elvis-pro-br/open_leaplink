package com.leaplink.app.transport.usb.carplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

class CarPlayAuthIdentityTest {

    @Test fun `the synthetic identity never claims to be authorized`() {
        // O iPhone rejeita uma identidade autoassinada; o codigo nunca pode
        // dizer o contrario.
        assertFalse(CarPlayAuthIdentity.Synthetic.generate().isAuthorized)
    }

    @Test fun `the default provider is the synthetic one`() {
        assertFalse(CarPlayAuthIdentity.SYNTHETIC.identity().isAuthorized)
    }

    @Test fun `a signature is 64 raw bytes, not DER`() {
        val identity = CarPlayAuthIdentity.Synthetic.generate()
        val challenge = ByteArray(CarPlayAuthIdentity.CHALLENGE_BYTES) { it.toByte() }
        val signature = identity.signChallenge(challenge)
        assertEquals(64, signature.size)
    }

    @Test fun `the signature verifies against the identity own public key`() {
        // Prova consistencia de chave — o mesmo cheque que a referencia faz ao
        // carregar uma identidade. Nao prova confianca: so que r,s batem com a
        // chave que vai no lugar do certificado.
        val identity = CarPlayAuthIdentity.Synthetic.generate()
        val challenge = ByteArray(CarPlayAuthIdentity.CHALLENGE_BYTES).also {
            java.security.SecureRandom().nextBytes(it)
        }
        val raw = identity.signChallenge(challenge)

        val publicKey = KeyFactory.getInstance("EC")
            .generatePublic(X509EncodedKeySpec(identity.publicKeyInfo()))
        val verifier = Signature.getInstance("NONEwithECDSA")
        verifier.initVerify(publicKey)
        verifier.update(challenge)
        assertTrue(verifier.verify(rawToDerP256(raw)))
    }

    @Test fun `a challenge that is not 32 bytes is refused`() {
        val identity = CarPlayAuthIdentity.Synthetic.generate()
        assertThrows(IllegalArgumentException::class.java) {
            identity.signChallenge(ByteArray(31))
        }
        assertThrows(IllegalArgumentException::class.java) {
            identity.signChallenge(ByteArray(33))
        }
    }

    @Test fun `der to raw strips the sign byte and left-pads each half`() {
        // DER com r e s de 32 bytes, r comecando em 0x00 (byte de sinal).
        val r = ByteArray(32) { 0x11 }
        val s = ByteArray(32) { 0x22 }
        val der = der(byteArrayOf(0x00) + r, s)  // r ganha o 0x00 de sinal
        val raw = CarPlayAuthIdentity.derToRawP256(der)
        assertEquals(64, raw.size)
        assertEquals(0x11.toByte(), raw[0])   // o 0x00 foi removido
        assertEquals(0x22.toByte(), raw[32])
    }

    @Test fun `der to raw left-pads a short integer with zeros`() {
        // r de 1 byte deve virar 31 zeros + o byte.
        val der = der(byteArrayOf(0x07), ByteArray(32) { 0x09 })
        val raw = CarPlayAuthIdentity.derToRawP256(der)
        assertEquals(64, raw.size)
        for (i in 0 until 31) assertEquals(0.toByte(), raw[i])
        assertEquals(0x07.toByte(), raw[31])
    }

    // -- helpers de DER para os testes --

    private fun der(r: ByteArray, s: ByteArray): ByteArray {
        val body = intTlv(r) + intTlv(s)
        return byteArrayOf(0x30, body.size.toByte()) + body
    }

    private fun intTlv(v: ByteArray): ByteArray = byteArrayOf(0x02, v.size.toByte()) + v

    /** Converte a assinatura crua de 64 bytes de volta para DER, para o verify. */
    private fun rawToDerP256(raw: ByteArray): ByteArray {
        fun trim(half: ByteArray): ByteArray {
            var v = half.dropWhile { it.toInt() == 0 }.toByteArray()
            if (v.isEmpty()) v = byteArrayOf(0)
            // Reintroduz o 0x00 se o bit alto estiver ligado (numero positivo).
            if (v[0].toInt() and 0x80 != 0) v = byteArrayOf(0) + v
            return v
        }
        val r = trim(raw.copyOfRange(0, 32))
        val s = trim(raw.copyOfRange(32, 64))
        return der(r, s)
    }
}
