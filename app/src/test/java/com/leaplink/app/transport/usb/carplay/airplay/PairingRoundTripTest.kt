package com.leaplink.app.transport.usb.carplay.airplay

import org.junit.Assert.*
import org.junit.Test
import java.math.BigInteger
import java.security.MessageDigest

/** Cliente SRP calculado separadamente para testar os seis estados do responder. */
class PairingRoundTripTest {
    private val accessory = AirPlayIdentity.generate()
    private val controller = AirPlayCrypto.ed25519Generate()
    private val controllerId = "iphone-discardable"

    @Test fun fullSetupPersistsControllerOnlyAfterVerifiedSignature() {
        val store = PairingStore()
        val setup = PairSetup(accessory, store)
        val key = setupThroughProof(setup)
        val result = finishSetup(setup, key)
        assertEquals(6, state(result))
        assertTrue(setup.complete)
        assertArrayEquals(controller.publicKey, store.get(controllerId))
        val encryptionKey = hkdf(key, "Pair-Setup-Encrypt-Salt", "Pair-Setup-Encrypt-Info")
        val response = Tlv8Codec.decode(AirPlayCrypto.chachaOpen(encryptionKey,
            AirPlayCrypto.nonceLabel("PS-Msg06"), result.getValue(5)))
        assertEquals(accessory.pairingId, response.getValue(1).toString(Charsets.UTF_8))
        val signKey = hkdf(key, "Pair-Setup-Accessory-Sign-Salt", "Pair-Setup-Accessory-Sign-Info")
        assertTrue(AirPlayCrypto.ed25519Verify(accessory.publicKey,
            signKey + response.getValue(1) + response.getValue(3), response.getValue(10)))
    }

    @Test fun wrongControllerSignatureDoesNotPersistPairing() {
        val store = PairingStore()
        val setup = PairSetup(accessory, store)
        val key = setupThroughProof(setup)
        val result = finishSetup(setup, key, tamper = true)
        assertEquals(2, result.getValue(7)[0].toInt())
        assertFalse(setup.complete)
        assertNull(store.get(controllerId))
    }

    @Test fun zeroPublicKeyAndWrongSrpProofAreRejected() {
        val setup = PairSetup(accessory, PairingStore())
        setup.handle(tlv(6 to byteArrayOf(1)))
        val result = decode(setup.handle(tlv(6 to byteArrayOf(3), 3 to byteArrayOf(0), 4 to ByteArray(64))))
        assertEquals(2, result.getValue(7)[0].toInt())
        assertFalse(setup.complete)
    }

    @Test fun verifyAuthenticatesBothPeersAndDerivesOppositeDirectionKeys() {
        val store = PairingStore().apply { save(controllerId, controller.publicKey) }
        val verify = PairVerify(accessory, store)
        val client = VerifyClient(accessory, controller, controllerId)
        val response = decode(verify.handle(client.first()))
        val last = client.finish(response)
        assertEquals(4, state(decode(verify.handle(last))))
        assertTrue(verify.isVerified)
        val keys = verify.controlKeys!!
        val phoneCipher = ControlCipher(client.readKey, client.writeKey)
        val receiverCipher = ControlCipher(keys.readKey, keys.writeKey)
        assertArrayEquals(byteArrayOf(1, 2), receiverCipher.decrypt(phoneCipher.encrypt(byteArrayOf(1, 2))).data)
        assertArrayEquals(byteArrayOf(3, 4), phoneCipher.decrypt(receiverCipher.encrypt(byteArrayOf(3, 4))).data)
    }

    @Test fun unknownControllerCannotVerify() {
        val verify = PairVerify(accessory, PairingStore())
        val client = VerifyClient(accessory, controller, controllerId)
        val last = client.finish(decode(verify.handle(client.first())))
        val result = decode(verify.handle(last))
        assertEquals(2, result.getValue(7)[0].toInt())
        assertFalse(verify.isVerified)
        assertNull(verify.controlKeys)
    }

    @Test fun pairingStoreDoesNotExposeMutableKeysOrCommitFailedWrites() {
        val key = controller.publicKey.copyOf()
        val store = PairingStore { _, bytes -> bytes.fill(0) }
        store.save(controllerId, key)
        key.fill(0)
        val returned = store.get(controllerId)!!
        returned.fill(0)
        assertArrayEquals(controller.publicKey, store.get(controllerId))
        val failed = PairingStore { _, _ -> throw java.io.IOException("discardable") }
        assertThrows(java.io.IOException::class.java) { failed.save(controllerId, controller.publicKey) }
        assertNull(failed.get(controllerId))
    }

    private fun setupThroughProof(setup: PairSetup): ByteArray {
        val m2 = decode(setup.handle(tlv(6 to byteArrayOf(1))))
        assertEquals(2, state(m2))
        val n = Srp6a.modulus()
        val g = BigInteger.valueOf(5)
        val exponent = BigInteger("123456789abcdef123456789abcdef", 16)
        val a = g.modPow(exponent, n)
        val b = BigInteger(1, m2.getValue(3))
        val hash = { data: ByteArray -> MessageDigest.getInstance("SHA-512").digest(data) }
        val x = BigInteger(1, hash(m2.getValue(2) + hash("Pair-Setup:3939".toByteArray())))
        val k = BigInteger(1, hash(unsigned(n) + pad(g)))
        val u = BigInteger(1, hash(pad(a) + pad(b)))
        val shared = (b - k * g.modPow(x, n)).mod(n).modPow(exponent + u * x, n)
        val key = hash(unsigned(shared))
        val hn = hash(unsigned(n)); val hg = hash(unsigned(g))
        val proof = hash(ByteArray(64) { (hn[it].toInt() xor hg[it].toInt()).toByte() } +
            hash("Pair-Setup".toByteArray()) + m2.getValue(2) + pad(a) + pad(b) + key)
        val m4 = decode(setup.handle(tlv(6 to byteArrayOf(3), 3 to pad(a), 4 to proof)))
        assertEquals(4, state(m4))
        assertArrayEquals(hash(pad(a) + proof + key), m4.getValue(4))
        return key
    }

    private fun finishSetup(setup: PairSetup, key: ByteArray, tamper: Boolean = false): Map<Int, ByteArray> {
        val identifier = controllerId.toByteArray()
        val signKey = hkdf(key, "Pair-Setup-Controller-Sign-Salt", "Pair-Setup-Controller-Sign-Info")
        val signature = AirPlayCrypto.ed25519Sign(controller.privateKey, signKey + identifier + controller.publicKey)
        if (tamper) signature[0] = (signature[0].toInt() xor 1).toByte()
        val encrypted = AirPlayCrypto.chachaSeal(hkdf(key, "Pair-Setup-Encrypt-Salt", "Pair-Setup-Encrypt-Info"),
            AirPlayCrypto.nonceLabel("PS-Msg05"), tlv(1 to identifier, 3 to controller.publicKey, 10 to signature))
        return decode(setup.handle(tlv(6 to byteArrayOf(5), 5 to encrypted)))
    }

    private fun unsigned(v: BigInteger): ByteArray = v.toByteArray().let {
        if (it.size > 1 && it[0] == 0.toByte()) it.copyOfRange(1, it.size) else it
    }
    private fun pad(v: BigInteger): ByteArray = unsigned(v).let { ByteArray(384 - it.size) + it }
    private fun state(tlv: Map<Int, ByteArray>) = tlv.getValue(6)[0].toInt()
}

internal fun tlv(vararg items: Pair<Int, ByteArray>) = Tlv8Codec.encode(items.map { Tlv8Item(it.first, it.second) })
internal fun decode(bytes: ByteArray) = Tlv8Codec.decode(bytes)
internal fun hkdf(key: ByteArray, salt: String, info: String) =
    AirPlayCrypto.hkdfSha512(key, salt.toByteArray(Charsets.US_ASCII), info.toByteArray(Charsets.US_ASCII))

internal class VerifyClient(
    private val accessory: AirPlayIdentity,
    private val controller: AirPlayCrypto.Ed25519KeyPair,
    private val id: String,
) {
    private val ephemeral = AirPlayCrypto.x25519Generate()
    lateinit var readKey: ByteArray
    lateinit var writeKey: ByteArray

    fun first() = tlv(6 to byteArrayOf(1), 3 to ephemeral.publicKey)
    fun finish(m2: Map<Int, ByteArray>): ByteArray {
        val server = m2.getValue(3)
        val shared = AirPlayCrypto.x25519Shared(ephemeral.privateKey, server)
        val encryption = hkdf(shared, "Pair-Verify-Encrypt-Salt", "Pair-Verify-Encrypt-Info")
        val decoded = decode(AirPlayCrypto.chachaOpen(encryption, AirPlayCrypto.nonceLabel("PV-Msg02"), m2.getValue(5)))
        assertTrue(AirPlayCrypto.ed25519Verify(accessory.publicKey,
            server + accessory.pairingId.toByteArray() + ephemeral.publicKey, decoded.getValue(10)))
        val sig = AirPlayCrypto.ed25519Sign(controller.privateKey, ephemeral.publicKey + id.toByteArray() + server)
        val last = AirPlayCrypto.chachaSeal(encryption, AirPlayCrypto.nonceLabel("PV-Msg03"),
            tlv(1 to id.toByteArray(), 10 to sig))
        readKey = hkdf(shared, "Control-Salt", "Control-Read-Encryption-Key")
        writeKey = hkdf(shared, "Control-Salt", "Control-Write-Encryption-Key")
        return tlv(6 to byteArrayOf(3), 5 to last)
    }
}
