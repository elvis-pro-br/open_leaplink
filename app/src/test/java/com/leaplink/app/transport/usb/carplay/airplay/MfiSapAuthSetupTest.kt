package com.leaplink.app.transport.usb.carplay.airplay

import com.leaplink.app.transport.usb.carplay.CarPlayAuthIdentity
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.DERSequence
import java.math.BigInteger

class MfiSapAuthSetupTest {
    @Test fun decryptsAndVerifiesActualSignatureWithoutHashingDigestTwice() {
        val phone = AirPlayCrypto.x25519Generate()
        val identity = CarPlayAuthIdentity.Synthetic.generate()
        val response = MfiSapAuthSetup.handle(byteArrayOf(1) + phone.publicKey, identity)!!
        val input = ByteBuffer.wrap(response)
        val accessory = ByteArray(32).also(input::get)
        val cert = ByteArray(input.int).also(input::get)
        val encrypted = ByteArray(input.int).also(input::get)
        assertEquals(0, input.remaining())
        assertArrayEquals(identity.certificate(), cert)
        val shared = AirPlayCrypto.x25519Shared(phone.privateKey, accessory)
        fun sha1(label: String) = MessageDigest.getInstance("SHA-1").digest(label.toByteArray() + shared).copyOf(16)
        val signature = Cipher.getInstance("AES/CTR/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(sha1("AES-KEY"), "AES"), IvParameterSpec(sha1("AES-IV")))
        }.doFinal(encrypted)
        assertEquals(64, signature.size)
        val der = DERSequence(arrayOf(
            ASN1Integer(BigInteger(1, signature.copyOfRange(0, 32))),
            ASN1Integer(BigInteger(1, signature.copyOfRange(32, 64))),
        )).encoded
        val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(identity.publicKeyInfo()))
        val verifier = Signature.getInstance("NONEwithECDSA").apply {
            initVerify(key); update(MessageDigest.getInstance("SHA-256").digest(accessory + phone.publicKey))
        }
        assertTrue(verifier.verify(der))
    }

    @Test fun invalidVersionLengthAndLowOrderKeyNeverReachSigning() {
        val forbidden = object : CarPlayAuthIdentity {
            override val label = "discardable"
            override val isAuthorized = false
            override fun publicKeyInfo(): ByteArray = error("certificate must not be read")
            override fun signChallenge(challenge: ByteArray): ByteArray = error("must not sign")
        }
        for (request in listOf(ByteArray(0), ByteArray(32), byteArrayOf(2) + ByteArray(32), byteArrayOf(1) + ByteArray(32))) {
            assertNull(MfiSapAuthSetup.handle(request, forbidden))
        }
    }
}
