package com.aliothmoon.maafw.notification

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.aliothmoon.maafw.R
import com.aliothmoon.maafw.i18n.UiText
import com.aliothmoon.maafw.i18n.uiTextOf
import timber.log.Timber

/** 关机倒计时与失败通知；取消动作按应用包名动态隔离（适配 .dev 与 profile 包） */
class ShutdownNotice(
    context: Context,
    private val renderText: (UiText) -> String,
) {
    private val appContext = context.applicationContext
    private val manager by lazy { appContext.getSystemService(NotificationManager::class.java) }
    private val cancelAction = "${appContext.packageName}.action.CANCEL_SHUTDOWN"
    private var receiver: BroadcastReceiver? = null

    fun showCountdown(countdownMs: Long, onCancel: () -> Unit) {
        unregister()
        receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = onCancel()
        }.also {
            ContextCompat.registerReceiver(
                appContext,
                it,
                IntentFilter(cancelAction),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }
        val cancel = PendingIntent.getBroadcast(
            appContext,
            NOTIFY_ID,
            Intent(cancelAction).setPackage(appContext.packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        post(
            builder(R.string.shutdown_countdown_title, R.string.shutdown_countdown_text)
                .setWhen(System.currentTimeMillis() + countdownMs)
                .setShowWhen(true)
                .setUsesChronometer(true)
                .setChronometerCountDown(true)
                .setOngoing(true)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .addAction(0, renderText(uiTextOf(R.string.shutdown_cancel)), cancel),
        )
    }

    fun showFailed() {
        unregister()
        post(
            builder(R.string.shutdown_failed_title, R.string.shutdown_failed_text)
                .setAutoCancel(true)
                .setCategory(NotificationCompat.CATEGORY_ERROR),
        )
    }

    fun dismiss() {
        unregister()
        runCatching { manager?.cancel(NOTIFY_ID) }
    }

    private fun builder(titleRes: Int, textRes: Int): NotificationCompat.Builder {
        val text = renderText(uiTextOf(textRes))
        return NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(renderText(uiTextOf(titleRes)))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
    }

    private fun post(builder: NotificationCompat.Builder) {
        val nm = manager ?: return
        try {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    renderText(uiTextOf(R.string.shutdown_channel_name)),
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply { description = renderText(uiTextOf(R.string.shutdown_channel_desc)) },
            )
            nm.notify(NOTIFY_ID, builder.build())
        } catch (e: Exception) {
            Timber.e(e, "ShutdownNotice: notify failed")
        }
    }

    private fun unregister() {
        receiver?.let { runCatching { appContext.unregisterReceiver(it) } }
        receiver = null
    }

    private companion object {
        const val CHANNEL_ID = "device_shutdown"
        const val NOTIFY_ID = 9008
    }
}
