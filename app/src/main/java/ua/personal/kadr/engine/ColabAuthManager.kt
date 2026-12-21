package ua.personal.kadr.engine

import android.content.Context
import okhttp3.FormBody
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

data class ColabAuthResult(
    val accessToken: String,
    val refreshToken: String,
    val expiresAtMs: Long,
    val email: String?
)

class ColabAuthManager(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Volatile
    private var activeServerSocket: ServerSocket? = null

    fun isSignedIn(): Boolean = !prefs.getString(KEY_REFRESH_TOKEN, null).isNullOrBlank()

    fun signedInEmail(): String? = prefs.getString(KEY_EMAIL, null)?.takeIf { it.isNotBlank() }

    fun signOut() {
        prefs.edit().clear().apply()
    }

    fun cancelPendingSignIn() {
        try {
            activeServerSocket?.close()
        } catch (_: Exception) {
        }
        activeServerSocket = null
    }

    fun startLoopbackSignIn(
        http: OkHttpClient,
        onAuthUrlReady: (String) -> Unit
    ): ColabAuthResult {
        cancelPendingSignIn()
        val (codeVerifier, codeChallenge) = generatePkcePair()
        val state = randomUrlSafeString(24)

        val serverSocket = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).apply {
            soTimeout = 180_000
        }
        activeServerSocket = serverSocket
        val port = serverSocket.localPort
        val redirectUri = "http://localhost:$port"
        val authUrl = buildLoopbackAuthUrl(port, state, codeChallenge)
        onAuthUrlReady(authUrl)

        var code: String? = null
        var authError: String? = null

        try {
            while (code == null && authError == null) {
                val socket = serverSocket.accept()
                socket.soTimeout = 10_000
                socket.use { s ->
                    val reader = BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8))
                    val requestLine = reader.readLine() ?: return@use
                    // Drain headers
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }

                    val target = requestLine.split(" ").getOrNull(1).orEmpty()
                    if (target.startsWith("/favicon.ico")) {
                        val resp = "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        s.getOutputStream().write(resp.toByteArray(StandardCharsets.UTF_8))
                        s.getOutputStream().flush()
                        return@use
                    }

                    val query = target.substringAfter('?', "")
                    val params = parseQueryParams(query)
                    val gotState = params["state"]
                    val gotError = params["error"]
                    val gotCode = params["code"]

                    val bodyHtml = when {
                        gotError != null -> {
                            authError = params["error_description"] ?: gotError
                            renderResultPage("Не вдалося увійти", "Помилка Google OAuth: $authError. Можна закрити цю вкладку.")
                        }
                        gotCode != null && gotState == state -> {
                            code = gotCode
                            renderResultPage("Готово!", "Авторизацію виконано. Поверніться в застосунок «Кадр».")
                        }
                        gotCode != null -> {
                            authError = "Невідповідність параметра state — спробуйте ще раз"
                            renderResultPage("Помилка безпеки", "$authError. Можна закрити цю вкладку.")
                        }
                        else -> {
                            renderResultPage("Очікування…", "Немає коду авторизації. Спробуйте ще раз у «Кадрі».")
                        }
                    }

                    val bodyBytes = bodyHtml.toByteArray(StandardCharsets.UTF_8)
                    val headers = "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: text/html; charset=utf-8\r\n" +
                        "Content-Length: ${bodyBytes.size}\r\n" +
                        "Connection: close\r\n\r\n"
                    s.getOutputStream().write(headers.toByteArray(StandardCharsets.UTF_8))
                    s.getOutputStream().write(bodyBytes)
                    s.getOutputStream().flush()
                }
            }
        } catch (_: SocketTimeoutException) {
            error("Час очікування входу минув (3 хв)")
        } catch (e: SocketException) {
            error("Вхід скасовано")
        } finally {
            cancelPendingSignIn()
        }

        if (authError != null) {
            error("Помилка Google OAuth: $authError")
        }
        val finalCode = code ?: error("Google не повернув код авторизації")
        return exchangeAuthCode(http, finalCode, redirectUri, codeVerifier)
    }

    fun exchangeAuthCode(
        http: OkHttpClient,
        code: String,
        redirectUri: String,
        codeVerifier: String?
    ): ColabAuthResult {
        val form = FormBody.Builder()
            .add("client_id", CLIENT_ID)
            .add("client_secret", CLIENT_SECRET)
            .add("code", code.trim())
            .add("grant_type", "authorization_code")
            .add("redirect_uri", redirectUri)
        if (!codeVerifier.isNullOrBlank()) {
            form.add("code_verifier", codeVerifier)
        }

        val req = okhttp3.Request.Builder()
            .url(TOKEN_URI)
            .post(form.build())
            .build()

        http.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val errMsg = runCatching {
                    val j = JSONObject(body)
                    j.optString("error_description").ifBlank { j.optString("error", body) }
                }.getOrDefault(body)
                error("Google token HTTP ${resp.code}: ${errMsg.take(220)}")
            }
            val json = JSONObject(body)
            val accessToken = json.optString("access_token", "")
            require(accessToken.isNotBlank()) { "Google не повернув access_token" }
            val refreshToken = json.optString("refresh_token", "")
                .ifBlank { prefs.getString(KEY_REFRESH_TOKEN, "").orEmpty() }
            require(refreshToken.isNotBlank()) { "Google не повернув refresh_token — повторіть вхід із підтвердженням доступу" }
            val expiresIn = json.optLong("expires_in", 3600L)
            val expiresAtMs = System.currentTimeMillis() + expiresIn * 1000L
            val email = extractEmailFromIdToken(json.optString("id_token", ""))

            saveTokens(accessToken, refreshToken, expiresAtMs, email)
            return ColabAuthResult(
                accessToken = accessToken,
                refreshToken = refreshToken,
                expiresAtMs = expiresAtMs,
                email = email ?: signedInEmail()
            )
        }
    }

    @Synchronized
    fun getValidAccessToken(http: OkHttpClient): String {
        val cached = prefs.getString(KEY_ACCESS_TOKEN, null)
        val expiresAtMs = prefs.getLong(KEY_EXPIRES_AT_MS, 0L)
        if (!cached.isNullOrBlank() && System.currentTimeMillis() < expiresAtMs - 120_000L) {
            return cached
        }
        val refreshToken = prefs.getString(KEY_REFRESH_TOKEN, null)
            ?.takeIf { it.isNotBlank() }
            ?: error("Увійдіть у Google Colab у налаштуваннях")

        val form = FormBody.Builder()
            .add("client_id", CLIENT_ID)
            .add("client_secret", CLIENT_SECRET)
            .add("refresh_token", refreshToken)
            .add("grant_type", "refresh_token")
            .build()

        val req = okhttp3.Request.Builder()
            .url(TOKEN_URI)
            .post(form)
            .build()

        http.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val errCode = runCatching { JSONObject(body).optString("error", "") }.getOrDefault("")
                if (errCode == "invalid_grant") {
                    signOut()
                    error("Сесія Google застаріла — увійдіть у Colab повторно")
                }
                error("Не вдалося оновити токен Google (HTTP ${resp.code}): ${body.take(180)}")
            }
            val json = JSONObject(body)
            val accessToken = json.optString("access_token", "")
            require(accessToken.isNotBlank()) { "Порожній access_token при оновленні" }
            val expiresIn = json.optLong("expires_in", 3600L)
            val newExpiresAtMs = System.currentTimeMillis() + expiresIn * 1000L
            val newRefresh = json.optString("refresh_token", "").ifBlank { refreshToken }
            val newEmail = extractEmailFromIdToken(json.optString("id_token", ""))
            saveTokens(accessToken, newRefresh, newExpiresAtMs, newEmail)
            return accessToken
        }
    }

    private fun saveTokens(accessToken: String, refreshToken: String, expiresAtMs: Long, email: String?) {
        val edit = prefs.edit()
            .putString(KEY_ACCESS_TOKEN, accessToken)
            .putString(KEY_REFRESH_TOKEN, refreshToken)
            .putLong(KEY_EXPIRES_AT_MS, expiresAtMs)
        if (!email.isNullOrBlank()) {
            edit.putString(KEY_EMAIL, email)
        }
        edit.apply()
    }

    private fun parseQueryParams(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (pair in query.split('&')) {
            val idx = pair.indexOf('=')
            if (idx <= 0) continue
            val k = URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8.name())
            val v = URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8.name())
            result[k] = v
        }
        return result
    }

    private fun renderResultPage(title: String, message: String): String =
        """<!doctype html><html lang="uk"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>$title</title>
<style>body{background:#111;color:#f2f2f2;font-family:sans-serif;display:flex;align-items:center;justify-content:center;min-height:100vh;margin:0;padding:24px;text-align:center}
.card{background:#1c1c1e;border:1px solid #2c2c2e;border-radius:16px;padding:24px;max-width:360px}h2{margin:0 0 10px;font-size:20px}p{margin:0;color:#b8b8be;line-height:1.4}</style>
</head><body><div class="card"><h2>$title</h2><p>$message</p></div></body></html>"""

    companion object {
        const val CLIENT_ID = "764086051850-6qr4p6gpi6hn506pt8ejuq83di341hur.apps.googleusercontent.com"
        const val CLIENT_SECRET = "d-FL95Q19q7MQmFpd7hHD0Ty"
        const val AUTH_URI = "https://accounts.google.com/o/oauth2/auth"
        const val TOKEN_URI = "https://oauth2.googleapis.com/token"
        const val REMOTE_REDIRECT_URI = "https://sdk.cloud.google.com/applicationdefaultauthcode.html"
        const val SCOPES =
            "openid https://www.googleapis.com/auth/userinfo.email https://www.googleapis.com/auth/cloud-platform https://www.googleapis.com/auth/colaboratory"

        private const val PREFS_NAME = "kadr_colab_auth"
        private const val KEY_ACCESS_TOKEN = "access_token"
        private const val KEY_REFRESH_TOKEN = "refresh_token"
        private const val KEY_EXPIRES_AT_MS = "expires_at_ms"
        private const val KEY_EMAIL = "email"

        private val secureRandom = SecureRandom()
        private val EMAIL_REGEX = Regex("\"email\"\\s*:\\s*\"([^\"]+)\"")

        private fun randomUrlSafeString(byteCount: Int): String {
            val bytes = ByteArray(byteCount)
            secureRandom.nextBytes(bytes)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }

        fun generatePkcePair(): Pair<String, String> {
            val verifier = randomUrlSafeString(64)
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(verifier.toByteArray(StandardCharsets.US_ASCII))
            val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
            return verifier to challenge
        }

        fun buildLoopbackAuthUrl(port: Int, state: String, codeChallenge: String): String {
            val enc = { s: String -> URLEncoder.encode(s, StandardCharsets.UTF_8.name()) }
            return "$AUTH_URI?" +
                "client_id=${enc(CLIENT_ID)}" +
                "&redirect_uri=${enc("http://localhost:$port")}" +
                "&response_type=code" +
                "&scope=${enc(SCOPES)}" +
                "&access_type=offline" +
                "&prompt=consent" +
                "&state=${enc(state)}" +
                "&code_challenge=${enc(codeChallenge)}" +
                "&code_challenge_method=S256"
        }

        fun buildManualCodeAuthUrl(codeChallenge: String): String {
            val enc = { s: String -> URLEncoder.encode(s, StandardCharsets.UTF_8.name()) }
            return "$AUTH_URI?" +
                "client_id=${enc(CLIENT_ID)}" +
                "&redirect_uri=${enc(REMOTE_REDIRECT_URI)}" +
                "&response_type=code" +
                "&scope=${enc(SCOPES)}" +
                "&access_type=offline" +
                "&prompt=consent" +
                "&token_usage=remote" +
                "&code_challenge=${enc(codeChallenge)}" +
                "&code_challenge_method=S256"
        }

        fun extractEmailFromIdToken(idToken: String?): String? {
            if (idToken.isNullOrBlank()) return null
            val parts = idToken.split('.')
            if (parts.size < 2) return null
            return runCatching {
                val payloadBytes = Base64.getUrlDecoder().decode(parts[1])
                val payload = String(payloadBytes, StandardCharsets.UTF_8)
                EMAIL_REGEX.find(payload)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
            }.getOrNull()
        }
    }
}
