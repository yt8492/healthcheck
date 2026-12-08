package com.yt8492.healthcheck

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import healthcheck.dateTime
import healthcheck.millis

private const val CHANNEL = "heart_rate"
private const val NOTIFICATION_ID = 1

internal class HeartNotifications(private val context: Context) {
    private val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    fun createChannel() {
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "心拍数の通知", NotificationManager.IMPORTANCE_DEFAULT),
        )
    }

    fun needsPermission(): Boolean = Build.VERSION.SDK_INT >= 33 &&
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED

    fun allowed(): Boolean = !needsPermission() && manager.areNotificationsEnabled() &&
        manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE

    fun settingsIntent(): Intent {
        val action = if (manager.areNotificationsEnabled()) {
            Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS
        } else {
            Settings.ACTION_APP_NOTIFICATION_SETTINGS
        }
        return Intent(action).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            .putExtra(Settings.EXTRA_CHANNEL_ID, CHANNEL)
    }

    fun post(alert: HeartAlert, threshold: Int): Boolean {
        if (!allowed()) {
            return false
        }
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val body = buildString {
            if (alert.count > 1) {
                append("${alert.count}回の低下のうち直近の記録\n")
            }
            append("${dateTime(alert.time)} JST　1分平均 ${alert.avg} bpm（設定値 ${threshold} bpm）")
        }
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_pulse)
            .setContentTitle("マヤミトの心拍数が設定値を下回りました")
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setWhen(millis(alert.time))
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        return try {
            manager.notify(NOTIFICATION_ID, notification)
            true
        } catch (_: SecurityException) {
            // Permission may have changed while the request was in flight.
            false
        }
    }

    fun cancel() {
        manager.cancel(NOTIFICATION_ID)
    }
}
