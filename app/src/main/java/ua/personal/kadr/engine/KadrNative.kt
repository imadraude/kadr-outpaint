package ua.personal.kadr.engine

import android.util.Log
import java.io.File

interface NativeProgressListener {
    fun onProgress(stage: String, detail: String, completed: Int, total: Int, stepSeconds: Float)
    fun onPreviewRgb(rgbBytes: ByteArray, width: Int, height: Int)
}

data class NativeOutpaintResult(
    val statusCode: Int,
    val error: String,
    val rgbBytes: ByteArray?,
    val width: Int,
    val height: Int,
    val elapsedSeconds: Double,
    val usedBackend: String
) {
    val isOk: Boolean get() = statusCode == 0 && rgbBytes != null && width > 0 && height > 0
    val isCancelled: Boolean get() = statusCode == 10
}

data class DeviceInfo(
    val name: String,
    val description: String,
    val freeBytes: Long,
    val totalBytes: Long
)

data class RamInfo(
    val availableMb: Long,
    val totalMb: Long
)

object KadrNative {
    private const val TAG = "KadrNative"

    @Volatile
    var isLoaded: Boolean = false
        private set

    @Volatile
    var loadError: String? = null
        private set

    init {
        try {
            System.loadLibrary("c++_shared")
        } catch (_: UnsatisfiedLinkError) {
            // Optional if statically linked
        }
        try {
            System.loadLibrary("kadr_engine")
            nativeInit()
            isLoaded = true
        } catch (t: Throwable) {
            loadError = t.message ?: t.javaClass.simpleName
            Log.e(TAG, "Failed to load native engine", t)
        }
    }

    external fun nativeInit()
    external fun nativeVersion(): String
    external fun nativeSystemInfo(): String
    external fun nativePhysicalCores(): Int
    external fun nativeListDevices(): String
    external fun nativeDeviceMemory(device: String): LongArray
    external fun nativeGetLogs(): String
    external fun nativeClearLogs()
    external fun nativeCancel()

    external fun nativeRunOutpaint(
        pipelineCode: Int,
        modelPath: String,
        diffusionPath: String,
        llmPath: String,
        vaePath: String,
        loraPath: String,
        loraStrength: Float,
        backend: String,
        paramsBackend: String,
        attnType: String,
        nThreads: Int,
        prompt: String,
        negativePrompt: String,
        width: Int,
        height: Int,
        steps: Int,
        cfgScale: Float,
        strength: Float,
        eta: Float,
        sampleMethod: String,
        scheduler: String,
        seed: Long,
        previewEnabled: Boolean,
        inputRgb: ByteArray,
        maskGray: ByteArray?,
        listener: NativeProgressListener?
    ): NativeOutpaintResult

    fun listDevicesSafe(): List<DeviceInfo> {
        if (!isLoaded) return emptyList()
        return try {
            nativeListDevices().lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .map { line ->
                    val parts = line.split('\t', limit = 2)
                    val name = parts[0]
                    val desc = parts.getOrElse(1) { name }
                    val mem = try {
                        nativeDeviceMemory(name)
                    } catch (_: Throwable) {
                        longArrayOf(0L, 0L)
                    }
                    DeviceInfo(
                        name = name,
                        description = desc,
                        freeBytes = mem.getOrElse(0) { 0L },
                        totalBytes = mem.getOrElse(1) { 0L }
                    )
                }.toList()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun hasVulkanDevice(): Boolean =
        listDevicesSafe().any { it.name.startsWith("Vulkan", ignoreCase = true) }

    fun readRamInfo(): RamInfo {
        return try {
            var totalKb = 0L
            var availKb = 0L
            File("/proc/meminfo").forEachLine { line ->
                when {
                    line.startsWith("MemTotal:") -> totalKb = line.filter { it.isDigit() }.toLongOrNull() ?: 0L
                    line.startsWith("MemAvailable:") -> availKb = line.filter { it.isDigit() }.toLongOrNull() ?: 0L
                }
            }
            RamInfo(availableMb = availKb / 1024L, totalMb = totalKb / 1024L)
        } catch (_: Exception) {
            RamInfo(0L, 0L)
        }
    }
}
