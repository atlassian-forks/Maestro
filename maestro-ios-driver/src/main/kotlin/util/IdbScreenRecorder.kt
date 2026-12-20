package util

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.slf4j.LoggerFactory
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread

internal class IdbScreenRecorder private constructor(
    val process: Process,
    private val file: File,
    private val stopTimeoutMs: Long,
) : Closeable {
    private val ready = CompletableFuture<Unit>()
    private val diagnostics = StringBuilder()
    private var closed = false
    private val outputReader = thread(isDaemon = true, name = "maestro-idb-recording-output") {
        try {
            process.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    synchronized(diagnostics) {
                        diagnostics.appendLine(line)
                        if (diagnostics.length > 8192) diagnostics.delete(0, diagnostics.length - 8192)
                    }
                    if (line.contains("Going into PLAYING state.")) ready.complete(Unit)
                }
            }
        } catch (error: IOException) {
            ready.completeExceptionally(error)
        } finally {
            ready.completeExceptionally(IllegalStateException(message("idb exited before its first frame")))
        }
    }

    private fun message(reason: String): String = synchronized(diagnostics) {
        "$reason\n$diagnostics"
    }

    private fun abort() {
        process.destroyForcibly()
        process.waitFor(5, TimeUnit.SECONDS)
        outputReader.join(1000)
    }

    private fun failStart(error: Throwable, timeoutMs: Long): Nothing {
        abort()
        if (error is InterruptedException) Thread.currentThread().interrupt()
        throw IllegalStateException(message("Unable to start idb recording within ${timeoutMs}ms"), error)
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        val started = System.nanoTime()
        try {
            // Direct stdin ownership also makes idb stop when the Maestro JVM exits.
            runCatching { process.outputStream.close() }
            check(process.waitFor(stopTimeoutMs, TimeUnit.MILLISECONDS)) {
                message("idb did not finalize within ${stopTimeoutMs}ms")
            }
            outputReader.join(1000)
            check(process.exitValue() == 0) { message("idb recording failed with exit ${process.exitValue()}") }
            check(file.isFile && file.length() > 0) { message("idb produced no recording") }
            val metadata = jacksonObjectMapper().readTree(File("${file.path}.json"))
            check(metadata.path("duration").asDouble() > 0 && metadata.path("encoding").asText() == "h264") {
                message("idb produced invalid video metadata")
            }
            logger.info(
                "iOS idb recording finalized: {}x{}, duration={}s, bytes={}, finalizeMs={}",
                metadata.path("width").asInt(), metadata.path("height").asInt(),
                metadata.path("duration").asDouble(), file.length(),
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started),
            )
        } catch (error: InterruptedException) {
            abort()
            Thread.currentThread().interrupt()
            throw error
        } finally {
            if (process.isAlive) abort()
        }
    }

    companion object {
        private val logger = LoggerFactory.getLogger(IdbScreenRecorder::class.java)

        fun start(
            deviceId: String,
            file: File,
            options: IOSRecordingOptions,
            executable: File = options.idbExecutable(),
            startTimeoutMs: Long = 20_000,
            stopTimeoutMs: Long = 20_000,
        ): IdbScreenRecorder {
            val started = System.nanoTime()
            val process = ProcessBuilder(
                executable.absolutePath, "record",
                "--set", File(System.getProperty("user.home"), "Library/Developer/CoreSimulator/Devices").path,
                "--udid", deviceId, "--encoding", "h264", "--scale", options.scale.toString(),
                "--fps", options.fps.toString(), "--avg-bitrate", options.bitrate.toString(), file.path,
            ).redirectErrorStream(true).start()
            val recorder = IdbScreenRecorder(process, file, stopTimeoutMs)
            try {
                recorder.ready.get(startTimeoutMs, TimeUnit.MILLISECONDS)
            } catch (error: InterruptedException) {
                recorder.failStart(error, startTimeoutMs)
            } catch (error: TimeoutException) {
                recorder.failStart(error, startTimeoutMs)
            } catch (error: ExecutionException) {
                recorder.failStart(error, startTimeoutMs)
            }
            check(process.isAlive) { recorder.message("idb exited immediately after starting") }
            logger.info(
                "iOS idb recording started: bitrate={}, scale={}, fps={}, readyMs={}",
                options.bitrate, options.scale, options.fps,
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started),
            )
            return recorder
        }
    }
}
