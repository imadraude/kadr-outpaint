package ua.personal.kadr.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID

class ColabProtocolTest {

    @Test
    fun stripXssiPrefixHandlesVariants() {
        assertEquals("{\"ok\":true}", ColabApiClient.stripXssiPrefix(")]}'\n{\"ok\":true}"))
        assertEquals("{\"ok\":true}", ColabApiClient.stripXssiPrefix(")]}'\r\n{\"ok\":true}"))
        assertEquals("{\"ok\":true}", ColabApiClient.stripXssiPrefix("{\"ok\":true}"))
        assertEquals("", ColabApiClient.stripXssiPrefix(""))
    }

    @Test
    fun uuidToWebSafeBase64MatchesColabCliFormat() {
        val u = UUID.fromString("12345678-1234-5678-1234-567812345678")
        val encoded = ColabApiClient.uuidToWebSafeBase64(u)
        assertEquals(44, encoded.length)
        assertEquals("12345678_1234_5678_1234_567812345678........", encoded)
    }

    @Test
    fun extractEmailFromIdTokenDecodesJwtPayload() {
        val header = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("""{"alg":"RS256"}""".toByteArray(StandardCharsets.UTF_8))
        val payload = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("""{"sub":"123","email":"user@example.com"}""".toByteArray(StandardCharsets.UTF_8))
        val jwt = "$header.$payload.sig"
        assertEquals("user@example.com", ColabAuthManager.extractEmailFromIdToken(jwt))
        assertNull(ColabAuthManager.extractEmailFromIdToken("not-a-jwt"))
        assertNull(ColabAuthManager.extractEmailFromIdToken(null))
    }

    @Test
    fun extractWsBinaryJsonDecodesDefaultJupyterFrame() {
        val jsonBytes = """{"header":{"msg_type":"stream"},"content":{"text":"hi"}}"""
            .toByteArray(StandardCharsets.UTF_8)
        val extraBuf = byteArrayOf(1, 2, 3, 4)
        val nbufs = 2
        val headerSize = 4 * (nbufs + 1)
        val offset0 = headerSize
        val offset1 = headerSize + jsonBytes.size
        val bb = ByteBuffer.allocate(offset1 + extraBuf.size).order(ByteOrder.BIG_ENDIAN)
        bb.putInt(nbufs)
        bb.putInt(offset0)
        bb.putInt(offset1)
        bb.put(jsonBytes)
        bb.put(extraBuf)

        val decoded = ColabKernelExecutor.extractWsBinaryJson(bb.array())
        assertNotNull(decoded)
        assertEquals(String(jsonBytes, StandardCharsets.UTF_8), decoded)
        assertNull(ColabKernelExecutor.extractWsBinaryJson(byteArrayOf(0, 1, 2)))
    }

    @Test
    fun buildOutpaintScriptSafelyBase64EncodesSpecialChars() {
        val cfg = """{"prompt":"line1\nline2 'quotes' \"double\"","model":"sdxl_inpaint"}"""
        val script = ColabKernelExecutor.buildOutpaintScript(cfg)
        val expectedB64 = Base64.getEncoder().encodeToString(cfg.toByteArray(StandardCharsets.UTF_8))
        assertTrue(script.contains(expectedB64))
        assertTrue(script.contains("KADR_STEP:"))
        assertTrue(script.contains("KADR_DONE:"))
    }
}
