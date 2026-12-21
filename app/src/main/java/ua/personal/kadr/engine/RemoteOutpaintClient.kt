package ua.personal.kadr.engine

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class RemoteHealth(
    val ok: Boolean,
    val gpu: String = "",
    val models: List<String> = emptyList(),
    val error: String? = null
)

object RemoteOutpaintClient {

    private fun normalizeBaseUrl(raw: String): String =
        raw.trim().trimEnd('/')

    private fun openConnection(urlStr: String, token: String, method: String, connectMs: Int, readMs: Int): HttpURLConnection {
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = connectMs
        conn.readTimeout = readMs
        conn.useCaches = false
        val trimmedToken = token.trim()
        if (trimmedToken.isNotEmpty()) {
            conn.setRequestProperty("Authorization", "Bearer $trimmedToken")
        }
        return conn
    }

    fun checkHealth(baseUrl: String, token: String): RemoteHealth {
        val clean = normalizeBaseUrl(baseUrl)
        if (clean.isEmpty()) {
            return RemoteHealth(ok = false, error = "Порожній URL")
        }
        var conn: HttpURLConnection? = null
        return try {
            conn = openConnection("$clean/v1/health", token, "GET", connectMs = 8_000, readMs = 10_000)
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                return RemoteHealth(ok = false, error = "HTTP $code: ${body.take(180)}")
            }
            val json = JSONObject(body)
            val modelsArr = json.optJSONArray("models")
            val models = mutableListOf<String>()
            if (modelsArr != null) {
                for (i in 0 until modelsArr.length()) {
                    val m = modelsArr.optString(i)
                    if (m.isNotBlank()) models.add(m)
                }
            }
            RemoteHealth(
                ok = json.optBoolean("ok", true),
                gpu = json.optString("gpu", "GPU"),
                models = models
            )
        } catch (t: Throwable) {
            RemoteHealth(ok = false, error = t.message ?: t.javaClass.simpleName)
        } finally {
            conn?.disconnect()
        }
    }

    fun runOutpaint(
        baseUrl: String,
        token: String,
        model: String,
        inputBitmap: Bitmap,
        maskGray: ByteArray?,
        width: Int,
        height: Int,
        prompt: String,
        negativePrompt: String,
        steps: Int,
        seed: Long,
        useGreenBorder: Boolean,
        onConnection: (HttpURLConnection?) -> Unit
    ): Bitmap {
        val clean = normalizeBaseUrl(baseUrl)
        require(clean.isNotEmpty()) { "Вкажіть URL сервера Colab / LAN у налаштуваннях" }

        val imageB64 = bitmapToPngBase64(inputBitmap)
        val maskB64 = if (maskGray != null && maskGray.size == width * height) {
            grayMaskToPngBase64(maskGray, width, height)
        } else {
            null
        }

        val payload = JSONObject().apply {
            put("image_b64", imageB64)
            if (maskB64 != null) put("mask_b64", maskB64)
            put("prompt", prompt)
            put("negative_prompt", negativePrompt)
            put("width", width)
            put("height", height)
            put("steps", steps)
            put("seed", seed)
            put("model", model)
            put("use_green_border", useGreenBorder)
        }
        val payloadBytes = payload.toString().toByteArray(Charsets.UTF_8)

        var conn: HttpURLConnection? = null
        try {
            conn = openConnection("$clean/v1/outpaint", token, "POST", connectMs = 15_000, readMs = 300_000)
            onConnection(conn)
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setFixedLengthStreamingMode(payloadBytes.size)
            conn.outputStream.use { out ->
                out.write(payloadBytes)
                out.flush()
            }

            val code = conn.responseCode
            if (code !in 200..299) {
                val errBody = conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                val msg = runCatching { JSONObject(errBody).optString("error", errBody) }.getOrDefault(errBody)
                error("Colab/LAN HTTP $code: ${msg.take(240)}")
            }

            val contentType = conn.contentType.orEmpty().lowercase()
            if (contentType.startsWith("image/")) {
                return conn.inputStream.use { input ->
                    BitmapFactory.decodeStream(input)
                        ?: error("Не вдалося декодувати зображення з відповіді сервера")
                }
            }

            val respText = conn.inputStream.use { input ->
                input.bufferedReader(Charsets.UTF_8).readText()
            }
            val json = JSONObject(respText)
            if (json.has("error") && !json.isNull("error")) {
                error(json.optString("error"))
            }
            val outB64 = json.optString("image_b64", "")
            require(outB64.isNotBlank()) { "Сервер не повернув image_b64" }
            val imgBytes = Base64.decode(outB64, Base64.DEFAULT)
            return BitmapFactory.decodeByteArray(imgBytes, 0, imgBytes.size)
                ?: error("Не вдалося декодувати PNG із відповіді сервера")
        } finally {
            onConnection(null)
            conn?.disconnect()
        }
    }

    private fun bitmapToPngBase64(bitmap: Bitmap): String {
        val baos = ByteArrayOutputStream()
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, baos)) { "Помилка кодування PNG" }
        return Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
    }

    private fun grayMaskToPngBase64(maskGray: ByteArray, width: Int, height: Int): String {
        val pixels = IntArray(width * height)
        for (i in pixels.indices) {
            val v = maskGray[i].toInt() and 0xFF
            pixels[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        val bmp = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
        return try {
            bitmapToPngBase64(bmp)
        } finally {
            bmp.recycle()
        }
    }
}
