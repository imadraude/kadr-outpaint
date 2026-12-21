package ua.personal.kadr.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.core.app.NotificationCompat
import ua.personal.kadr.R
import ua.personal.kadr.ui.MainActivity

internal object GenerationNotifications {
    const val PROGRESS_ID = 4101
    const val RESULT_ID = 4102
    const val PROGRESS_CHANNEL = "kadr_gen"
    const val RESULT_CHANNEL = "kadr_results"

    fun register(context: Context) {
        val progress = NotificationChannel(
            PROGRESS_CHANNEL, context.getString(R.string.notification_channel_gen),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setShowBadge(false)
            setSound(null, null)
        }
        // Для старого каналу Android зберігає тихий режим і вибір користувача.
        val results = NotificationChannel(
            RESULT_CHANNEL, context.getString(R.string.notification_channel_results),
            NotificationManager.IMPORTANCE_DEFAULT
        )
        context.getSystemService(NotificationManager::class.java)
            .createNotificationChannels(listOf(progress, results))
    }

    fun settingsIntent(context: Context): Intent {
        register(context)
        val enabled = context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()
        return Intent(if (enabled) Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS else Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            .apply { if (enabled) putExtra(Settings.EXTRA_CHANNEL_ID, RESULT_CHANNEL) }
    }

    private fun openMain(context: Context): PendingIntent =
        PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    fun progress(context: Context, title: String, text: String, completed: Int, total: Int): Notification {
        val cancelIntent = PendingIntent.getService(
            context, 1, Intent(context, GenerationService::class.java).setAction(GenerationService.ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(context, PROGRESS_CHANNEL)
            .setSmallIcon(R.drawable.ic_expand)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openMain(context))
            .addAction(0, context.getString(R.string.cancel), cancelIntent)
            .setProgress(total.coerceAtLeast(0), completed.coerceIn(0, total.coerceAtLeast(0)), total <= 0)
            .build()
    }

    fun postResult(context: Context, seq: Long, state: GenerationUiState) {
        if (state.jobSeq != seq || state.isRunning || state.cancelled || state.cancelling) return
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return

        // Подробиці помилки можуть містити приватні дані. Вони доступні лише в застосунку.
        val (title, body) = when {
            state.error != null ->
                R.string.notification_failed to context.getString(R.string.notification_failed_body)
            state.saveError != null ->
                R.string.notification_unsaved to context.getString(R.string.notification_unsaved_body)
            state.savedUri != null ->
                R.string.notification_ready to context.getString(
                    R.string.notification_ready_body, state.elapsedSeconds, state.activeBackend
                )
            else -> return
        }
        val result = NotificationCompat.Builder(context, RESULT_CHANNEL)
            .setSmallIcon(R.drawable.ic_expand)
            .setContentTitle(context.getString(title))
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setContentIntent(openMain(context))
            .build()
        manager.notify(RESULT_ID, result)
    }
}
