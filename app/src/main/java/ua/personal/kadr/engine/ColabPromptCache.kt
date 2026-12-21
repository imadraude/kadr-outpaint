package ua.personal.kadr.engine

import java.io.File
import java.security.MessageDigest

/** Приватний кеш двох тензорів BF16. Назва і вміст узгоджені з kadr_flux.py. */
internal class ColabPromptCache(cacheDir: File, prompt: String) {
    private val directory = File(cacheDir, "flux-prompts")
    private val file: File

    init {
        val key = sha256().digest("kadr-bf16-v1:$MODEL_REV:256:$prompt".toByteArray())
        val hex = key.joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
        file = File(directory, "kadr_pe_$hex.bin")
    }

    val remotePath: String get() = "content/${file.name}"

    fun read(): ByteArray? {
        if (file.length() != FILE_SIZE.toLong()) return null
        val bytes = file.readBytes()
        if (!valid(bytes)) return null
        file.setLastModified(System.currentTimeMillis())
        return bytes
    }

    fun save(bytes: ByteArray) {
        require(valid(bytes)) { "Файл не відповідає опису або пошкоджений" }
        directory.mkdirs()
        val temp = File.createTempFile("prompt-", ".tmp", directory)
        try {
            temp.writeBytes(bytes)
            check(temp.renameTo(file)) { "Не вдалося записати кеш опису" }
        } finally {
            temp.delete()
        }
        directory.listFiles()?.filter { it != file && it.extension == "bin" }
            ?.sortedByDescending { it.lastModified() }?.drop(MAX_ENTRIES - 1)?.forEach { it.delete() }
    }

    fun onServer(sessionId: String): Boolean = synchronized(resident) {
        resident[file.name] == sessionId
    }

    fun markOnServer(sessionId: String) = synchronized(resident) {
        resident[file.name] = sessionId
        if (resident.size > MAX_ENTRIES) resident.remove(resident.keys.first())
        Unit
    }

    private fun valid(bytes: ByteArray): Boolean {
        if (bytes.size != FILE_SIZE) return false
        val digest = sha256()
        digest.update(file.name.toByteArray())
        digest.update(bytes, 32, bytes.size - 32)
        return MessageDigest.isEqual(bytes.copyOfRange(0, 32), digest.digest())
    }

    companion object {
        private const val MODEL_REV = "ca6d0e38687c451b1efa7538a64cd442bb30ebc7"
        const val FILE_SIZE = 32 + 2 * (256 * 4096 + 768)
        const val MAX_ENTRIES = 8
        private val resident = linkedMapOf<String, String>()
        private fun sha256() = MessageDigest.getInstance("SHA-256")
    }
}
