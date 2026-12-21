package ua.personal.kadr.engine

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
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

        // Reuse any running kernel on the VM
        val listReq = Request.Builder()
            .url("$cleanBase/api/kernels?$tokParam")
            .header("X-Colab-Client-Agent", ColabApiClient.CLIENT_AGENT)
            .header("X-Colab-Runtime-Proxy-Token", proxyToken)
            .header("Authorization", "Bearer $proxyToken")
            .header("Accept", "application/json")
            .get()
            .build()
        runCatching {
            http.newCall(listReq).execute().use { resp ->
                if (resp.isSuccessful) {
                    val arr = JSONArray(resp.body?.string().orEmpty())
                    for (i in 0 until arr.length()) {
                        val id = arr.optJSONObject(i)?.optString("id", "").orEmpty()
                        if (id.isNotBlank()) return id
                    }
                }
            }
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

    fun runOutpaint(
        session: ColabSessionState,
        sessionStore: ColabSessionStore,
        inputBitmap: Bitmap,
        maskGray: ByteArray?,
        width: Int,
        height: Int,
        model: String,
        prompt: String,
        negativePrompt: String,
        steps: Int,
        seed: Long,
        hfToken: String,
        cfgScale: Float = 5.0f,
        controlScale: Float = 0.85f,
        hasCustomPrompt: Boolean = false,
        onProgress: (stage: String, detail: String, completed: Int, total: Int, stepSeconds: Float) -> Unit,
        onCancelHandle: (() -> Unit) -> Unit
    ): Pair<Bitmap, String> {
        onProgress("Підключення до ядра…", session.accelerator, 0, 0, 0f)
        val kernelId = ensureKernel(session.proxyUrl, session.proxyToken, session.kernelId)
        val updatedSession = session.copy(kernelId = kernelId)
        sessionStore.save(updatedSession)

        onProgress("Відправка фото на Colab…", "${width}×${height}", 0, 0, 0f)
        uploadFile(updatedSession.proxyUrl, updatedSession.proxyToken, "content/kadr_in.png", bitmapToPng(inputBitmap))
        val maskBytes = if (maskGray != null && maskGray.size == width * height) {
            grayMaskToPng(maskGray, width, height)
        } else {
            val white = ByteArray(width * height) { 0xFF.toByte() }
            grayMaskToPng(white, width, height)
        }
        uploadFile(updatedSession.proxyUrl, updatedSession.proxyToken, "content/kadr_mask.png", maskBytes)

        val configJson = JSONObject().apply {
            put("model", model)
            put("prompt", prompt)
            put("negative_prompt", negativePrompt)
            put("width", width)
            put("height", height)
            put("steps", steps)
            put("seed", seed)
            put("hf_token", hfToken.trim())
            put("cfg_scale", cfgScale.toDouble())
            put("control_scale", controlScale.toDouble())
            put("has_custom_prompt", hasCustomPrompt)
        }.toString()

        val script = buildOutpaintScript(configJson)
        val modelLabel = if (model == "flux_fill") "FLUX.1-Fill GGUF" else "RealVisXL Outpaint"
        val gpuNameRef = AtomicReference(updatedSession.accelerator.ifBlank { "T4" })
        val currentStageRef = AtomicReference("Запуск скрипта на Colab…")
        val inStepsRef = AtomicBoolean(false)

        executeCode(
            proxyUrl = updatedSession.proxyUrl,
            proxyToken = updatedSession.proxyToken,
            kernelId = kernelId,
            sessionId = updatedSession.sessionId.ifBlank { UUID.randomUUID().toString() },
            code = script,
            idleTimeoutMs = 180_000L,
            onStdoutLine = { line ->
                when {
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
                        onProgress("Генерація", detail, done, tot, stepSec)
                    }
                    line.startsWith("KADR_DONE:") -> {
                        val g = line.removePrefix("KADR_DONE:").trim()
                        if (g.isNotEmpty()) gpuNameRef.set(g)
                    }
                }
            },
            onCancelHandle = onCancelHandle
        )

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
            return """
import base64, contextlib, gc, json, os, subprocess, sys, threading, time

_kadr_cfg = json.loads(base64.b64decode('$cfgB64').decode('utf-8'))
_kadr_hb_stop = threading.Event()
_kadr_stage_t0 = [time.monotonic()]
_kadr_in_steps = [False]
_kadr_dl_repo = ['']
_kadr_dl_total_mb = [0]

def _scan_hf_cache_mb(repo_id):
    try:
        from huggingface_hub import constants as _hfc
        cache_root = getattr(_hfc, 'HF_HUB_CACHE', os.path.join(os.path.expanduser('~'), '.cache', 'huggingface', 'hub'))
        repo_dir = os.path.join(cache_root, 'models--' + repo_id.replace('/', '--'))
        if not os.path.isdir(repo_dir):
            return 0
        seen = set()
        total = 0
        for root, _dirs, files in os.walk(repo_dir):
            for name in files:
                p = os.path.join(root, name)
                if os.path.islink(p):
                    continue
                try:
                    st = os.stat(p)
                    if st.st_ino in seen:
                        continue
                    seen.add(st.st_ino)
                    total += st.st_size
                except OSError:
                    pass
        return int(total // (1024 * 1024))
    except Exception:
        return 0

def _set_stage(label, dl_repo='', dl_total_mb=0):
    _kadr_dl_repo[0] = dl_repo
    _kadr_dl_total_mb[0] = int(dl_total_mb)
    _kadr_stage_t0[0] = time.monotonic()
    _kadr_in_steps[0] = False
    print('KADR_STAGE:' + label, flush=True)

def _kadr_heartbeat():
    while not _kadr_hb_stop.wait(2.0):
        elapsed = int(time.monotonic() - _kadr_stage_t0[0])
        if _kadr_dl_repo[0] and _kadr_dl_total_mb[0] > 0:
            done_mb = _scan_hf_cache_mb(_kadr_dl_repo[0])
            print(f'KADR_DL:{done_mb}:{_kadr_dl_total_mb[0]}:{elapsed}', flush=True)
        else:
            print(f'KADR_HB:{elapsed}', flush=True)

_kadr_hb_t = threading.Thread(target=_kadr_heartbeat, daemon=True)
_kadr_hb_t.start()

try:
    os.environ['HF_XET_HIGH_PERFORMANCE'] = '1'
    os.environ['HF_HUB_ENABLE_HF_TRANSFER'] = '1'
    if _kadr_cfg.get('hf_token'):
        os.environ.pop('HF_HUB_DISABLE_IMPLICIT_TOKEN', None)
        os.environ['HF_TOKEN'] = _kadr_cfg['hf_token']
    else:
        os.environ['HF_HUB_DISABLE_IMPLICIT_TOKEN'] = '1'

    if not globals().get('_kadr_deps_v5'):
        _set_stage('Встановлення бібліотек…')
        subprocess.check_call([
            sys.executable, '-m', 'pip', 'install', '-q', '--upgrade',
            'diffusers', 'transformers', 'accelerate', 'safetensors', 'pillow',
            'bitsandbytes', 'sentencepiece', 'protobuf', 'gguf', 'hf-xet', 'hf_transfer'
        ])
        globals()['_kadr_deps_v5'] = True

    import numpy as np
    import torch
    from PIL import Image
    from huggingface_hub import hf_hub_download, snapshot_download

    _kadr_device = 'cuda' if torch.cuda.is_available() else 'cpu'
    _kadr_gpu = torch.cuda.get_device_name(0) if torch.cuda.is_available() else 'CPU'
    _has_bf16 = torch.cuda.is_available() and torch.cuda.get_device_capability(0)[0] >= 8
    _flux_dtype = torch.bfloat16 if _has_bf16 else torch.float16
    _kadr_model = _kadr_cfg.get('model') or 'flux_fill'
    _prompt = _kadr_cfg['prompt']
    _kadr_pipes = globals().setdefault('_kadr_pipes', {})
    _kadr_flux_prompt_cache = globals().setdefault('_kadr_flux_prompt_cache', {})
    _kadr_flux_dir = globals().setdefault('_kadr_flux_dir', {})

    if globals().get('_kadr_worker_ver') != 8:
        for _k in list(_kadr_pipes.keys()):
            del _kadr_pipes[_k]
        _kadr_flux_prompt_cache.clear()
        gc.collect()
        if torch.cuda.is_available():
            torch.cuda.empty_cache()
        globals()['_kadr_worker_ver'] = 8

    _w = int(_kadr_cfg['width'])
    _h = int(_kadr_cfg['height'])
    _steps = int(_kadr_cfg['steps'])
    _img = Image.open('/content/kadr_in.png').convert('RGB').resize((_w, _h))
    _mask = Image.open('/content/kadr_mask.png').convert('L').resize((_w, _h))
    _gen = torch.Generator(device=_kadr_device)
    _seed = int(_kadr_cfg.get('seed', -1))
    if _seed >= 0:
        _gen = _gen.manual_seed(_seed)

    if _kadr_model == 'flux_fill':
        from diffusers import FluxFillPipeline, FluxTransformer2DModel, GGUFQuantizationConfig
        if 'dir' not in _kadr_flux_dir or not os.path.isdir(_kadr_flux_dir['dir']):
            _set_stage('Завантаження T5/VAE FLUX.1-Fill…', 'CutePickle/FLUX.1-Fill-dev-nf4', 6900)
            _kadr_flux_dir['dir'] = snapshot_download(
                'CutePickle/FLUX.1-Fill-dev-nf4',
                ignore_patterns=['transformer/*.safetensors']
            )
        _local_dir = _kadr_flux_dir['dir']

        if 'gguf' not in _kadr_flux_dir or not os.path.isfile(_kadr_flux_dir['gguf']):
            _set_stage('Завантаження FLUX.1-Fill GGUF…', 'YarvixPA/FLUX.1-Fill-dev-GGUF', 6900)
            _kadr_flux_dir['gguf'] = hf_hub_download(
                'YarvixPA/FLUX.1-Fill-dev-GGUF',
                filename='flux1-fill-dev-Q4_K_S.gguf'
            )
        _gguf_path = _kadr_flux_dir['gguf']

        if _prompt not in _kadr_flux_prompt_cache:
            if _kadr_pipes:
                for _k in list(_kadr_pipes.keys()):
                    del _kadr_pipes[_k]
                gc.collect()
                if torch.cuda.is_available():
                    torch.cuda.empty_cache()
            _set_stage('Кодування промпту (T5-XXL)…')
            _enc_pipe = FluxFillPipeline.from_pretrained(
                _local_dir,
                transformer=None,
                vae=None,
                dtype=torch.bfloat16,
                local_files_only=True
            )
            _enc_pipe.text_encoder.to(_kadr_device)
            with torch.no_grad():
                _pe, _ppe, _ = _enc_pipe.encode_prompt(
                    prompt=_prompt,
                    prompt_2=_prompt,
                    device=_kadr_device,
                    max_sequence_length=256
                )
            if len(_kadr_flux_prompt_cache) >= 16:
                _kadr_flux_prompt_cache.pop(next(iter(_kadr_flux_prompt_cache)))
            _kadr_flux_prompt_cache[_prompt] = (_pe.detach().cpu(), _ppe.detach().cpu())
            del _enc_pipe, _pe, _ppe
            gc.collect()
            if torch.cuda.is_available():
                torch.cuda.empty_cache()

        if 'flux_fill' not in _kadr_pipes:
            for _k in list(_kadr_pipes.keys()):
                del _kadr_pipes[_k]
            gc.collect()
            if torch.cuda.is_available():
                torch.cuda.empty_cache()
            _set_stage('Завантаження FLUX.1-Fill у GPU…')
            os.makedirs('/tmp/kadr_flux_fill_cfg', exist_ok=True)
            with open(os.path.join(_local_dir, 'transformer', 'config.json'), 'r') as _f:
                _tcfg = json.load(_f)
            _tcfg.pop('quantization_config', None)
            with open('/tmp/kadr_flux_fill_cfg/config.json', 'w') as _f:
                json.dump(_tcfg, _f)
            _tr = FluxTransformer2DModel.from_single_file(
                _gguf_path,
                config='/tmp/kadr_flux_fill_cfg',
                quantization_config=GGUFQuantizationConfig(compute_dtype=_flux_dtype),
                dtype=_flux_dtype
            )
            _pipe = FluxFillPipeline.from_pretrained(
                _local_dir,
                transformer=_tr,
                text_encoder=None,
                text_encoder_2=None,
                tokenizer=None,
                tokenizer_2=None,
                dtype=_flux_dtype,
                local_files_only=True
            )
            if torch.cuda.is_available():
                _pipe.to(_kadr_device)
            if hasattr(_pipe, 'enable_vae_slicing'):
                _pipe.enable_vae_slicing()
            if hasattr(_pipe, 'enable_vae_tiling'):
                _pipe.enable_vae_tiling()
            try:
                from diffusers.hooks import apply_first_block_cache, FirstBlockCacheConfig
                apply_first_block_cache(_pipe.transformer, FirstBlockCacheConfig(threshold=0.08))
            except Exception as _fbc_err:
                print(f'KADR_INFO:FBCache skipped: {_fbc_err}', flush=True)
            _kadr_pipes['flux_fill'] = _pipe

        _pipe = _kadr_pipes['flux_fill']
        _kadr_in_steps[0] = True
        _step_t = [time.monotonic()]
        print(f'KADR_STEP:0/{_steps}:0.00', flush=True)

        def _on_step(pipe, step_idx, timestep, callback_kwargs):
            _now = time.monotonic()
            _dt = _now - _step_t[0]
            _step_t[0] = _now
            print(f'KADR_STEP:{step_idx + 1}/{_steps}:{_dt:.2f}', flush=True)
            return callback_kwargs

        _pe_cpu, _ppe_cpu = _kadr_flux_prompt_cache[_prompt]
        _in_np = np.array(_img).copy()
        _mask_np = np.array(_mask)
        _unmasked = _in_np[_mask_np <= 127]
        if len(_unmasked) > 0:
            _fill_rgb = np.median(_unmasked.reshape(-1, 3), axis=0).astype(np.uint8)
        else:
            _fill_rgb = np.array([128, 128, 128], dtype=np.uint8)
        _in_np[_mask_np > 127] = _fill_rgb
        _flux_img = Image.fromarray(_in_np)
        _flux_gs = 25.0 if _kadr_cfg.get('has_custom_prompt') else 18.0
        if hasattr(_pipe.transformer, '_reset_stateful_cache'):
            _pipe.transformer._reset_stateful_cache()
        _cache_ctx = _pipe.transformer.cache_context('cond') if hasattr(_pipe.transformer, 'cache_context') else contextlib.nullcontext()
        with _cache_ctx:
            _out = _pipe(
                prompt=None,
                prompt_embeds=_pe_cpu.to(_kadr_device, dtype=_flux_dtype),
                pooled_prompt_embeds=_ppe_cpu.to(_kadr_device, dtype=_flux_dtype),
                image=_flux_img,
                mask_image=_mask,
                height=_h,
                width=_w,
                num_inference_steps=_steps,
                guidance_scale=_flux_gs,
                generator=_gen,
                callback_on_step_end=_on_step
            ).images[0]
        if float(np.asarray(_out).std()) < 0.5:
            raise RuntimeError('FP16 overflow (чорний кадр) — перемкніться на RealVisXL або зменшіть роздільність')
    else:
        if _kadr_model not in _kadr_pipes:
            for _k in list(_kadr_pipes.keys()):
                del _kadr_pipes[_k]
            gc.collect()
            if torch.cuda.is_available():
                torch.cuda.empty_cache()
            from diffusers import AutoencoderKL, DPMSolverMultistepScheduler, StableDiffusionXLControlNetUnionInpaintPipeline
            from diffusers.models.controlnets.controlnet_union import ControlNetUnionModel
            _set_stage('Завантаження ControlNet ProMax (1/3)…', 'brad-twinkl/controlnet-union-sdxl-1.0-promax', 2500)
            _cnet_dir = snapshot_download('brad-twinkl/controlnet-union-sdxl-1.0-promax')
            _cnet = ControlNetUnionModel.from_pretrained(
                _cnet_dir,
                dtype=torch.float16,
                local_files_only=True
            )
            _set_stage('Завантаження SDXL VAE (2/3)…', 'madebyollin/sdxl-vae-fp16-fix', 340)
            _vae_dir = snapshot_download('madebyollin/sdxl-vae-fp16-fix')
            _vae = AutoencoderKL.from_pretrained(
                _vae_dir,
                dtype=torch.float16,
                local_files_only=True
            )
            _set_stage('Завантаження RealVisXL V5.0 (3/3)…', 'SG161222/RealVisXL_V5.0', 6900)
            _pipe = StableDiffusionXLControlNetUnionInpaintPipeline.from_pretrained(
                'SG161222/RealVisXL_V5.0',
                controlnet=_cnet,
                vae=_vae,
                dtype=torch.float16,
                variant='fp16'
            )
            _set_stage('Підготовка пайплайна на GPU…')
            _pipe.scheduler = DPMSolverMultistepScheduler.from_config(
                _pipe.scheduler.config,
                use_karras_sigmas=True,
                algorithm_type='dpmsolver++'
            )
            if torch.cuda.is_available():
                _pipe.enable_model_cpu_offload()
            if hasattr(_pipe, 'enable_vae_slicing'):
                _pipe.enable_vae_slicing()
            _kadr_pipes[_kadr_model] = _pipe

        _pipe = _kadr_pipes[_kadr_model]
        _kadr_in_steps[0] = True
        _step_t = [time.monotonic()]
        print(f'KADR_STEP:0/{_steps}:0.00', flush=True)

        def _on_step(pipe, step_idx, timestep, callback_kwargs):
            _now = time.monotonic()
            _dt = _now - _step_t[0]
            _step_t[0] = _now
            print(f'KADR_STEP:{step_idx + 1}/{_steps}:{_dt:.2f}', flush=True)
            return callback_kwargs

        _cnet_np = np.array(_img)
        _mask_np = np.array(_mask)
        _cnet_np[_mask_np > 127] = 0
        _cnet_img = Image.fromarray(_cnet_np)
        _neg_base = _kadr_cfg.get('negative_prompt', '').strip()
        _neg_extra = 'collage, split screen, grid, multiple panels, photo strip, duplicate person, repeated face, extra object, hat on head, floating object, artifacts'
        _neg = f'{_neg_base}, {_neg_extra}' if _neg_base else _neg_extra
        _out = _pipe(
            prompt=_prompt,
            negative_prompt=_neg,
            image=_img,
            mask_image=_mask,
            control_image=[_cnet_img],
            control_mode=[7],
            controlnet_conditioning_scale=float(_kadr_cfg.get('control_scale', 0.85)),
            height=_h,
            width=_w,
            num_inference_steps=_steps,
            guidance_scale=float(_kadr_cfg.get('cfg_scale', 5.0)),
            strength=1.0,
            generator=_gen,
            callback_on_step_end=_on_step
        ).images[0]

    _set_stage('Збереження PNG на Colab…')
    _out.save('/content/kadr_out.png', format='PNG')
    print('KADR_DONE:' + _kadr_gpu, flush=True)
finally:
    _kadr_hb_stop.set()
    for _tmp_name in ('_out', '_img', '_mask', '_flux_img', '_cnet_img'):
        globals().pop(_tmp_name, None)
    try:
        del _out, _img, _mask
    except Exception:
        pass
    gc.collect()
    try:
        if torch.cuda.is_available():
            torch.cuda.empty_cache()
    except Exception:
        pass
""".trimIndent()
        }
    }
}
