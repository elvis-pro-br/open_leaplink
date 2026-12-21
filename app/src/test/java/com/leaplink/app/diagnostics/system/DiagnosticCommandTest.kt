package com.leaplink.app.diagnostics.system

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

/** Executed on the Linux build host; commands are local synthetic fixtures. */
class DiagnosticCommandTest {
    @Test fun drainsMoreThanAPipeBufferAndStopsAtTheOutputLimit() {
        val runner = DiagnosticCommand()
        val result = runner.capture(listOf("/usr/bin/python3", "-c", "print('x' * 200000)"), 2000, 1024)
        assertEquals("output_limit", result.getValue("status").jsonPrimitive.content)
        assertEquals(1024, result.getValue("capturedBytes").jsonPrimitive.content.toInt())
        assertTrue(result.getValue("truncated").jsonPrimitive.content.toBoolean())
    }

    @Test fun timeoutKillsTheChildAndAllowsAnotherCapture() {
        val runner = DiagnosticCommand()
        val started = System.nanoTime()
        val result = runner.capture(listOf("/usr/bin/python3", "-c", "import time; time.sleep(20)"), 200)
        assertEquals("timeout", result.getValue("status").jsonPrimitive.content)
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 3000)
        // Cleanup of the output reader may finish just after the bounded caller returns.
        var next = runner.capture(listOf("/usr/bin/printf", "%s", "recovered"), 1000)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (next.getValue("status").jsonPrimitive.content == "previous_output_read_still_running" &&
            System.nanoTime() < deadline) {
            Thread.sleep(10)
            next = runner.capture(listOf("/usr/bin/printf", "%s", "recovered"), 1000)
        }
        assertEquals("read", next.getValue("status").jsonPrimitive.content)
        assertEquals("recovered", next.getValue("output").jsonPrimitive.content)
    }

    @Test fun preservesFailedCommandOutputAndTreatsArgumentsAsLiteralText() {
        val runner = DiagnosticCommand()
        val failure = runner.capture(listOf("/usr/bin/python3", "-c", "import sys; print('denied'); sys.exit(7)"), 2000)
        assertEquals("command_failed", failure.getValue("status").jsonPrimitive.content)
        assertEquals(7, failure.getValue("exitCode").jsonPrimitive.content.toInt())
        assertEquals("denied\n", failure.getValue("output").jsonPrimitive.content)
        val literal = runner.capture(listOf("/usr/bin/printf", "%s", "$(false); * & test"), 1000)
        assertEquals("$(false); * & test", literal.getValue("output").jsonPrimitive.content)
    }

    @Test fun cancellationStopsWaitAndDoesNotBecomeAnAccessError() {
        val checks = AtomicInteger()
        val error = assertThrows(VehicleProbeStopped::class.java) {
            DiagnosticCommand().capture(listOf("/usr/bin/python3", "-c", "import time; time.sleep(20)"), 5000) {
                if (checks.incrementAndGet() >= 3) throw VehicleProbeStopped("paused_for_projection")
            }
        }
        assertEquals("paused_for_projection", error.status)
    }

    @Test fun preservesEvidenceWrittenBeforeACommandTimesOut() {
        val result = DiagnosticCommand().capture(listOf("/usr/bin/python3", "-c",
            "import time; print('someip_route 192.168.1.3:30515', flush=True); time.sleep(20)"), 1000)
        assertEquals("timeout", result.getValue("status").jsonPrimitive.content)
        assertEquals("someip_route 192.168.1.3:30515\n", result.getValue("output").jsonPrimitive.content)
        assertFalse(result.getValue("outputComplete").jsonPrimitive.content.toBoolean())
        assertFalse(result.getValue("truncated").jsonPrimitive.content.toBoolean())
    }
}
