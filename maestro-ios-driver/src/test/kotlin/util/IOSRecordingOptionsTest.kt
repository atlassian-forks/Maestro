package util

import com.google.common.truth.Truth.assertThat
import maestro.utils.TempFileHandler
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.io.File

class IOSRecordingOptionsTest {
    @Test
    fun `existing recorder remains default and does not read idb-only settings`() {
        assertThat(IOSRecordingOptions.fromEnvironment(emptyMap()).backend).isEqualTo(IOSRecordingOptions.Backend.SIMCTL)
        assertThat(IOSRecordingOptions.fromEnvironment(mapOf("MAESTRO_IOS_RECORDING_FPS" to "invalid")).backend)
            .isEqualTo(IOSRecordingOptions.Backend.SIMCTL)
    }

    @Test
    fun `idb uses tested defaults and accepts explicit encoding settings`() {
        val environment = mapOf("MAESTRO_IOS_RECORDING_BACKEND" to "idb")
        val defaults = IOSRecordingOptions.fromEnvironment(environment)
        assertThat(defaults.bitrate).isEqualTo(600_000)
        assertThat(defaults.scale).isEqualTo(0.375)
        assertThat(defaults.fps).isEqualTo(15)
        val custom = IOSRecordingOptions.fromEnvironment(
            environment + mapOf(
                "MAESTRO_IOS_RECORDING_BITRATE" to "450000",
                "MAESTRO_IOS_RECORDING_SCALE" to "0.5",
                "MAESTRO_IOS_RECORDING_FPS" to "10",
            )
        )
        assertThat(custom.bitrate).isEqualTo(450_000)
        assertThat(custom.scale).isEqualTo(0.5)
        assertThat(custom.fps).isEqualTo(10)
    }

    @Test
    fun `invalid settings fail before starting a recorder`() {
        assertThrows(IllegalArgumentException::class.java) {
            IOSRecordingOptions.fromEnvironment(mapOf("MAESTRO_IOS_RECORDING_BACKEND" to "typo"))
        }
        val environment = mapOf("MAESTRO_IOS_RECORDING_BACKEND" to "idb")
        for (name in listOf("MAESTRO_IOS_RECORDING_BITRATE", "MAESTRO_IOS_RECORDING_FPS")) {
            for (value in listOf("0", "-1", "1.5", "bad", "2147483648")) {
                assertThrows(IllegalArgumentException::class.java) {
                    IOSRecordingOptions.fromEnvironment(environment + (name to value))
                }
            }
        }
        for (value in listOf("0", "-0.1", "1.1", "NaN", "Infinity", "bad")) {
            assertThrows(IllegalArgumentException::class.java) {
                IOSRecordingOptions.fromEnvironment(environment + ("MAESTRO_IOS_RECORDING_SCALE" to value))
            }
        }
    }

    @Test
    fun `missing explicit recorder reports an actionable error`() {
        TempFileHandler().use { files ->
            val missing = File(files.createTempDirectory("idb-options"), "missing/sim-video")
            val error = assertThrows(IllegalArgumentException::class.java) {
                IOSRecordingOptions(idbPath = missing.path).idbExecutable()
            }
            assertThat(error.message).contains("MAESTRO_IOS_RECORDING_IDB_PATH")
        }
    }
}
