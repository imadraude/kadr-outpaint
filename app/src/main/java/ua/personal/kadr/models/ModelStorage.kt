package ua.personal.kadr.models

import android.content.Context
import android.net.Uri
import android.os.StatFs
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale

class ModelStorage(private val context: Context) {

    val modelsDir: File
        get() = File(context.getExternalFilesDir(null) ?: context.filesDir, "models").apply {
            if (!exists()) mkdirs()
        }

    fun fileFor(spec: ModelFileSpec): File = File(modelsDir, spec.fileName)

    fun partFileFor(spec: ModelFileSpec): File = File(modelsDir, "${spec.fileName}.part")

    fun isFileComplete(spec: ModelFileSpec): Boolean {
        val f = fileFor(spec)
        return f.exists() && f.isFile && f.length() == spec.sizeBytes
    }

    fun isFilePresentAnySize(spec: ModelFileSpec): Boolean {
        val f = fileFor(spec)
        return f.exists() && f.isFile && f.length() > 1024L
    }

    fun downloadedBytes(spec: ModelFileSpec): Long {
        val f = fileFor(spec)
        if (f.exists() && f.length() > 0L) return f.length()
        val p = partFileFor(spec)
        return if (p.exists()) p.length() else 0L
    }

    fun isPresetReady(preset: ModelPreset): Boolean =
        preset.files.all { isFilePresentAnySize(it) && (!isPartialMismatch(it)) }

    private fun isPartialMismatch(spec: ModelFileSpec): Boolean {
        val f = fileFor(spec)
        if (!f.exists()) return true
        // Allow user-imported custom file only if registered via override; catalog files must match size.
        val override = getCustomOverride(spec.id)
        if (override != null && File(override).exists()) return false
        return f.length() != spec.sizeBytes
    }

    fun resolvedPath(spec: ModelFileSpec): String? {
        val override = getCustomOverride(spec.id)
        if (override != null) {
            val f = File(override)
            if (f.exists() && f.length() > 0L) return f.absolutePath
        }
        val f = fileFor(spec)
        return if (f.exists() && f.length() == spec.sizeBytes) f.absolutePath else null
    }

    fun missingFiles(preset: ModelPreset): List<ModelFileSpec> =
        preset.files.filter { resolvedPath(it) == null }

    fun presetBytesOnDisk(preset: ModelPreset): Long =
        preset.files.sumOf { downloadedBytes(it).coerceAtMost(it.sizeBytes) }

    fun availableDiskBytes(): Long {
        return try {
            val stat = StatFs(modelsDir.absolutePath)
            stat.availableBytes
        } catch (_: Exception) {
            0L
        }
    }

    fun deleteFile(spec: ModelFileSpec) {
        fileFor(spec).delete()
        partFileFor(spec).delete()
        clearCustomOverride(spec.id)
    }

    fun deletePresetExclusive(preset: ModelPreset) {
        val sharedWithExisting = ModelCatalog.presets
            .filter { it.id != preset.id }
            .flatMap { other ->
                val hasNonShared = other.files.any { candidate ->
                    preset.files.none { it.id == candidate.id } && fileFor(candidate).exists()
                }
                if (hasNonShared) other.files.map { it.id } else emptyList()
            }
            .toSet()

        preset.files.forEach { spec ->
            if (spec.id !in sharedWithExisting) {
                deleteFile(spec)
            }
        }
    }

    fun importLocalFile(spec: ModelFileSpec, sourceUri: Uri, onProgress: (Long) -> Unit): File {
        val target = File(modelsDir, spec.fileName)
        val tmp = File(modelsDir, "${spec.fileName}.importing")
        var total = 0L
        context.contentResolver.openInputStream(sourceUri)?.use { input ->
            FileOutputStream(tmp).use { output ->
                val buf = ByteArray(256 * 1024)
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    output.write(buf, 0, read)
                    total += read
                    onProgress(total)
                }
                output.fd.sync()
            }
        } ?: error("Не вдалося відкрити обраний файл")

        if (target.exists()) target.delete()
        check(tmp.renameTo(target)) { "Не вдалося зберегти імпортований файл" }
        if (target.length() != spec.sizeBytes) {
            setCustomOverride(spec.id, target.absolutePath)
        } else {
            clearCustomOverride(spec.id)
        }
        return target
    }

    private val prefs by lazy {
        context.getSharedPreferences("kadr_model_overrides", Context.MODE_PRIVATE)
    }

    private fun getCustomOverride(specId: String): String? = prefs.getString("override_$specId", null)

    private fun setCustomOverride(specId: String, path: String) {
        prefs.edit().putString("override_$specId", path).apply()
    }

    private fun clearCustomOverride(specId: String) {
        prefs.edit().remove("override_$specId").apply()
    }

    companion object {
        fun computeSha256(file: File, onProgress: ((Long, Long) -> Unit)? = null): String {
            val md = MessageDigest.getInstance("SHA-256")
            val total = file.length()
            var readTotal = 0L
            FileInputStream(file).use { input ->
                val buf = ByteArray(1024 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                    readTotal += n
                    onProgress?.invoke(readTotal, total)
                }
            }
            return md.digest().joinToString("") { String.format(Locale.US, "%02x", it) }
        }

        fun formatBytes(bytes: Long): String {
            if (bytes < 1024L) return "$bytes Б"
            val kb = bytes / 1024.0
            if (kb < 1024.0) return String.format(Locale.US, "%.0f КБ", kb)
            val mb = kb / 1024.0
            if (mb < 1024.0) return String.format(Locale.US, "%.1f МБ", mb)
            val gb = mb / 1024.0
            return String.format(Locale.US, "%.2f ГБ", gb)
        }
    }
}
