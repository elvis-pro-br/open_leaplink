package com.leaplink.app.transport.usb.carplay.iap2

import com.leaplink.app.transport.usb.carplay.BlockingDuplexByteStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test

class Iap2TransportClosedTest {
    private class Peer : BlockingDuplexByteStream {
        val end = AtomicBoolean(false)
        var failure = false
        override fun send(data: ByteArray) = Unit
        override fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray? {
            if (end.get()) {
                if (failure) throw IOException("synthetic transport failure")
                return byteArrayOf()
            }
            Thread.sleep(1)
            return null
        }
        override fun close() { end.set(true) }
    }
    @Test fun `EOF is visible without any CSM consumer during hotspot startup`() {
        val peer = Peer()
        val session = Iap2Session.openWireless(peer)
        try {
            assertFalse(session.isClosed)
            peer.end.set(true)
            awaitClosed(session)
        } finally { runCatching { session.close() } }
    }
    @Test fun `transport failure is visible even before control receive runs`() {
        val peer = Peer()
        val session = Iap2Session.openWireless(peer)
        try {
            peer.failure = true
            peer.end.set(true)
            awaitClosed(session)
        } finally { runCatching { session.close() } }
    }
    private fun awaitClosed(session: Iap2Session) {
        val deadline = System.nanoTime() + 1_000_000_000L
        while (!session.isClosed && System.nanoTime() < deadline) Thread.sleep(1)
        assertTrue("Bootstrap guard must observe an ended transport", session.isClosed)
    }
}
