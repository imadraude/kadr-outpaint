package ua.personal.kadr.engine

import android.content.Context
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.UUID

data class ColabRuntimeInfo(
    val endpoint: String,
    val proxyUrl: String,
    val proxyToken: String,
    val tokenExpiresAtMs: Long,
    val accelerator: String
)

data class ColabSessionState(
    val endpoint: String,
    val proxyUrl: String,
    val proxyToken: String,
    val tokenExpiresAtMs: Long,
    val accelerator: String,
    val kernelId: String,
    val sessionId: String
)

class ColabSessionStore(context: Context) {

    private val prefs = context.getSharedPreferences("kadr_colab_session", Context.MODE_PRIVATE)

    fun load(): ColabSessionState? {
        // Старі версії зберігали також сесії інших ноутбуків.
        if (!prefs.getBoolean("created_by_kadr", false)) return null
        return readSession()
    }

    fun previousSession(): ColabSessionState? {
        if (prefs.contains("created_by_kadr")) return null
        return readSession()?.takeIf { it.kernelId.isNotBlank() && it.sessionId.isNotBlank() }
    }

    private fun readSession(): ColabSessionState? {
        val endpoint = prefs.getString("endpoint", null)?.takeIf { it.isNotBlank() } ?: return null
        val proxyUrl = prefs.getString("proxy_url", null)?.takeIf { it.isNotBlank() } ?: return null
        val proxyToken = prefs.getString("proxy_token", null)?.takeIf { it.isNotBlank() } ?: return null
        return ColabSessionState(
            endpoint = endpoint,
            proxyUrl = proxyUrl,
            proxyToken = proxyToken,
            tokenExpiresAtMs = prefs.getLong("token_expires_at_ms", 0L),
            accelerator = prefs.getString("accelerator", "T4") ?: "T4",
            kernelId = prefs.getString("kernel_id", "") ?: "",
            sessionId = prefs.getString("session_id", "") ?: ""
        )
    }

    fun save(state: ColabSessionState) {
        prefs.edit()
            .putBoolean("created_by_kadr", true)
            .putString("endpoint", state.endpoint)
            .putString("proxy_url", state.proxyUrl)
            .putString("proxy_token", state.proxyToken)
            .putLong("token_expires_at_ms", state.tokenExpiresAtMs)
            .putString("accelerator", state.accelerator)
            .putString("kernel_id", state.kernelId)
            .putString("session_id", state.sessionId)
            .apply()
    }

    fun setSleepAtMs(ts: Long) {
        prefs.edit().putLong("sleep_at_ms", ts).apply()
    }

    fun getSleepAtMs(): Long = prefs.getLong("sleep_at_ms", 0L)

    fun clear() {
        prefs.edit().clear().apply()
    }
}

class ColabApiClient(private val http: OkHttpClient) {

    fun listAssignments(accessToken: String): List<ColabRuntimeInfo> {
        val req = Request.Builder()
            .url("$COLAB_DOMAIN/tun/m/assignments?authuser=0")
            .header("Authorization", "Bearer $accessToken")
            .header("Accept", "application/json")
            .header("X-Colab-Client-Agent", CLIENT_AGENT)
            .get()
            .build()

        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throwHttpError("listAssignments", resp.code, raw)
            }
            val clean = stripXssiPrefix(raw)
            if (clean.isBlank()) return emptyList()
            val arr = JSONObject(clean).optJSONArray("assignments") ?: return emptyList()
            val out = ArrayList<ColabRuntimeInfo>(arr.length())
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                parseRuntimeInfo(item)?.let { out.add(it) }
            }
            return out
        }
    }

    fun assignT4Gpu(accessToken: String): ColabRuntimeInfo {
        val nbh = uuidToWebSafeBase64(UUID.randomUUID())
        val assignUrl = "$COLAB_DOMAIN/tun/m/assign?" +
            "nbh=${URLEncoder.encode(nbh, StandardCharsets.UTF_8.name())}" +
            "&variant=GPU&accelerator=T4&authuser=0"

        var getJson = getAssignmentJson(accessToken, assignUrl)
        parseRuntimeInfo(getJson)?.let { return it }

        var xsrfToken = getJson.optString("token", "")
        require(xsrfToken.isNotBlank()) { "Colab не повернув XSRF-токен для запуску T4 GPU" }

        val maxRetries = 3
        var backoffMs = 5_000L
        var lastError: Throwable? = null

        for (attempt in 0..maxRetries) {
            try {
                val postReq = Request.Builder()
                    .url(assignUrl)
                    .header("Authorization", "Bearer $accessToken")
                    .header("Accept", "application/json")
                    .header("X-Colab-Client-Agent", CLIENT_AGENT)
                    .header("X-Goog-Colab-Token", xsrfToken)
                    .post(EMPTY_JSON_BODY)
                    .build()

                http.newCall(postReq).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (resp.code == 412) {
                        error("Забагато активних сесій Colab або тимчасово вичерпано безкоштовну квоту T4. Зупиніть стару сесію та спробуйте знову.")
                    }
                    if (resp.code in listOf(502, 503, 504)) {
                        throw RetryableColabException("Colab HTTP ${resp.code}: ${raw.take(180)}")
                    }
                    if (!resp.isSuccessful) {
                        throwHttpError("assignT4Gpu", resp.code, raw)
                    }
                    val clean = stripXssiPrefix(raw)
                    val json = JSONObject(clean)
                    parseRuntimeInfo(json)?.let { return it }
                    val outcome = json.optString("outcome", "")
                    val hint = if (outcome.isNotBlank()) " (outcome=$outcome)" else ""
                    error("Colab не виділив T4 GPU$hint. Можливо, безкоштовна квота вичерпана або немає вільних T4.")
                }
            } catch (e: Exception) {
                val retryable = e is RetryableColabException || e is SocketTimeoutException
                if (!retryable || attempt >= maxRetries) {
                    throw e
                }
                lastError = e
                Thread.sleep(backoffMs)
                backoffMs *= 2
                // Reconcile uncertain POST before submitting again
                getJson = getAssignmentJson(accessToken, assignUrl)
                parseRuntimeInfo(getJson)?.let { return it }
                val refreshedXsrf = getJson.optString("token", "")
                if (refreshedXsrf.isNotBlank()) xsrfToken = refreshedXsrf
            }
        }
        throw lastError ?: IllegalStateException("Не вдалося отримати T4 GPU від Colab")
    }

    fun stopOwned(accessToken: String, store: ColabSessionStore): Boolean {
        val owned = store.load() ?: return false
        if (GenerationBus.state.value.isRunning) return false
        unassign(accessToken, owned.endpoint)
        if (store.load()?.sessionId == owned.sessionId) store.clear()
        return true
    }

    private fun unassign(accessToken: String, endpoint: String) {
        val url = "$COLAB_DOMAIN/tun/m/unassign/${URLEncoder.encode(endpoint, StandardCharsets.UTF_8.name())}?authuser=0"
        val getReq = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $accessToken")
            .header("Accept", "application/json")
            .header("X-Colab-Client-Agent", CLIENT_AGENT)
            .get()
            .build()

        val xsrfToken = http.newCall(getReq).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (resp.code == 404) return
            if (!resp.isSuccessful) {
                throwHttpError("unassign GET", resp.code, raw)
            }
            val clean = stripXssiPrefix(raw)
            if (clean.isBlank()) "" else JSONObject(clean).optString("token", "")
        }

        val postBuilder = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $accessToken")
            .header("Accept", "application/json")
            .header("X-Colab-Client-Agent", CLIENT_AGENT)
            .post(EMPTY_JSON_BODY)
        if (xsrfToken.isNotBlank()) {
            postBuilder.header("X-Goog-Colab-Token", xsrfToken)
        }

        http.newCall(postBuilder.build()).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (resp.code !in 200..299 && resp.code != 404) {
                throwHttpError("unassign POST", resp.code, raw)
            }
        }
    }

    fun restorePrevious(accessToken: String, store: ColabSessionStore, previous: ColabSessionState) {
        check(store.previousSession() == previous) { "Сесія вже змінилася" }
        val current = listAssignments(accessToken).firstOrNull { it.endpoint == previous.endpoint }
        if (current == null) {
            store.clear()
            return
        }
        check(!GenerationBus.state.value.isRunning) { "Генерація вже триває" }
        // Попереднє ядро тримає старі бібліотеки й ваги у VRAM.
        val kernelId = ColabKernelExecutor(http).restartPreviousIfIdle(
            current.proxyUrl, current.proxyToken, previous.kernelId
        )
        check(store.previousSession() == previous) { "Сесія вже змінилася" }
        store.save(previous.copy(
            kernelId = kernelId,
            proxyUrl = current.proxyUrl,
            proxyToken = current.proxyToken,
            tokenExpiresAtMs = current.tokenExpiresAtMs,
            accelerator = current.accelerator
        ))
    }

    fun ensureT4Runtime(
        accessToken: String,
        store: ColabSessionStore,
        onStatus: (String) -> Unit
    ): ColabSessionState {
        onStatus("Перевірка активних GPU…")
        val saved = store.load()
        val assignments = listAssignments(accessToken)

        if (saved != null) {
            val match = assignments.firstOrNull { it.endpoint == saved.endpoint }
            if (match != null) {
                val refreshed = saved.copy(
                    proxyUrl = match.proxyUrl,
                    proxyToken = match.proxyToken,
                    tokenExpiresAtMs = match.tokenExpiresAtMs,
                    accelerator = match.accelerator.ifBlank { saved.accelerator }
                )
                store.save(refreshed)
                onStatus("Підхоплено активну ${refreshed.accelerator}")
                return refreshed
            }
        }

        onStatus("Запуск нової T4 GPU у Colab…")
        val created = assignT4Gpu(accessToken)
        check(assignments.none { it.endpoint == created.endpoint }) {
            "Colab повернув наявну сесію іншого ноутбука. Потрібна окрема GPU для «Кадра»."
        }
        val state = ColabSessionState(
            endpoint = created.endpoint,
            proxyUrl = created.proxyUrl,
            proxyToken = created.proxyToken,
            tokenExpiresAtMs = created.tokenExpiresAtMs,
            accelerator = created.accelerator.ifBlank { "T4" },
            kernelId = "",
            sessionId = UUID.randomUUID().toString()
        )
        store.save(state)
        return state
    }

    private fun getAssignmentJson(accessToken: String, url: String): JSONObject {
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $accessToken")
            .header("Accept", "application/json")
            .header("X-Colab-Client-Agent", CLIENT_AGENT)
            .get()
            .build()

        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throwHttpError("getAssignment", resp.code, raw)
            }
            val clean = stripXssiPrefix(raw)
            return JSONObject(clean)
        }
    }

    private fun parseRuntimeInfo(json: JSONObject): ColabRuntimeInfo? {
        val proxy = json.optJSONObject("runtimeProxyInfo") ?: return null
        val endpoint = json.optString("endpoint", "")
        val url = proxy.optString("url", "").trimEnd('/')
        val token = proxy.optString("token", "")
        if (endpoint.isBlank() || url.isBlank() || token.isBlank()) return null
        val expiresSec = proxy.optLong("tokenExpiresInSeconds", 3600L)
        val accel = json.optString("accelerator", "T4").ifBlank { "T4" }
        return ColabRuntimeInfo(
            endpoint = endpoint,
            proxyUrl = url,
            proxyToken = token,
            tokenExpiresAtMs = System.currentTimeMillis() + expiresSec * 1000L,
            accelerator = accel
        )
    }

    private fun throwHttpError(op: String, code: Int, body: String): Nothing {
        if (code == 401 || code == 403) {
            error("Доступ до Colab заборонено (HTTP $code). Спробуйте увійти в Google повторно.")
        }
        error("Colab $op HTTP $code: ${stripXssiPrefix(body).take(220)}")
    }

    private class RetryableColabException(message: String) : RuntimeException(message)

    companion object {
        const val COLAB_DOMAIN = "https://colab.research.google.com"
        const val CLIENT_AGENT = "colab-cli"
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private val EMPTY_JSON_BODY = "{}".toRequestBody(JSON_MEDIA)

        fun stripXssiPrefix(body: String): String = when {
            body.startsWith(")]}'\r\n") -> body.substring(6)
            body.startsWith(")]}'\n") -> body.substring(5)
            else -> body
        }

        fun uuidToWebSafeBase64(uuid: UUID): String {
            val s = uuid.toString().replace('-', '_')
            val padCount = (44 - s.length).coerceAtLeast(0)
            return s + ".".repeat(padCount)
        }
    }
}
