package ua.personal.kadr.engine

import java.io.File
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ColabPromptCacheTest {
    @get:Rule val root = TemporaryFolder()

    private fun cache(prompt: String) = ColabPromptCache(root.root, prompt)

    private fun blankRecord(entry: ColabPromptCache): ByteArray {
        val bytes = ByteArray(ColabPromptCache.FILE_SIZE)
        val hash = MessageDigest.getInstance("SHA-256")
        hash.update(entry.remotePath.substringAfterLast('/').toByteArray())
        hash.update(bytes, 32, bytes.size - 32)
        hash.digest().copyInto(bytes)
        return bytes
    }

    @Test fun matchesPythonAndRejectsWrongOrDamagedRecords() {
        val entry = cache("Небо ☁️\n\"sky\"")
        val (name, digest) = javaClass.getResourceAsStream("/prompt-cache-v1.txt")!!.bufferedReader().use { it.readLines() }
        assertEquals("content/$name", entry.remotePath)
        val bytes = blankRecord(entry)
        val expected = digest.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        assertArrayEquals(expected, bytes.copyOf(32))
        assertNull(entry.read())
        entry.save(bytes)
        assertArrayEquals(bytes, entry.read())
        assertThrows(IllegalArgumentException::class.java) { cache("інший опис").save(bytes) }
        bytes[123] = 1
        assertThrows(IllegalArgumentException::class.java) { entry.save(bytes) }
        val onDisk = File(root.root, "flux-prompts/$name")
        onDisk.writeBytes(bytes)
        assertNull(entry.read())
        onDisk.writeBytes(bytes.copyOf(30))
        assertNull(entry.read())
    }

    @Test fun uploadIsRememberedOnlyForThisPromptAndSession() {
        val entry = cache("first")
        entry.markOnServer("one")
        assertTrue(cache("first").onServer("one"))
        assertFalse(cache("first").onServer("two"))
        assertFalse(cache("second").onServer("one"))
    }

    @Test fun boundedCacheKeepsLatestEntry() {
        for (i in 1..ColabPromptCache.MAX_ENTRIES + 2) {
            val entry = cache("prompt $i")
            entry.save(blankRecord(entry))
            assertNotNull(entry.read())
        }
        assertEquals(ColabPromptCache.MAX_ENTRIES, File(root.root, "flux-prompts").listFiles()!!.size)
    }
}
