package com.leaplink.app.transport.usb.carplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class UsbReadQueuePolicyTest {

    private val big = UsbReadQueuePolicy.COMPATIBILITY_BYTES * 4

    private fun direct(bytes: Int): ByteBuffer = ByteBuffer.allocateDirect(bytes)

    @Test fun `queues the full buffer when the device accepts it`() {
        val policy = UsbReadQueuePolicy()
        val buffer = direct(big)
        var submitted = -1

        val result = policy.queue(buffer, checkOpen = {}) { submitted = it.remaining(); true }

        assertTrue(result.queued)
        assertEquals(big, result.firstBytes)
        assertNull("não houve segunda tentativa", result.fallbackBytes)
        assertEquals(big, submitted)
    }

    @Test fun `falls back to the compatibility size when a big queue is refused`() {
        val policy = UsbReadQueuePolicy()
        val buffer = direct(big)
        val attempts = mutableListOf<Int>()

        val result = policy.queue(buffer, checkOpen = {}) {
            attempts += it.remaining()
            attempts.size > 1 // recusa a primeira, aceita a segunda
        }

        assertTrue(result.queued)
        assertEquals(big, result.firstBytes)
        assertEquals(UsbReadQueuePolicy.COMPATIBILITY_BYTES, result.fallbackBytes)
        assertEquals(listOf(big, UsbReadQueuePolicy.COMPATIBILITY_BYTES), attempts)
    }

    @Test fun `remembers the working limit and stops asking for more`() {
        val policy = UsbReadQueuePolicy()
        val attempts = mutableListOf<Int>()
        val submit: (ByteBuffer) -> Boolean = {
            attempts += it.remaining()
            it.remaining() <= UsbReadQueuePolicy.COMPATIBILITY_BYTES
        }

        policy.queue(direct(big), checkOpen = {}, submit = submit)
        attempts.clear()
        // Segunda chamada: já aprendeu o teto, então pede direto o tamanho bom.
        val result = policy.queue(direct(big), checkOpen = {}, submit = submit)

        assertTrue(result.queued)
        assertEquals(
            "sem nova tentativa grande",
            listOf(UsbReadQueuePolicy.COMPATIBILITY_BYTES),
            attempts,
        )
        assertNull(result.fallbackBytes)
    }

    @Test fun `a refusal at or below the compatibility size restores the limit`() {
        val policy = UsbReadQueuePolicy()
        val small = UsbReadQueuePolicy.COMPATIBILITY_BYTES / 2
        val buffer = direct(small)

        val result = policy.queue(buffer, checkOpen = {}) { false }

        assertFalse(result.queued)
        assertEquals(small, result.firstBytes)
        assertEquals("limite devolvido ao original", small, buffer.limit())
    }

    @Test fun `aborts instead of retrying when a refused queue touched the buffer`() {
        // A guarda que impede entregar bytes deslocados ao desenquadrador.
        val policy = UsbReadQueuePolicy()
        val buffer = direct(big)

        assertThrows(IllegalStateException::class.java) {
            policy.queue(buffer, checkOpen = {}) { it.position(8); false }
        }
    }

    @Test fun `refuses a non-direct buffer`() {
        val policy = UsbReadQueuePolicy()
        assertThrows(IllegalArgumentException::class.java) {
            policy.queue(ByteBuffer.allocate(1024), checkOpen = {}) { true }
        }
    }

    @Test fun `checks the pipe is open before each attempt`() {
        val policy = UsbReadQueuePolicy()
        var checks = 0

        policy.queue(direct(big), checkOpen = { checks++ }) { it.remaining() <= UsbReadQueuePolicy.COMPATIBILITY_BYTES }

        assertEquals("uma checagem antes de cada submit", 2, checks)
    }

    @Test fun `a closed pipe stops the attempt`() {
        val policy = UsbReadQueuePolicy()
        assertThrows(CarPlayUsbException.DeviceUnavailable::class.java) {
            policy.queue(
                direct(big),
                checkOpen = { throw CarPlayUsbException.DeviceUnavailable("pipe fechado") },
            ) { true }
        }
    }
}
