package com.leaplink.app.diagnostics.apps

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class BoundedOemReadTest {
    @Test fun timedOutOemCallCannotAccumulateThreadsOrQueuedReads() {
        val executor = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        try {
            val reader = BoundedOemRead(executor)
            val timedOut = reader.read(30, {}) {
                calls.incrementAndGet()
                entered.countDown()
                release.await()
                buildJsonObject { put("status", "read") }
            }
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            assertEquals("read_timeout", timedOut.getValue("status").jsonPrimitive.content)
            repeat(3) {
                assertEquals("previous_read_still_running", reader.read(30, {}) {
                    calls.incrementAndGet()
                    buildJsonObject { put("status", "read") }
                }.getValue("status").jsonPrimitive.content)
            }
            assertEquals(1, calls.get())
        } finally { release.countDown(); executor.shutdownNow() }
    }

    @Test fun cancellationDoesNotStartReadAndSuccessfulReadReturnsContent() {
        val executor = Executors.newSingleThreadExecutor()
        try {
            val reader = BoundedOemRead(executor)
            var called = false
            assertThrows(CollectionPaused::class.java) {
                reader.read(100, { throw CollectionPaused() }) {
                    called = true
                    buildJsonObject { put("content", "should not run") }
                }
            }
            assertFalse(called)
            val result = reader.read(1000, {}) { buildJsonObject { put("content", "actual whitelist") } }
            assertEquals("actual whitelist", result.getValue("content").jsonPrimitive.content)
        } finally { executor.shutdownNow() }
    }
}
