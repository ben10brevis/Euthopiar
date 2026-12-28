package com.euthopiar.data.notifications

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.euthopiar.MainActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

/**
 * Central Live Alerts notification manager for NavPlay:
 * - Watch Party live room alerts (joins, shared streams, host changes)
 * - Download progress & completion Live Alerts (optimized for ColorOS 15-17 / Android 16+ Live Updates)
 */
object LiveAlertManager {
    const val CHANNEL_LIVE_ALERTS = "navplay_live_alerts"
    const val CHANNEL_DOWNLOAD_LIVE_ALERTS = "navplay_download_live_alerts"
    private const val PREFS_NAME = "navplay_live_alerts_prefs"
    private const val KEY_ENABLED = "live_alerts_enabled"
    private const val PROGRESS_THROTTLE_MS = 900L

    private var appContext: Context? = null
    private val _enabled = MutableStateFlow(true)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()
    private val lastProgressPostMs = ConcurrentHashMap<String, Long>()

    fun initialize(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        _enabled.value = prefs.getBoolean(KEY_ENABLED, true)
        ensureChannel(ctx)
    }

    fun setEnabled(enabled: Boolean) {
        _enabled.value = enabled
        appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?.edit()
            ?.putBoolean(KEY_ENABLED, enabled)
            ?.apply()
    }

    private fun canPost(ctx: Context): Boolean {
        if (!_enabled.value) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return true
    }

    private fun stableDownloadNotificationId(key: String): Int =
        30_000 + (key.hashCode() and 0x0FFF_FFFF) % 100_000

    fun postDownloadProgress(
        downloadId: String,
        title: String,
        subtitle: String,
        progress: Int,
    ) {
        val ctx = appContext ?: return
        if (!canPost(ctx)) return
        val clamped = progress.coerceIn(0, 100)
        val now = System.currentTimeMillis()
        val prev = lastProgressPostMs[downloadId] ?: 0L
        if (clamped in 1..99 && now - prev < PROGRESS_THROTTLE_MS) return
        lastProgressPostMs[downloadId] = now

        ensureChannel(ctx)
        val notificationId = stableDownloadNotificationId(downloadId)
        val launchIntent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            ctx,
            notificationId,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val extras = Bundle().apply {
            putBoolean("android.requestPromotedOngoing", true)
            putString("android.shortCriticalText", "$clamped%")
        }

        val builder = NotificationCompat.Builder(ctx, CHANNEL_DOWNLOAD_LIVE_ALERTS)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setProgress(100, clamped, false)
            .addExtras(extras)
            .setContentIntent(contentPendingIntent)

        val notification = builder.build()
        applyPromotedLiveUpdateFlags(notification, "$clamped%")

        runCatching {
            NotificationManagerCompat.from(ctx).notify(notificationId, notification)
        }
    }

    fun completeDownloadAlert(
        downloadId: String?,
        title: String,
        success: Boolean,
        reason: String? = null,
    ) {
        val key = downloadId ?: title
        lastProgressPostMs.remove(key)
        val notificationId = stableDownloadNotificationId(key)
        if (success) {
            postLiveAlert(
                title = "Download Complete",
                message = "$title is ready to watch offline.",
                notificationId = notificationId,
            )
        } else {
            postLiveAlert(
                title = "Download Failed",
                message = "$title: ${reason ?: "Network error"}",
                notificationId = notificationId,
            )
        }
    }

    fun postLiveAlert(
        title: String,
        message: String,
        notificationId: Int = (System.currentTimeMillis() and 0x7FFFFFFF).toInt(),
    ) {
        val ctx = appContext ?: return
        if (!canPost(ctx)) return
        ensureChannel(ctx)

        val launchIntent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            ctx,
            notificationId,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = NotificationCompat.Builder(ctx, CHANNEL_LIVE_ALERTS)
            .setSmallIcon(android.R.drawable.stat_notify_more)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setContentIntent(contentPendingIntent)
            .build()

        runCatching {
            NotificationManagerCompat.from(ctx).notify(notificationId, notification)
        }
    }

    private fun applyPromotedLiveUpdateFlags(notification: Notification, shortText: String) {
        if (Build.VERSION.SDK_INT >= 36) {
            runCatching {
                notification.extras.putBoolean("android.requestPromotedOngoing", true)
                notification.extras.putString("android.shortCriticalText", shortText)
            }
        }
    }

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (manager.getNotificationChannel(CHANNEL_LIVE_ALERTS) == null) {
            val channel = NotificationChannel(
                CHANNEL_LIVE_ALERTS,
                "NavPlay Live Alerts",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "Live alerts for Watch Party, downloads, and new releases"
            }
            manager.createNotificationChannel(channel)
        }
        if (manager.getNotificationChannel(CHANNEL_DOWNLOAD_LIVE_ALERTS) == null) {
            val dlChannel = NotificationChannel(
                CHANNEL_DOWNLOAD_LIVE_ALERTS,
                "Download Live Alerts",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "Real-time download progress capsule for Live Alerts"
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            }
            manager.createNotificationChannel(dlChannel)
        }
    }
}
