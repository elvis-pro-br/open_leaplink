package com.leaplink.app.transport.usb.carplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class UsbCompletionHubTest {
    private class Req(val name: String)

    /** Kernel de mentira: o que for posto em [done] sai no próximo "requestWait". */
    private class FakeKernel {
        val done = LinkedBlockingQueue<Any>()
        fun reap(timeoutMillis: Long): Req? {
            val next = done.poll(timeoutMillis, TimeUnit.MILLISECONDS) ?: throw TimeoutException()
            return next as? Req
        }
    }

    private object Failed

    @Test fun `each waiter gets its own completion`() {
        val kernel = FakeKernel()
        val hub = UsbCompletionHub("t", kernel::reap)
        val read = Req("read")
        val write = Req("write")
        val readDone = hub.submit(read) { true }!!
        val writeDone = hub.submit(write) { true }!!
        kernel.done.put(write)
        assertTrue(writeDone.await(1_000))
        assertFalse(writeDone.failed)
        assertFalse(readDone.await(50))
        kernel.done.put(read)
        assertTrue(readDone.await(1_000))
        hub.close()
    }

    @Test fun `a refused queue is not registered`() {
        val hub = UsbCompletionHub("t", FakeKernel()::reap)
        val req = Req("r")
        assertNull(hub.submit(req) { false })
        // Pode ser enfileirado de novo depois da recusa.
        assertTrue(hub.submit(req) { true } != null)
        hub.close()
    }

    @Test fun `a failed connection releases every waiter`() {
        val kernel = FakeKernel()
        val hub = UsbCompletionHub("t", kernel::reap)
        val waiting = hub.submit(Req("r")) { true }!!
        kernel.done.put(Failed)
        assertTrue(waiting.await(1_000))
        assertTrue(waiting.failed)
        val late = hub.submit(Req("late")) { true }!!
        assertTrue(late.failed)
        hub.close()
    }

    @Test fun `close releases waiters`() {
        val hub = UsbCompletionHub("t", FakeKernel()::reap)
        val waiting = hub.submit(Req("r")) { true }!!
        hub.close()
        assertTrue(waiting.isDone)
        assertTrue(waiting.failed)
        assertEquals("conexão USB fechada", hub.failure)
    }
}
