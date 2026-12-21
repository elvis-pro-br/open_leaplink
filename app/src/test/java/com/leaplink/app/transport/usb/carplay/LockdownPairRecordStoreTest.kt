package com.leaplink.app.transport.usb.carplay

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** O escrow do lockdown sobrevive entre plugadas: é ele que evita o "Confiar" repetido. */
class LockdownPairRecordStoreTest {
    private val dir: File = Files.createTempDirectory("lockdown-store").toFile()
    private val store = LockdownPairRecordStore(dir)

    @After fun tearDown() { dir.deleteRecursively() }

    @Test fun escrowRoundTripsAndSurvivesAcrossInstances() {
        val bag = ByteArray(240) { (it * 7 + 3).toByte() }
        store.saveEscrow(bag)
        assertArrayEquals(bag, store.loadEscrow())
        assertArrayEquals(bag, LockdownPairRecordStore(dir).loadEscrow())
    }

    @Test fun clearForgetsTheEscrow() {
        store.saveEscrow(ByteArray(32) { 1 })
        store.clear()
        assertNull(store.loadEscrow())
    }

    @Test fun savingNullOrEmptyEscrowRemovesIt() {
        store.saveEscrow(ByteArray(16) { 9 })
        store.saveEscrow(null)
        assertNull(store.loadEscrow())
        store.saveEscrow(ByteArray(0))
        assertNull(store.loadEscrow())
    }

    @Test fun noEscrowYetReadsNull() {
        assertNull(store.loadEscrow())
    }
}
