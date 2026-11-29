package com.tlmc.player.ui.player

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.view.View
import android.widget.RemoteViews
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaNotification
import androidx.media3.session.MediaSession
import com.google.common.collect.ImmutableList
import com.tlmc.player.R
import com.tlmc.player.util.ArtworkUtils
import java.util.Locale

/**
 * 基于纯 Media3 [DefaultMediaNotificationProvider] 的紧凑型媒体通知提供者：
 * - 保留 Media3 原生 MediaStyle 与 MediaSession.Token（不混用旧版 androidx.media:media）
 * - 按钮采用 上一首 / 快退15秒 / 播放暂停 / 快进30秒 / 下一首
 * - 挂载紧凑自定义 RemoteViews 进度条，供不支持 MediaStyle 原生进度条的系统通知栏展示
 */
@OptIn(UnstableApi::class)
class PlayerMediaNotificationProvider(
    context: Context,
    channelId: String,
    channelNameResId: Int
) : DefaultMediaNotificationProvider(
    context,
    NotificationIdProvider { NOTIFICATION_ID },
    channelId,
    channelNameResId
) {
    private val appContext = context.applicationContext

    private var lastSession: MediaSession? = null
    private var lastActionFactory: MediaNotification.ActionFactory? = null
    private var cachedArtworkData: ByteArray? = null
    private var cachedArtworkBitmap: Bitmap? = null

    private val fallbackLargeIcon: Bitmap by lazy(LazyThreadSafetyMode.NONE) {
        val size = (40 * appContext.resources.displayMetrics.density).toInt().coerceAtLeast(40)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        runCatching {
            val drawable = appContext.packageManager.getApplicationIcon(appContext.applicationInfo)
            val canvas = Canvas(bitmap)
            drawable.setBounds(0, 0, size, size)
            drawable.draw(canvas)
        }
        bitmap
    }

    override fun getMediaButtons(
        session: MediaSession,
        playerCommands: Player.Commands,
        customLayout: ImmutableList<CommandButton>,
        showPauseButton: Boolean
    ): ImmutableList<CommandButton> {
        val buttons = ImmutableList.builder<CommandButton>()

        if (playerCommands.containsAny(
                Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_PREVIOUS
            )
        ) {
            buttons.add(
                CommandButton.Builder()
                    .setPlayerCommand(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                    .setIconResId(R.drawable.ic_previous)
                    .setDisplayName("上一首")
                    .setExtras(compactExtras(0))
                    .build()
            )
        }

        if (playerCommands.contains(Player.COMMAND_SEEK_BACK)) {
            buttons.add(
                CommandButton.Builder()
                    .setPlayerCommand(Player.COMMAND_SEEK_BACK)
                    .setIconResId(R.drawable.ic_replay_15)
                    .setDisplayName("快退15秒")
                    .build()
            )
        }

        if (playerCommands.contains(Player.COMMAND_PLAY_PAUSE)) {
            buttons.add(
                CommandButton.Builder()
                    .setPlayerCommand(Player.COMMAND_PLAY_PAUSE)
                    .setIconResId(if (showPauseButton) R.drawable.ic_pause else R.drawable.ic_play)
                    .setDisplayName(if (showPauseButton) "暂停" else "播放")
                    .setExtras(compactExtras(1))
                    .build()
            )
        }

        if (playerCommands.contains(Player.COMMAND_SEEK_FORWARD)) {
            buttons.add(
                CommandButton.Builder()
                    .setPlayerCommand(Player.COMMAND_SEEK_FORWARD)
                    .setIconResId(R.drawable.ic_forward_30)
                    .setDisplayName("快进30秒")
                    .build()
            )
        }

        if (playerCommands.containsAny(
                Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_NEXT
            )
        ) {
            buttons.add(
                CommandButton.Builder()
                    .setPlayerCommand(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                    .setIconResId(R.drawable.ic_next)
                    .setDisplayName("下一首")
                    .setExtras(compactExtras(2))
                    .build()
            )
        }

        return buttons.build()
    }

    override fun addNotificationActions(
        mediaSession: MediaSession,
        mediaButtons: ImmutableList<CommandButton>,
        builder: NotificationCompat.Builder,
        actionFactory: MediaNotification.ActionFactory
    ): IntArray {
        lastSession = mediaSession
        lastActionFactory = actionFactory

        val compactIndices = super.addNotificationActions(
            mediaSession,
            mediaButtons,
            builder,
            actionFactory
        )

        val views = buildCustomViews(mediaSession, actionFactory, mediaSession.player)
        builder.setShowWhen(false)
        builder.setOnlyAlertOnce(true)
        builder.setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        builder.setCustomContentView(views)
        builder.setCustomBigContentView(views)

        return compactIndices
    }

    /**
     * 播放中定期刷新通知中的进度条。
     */
    fun refreshProgress(session: MediaSession) {
        val actionFactory = lastActionFactory ?: return
        if (lastSession !== session) return
        if (!isNotificationActive()) return

        try {
            val notification = createNotification(
                session,
                ImmutableList.of(),
                actionFactory
            ) { updated ->
                postNotification(updated)
            }
            postNotification(notification)
        } catch (_: Exception) {
            // 通知刷新失败不影响播放
        }
    }

    private fun buildCustomViews(
        session: MediaSession,
        actionFactory: MediaNotification.ActionFactory,
        player: Player
    ): RemoteViews {
        val views = RemoteViews(appContext.packageName, R.layout.notification_media_custom)

        val metadata = if (player.isCommandAvailable(Player.COMMAND_GET_METADATA)) {
            player.mediaMetadata
        } else {
            null
        }
        views.setTextViewText(
            R.id.notificationTitle,
            metadata?.title?.toString()?.ifEmpty { "未知曲目" } ?: "未知曲目"
        )
        views.setTextViewText(
            R.id.notificationArtist,
            metadata?.artist?.toString()
                ?: metadata?.albumTitle?.toString()
                ?: ""
        )
        views.setImageViewBitmap(
            R.id.notificationArtwork,
            artworkBitmap(metadata?.artworkData) ?: fallbackLargeIcon
        )

        val duration = player.duration
        if (duration > 0L) {
            val position = player.currentPosition.coerceIn(0L, duration)
            val progress = (position * 1000L / duration)
                .toInt()
                .coerceIn(0, 1000)
            views.setProgressBar(R.id.notificationProgress, 1000, progress, false)
            views.setTextViewText(R.id.notificationCurrentTime, formatTime(position))
            views.setTextViewText(R.id.notificationDuration, formatTime(duration))
            views.setViewVisibility(R.id.notificationProgressRow, View.VISIBLE)
        } else {
            views.setViewVisibility(R.id.notificationProgressRow, View.GONE)
        }

        val showPause = player.playWhenReady && player.playbackState != Player.STATE_ENDED
        views.setImageViewResource(
            R.id.notificationPlayPause,
            if (showPause) R.drawable.ic_pause else R.drawable.ic_play
        )
        views.setImageViewResource(R.id.notificationOrder, orderIconRes(player))

        views.setOnClickPendingIntent(
            R.id.notificationPrev,
            actionFactory.createMediaActionPendingIntent(
                session,
                Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM.toLong()
            )
        )
        views.setOnClickPendingIntent(
            R.id.notificationSeekBack,
            actionFactory.createMediaActionPendingIntent(
                session,
                Player.COMMAND_SEEK_BACK.toLong()
            )
        )
        views.setOnClickPendingIntent(
            R.id.notificationPlayPause,
            actionFactory.createMediaActionPendingIntent(
                session,
                Player.COMMAND_PLAY_PAUSE.toLong()
            )
        )
        views.setOnClickPendingIntent(
            R.id.notificationSeekForward,
            actionFactory.createMediaActionPendingIntent(
                session,
                Player.COMMAND_SEEK_FORWARD.toLong()
            )
        )
        views.setOnClickPendingIntent(
            R.id.notificationNext,
            actionFactory.createMediaActionPendingIntent(
                session,
                Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM.toLong()
            )
        )
        views.setOnClickPendingIntent(R.id.notificationOrder, playOrderPendingIntent())

        return views
    }

    private fun playOrderPendingIntent(): PendingIntent {
        val intent = Intent(appContext, PlayerService::class.java)
            .setAction(ACTION_CYCLE_PLAY_ORDER)
        return PendingIntent.getService(
            appContext,
            1002,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun orderIconRes(player: Player): Int {
        return when {
            player.shuffleModeEnabled -> R.drawable.ic_shuffle
            player.repeatMode == Player.REPEAT_MODE_ONE -> R.drawable.ic_repeat_one
            player.repeatMode == Player.REPEAT_MODE_ALL -> R.drawable.ic_repeat
            else -> R.drawable.ic_sequential
        }
    }

    private fun artworkBitmap(data: ByteArray?): Bitmap? {
        if (data == null) return null
        if (data === cachedArtworkData) return cachedArtworkBitmap
        val bitmap = ArtworkUtils.decodeArtwork(data)
        cachedArtworkData = data
        cachedArtworkBitmap = bitmap
        return bitmap
    }

    private fun postNotification(mediaNotification: MediaNotification) {
        try {
            NotificationManagerCompat.from(appContext)
                .notify(mediaNotification.notificationId, mediaNotification.notification)
        } catch (_: SecurityException) {
            // 缺少通知权限时忽略
        }
    }

    private fun isNotificationActive(): Boolean {
        return try {
            appContext.getSystemService(NotificationManager::class.java)
                ?.activeNotifications
                ?.any { it.id == NOTIFICATION_ID } == true
        } catch (_: Exception) {
            false
        }
    }

    private fun compactExtras(index: Int): Bundle {
        return Bundle().apply {
            putInt(COMMAND_KEY_COMPACT_VIEW_INDEX, index)
        }
    }

    private fun formatTime(ms: Long): String {
        val totalSeconds = (ms / 1000L).coerceAtLeast(0L)
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) {
            String.format(Locale.ROOT, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.ROOT, "%02d:%02d", minutes, seconds)
        }
    }

    companion object {
        const val ACTION_CYCLE_PLAY_ORDER = "com.tlmc.player.CYCLE_PLAY_ORDER"
        private const val NOTIFICATION_ID = 1001
    }
}
