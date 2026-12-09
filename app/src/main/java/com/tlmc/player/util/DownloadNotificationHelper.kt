package com.tlmc.player.util

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.tlmc.player.R
import com.tlmc.player.ui.browser.BrowserActivity

/**
 * 独立的下载进度通知工具：使用独立渠道与通知 ID，避免与 Media3 播放通知冲突，
 * 确保在播放音乐的同时可在通知栏查看实时下载进度。
 */
object DownloadNotificationHelper {

    private const val CHANNEL_ID = "tlmc_downloads_v2"
    private const val CHANNEL_NAME = "文件与离线下载"
    const val NOTIFICATION_ID_BATCH = 2001
    const val NOTIFICATION_ID_SINGLE = 2002

    fun showProgress(
        context: Context,
        notificationId: Int,
        title: String,
        content: String,
        progress: Int,
        max: Int,
        indeterminate: Boolean = false,
        expandedText: String? = null
    ) {
        if (!canPostNotifications(context)) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        ensureChannel(manager)

        val percentSuffix = if (!indeterminate && max > 0) {
            " (${(progress * 100 / max).coerceIn(0, 100)}%)"
        } else {
            ""
        }
        val displayTitle = "$title$percentSuffix"

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_music)
            .setContentTitle(displayTitle)
            .setContentText(content)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(createContentIntent(context))
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "取消",
                createCancelIntent(context, notificationId)
            )

        if (!expandedText.isNullOrBlank()) {
            builder.setStyle(
                NotificationCompat.BigTextStyle()
                    .setBigContentTitle(displayTitle)
                    .bigText(expandedText)
            )
        }

        manager.notify(notificationId, builder.build())
    }

    fun cancel(context: Context, notificationId: Int) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.cancel(notificationId)
    }

    private fun createCancelIntent(context: Context, notificationId: Int): PendingIntent {
        val intent = Intent(context, DownloadCancelReceiver::class.java).apply {
            action = DownloadCancelReceiver.ACTION_CANCEL_DOWNLOAD
            putExtra(DownloadCancelReceiver.EXTRA_NOTIFICATION_ID, notificationId)
        }
        return PendingIntent.getBroadcast(
            context,
            notificationId,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    fun showCompleted(
        context: Context,
        notificationId: Int,
        title: String,
        content: String
    ) {
        if (!canPostNotifications(context)) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        ensureChannel(manager)

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_music)
            .setContentTitle(title)
            .setContentText(content)
            .setOngoing(false)
            .setAutoCancel(true)
            .setSilent(true)
            .setProgress(0, 0, false)
            .setContentIntent(createContentIntent(context))

        manager.notify(notificationId, builder.build())
    }

    private fun ensureChannel(manager: NotificationManager) {
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            CHANNEL_NAME,
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun createContentIntent(context: Context): PendingIntent {
        val intent = Intent(context, BrowserActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        return PendingIntent.getActivity(
            context,
            notificationIdRequestCode(),
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun notificationIdRequestCode(): Int = 2000

    fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB")
        var value = bytes.toDouble()
        var unitIndex = 0
        while (value >= 1024.0 && unitIndex < units.size - 1) {
            value /= 1024.0
            unitIndex++
        }
        return if (unitIndex == 0) {
            "%d B".format(bytes)
        } else {
            "%.1f %s".format(value, units[unitIndex])
        }
    }

    fun formatSpeed(bytesPerSec: Long): String {
        if (bytesPerSec <= 0L) return "0 KB/s"
        return "${formatBytes(bytesPerSec)}/s"
    }

    fun formatTransferContent(
        downloadedBytes: Long,
        totalBytes: Long,
        speedBytesPerSec: Long
    ): String {
        val downloadedText = formatBytes(downloadedBytes)
        val sizePart = if (totalBytes > 0L) {
            "$downloadedText / ${formatBytes(totalBytes)}"
        } else {
            downloadedText
        }
        return if (speedBytesPerSec > 0L) {
            "$sizePart · ${formatSpeed(speedBytesPerSec)}"
        } else {
            sizePart
        }
    }

    private fun canPostNotifications(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }
}
