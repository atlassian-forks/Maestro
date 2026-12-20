package util

import com.google.common.truth.Truth.assertThat
import maestro.utils.TempFileHandler
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import java.io.File

@EnabledOnOs(OS.MAC, OS.LINUX)
class IdbScreenRecorderTest {
    private fun fixture(root: File, behavior: String): File = File(root, "sim-video").apply {
        writeText(
            """
            #!/bin/bash
            printf '%s\n' "${'$'}@" > '${root.path}/arguments'
            printf '%s' "${'$'}${'$'}" > '${root.path}/pid'
            output="${'$'}{!#}"
            $behavior
            """.trimIndent()
        )
        check(setExecutable(true))
    }

    private val finish = """
        printf 'encoded media fixture' > "${'$'}output"
        printf '{"encoding":"h264","width":452,"height":984,"duration":5}' > "${'$'}output.json"
    """.trimIndent()

    @Test
    fun `waits for first frame and finalizes on stdin EOF with selected device and options`() {
        TempFileHandler().use { files ->
            val root = files.createTempDirectory("idb-lifecycle")
            val binary = fixture(
                root,
                """
                echo 'Going into PLAYING state.' >&2
                cat > /dev/null
                $finish
                """.trimIndent()
            )
            val file = File(root, "recording with spaces.mov")
            val options = IOSRecordingOptions(IOSRecordingOptions.Backend.IDB, 450_000, 0.5, 10)
            val recorder = IdbScreenRecorder.start("selected-device", file, options, binary)
            assertThat(recorder.process.isAlive).isTrue()
            recorder.close()
            recorder.close()
            assertThat(recorder.process.isAlive).isFalse()
            assertThat(file.readText()).isEqualTo("encoded media fixture")
            assertThat(File(root, "arguments").readLines().drop(3)).containsExactly(
                "--udid", "selected-device", "--encoding", "h264", "--scale", "0.5",
                "--fps", "10", "--avg-bitrate", "450000", file.path,
            ).inOrder()
        }
    }

    @Test
    fun `early encoder failure reports diagnostics`() {
        TempFileHandler().use { files ->
            val root = files.createTempDirectory("idb-failure")
            val binary = fixture(root, "echo 'simulator unavailable' >&2; exit 7")
            val error = assertThrows(IllegalStateException::class.java) {
                IdbScreenRecorder.start("device", File(root, "recording.mov"), IOSRecordingOptions(), binary)
            }
            assertThat(error.message).contains("simulator unavailable")
        }
    }

    @Test
    fun `startup timeout terminates the owned process`() {
        TempFileHandler().use { files ->
            val root = files.createTempDirectory("idb-timeout")
            val binary = fixture(root, "exec sleep 60")
            assertThrows(IllegalStateException::class.java) {
                IdbScreenRecorder.start("device", File(root, "recording.mov"), IOSRecordingOptions(), binary, startTimeoutMs = 1000)
            }
            val pid = File(root, "pid").readText().toLong()
            assertThat(ProcessHandle.of(pid).map { it.isAlive }.orElse(false)).isFalse()
        }
    }

    @Test
    fun `finalization timeout terminates the owned process`() {
        TempFileHandler().use { files ->
            val root = files.createTempDirectory("idb-timeout")
            val binary = fixture(root, "echo 'Going into PLAYING state.' >&2; cat > /dev/null; exec sleep 60")
            val recorder = IdbScreenRecorder.start("device", File(root, "recording.mov"), IOSRecordingOptions(), binary, stopTimeoutMs = 100)
            assertThrows(IllegalStateException::class.java) { recorder.close() }
            assertThat(recorder.process.isAlive).isFalse()
        }
    }

    @Test
    fun `failed finalization and empty video are rejected`() {
        for (ending in listOf("echo 'encoder failed' >&2; exit 9", "exit 0")) {
            TempFileHandler().use { files ->
                val root = files.createTempDirectory("idb-finalization")
                val binary = fixture(root, "echo 'Going into PLAYING state.' >&2; cat > /dev/null; $ending")
                val recorder = IdbScreenRecorder.start("device", File(root, "recording.mov"), IOSRecordingOptions(), binary)
                assertThrows(IllegalStateException::class.java) { recorder.close() }
                assertThat(recorder.process.isAlive).isFalse()
            }
        }
    }

    @Test
    fun `drains encoder diagnostics while recording`() {
        TempFileHandler().use { files ->
            val root = files.createTempDirectory("idb-output")
            val binary = fixture(
                root,
                """
                echo 'Going into PLAYING state.' >&2
                for ((i=0; i<10000; i++)); do echo 'encoder diagnostic output' >&2; done
                cat > /dev/null
                $finish
                """.trimIndent()
            )
            val recorder = IdbScreenRecorder.start("device", File(root, "recording.mov"), IOSRecordingOptions(), binary)
            recorder.close()
            assertThat(recorder.process.exitValue()).isEqualTo(0)
        }
    }
}
