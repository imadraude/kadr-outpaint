package ua.personal.kadr.engine

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.provider.Settings
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import ua.personal.kadr.R

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GenerationNotificationsTest {
    private lateinit var context: Context
    private lateinit var manager: NotificationManager

    @Before fun prepare() {
        context = RuntimeEnvironment.getApplication()
        manager = context.getSystemService(NotificationManager::class.java)
        GenerationNotifications.register(context)
    }

    private fun result() = shadowOf(manager).getNotification(GenerationNotifications.RESULT_ID)

    @Test fun progressIsQuietAndHasCancelAction() {
        val notification = GenerationNotifications.progress(context, "Кадр", "Підготовка", 12, 28)
        val channel = manager.getNotificationChannel(notification.channelId)
        assertEquals(NotificationManager.IMPORTANCE_LOW, channel.importance)
        assertNull(channel.sound)
        assertEquals(12, notification.extras.getInt(Notification.EXTRA_PROGRESS))
        assertEquals(28, notification.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
        assertEquals(GenerationService.ACTION_CANCEL, shadowOf(notification.actions.single().actionIntent).savedIntent.action)
    }

    @Test fun finishedOrFailedGetsOneAlertOnSeparateChannel() {
        val done = GenerationUiState(jobSeq = 2, savedUri = "content://example", activeBackend = "T4")
        val states = listOf(
            done to R.string.notification_ready,
            done.copy(savedUri = null, saveError = "private") to R.string.notification_unsaved,
            GenerationUiState(jobSeq = 2, error = "private") to R.string.notification_failed
        )
        for ((state, title) in states) {
            GenerationNotifications.postResult(context, 2, state)
            val notification = result()!!
            assertEquals(context.getString(title), notification.extras.getString(Notification.EXTRA_TITLE))
            assertFalse(notification.extras.getString(Notification.EXTRA_TEXT).orEmpty().contains("private"))
            assertNotNull(notification.contentIntent)
            assertEquals(GenerationNotifications.RESULT_CHANNEL, notification.channelId)
            val channel = manager.getNotificationChannel(notification.channelId)
            assertEquals(NotificationManager.IMPORTANCE_DEFAULT, channel.importance)
            assertNotNull(channel.sound)
            assertEquals(1, shadowOf(manager).size())
        }
    }

    @Test fun manualCancelOldJobsAndDisabledNotificationsStayQuiet() {
        val failed = GenerationUiState(jobSeq = 5, error = "example")
        GenerationNotifications.postResult(context, 4, failed)
        GenerationNotifications.postResult(context, 5, failed.copy(cancelled = true))
        GenerationNotifications.postResult(context, 5, failed.copy(cancelling = true))
        GenerationNotifications.postResult(context, 5, failed.copy(isRunning = true))
        assertNull(result())
        val intent = GenerationNotifications.settingsIntent(context)
        assertEquals(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS, intent.action)
        assertEquals(GenerationNotifications.RESULT_CHANNEL, intent.getStringExtra(Settings.EXTRA_CHANNEL_ID))
        shadowOf(manager).setNotificationsEnabled(false)
        GenerationNotifications.postResult(context, 5, failed)
        assertNull(result())
        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, GenerationNotifications.settingsIntent(context).action)
    }
}
