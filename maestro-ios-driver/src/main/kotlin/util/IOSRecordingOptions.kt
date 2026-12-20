package util

import java.io.File
import java.util.Locale

internal data class IOSRecordingOptions(
    val backend: Backend = Backend.SIMCTL,
    val bitrate: Int = 600_000,
    val scale: Double = 0.375,
    val fps: Int = 15,
    val idbPath: String? = null,
) {
    enum class Backend { SIMCTL, IDB }

    fun idbExecutable(): File {
        val executable = if (idbPath != null) {
            File(idbPath).absoluteFile
        } else {
            val jar = File(IOSRecordingOptions::class.java.protectionDomain.codeSource.location.toURI())
            File(jar.parentFile, "idb/sim-video")
        }
        require(executable.isFile && executable.canExecute()) {
            "idb recorder is unavailable at $executable. Use a Maestro macOS distribution with bundled idb " +
                "or set MAESTRO_IOS_RECORDING_IDB_PATH to sim-video."
        }
        return executable
    }

    companion object {
        fun fromEnvironment(environment: Map<String, String> = System.getenv()): IOSRecordingOptions {
            val backend = when (val value = environment["MAESTRO_IOS_RECORDING_BACKEND"]?.lowercase(Locale.ROOT)) {
                null, "simctl" -> Backend.SIMCTL
                "idb" -> Backend.IDB
                else -> throw IllegalArgumentException("Unsupported MAESTRO_IOS_RECORDING_BACKEND: $value")
            }
            // Preserve the existing recorder unless the optional backend is explicitly selected.
            if (backend == Backend.SIMCTL) return IOSRecordingOptions()
            fun positiveInt(name: String, default: Int): Int {
                val value = environment[name] ?: return default
                return requireNotNull(value.toIntOrNull()?.takeIf { it > 0 }) {
                    "$name must be a positive integer"
                }
            }
            val scale = environment["MAESTRO_IOS_RECORDING_SCALE"]?.let { value ->
                requireNotNull(value.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 && it <= 1 }) {
                    "MAESTRO_IOS_RECORDING_SCALE must be greater than 0 and at most 1"
                }
            } ?: 0.375
            return IOSRecordingOptions(
                backend = backend,
                bitrate = positiveInt("MAESTRO_IOS_RECORDING_BITRATE", 600_000),
                scale = scale,
                fps = positiveInt("MAESTRO_IOS_RECORDING_FPS", 15),
                idbPath = environment["MAESTRO_IOS_RECORDING_IDB_PATH"],
            )
        }
    }
}
