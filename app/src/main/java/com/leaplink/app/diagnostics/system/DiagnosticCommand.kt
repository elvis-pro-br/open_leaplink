package com.leaplink.app.diagnostics.system

import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** No shell interpolation. One stream reader, no queued jobs when a platform read gets stuck. */
internal class DiagnosticCommand {
    private val active = AtomicReference<FutureTask<DiagnosticText>?>(null)
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "leapos-command-output").apply { isDaemon = true }
    }

    fun capture(command: List<String>, timeoutMs: Long, maxBytes: Int = 32 * 1024,
                checkRunning: () -> Unit = {}): JsonObject {
        require(command.isNotEmpty() && timeoutMs > 0 && maxBytes in 1..128 * 1024)
        checkRunning()
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        var process: Process? = null
        var admitted: FutureTask<DiagnosticText>? = null
        var submitted = false
        val progress = DiagnosticTextProgress(maxBytes)
        return buildJsonObject {
            put("command", JsonArray(command.map { JsonPrimitive(it) }))
            try {
                if (active.get() != null) {
                    put("status", "previous_output_read_still_running")
                    return@buildJsonObject
                }
                process = ProcessBuilder(command).redirectErrorStream(true).start()
                val child = process!!
                child.outputStream.close()
                val task = FutureTask { child.inputStream.use {
                    progress.read(it, checkRunning)
                } }
                if (!active.compareAndSet(null, task)) {
                    put("status", "previous_output_read_still_running")
                    return@buildJsonObject
                }
                admitted = task
                executor.execute {
                    try { task.run() } finally { active.compareAndSet(task, null) }
                }
                submitted = true
                var captured: DiagnosticText? = null
                while (captured == null) {
                    checkRunning()
                    val left = deadline - System.nanoTime()
                    if (left <= 0) break
                    try { captured = task.get(minOf(left, TimeUnit.MILLISECONDS.toNanos(25)), TimeUnit.NANOSECONDS) }
                    catch (_: TimeoutException) { /* Drain while waiting; never wait on a full stdout pipe. */ }
                }
                if (captured == null) {
                    put("status", "timeout")
                    progress.snapshot().let { partial ->
                        put("output", partial.text)
                        put("capturedBytes", partial.bytes.size)
                        put("truncated", partial.truncated)
                    }
                    put("outputComplete", false)
                } else {
                    put("output", captured.text)
                    put("capturedBytes", captured.bytes.size)
                    put("truncated", captured.truncated)
                    put("outputComplete", !captured.truncated)
                    if (captured.truncated) {
                        put("status", "output_limit")
                    } else {
                        while (child.isAlive && System.nanoTime() < deadline) {
                            checkRunning()
                            child.waitFor(20, TimeUnit.MILLISECONDS)
                        }
                        if (child.isAlive) put("status", "timeout_after_output") else {
                            put("exitCode", child.exitValue())
                            put("status", if (child.exitValue() == 0) "read" else "command_failed")
                        }
                    }
                }
            } catch (stop: VehicleProbeStopped) { throw stop }
            catch (error: Exception) {
                put("status", "unavailable")
                val actual = (error as? java.util.concurrent.ExecutionException)?.cause ?: error
                if (actual is VehicleProbeStopped) throw actual
                put("error", actual.javaClass.simpleName)
                val partial = progress.snapshot()
                if (partial.bytes.isNotEmpty()) {
                    put("output", partial.text); put("capturedBytes", partial.bytes.size)
                    put("truncated", partial.truncated); put("outputComplete", false)
                }
            } finally {
                process?.let { child ->
                    // No Future.cancel: an ignored interruption must continue occupying the single reader slot.
                    runCatching { child.destroy() }
                    runCatching { if (child.isAlive) child.destroyForcibly() }
                    runCatching { child.inputStream.close() }
                    runCatching { child.errorStream.close() }
                    runCatching { child.outputStream.close() }
                }
                if (!submitted || admitted?.isDone == true) active.compareAndSet(admitted, null)
            }
            put("timeoutMs", timeoutMs)
            put("stderr", "merged_into_output")
        }
    }
}
