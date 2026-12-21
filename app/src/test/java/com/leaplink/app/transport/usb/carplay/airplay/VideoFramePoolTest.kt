package com.leaplink.app.transport.usb.carplay.airplay

import com.leaplink.app.transport.usb.carplay.CarPlayVideoQueue
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoFramePoolTest {
    @Test fun `a released array is reused for a frame that fits`() {
        val pool = VideoFramePool()
        val first = pool.acquire(70_000)
        assertTrue(first.size >= 70_000)
        pool.release(first)
        assertSame(first, pool.acquire(60_000))
        // Não cabe: array novo.
        assertNotSame(first, pool.acquire(first.size + 1))
    }

    @Test fun `release is idempotent and detach copies only the useful bytes`() {
        val pool = VideoFramePool(maxPooled = 4)
        val array = pool.acquire(10).also { it[0] = 7; it[1] = 8 }
        val payload = VideoPayload(array, 2, pool)
        assertArrayEquals(byteArrayOf(7, 8), payload.detach())
        payload.release()
        // Uma devolução só: o array sai do pool uma vez.
        assertSame(array, pool.acquire(10))
        assertNotSame(array, pool.acquire(10))
    }

    @Test fun `the video queue returns what it drops to the pool`() {
        val pool = VideoFramePool()
        val queue = CarPlayVideoQueue(nowNanos = { 0L })
        // Sem ponto de entrada a fila recusa o quadro comum: o array volta na hora.
        val refused = pool.acquire(100)
        assertFalse(queue.offerFrame(frame(refused, pool, randomAccess = false)))
        assertSame(refused, pool.acquire(100))

        assertTrue(queue.offerFrame(CarPlayVideoQueue.Item.Frame(ByteArray(10), true, 0, 0)))
        val pooled = pool.acquire(100)
        assertTrue(queue.offerFrame(frame(pooled, pool, randomAccess = false)))
        queue.close()
        assertSame(pooled, pool.acquire(100))
    }

    @Test fun `a taken frame keeps its useful length`() {
        val pool = VideoFramePool()
        val queue = CarPlayVideoQueue(nowNanos = { 0L })
        queue.offerFrame(CarPlayVideoQueue.Item.Frame(ByteArray(10), true, 0, 0))
        queue.offerFrame(frame(pool.acquire(100), pool, randomAccess = false, length = 42))
        queue.take(0L)
        val taken = queue.take(0L) as CarPlayVideoQueue.Item.Frame
        assertEquals(42, taken.length)
        taken.release()
    }

    private fun frame(data: ByteArray, pool: VideoFramePool, randomAccess: Boolean, length: Int = 10) =
        CarPlayVideoQueue.Item.Frame(data, randomAccess, 0, 0, 0, length = length,
            payload = VideoPayload(data, length, pool))
}
