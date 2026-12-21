package ua.personal.kadr.engine

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import ua.personal.kadr.R
import java.util.concurrent.TimeUnit
import kotlin.math.ceil

object ColabIdleManager {

    private const val ACTION_AUTO_STOP = "ua.personal.kadr.action.COLAB_AUTO_STOP"
    private const val REQ_CODE = 4201

    private fun buildPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, ColabIdleStopReceiver::class.java).apply {
            action = ACTION_AUTO_STOP
        }
        return PendingIntent.getBroadcast(
            context,
            REQ_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun scheduleAutoSleep(context: Context, minutes: Int) {
        if (minutes <= 0) {
            cancelAutoSleep(context)
            return
        }
        val appCtx = context.applicationContext
        val triggerAt = System.currentTimeMillis() + minutes * 60_000L
        ColabSessionStore(appCtx).setSleepAtMs(triggerAt)
        val am = appCtx.getSystemService(AlarmManager::class.java) ?: return
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, buildPendingIntent(appCtx))
    }

    fun cancelAutoSleep(context: Context) {
        val appCtx = context.applicationContext
        val am = appCtx.getSystemService(AlarmManager::class.java)
        am?.cancel(buildPendingIntent(appCtx))
        ColabSessionStore(appCtx).setSleepAtMs(0L)
    }

    fun remainingSleepMinutes(context: Context): Int? {
        val sleepAt = ColabSessionStore(context.applicationContext).getSleepAtMs()
        val diff = sleepAt - System.currentTimeMillis()
        if (sleepAt <= 0L || diff <= 0L) return null
        return ceil(diff / 60_000.0).toInt().coerceAtLeast(1)
    }
}

class ColabIdleStopReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val pending = goAsync()
        val appCtx = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (GenerationBus.state.value.isRunning) {
                    return@launch
                }
                val auth = ColabAuthManager(appCtx)
                val store = ColabSessionStore(appCtx)
                if (!auth.isSignedIn()) {
                    store.clear()
                    return@launch
                }

                val http = OkHttpClient.Builder()
                    .connectTimeout(15, TimeUnit.SECONDS)
                    .readTimeout(30, TimeUnit.SECONDS)
                    .build()

                val stoppedCount = runCatching {
                    val token = auth.getValidAccessToken(http)
                    val api = ColabApiClient(http)
                    val endpoints = linkedSetOf<String>()
                    store.load()?.endpoint?.let { endpoints.add(it) }
                    api.listAssignments(token).forEach { endpoints.add(it.endpoint) }
                    endpoints.forEach { ep -> api.unassign(token, ep) }
                    store.clear()
                    endpoints.size
                }.getOrDefault(0)

                if (stoppedCount > 0) {
                    postStoppedNotification(appCtx)
                }
            } finally {
                pending.finish()
            }
        }
    }

    private fun postStoppedNotification(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val ch = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.notification_channel_gen),
            NotificationManager.IMPORTANCE_LOW
        ).apply { setShowBadge(false) }
        nm.createNotificationChannel(ch)

        val notif = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_expand)
            .setContentTitle("Кадр · Colab GPU зупинено")
            .setContentText("Авто-сон: безкоштовну квоту T4 збережено")
            .setOngoing(false)
            .setAutoCancel(true)
            .build()
        nm.notify(NOTIF_ID, notif)
    }

    companion object {
        private const val CHANNEL_ID = "kadr_gen"
        private const val NOTIF_ID = 4103
    }
}
