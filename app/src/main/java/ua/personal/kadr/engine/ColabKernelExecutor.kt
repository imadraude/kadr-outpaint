package ua.personal.kadr.engine

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

class ColabKernelExecutor(private val http: OkHttpClient) {

    fun uploadFile(proxyUrl: String, proxyToken: String, remotePath: String, bytes: ByteArray) {
        val cleanBase = proxyUrl.trimEnd('/')
        val cleanPath = remotePath.trimStart('/')
        val encodedPath = encodePathSegments(cleanPath)
        val url = "$cleanBase/api/contents/$encodedPath?authuser=0&colab-runtime-proxy-token=${enc(proxyToken)}"

        val fileName = cleanPath.substringAfterLast('/')
        val b64 = Base64.getEncoder().encodeToString(bytes)
        val payload = JSONObject().apply {
            put("name", fileName)
            put("path", cleanPath)
            put("type", "file")
            put("format", "base64")
            put("content", b64)
            put("chunk", 1)
        }.toString()

        val req = Request.Builder()
            .url(url)
            .header("X-Colab-Client-Agent", ColabApiClient.CLIENT_AGENT)
            .header("X-Colab-Runtime-Proxy-Token", proxyToken)
            .header("Authorization", "Bearer $proxyToken")
            .header("Accept", "application/json")
            .put(payload.toRequestBody(JSON_MEDIA))
            .build()

        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                error("Upload $cleanPath HTTP ${resp.code}: ${raw.take(200)}")
            }
        }
    }

    fun downloadFile(proxyUrl: String, proxyToken: String, remotePath: String): ByteArray {
        val cleanBase = proxyUrl.trimEnd('/')
        val cleanPath = remotePath.trimStart('/')
        val encodedPath = encodePathSegments(cleanPath)
        val url = "$cleanBase/api/contents/$encodedPath?content=1&authuser=0&colab-runtime-proxy-token=${enc(proxyToken)}"

        val req = Request.Builder()
            .url(url)
            .header("X-Colab-Client-Agent", ColabApiClient.CLIENT_AGENT)
            .header("X-Colab-Runtime-Proxy-Token", proxyToken)
            .header("Authorization", "Bearer $proxyToken")
            .header("Accept", "application/json")
            .get()
            .build()

        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                error("Download $cleanPath HTTP ${resp.code}: ${raw.take(200)}")
            }
            val json = JSONObject(raw)
            val content = json.optString("content", "")
            val fmt = json.optString("format", "")
            require(content.isNotEmpty()) { "Файл $cleanPath на Colab порожній" }
            return if (fmt == "base64") {
                Base64.getMimeDecoder().decode(content)
            } else {
                content.toByteArray(StandardCharsets.UTF_8)
            }
        }
    }

    fun ensureKernel(proxyUrl: String, proxyToken: String, existingKernelId: String): String {
        val cleanBase = proxyUrl.trimEnd('/')
        val tokParam = "authuser=0&colab-runtime-proxy-token=${enc(proxyToken)}"

        if (existingKernelId.isNotBlank()) {
            val checkReq = Request.Builder()
                .url("$cleanBase/api/kernels/${enc(existingKernelId)}?$tokParam")
                .header("X-Colab-Client-Agent", ColabApiClient.CLIENT_AGENT)
                .header("X-Colab-Runtime-Proxy-Token", proxyToken)
                .header("Authorization", "Bearer $proxyToken")
                .header("Accept", "application/json")
                .get()
                .build()
            val alive = runCatching {
                http.newCall(checkReq).execute().use { it.isSuccessful }
            }.getOrDefault(false)
            if (alive) return existingKernelId
        }

        val startReq = Request.Builder()
            .url("$cleanBase/api/kernels?$tokParam")
            .header("X-Colab-Client-Agent", ColabApiClient.CLIENT_AGENT)
            .header("X-Colab-Runtime-Proxy-Token", proxyToken)
            .header("Authorization", "Bearer $proxyToken")
            .header("Accept", "application/json")
            .post("""{"name":"python3"}""".toRequestBody(JSON_MEDIA))
            .build()

        http.newCall(startReq).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                error("Не вдалося запустити Jupyter-ядро (HTTP ${resp.code}): ${raw.take(200)}")
            }
            val id = JSONObject(raw).optString("id", "")
            require(id.isNotBlank()) { "Jupyter не повернув kernel id" }
            return id
        }
    }

    fun interruptKernel(proxyUrl: String, proxyToken: String, kernelId: String) {
        if (kernelId.isBlank()) return
        val cleanBase = proxyUrl.trimEnd('/')
        val url = "$cleanBase/api/kernels/${enc(kernelId)}/interrupt?authuser=0&colab-runtime-proxy-token=${enc(proxyToken)}"
        val req = Request.Builder()
            .url(url)
            .header("X-Colab-Client-Agent", ColabApiClient.CLIENT_AGENT)
            .header("X-Colab-Runtime-Proxy-Token", proxyToken)
            .header("Authorization", "Bearer $proxyToken")
            .post("{}".toRequestBody(JSON_MEDIA))
            .build()
        runCatching { http.newCall(req).execute().close() }
    }

    fun restartPreviousIfIdle(proxyUrl: String, proxyToken: String, kernelId: String): String {
        val req = Request.Builder()
            .url("${proxyUrl.trimEnd('/')}/api/kernels/${enc(kernelId)}?authuser=0")
            .header("X-Colab-Client-Agent", ColabApiClient.CLIENT_AGENT)
            .header("X-Colab-Runtime-Proxy-Token", proxyToken)
            .header("Authorization", "Bearer $proxyToken")
            .build()
        http.newCall(req).execute().use { resp ->
            if (resp.code == 404) return ""
            check(resp.isSuccessful) { "Не вдалося перевірити ядро Colab (HTTP ${resp.code})" }
            val kernel = JSONObject(resp.body?.string().orEmpty())
            check(kernel.optString("id") == kernelId && kernel.optString("execution_state") == "idle") {
                "Попереднє ядро зайняте або змінилося. Повторіть пізніше."
            }
        }
        restartKernel(proxyUrl, proxyToken, kernelId)
        return kernelId
    }

    fun restartKernel(proxyUrl: String, proxyToken: String, kernelId: String) {
        if (kernelId.isBlank()) error("Немає активного ядра")
        val cleanBase = proxyUrl.trimEnd('/')
        val url = "$cleanBase/api/kernels/${enc(kernelId)}/restart?authuser=0&colab-runtime-proxy-token=${enc(proxyToken)}"
        val req = Request.Builder()
            .url(url)
            .header("X-Colab-Client-Agent", ColabApiClient.CLIENT_AGENT)
            .header("X-Colab-Runtime-Proxy-Token", proxyToken)
            .header("Authorization", "Bearer $proxyToken")
            .post("{}".toRequestBody(JSON_MEDIA))
            .build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                error("Restart ядра HTTP ${resp.code}: ${raw.take(200)}")
            }
        }
    }

    fun executeCode(
        proxyUrl: String,
        proxyToken: String,
        kernelId: String,
        sessionId: String,
        code: String,
        idleTimeoutMs: Long = 180_000L,
        onStdoutLine: (String) -> Unit,
        onCancelHandle: (() -> Unit) -> Unit
    ) {
        val cleanBase = proxyUrl.trimEnd('/')
        val wsBase = when {
            cleanBase.startsWith("https://") -> "wss://" + cleanBase.removePrefix("https://")
            cleanBase.startsWith("http://") -> "ws://" + cleanBase.removePrefix("http://")
            else -> "wss://$cleanBase"
        }
        val wsUrl = "$wsBase/api/kernels/${enc(kernelId)}/channels" +
            "?session_id=${enc(sessionId)}" +
            "&token=${enc(proxyToken)}" +
            "&colab-runtime-proxy-token=${enc(proxyToken)}"

        val msgId = UUID.randomUUID().toString()
        val doneLatch = CountDownLatch(1)
        val gotReply = AtomicBoolean(false)
        val gotIdle = AtomicBoolean(false)
        val cancelled = AtomicBoolean(false)
        val idleAtMs = AtomicLong(0L)
        val lastMsgAtMs = AtomicLong(System.currentTimeMillis())
        val failureRef = AtomicReference<Throwable?>(null)
        val stdoutBuf = StringBuilder()

        fun flushStdoutLines(forceRemainder: Boolean) {
            synchronized(stdoutBuf) {
                while (true) {
                    val idx = stdoutBuf.indexOf('\n')
                    if (idx < 0) break
                    val line = stdoutBuf.substring(0, idx).trimEnd('\r')
                    stdoutBuf.delete(0, idx + 1)
                    if (line.isNotEmpty()) {
                        appendLog(line)
                        onStdoutLine(line)
                    }
                }
                if (forceRemainder && stdoutBuf.isNotEmpty()) {
                    val rem = stdoutBuf.toString().trim()
                    stdoutBuf.clear()
                    if (rem.isNotEmpty()) {
                        appendLog(rem)
                        onStdoutLine(rem)
                    }
                }
            }
        }

        fun handleJson(msgJsonStr: String) {
            lastMsgAtMs.set(System.currentTimeMillis())
            val msg = runCatching { JSONObject(msgJsonStr) }.getOrNull() ?: return
            val header = msg.optJSONObject("header") ?: return
            val msgType = header.optString("msg_type", "")
            val parentId = msg.optJSONObject("parent_header")?.optString("msg_id", "").orEmpty()
            val content = msg.optJSONObject("content") ?: JSONObject()

            if (msgType == "status") {
                val execState = content.optString("execution_state", "")
                if (execState == "dead" || execState == "restarting") {
                    failureRef.compareAndSet(null, RuntimeException("Ядро Colab зупинилося ($execState)"))
                    doneLatch.countDown()
                    return
                }
                if (parentId == msgId && execState == "idle") {
                    gotIdle.set(true)
                    idleAtMs.compareAndSet(0L, System.currentTimeMillis())
                    if (gotReply.get()) doneLatch.countDown()
                }
                return
            }

            if (parentId != msgId) return

            when (msgType) {
                "stream" -> {
                    val text = content.optString("text", "")
                    if (text.isNotEmpty()) {
                        synchronized(stdoutBuf) { stdoutBuf.append(text) }
                        flushStdoutLines(forceRemainder = false)
                    }
                }
                "error" -> {
                    val ename = content.optString("ename", "Error")
                    val evalue = content.optString("evalue", "Unknown Python error")
                    appendLog("ERR $ename: $evalue")
                    failureRef.compareAndSet(null, RuntimeException("$ename: $evalue"))
                }
                "execute_reply" -> {
                    val status = content.optString("status", "")
                    if (status == "error") {
                        val ename = content.optString("ename", "Error")
                        val evalue = content.optString("evalue", "Execution failed")
                        failureRef.compareAndSet(null, RuntimeException("$ename: $evalue"))
                    }
                    gotReply.set(true)
                    if (gotIdle.get()) doneLatch.countDown()
                }
            }
        }

        val wsClient = http.newBuilder()
            .pingInterval(25, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()

        val wsReq = Request.Builder()
            .url(wsUrl)
            .header("X-Colab-Client-Agent", ColabApiClient.CLIENT_AGENT)
            .header("X-Colab-Runtime-Proxy-Token", proxyToken)
            .header("Authorization", "Bearer $proxyToken")
            .build()

        val wsRef = AtomicReference<WebSocket?>(null)
        val ws = wsClient.newWebSocket(wsReq, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val execReq = JSONObject().apply {
                    put("channel", "shell")
                    put("header", JSONObject().apply {
                        put("msg_id", msgId)
                        put("username", "kadr")
                        put("session", sessionId)
                        put("msg_type", "execute_request")
                        put("version", "5.3")
                    })
                    put("parent_header", JSONObject())
                    put("metadata", JSONObject())
                    put("content", JSONObject().apply {
                        put("code", code)
                        put("silent", false)
                        put("store_history", false)
                        put("user_expressions", JSONObject())
                        put("allow_stdin", false)
                        put("stop_on_error", true)
                    })
                }
                webSocket.send(execReq.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleJson(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val jsonStr = extractWsBinaryJson(bytes.toByteArray()) ?: return
                handleJson(jsonStr)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!cancelled.get()) {
                    val statusPart = response?.let { " (HTTP ${it.code})" }.orEmpty()
                    failureRef.compareAndSet(null, RuntimeException("Помилка WebSocket Colab$statusPart: ${t.message ?: t.javaClass.simpleName}", t))
                }
                doneLatch.countDown()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!gotIdle.get() && !gotReply.get() && !cancelled.get()) {
                    failureRef.compareAndSet(null, RuntimeException("З’єднання з ядром Colab закрито ($code: $reason)"))
                }
                doneLatch.countDown()
            }
        })
        wsRef.set(ws)

        onCancelHandle {
            cancelled.set(true)
            failureRef.compareAndSet(null, CancelledException("Скасовано"))
            wsRef.get()?.cancel()
            Thread { interruptKernel(proxyUrl, proxyToken, kernelId) }.start()
            doneLatch.countDown()
        }

        try {
            while (true) {
                if (doneLatch.await(1, TimeUnit.SECONDS)) break
                val now = System.currentTimeMillis()
                val idleAt = idleAtMs.get()
                if (idleAt > 0L && now - idleAt > 2_000L) {
                    // Grace period after idle without shell reply
                    break
                }
                if (now - lastMsgAtMs.get() > idleTimeoutMs) {
                    failureRef.compareAndSet(null, RuntimeException("Тайм-аут: ядро Colab не відповідало ${idleTimeoutMs / 1000} с"))
                    break
                }
            }
        } finally {
            onCancelHandle {}
            flushStdoutLines(forceRemainder = true)
            ws.close(1000, "done")
        }

        failureRef.get()?.let { throw it }
    }

    internal suspend fun runOutpaint(
        cache: ColabPromptCache?,
        cacheScope: CoroutineScope,
        session: ColabSessionState,
        sessionStore: ColabSessionStore,
        inputBitmap: Bitmap,
        maskGray: ByteArray?,
        width: Int,
        height: Int,
        prompt: String,
        steps: Int,
        seed: Long,
        hfToken: String,
        hasCustomPrompt: Boolean = false,
        autoCaption: Boolean = false,
        onProgress: (stage: String, detail: String, completed: Int, total: Int, stepSeconds: Float) -> Unit,
        onCancelHandle: (() -> Unit) -> Unit
    ): Pair<Bitmap, String> {
        onProgress("Підключення ядра й передавання фото…", "${width}×${height}", 0, 0, 0f)
        val sessionId = session.sessionId.ifBlank { UUID.randomUUID().toString() }
        val hasCache = AtomicBoolean(cache?.onServer(sessionId) == true)
        val updatedSession = coroutineScope {
            val kernel = async(Dispatchers.IO) {
                val id = ensureKernel(session.proxyUrl, session.proxyToken, session.kernelId)
                session.copy(kernelId = id, sessionId = sessionId).also(sessionStore::save)
            }
            launch(Dispatchers.IO) {
                uploadFile(session.proxyUrl, session.proxyToken, "content/kadr_in.png", bitmapToPng(inputBitmap))
            }
            launch(Dispatchers.IO) {
                val mask = maskGray?.takeIf { it.size == width * height } ?: ByteArray(width * height) { -1 }
                uploadFile(session.proxyUrl, session.proxyToken, "content/kadr_mask.png", grayMaskToPng(mask, width, height))
            }
            if (cache != null && !hasCache.get()) launch(Dispatchers.IO) {
                try {
                    val data = cache.read() ?: return@launch
                    uploadFile(session.proxyUrl, session.proxyToken, cache.remotePath, data)
                    hasCache.set(true)
                } catch (e: Exception) {
                    appendLog("Кеш опису недоступний (${e.javaClass.simpleName}). Опис обробить Colab.")
                }
            }
            kernel.await()
        }
        if (GenerationBus.state.value.cancelling) throw CancelledException("Скасовано")

        val configJson = JSONObject().apply {
            put("prompt", prompt)
            put("width", width)
            put("height", height)
            put("steps", steps)
            put("seed", seed)
            put("hf_token", hfToken.trim())
            put("has_custom_prompt", hasCustomPrompt)
            put("auto_caption", autoCaption)
        }.toString()

        val script = buildOutpaintScript(configJson)
        val modelLabel = "FLUX.1-Fill GGUF"
        val gpuNameRef = AtomicReference(updatedSession.accelerator.ifBlank { "T4" })
        val precision = AtomicReference("")
        val completed = AtomicBoolean(false)
        val currentStageRef = AtomicReference("Запуск скрипта на Colab…")
        val inStepsRef = AtomicBoolean(false)

        executeCode(
            proxyUrl = updatedSession.proxyUrl,
            proxyToken = updatedSession.proxyToken,
            kernelId = updatedSession.kernelId,
            sessionId = sessionId,
            code = script,
            idleTimeoutMs = 180_000L,
            onStdoutLine = { line ->
                when {
                    line == "KADR_PROMPT:ready" || line == "KADR_PROMPT:written" -> {
                        val activeCache = cache
                        if (activeCache != null) {
                            activeCache.markOnServer(sessionId)
                            // Завантаження кешу відбувається під час генерації, поза потоком WebSocket.
                            if (line == "KADR_PROMPT:written" || !hasCache.get()) {
                                cacheScope.launch(Dispatchers.IO) {
                                    try {
                                        activeCache.save(downloadFile(session.proxyUrl, session.proxyToken, activeCache.remotePath))
                                        appendLog("Кеш опису збережено на пристрої")
                                    } catch (e: Exception) {
                                        appendLog("Не вдалося зберегти кеш опису (${e.javaClass.simpleName})")
                                    }
                                }
                            }
                        }
                    }
                    line.startsWith("KADR_INFO:precision=") -> {
                        precision.set(line.substringAfter('=').trim().removePrefix("torch."))
                    }
                    line.startsWith("KADR_STAGE:") -> {
                        val stage = line.removePrefix("KADR_STAGE:").trim()
                        if (stage.isNotEmpty()) {
                            inStepsRef.set(false)
                            currentStageRef.set(stage)
                            onProgress(stage, "$modelLabel · ${width}×${height}", 0, 0, 0f)
                        }
                    }
                    line.startsWith("KADR_DL:") -> {
                        if (!inStepsRef.get()) {
                            val parts = line.removePrefix("KADR_DL:").trim().split(':')
                            val doneMb = parts.getOrNull(0)?.toIntOrNull() ?: 0
                            val totalMb = parts.getOrNull(1)?.toIntOrNull() ?: 0
                            val sec = parts.getOrNull(2)?.toIntOrNull() ?: 0
                            if (doneMb > 0 && totalMb > 0) {
                                val pct = ((doneMb * 100L) / totalMb).toInt().coerceIn(1, 99)
                                val detail = String.format(
                                    Locale.US,
                                    "%.1f / %.1f ГБ · %d с",
                                    doneMb / 1024f,
                                    totalMb / 1024f,
                                    sec
                                )
                                onProgress(currentStageRef.get(), detail, pct, 100, 0f)
                            } else if (sec > 0) {
                                onProgress(
                                    currentStageRef.get(),
                                    "${sec} с · $modelLabel · ${width}×${height}",
                                    0,
                                    0,
                                    0f
                                )
                            }
                        }
                    }
                    line.startsWith("KADR_HB:") -> {
                        if (!inStepsRef.get()) {
                            val sec = line.removePrefix("KADR_HB:").trim().toIntOrNull()
                            if (sec != null && sec > 0) {
                                onProgress(
                                    currentStageRef.get(),
                                    "${sec} с · $modelLabel · ${width}×${height}",
                                    0,
                                    0,
                                    0f
                                )
                            }
                        }
                    }
                    line.startsWith("KADR_STEP:") -> {
                        inStepsRef.set(true)
                        val body = line.removePrefix("KADR_STEP:").trim()
                        val parts = body.split(':')
                        val stepParts = parts[0].split('/')
                        val done = stepParts.getOrNull(0)?.toIntOrNull() ?: 0
                        val tot = stepParts.getOrNull(1)?.toIntOrNull() ?: steps
                        val stepSec = parts.getOrNull(1)?.toFloatOrNull() ?: 0f
                        val detail = if (stepSec > 0f && done in 1 until tot) {
                            val eta = ((tot - done) * stepSec).roundToInt()
                            "~${eta} с залишилось · $modelLabel · ${width}×${height}"
                        } else {
                            "$modelLabel · ${width}×${height}"
                        }
                        val mode = precision.get()
                        onProgress(if (mode.isBlank()) "Генерація" else "Генерація · $mode", detail, done, tot, stepSec)
                    }
                    line.startsWith("KADR_DONE:") -> {
                        completed.set(true)
                        val g = line.removePrefix("KADR_DONE:").trim()
                        if (g.isNotEmpty()) gpuNameRef.set(g)
                    }
                }
            },
            onCancelHandle = onCancelHandle
        )

        check(completed.get()) { "Ядро не підтвердило запис результату FLUX" }
        onProgress("Завантаження результату…", gpuNameRef.get(), steps, steps, 0f)
        val outBytes = downloadFile(updatedSession.proxyUrl, updatedSession.proxyToken, "content/kadr_out.png")
        val outBmp = BitmapFactory.decodeByteArray(outBytes, 0, outBytes.size)
            ?: error("Не вдалося декодувати PNG із Colab")
        return outBmp to gpuNameRef.get()
    }

    private fun bitmapToPng(bitmap: Bitmap): ByteArray {
        val baos = ByteArrayOutputStream()
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, baos)) { "Помилка кодування PNG" }
        return baos.toByteArray()
    }

    private fun grayMaskToPng(maskGray: ByteArray, width: Int, height: Int): ByteArray {
        val pixels = IntArray(width * height)
        for (i in pixels.indices) {
            val v = maskGray[i].toInt() and 0xFF
            pixels[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        val bmp = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
        return try {
            bitmapToPng(bmp)
        } finally {
            bmp.recycle()
        }
    }

    class CancelledException(message: String) : RuntimeException(message)

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private const val MAX_LOG_LINES = 120
        private val logLines = ArrayDeque<String>()

        fun appendLog(line: String) {
            // Повторювані оновлення прогресу швидко витісняють діагностику підготовки.
            if (line.startsWith("KADR_HB:") || line.startsWith("KADR_DL:")) return
            val clean = line.trim().take(240)
            if (clean.isEmpty()) return
            synchronized(logLines) {
                if (logLines.size >= MAX_LOG_LINES) logLines.removeFirst()
                logLines.addLast(clean)
            }
        }

        fun dumpLogs(): String = synchronized(logLines) {
            logLines.joinToString("\n")
        }

        fun clearLogs() = synchronized(logLines) {
            logLines.clear()
        }

        private fun enc(s: String): String = URLEncoder.encode(s, StandardCharsets.UTF_8.name())

        private fun encodePathSegments(path: String): String =
            path.split('/').filter { it.isNotEmpty() }.joinToString("/") { enc(it) }

        fun extractWsBinaryJson(wsMsg: ByteArray): String? {
            if (wsMsg.size < 8) return null
            val bb = ByteBuffer.wrap(wsMsg).order(ByteOrder.BIG_ENDIAN)
            val nbufs = bb.getInt(0)
            if (nbufs < 2 || wsMsg.size < 4 * (nbufs + 1)) return null
            val jsonStart = bb.getInt(4)
            val jsonStop = bb.getInt(8)
            if (jsonStart < 0 || jsonStop < jsonStart || jsonStop > wsMsg.size) return null
            return String(wsMsg, jsonStart, jsonStop - jsonStart, StandardCharsets.UTF_8)
        }

        fun buildOutpaintScript(configJson: String): String {
            val cfgB64 = Base64.getEncoder().encodeToString(configJson.toByteArray(StandardCharsets.UTF_8))
            val worker = checkNotNull(ColabKernelExecutor::class.java.getResourceAsStream("/kadr_flux.py")) {
                "У збірці бракує kadr_flux.py"
            }.bufferedReader().use { it.readText() }
            return worker + "\n_kadr_main('$cfgB64')\n"
        }
    }
}
