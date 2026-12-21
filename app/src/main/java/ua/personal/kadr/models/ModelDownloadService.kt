package ua.personal.kadr.models

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import ua.personal.kadr.R
import ua.personal.kadr.ui.ModelsActivity
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

data class DownloadState(
    val activePresetId: String? = null,
    val activeFileId: String? = null,
    val activeFileName: String = "",
    val phase: String = "", // "downloading" | "verifying" | "done" | "error" | "paused"
    val fileDownloaded: Long = 0L,
    val fileTotal: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val message: String? = null,
    val version: Long = 0L
)

object DownloadBus {
    private val _state = MutableStateFlow(DownloadState())
    val state: StateFlow<DownloadState> = _state.asStateFlow()

    fun update(transform: (DownloadState) -> DownloadState) {
        _state.value = transform(_state.value)
    }

    fun bumpVersion() {
        _state.value = _state.value.copy(version = _state.value.version + 1L)
    }
}

class ModelDownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE -> {
                activeJob?.cancel()
                activeJob = null
                DownloadBus.update {
                    it.copy(
                        activePresetId = null,
                        activeFileId = null,
                        phase = "paused",
                        speedBytesPerSec = 0L,
                        message = "Призупинено. Прогрес збережено.",
                        version = it.version + 1L
                    )
                }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_DOWNLOAD_PRESET -> {
                val presetId = intent.getStringExtra(EXTRA_PRESET_ID) ?: return START_NOT_STICKY
                val preset = ModelCatalog.presetById(presetId)
                val notif = buildNotification("Підготовка ${preset.shortTitle}…", 0, 100)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                } else {
                    startForeground(NOTIF_ID, notif)
                }
                activeJob?.cancel()
                activeJob = scope.launch {
                    downloadPreset(preset)
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun downloadPreset(preset: ModelPreset) {
        val storage = ModelStorage(this)
        val missing = storage.missingFiles(preset)
        if (missing.isEmpty()) {
            DownloadBus.update {
                it.copy(
                    activePresetId = null,
                    activeFileId = null,
                    phase = "done",
                    message = "${preset.shortTitle} уже готовий",
                    version = it.version + 1L
                )
            }
            return
        }

        val neededBytes = missing.sumOf { (it.sizeBytes - storage.downloadedBytes(it)).coerceAtLeast(0L) }
        val avail = storage.availableDiskBytes()
        if (avail in 1 until (neededBytes + 300L * 1024L * 1024L)) {
            DownloadBus.update {
                it.copy(
                    activePresetId = null,
                    activeFileId = null,
                    phase = "error",
                    message = "Бракує місця: потрібно ${ModelStorage.formatBytes(neededBytes)}, вільно ${ModelStorage.formatBytes(avail)}",
                    version = it.version + 1L
                )
            }
            return
        }

        for (spec in missing) {
            if (!scope.isActive) return
            val ok = downloadFileWithResume(preset.id, spec, storage)
            if (!ok) return
        }

        DownloadBus.update {
            it.copy(
                activePresetId = null,
                activeFileId = null,
                activeFileName = "",
                phase = "done",
                speedBytesPerSec = 0L,
                message = "${preset.shortTitle} готовий до роботи",
                version = it.version + 1L
            )
        }
    }

    private fun downloadFileWithResume(
        presetId: String,
        spec: ModelFileSpec,
        storage: ModelStorage
    ): Boolean {
        val partFile = storage.partFileFor(spec)
        val finalFile = storage.fileFor(spec)
        var existing = if (partFile.exists()) partFile.length() else 0L
        if (existing > spec.sizeBytes) {
            partFile.delete()
            existing = 0L
        }

        DownloadBus.update {
            it.copy(
                activePresetId = presetId,
                activeFileId = spec.id,
                activeFileName = spec.fileName,
                phase = "downloading",
                fileDownloaded = existing,
                fileTotal = spec.sizeBytes,
                speedBytesPerSec = 0L,
                message = null
            )
        }

        if (existing < spec.sizeBytes) {
            var conn: HttpURLConnection? = null
            try {
                conn = openFollowRedirects(spec.url, existing)
                val code = conn.responseCode
                if (code == HttpURLConnection.HTTP_OK && existing > 0L) {
                    // Server ignored Range header; restart cleanly
                    partFile.delete()
                    existing = 0L
                } else if (code != HttpURLConnection.HTTP_PARTIAL && code != HttpURLConnection.HTTP_OK) {
                    fail("HTTP $code для ${spec.fileName}")
                    return false
                }

                val append = (code == HttpURLConnection.HTTP_PARTIAL && existing > 0L)
                var downloaded = existing
                var lastTickMs = System.currentTimeMillis()
                var bytesSinceTick = 0L

                conn.inputStream.use { input ->
                    FileOutputStream(partFile, append).use { output ->
                        val buf = ByteArray(128 * 1024)
                        while (true) {
                            if (activeJob?.isCancelled == true) return false
                            val read = input.read(buf)
                            if (read <= 0) break
                            output.write(buf, 0, read)
                            downloaded += read
                            bytesSinceTick += read

                            val now = System.currentTimeMillis()
                            if (now - lastTickMs >= 450L) {
                                val dtSec = (now - lastTickMs).coerceAtLeast(1L) / 1000.0
                                val speed = (bytesSinceTick / dtSec).toLong()
                                lastTickMs = now
                                bytesSinceTick = 0L
                                val pct = ((downloaded * 100L) / spec.sizeBytes.coerceAtLeast(1L)).toInt()
                                updateNotification(
                                    "${spec.role.labelUa}: $pct% · ${ModelStorage.formatBytes(speed)}/с",
                                    pct, 100
                                )
                                DownloadBus.update {
                                    it.copy(
                                        fileDownloaded = downloaded,
                                        fileTotal = spec.sizeBytes,
                                        speedBytesPerSec = speed
                                    )
                                }
                            }
                        }
                        output.fd.sync()
                    }
                }
            } catch (t: Throwable) {
                if (activeJob?.isCancelled == true) return false
                fail("Помилка завантаження ${spec.fileName}: ${t.message}")
                return false
            } finally {
                conn?.disconnect()
            }
        }

        // Verify SHA-256 integrity
        DownloadBus.update {
            it.copy(
                phase = "verifying",
                fileDownloaded = spec.sizeBytes,
                fileTotal = spec.sizeBytes,
                speedBytesPerSec = 0L,
                message = "Перевірка SHA-256…"
            )
        }
        updateNotification("Перевірка ${spec.fileName}…", 0, 0)

        val actualSha = try {
            ModelStorage.computeSha256(partFile)
        } catch (t: Throwable) {
            fail("Не вдалося перевірити ${spec.fileName}: ${t.message}")
            return false
        }
        if (spec.sha256.isNotBlank() && !actualSha.equals(spec.sha256, ignoreCase = true)) {
            partFile.delete()
            fail("SHA-256 не збігся для ${spec.fileName} — файл видалено, спробуй ще раз")
            return false
        }

        if (finalFile.exists()) finalFile.delete()
        if (!partFile.renameTo(finalFile)) {
            fail("Не вдалося зберегти ${spec.fileName}")
            return false
        }
        DownloadBus.bumpVersion()
        return true
    }

    private fun openFollowRedirects(urlStr: String, rangeStart: Long): HttpURLConnection {
        var current = urlStr
        repeat(8) {
            val c = (URL(current).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 20_000
                readTimeout = 60_000
                setRequestProperty("User-Agent", "Kadr-Android/1.0")
                if (rangeStart > 0L) {
                    setRequestProperty("Range", "bytes=$rangeStart-")
                }
            }
            c.connect()
            val code = c.responseCode
            if (code in 301..308) {
                val loc = c.getHeaderField("Location")
                c.disconnect()
                if (loc.isNullOrBlank()) throw IllegalStateException("Redirect without Location")
                current = if (loc.startsWith("http")) loc else URL(URL(current), loc).toString()
            } else {
                return c
            }
        }
        throw IllegalStateException("Too many redirects")
    }

    private fun fail(msg: String) {
        DownloadBus.update {
            it.copy(
                activePresetId = null,
                activeFileId = null,
                phase = "error",
                speedBytesPerSec = 0L,
                message = msg,
                version = it.version + 1L
            )
        }
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_dl),
            NotificationManager.IMPORTANCE_LOW
        ).apply { setShowBadge(false) }
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(text: String, progress: Int, max: Int): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, ModelsActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val pause = PendingIntent.getService(
            this, 1, Intent(this, ModelDownloadService::class.java).apply { action = ACTION_PAUSE },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val b = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle("Кадр · Завантаження моделі")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, "Пауза", pause)
        if (max > 0) b.setProgress(max, progress.coerceIn(0, max), false)
        else b.setProgress(0, 0, true)
        return b.build()
    }

    private fun updateNotification(text: String, progress: Int, max: Int) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(text, progress, max))
    }

    override fun onDestroy() {
        activeJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "kadr_dl"
        private const val NOTIF_ID = 4102
        const val ACTION_DOWNLOAD_PRESET = "ua.personal.kadr.action.DL_PRESET"
        const val ACTION_PAUSE = "ua.personal.kadr.action.DL_PAUSE"
        const val EXTRA_PRESET_ID = "preset_id"

        fun startPreset(context: Context, presetId: String) {
            val intent = Intent(context, ModelDownloadService::class.java).apply {
                action = ACTION_DOWNLOAD_PRESET
                putExtra(EXTRA_PRESET_ID, presetId)
            }
            context.startForegroundService(intent)
        }

        fun pause(context: Context) {
            val intent = Intent(context, ModelDownloadService::class.java).apply {
                action = ACTION_PAUSE
            }
            context.startService(intent)
        }
    }
}
