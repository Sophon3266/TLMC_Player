package com.tlmc.player.ui.player

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.util.EventLogger
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaNotification
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.collect.ImmutableList
import com.tlmc.player.BuildConfig
import com.tlmc.player.R
import com.tlmc.player.data.alist.AlistClient
import com.tlmc.player.data.model.ServerType
import com.tlmc.player.data.model.TrackRecord
import com.tlmc.player.data.repository.ConfigManager
import com.tlmc.player.data.repository.LibraryManager
import com.tlmc.player.data.repository.WebDavRepository
import com.tlmc.player.util.ArtworkUtils
import com.tlmc.player.util.FileUtils
import com.tlmc.player.util.FlacCueExtractor
import com.tlmc.player.util.FlacMetadata
import com.tlmc.player.ui.browser.BrowserActivity
import com.tlmc.player.data.model.ServerConfig
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import java.util.Locale
import javax.inject.Inject

@OptIn(UnstableApi::class)
@AndroidEntryPoint
class PlayerService : MediaSessionService() {

    @Inject
    lateinit var okHttpClient: OkHttpClient

    @Inject
    lateinit var configManager: ConfigManager

    @Inject
    lateinit var audioEqualizer: AudioEqualizer

    @Inject
    lateinit var mediaCache: SimpleCache

    @Inject
    lateinit var repository: WebDavRepository

    @Inject
    lateinit var libraryManager: LibraryManager

    @Inject
    lateinit var alistClient: AlistClient

    private var lastRecordedHistoryKey: String? = null

    private var mediaSession: MediaSession? = null
    private var notificationProvider: PlayerMediaNotificationProvider? = null
    private val artworkScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val artworkCache = HashMap<String, ByteArray?>()
    private val artworkLoading = HashSet<String>()
    private val flacMetadataCache = HashMap<String, FlacMetadata?>()
    private val flacMetadataLoading = HashSet<String>()
    private val flacMetadataSemaphore = Semaphore(1)
    private val coverNames = setOf("cover", "folder", "front", "album", "albumart", "artwork")
    @Volatile
    private var lastSavedQueueSignature: Int = 0
    private val handler = Handler(Looper.getMainLooper())
    private val saveProgressRunnable = object : Runnable {
        override fun run() {
            mediaSession?.player?.let { player ->
                savePlaybackState(player)
            }
            handler.postDelayed(this, SAVE_PROGRESS_INTERVAL_MS)
        }
    }
    private val notificationProgressRunnable = object : Runnable {
        override fun run() {
            val session = mediaSession ?: return
            if (BuildConfig.ENABLE_NOTIFICATIONS && session.player.isPlaying) {
                notificationProvider?.refreshProgress(session)
                handler.postDelayed(this, NOTIFICATION_PROGRESS_INTERVAL_MS)
            }
        }
    }
    private var skipNextAutomaticPositionRestore = false
    private var playbackRecoveryAttempts = 0
    private var lastWatchdogBufferedPosMs = -1L
    private var lastWatchdogMediaItemIndex = -1
    private val recoveryRunnable = Runnable { retryPlayback() }
    private val bufferingWatchdog = Runnable { recoverStuckBuffering() }

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()

        if (BuildConfig.ENABLE_NOTIFICATIONS) {
            // 使用纯 Media3 DefaultMediaNotificationProvider 子类维护标准 MediaStyle 前台通知，
            // 避免混用旧版 MediaStyle 或 RemoteViews 影响系统识别。
            val provider = PlayerMediaNotificationProvider(
                context = this,
                channelId = MEDIA_NOTIFICATION_CHANNEL_ID,
                channelNameResId = R.string.media_notification_channel_name
            ).apply {
                setSmallIcon(R.drawable.ic_music)
            }
            notificationProvider = provider
            setMediaNotificationProvider(provider)
        } else {
            setMediaNotificationProvider(createMinimalKeepAliveNotificationProvider())
        }

        // Create dynamic host-aware OkHttpClient for media streaming
        val authenticatedClient = okHttpClient.newBuilder()
            // 媒体流单独使用更短的超时，卡死时尽快失败并触发自动恢复
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val request = chain.request()
                val currentConfig = configManager.getConfig()
                val configuredHost = currentConfig.url.toHttpUrlOrNull()?.host
                if (currentConfig.isAlist &&
                    configuredHost != null &&
                    request.url.host.equals(configuredHost, ignoreCase = true) &&
                    request.url.encodedPath.startsWith("/d/")
                ) {
                    val resolved = runCatching {
                        runBlocking { alistClient.resolveRawUrlForDirectUrl(request.url) }
                    }.getOrNull()
                    if (!resolved.isNullOrBlank() && resolved != request.url.toString()) {
                        return@addInterceptor chain.proceed(
                            request.newBuilder().url(resolved).build()
                        )
                    }
                }
                chain.proceed(request)
            }
            .addNetworkInterceptor { chain ->
                val request = chain.request()
                val currentConfig = configManager.getConfig()
                val configuredHost = currentConfig.url.toHttpUrlOrNull()?.host
                val builder = request.newBuilder()

                if (configuredHost != null && request.url.host.equals(configuredHost, ignoreCase = true)) {
                    when (currentConfig.type) {
                        ServerType.WEBDAV -> {
                            if (currentConfig.username.isNotBlank() || currentConfig.password.isNotBlank()) {
                                builder.header(
                                    "Authorization",
                                    Credentials.basic(currentConfig.username, currentConfig.password)
                                )
                            }
                        }
                        ServerType.ALIST -> {
                            val cookie = runCatching {
                                CookieManager.getInstance().getCookie(request.url.toString())
                            }.getOrNull()
                            if (!cookie.isNullOrBlank()) {
                                builder.header("Cookie", cookie)
                            }
                            val userAgent = configManager.getWebViewUserAgent()
                            if (!userAgent.isNullOrBlank()) {
                                builder.header("User-Agent", userAgent)
                            }
                            val token = alistClient.getCachedToken()
                            if (!token.isNullOrBlank()) {
                                builder.header("Authorization", token)
                            }
                        }
                    }
                }

                chain.proceed(builder.build())
            }
            .build()

        val upstreamFactory = OkHttpDataSource.Factory(authenticatedClient)
        val cacheDataSourceFactory = CacheDataSource.Factory()
            .setCache(mediaCache)
            .setUpstreamDataSourceFactory(upstreamFactory)
            // 缓存异常时回退到网络，避免影响播放
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        // 让本地 content:// 与 file:// 也能播放；http(s) 继续走缓存 + WebDAV 认证
        val dataSourceFactory = DefaultDataSource.Factory(this, cacheDataSourceFactory)
        val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory)

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        val handleAudioFocus = !configManager.isParallelAudioPlayback()

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                30_000, // minBufferMs
                60_000, // maxBufferMs
                2_500,  // bufferForPlaybackMs
                5_000   // bufferForPlaybackAfterRebufferMs
            )
            .build()

        val player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(mediaSourceFactory)
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttributes, handleAudioFocus)
            .setHandleAudioBecomingNoisy(true)
            // 后台播放（息屏/切换应用）时保持 CPU 与网络唤醒
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setSeekBackIncrementMs(15_000L)
            .setSeekForwardIncrementMs(30_000L)
            .build()

        if (BuildConfig.DEBUG && BuildConfig.ENABLE_DEBUG_LOG) {
            player.addAnalyticsListener(EventLogger("TLMC_Exo"))
        }

        player.addListener(object : Player.Listener {
            @OptIn(UnstableApi::class)
            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                audioEqualizer.attach(audioSessionId)
            }

            override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
                saveQueueState(player)
                prewarmAlistRawUrls(player)
                requestFlacMetadata(player)
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                handler.removeCallbacks(bufferingWatchdog)
                if (skipNextAutomaticPositionRestore) {
                    skipNextAutomaticPositionRestore = false
                } else {
                    restoreSavedPositionForCurrentItem(player)
                }
                // 切换后仍处于缓冲时重新计时，避免新曲目卡住却没有超时保护
                if (player.playWhenReady && player.playbackState == Player.STATE_BUFFERING) {
                    scheduleBufferingWatchdog()
                }
                savePlaybackState(player, includeQueue = true)
                prewarmAlistRawUrls(player)
                requestArtwork(player)
                requestFlacMetadata(player)
            }

            override fun onPlayerError(error: PlaybackException) {
                schedulePlaybackRecovery()
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                // 通知栏/蓝牙等后台控制发来的播放指令：若已停止则重新准备
                if (playWhenReady &&
                    player.playbackState == Player.STATE_IDLE &&
                    player.mediaItemCount > 0
                ) {
                    try {
                        player.prepare()
                    } catch (_: Exception) {
                        // 忽略，等待下一次状态回调
                    }
                }
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                if (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION) {
                    clearCompletedPositionForIndex(player, oldPosition.mediaItemIndex)
                }
                savePlaybackState(player)
                mediaSession?.let { notificationProvider?.refreshProgress(it) }
            }

            @OptIn(UnstableApi::class)
            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_ENDED -> {
                        handler.removeCallbacks(bufferingWatchdog)
                        clearCompletedPositionForCurrentItem(player)
                    }
                    Player.STATE_READY -> {
                        // AudioTrack 已就绪，此时绑定均衡器才能生效
                        audioEqualizer.attach(player.audioSessionId)
                        resetPlaybackRecovery()
                        requestArtwork(player)
                        requestFlacMetadata(player)
                        mediaSession?.let { notificationProvider?.refreshProgress(it) }
                    }
                    Player.STATE_BUFFERING -> {
                        // 切轨/网络波动时通常几秒；超时仍未恢复则重建播放源
                        if (player.playWhenReady) {
                            scheduleBufferingWatchdog()
                        }
                    }
                    Player.STATE_IDLE -> {
                        handler.removeCallbacks(bufferingWatchdog)
                        if (player.playWhenReady && player.mediaItemCount > 0) {
                            schedulePlaybackRecovery()
                        }
                    }
                }
                savePlaybackState(player)
            }

            @OptIn(UnstableApi::class)
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                handler.removeCallbacks(notificationProgressRunnable)
                if (isPlaying) {
                    audioEqualizer.attach(player.audioSessionId)
                    resetPlaybackRecovery()
                    player.currentMediaItem?.let { item ->
                        TrackRecord.fromMediaItem(item)?.let { record ->
                            if (record.key != lastRecordedHistoryKey) {
                                lastRecordedHistoryKey = record.key
                                libraryManager.recordHistory(record)
                            }
                        }
                    }
                    if (BuildConfig.ENABLE_NOTIFICATIONS) {
                        handler.postDelayed(notificationProgressRunnable, NOTIFICATION_PROGRESS_INTERVAL_MS)
                    }
                } else {
                    mediaSession?.let { notificationProvider?.refreshProgress(it) }
                }
            }

            override fun onRepeatModeChanged(repeatMode: Int) {
                saveQueueState(player)
                mediaSession?.let { notificationProvider?.refreshProgress(it) }
            }

            override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
                saveQueueState(player)
                mediaSession?.let { notificationProvider?.refreshProgress(it) }
            }
        })

        restoreQueueState(player)
        requestFlacMetadata(player)

        // 点击通知回到应用，后台播放时仍可继续控制
        val sessionActivity = PendingIntent.getActivity(
            this,
            0,
            Intent(this, BrowserActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        mediaSession = MediaSession.Builder(this, player)
            .setSessionActivity(sessionActivity)
            .build()

        handler.post(saveProgressRunnable)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        return mediaSession
    }

    private fun createMinimalKeepAliveNotificationProvider(): MediaNotification.Provider {
        return object : MediaNotification.Provider {
            override fun createNotification(
                mediaSession: MediaSession,
                customLayout: ImmutableList<CommandButton>,
                actionFactory: MediaNotification.ActionFactory,
                onNotificationChangedCallback: MediaNotification.Provider.Callback
            ): MediaNotification {
                val manager = getSystemService(NotificationManager::class.java)
                if (manager != null && manager.getNotificationChannel(KEEPALIVE_CHANNEL_ID) == null) {
                    val channel = NotificationChannel(
                        KEEPALIVE_CHANNEL_ID,
                        "后台播放保活",
                        NotificationManager.IMPORTANCE_MIN
                    ).apply {
                        setShowBadge(false)
                        setSound(null, null)
                        enableVibration(false)
                    }
                    manager.createNotificationChannel(channel)
                }

                val contentIntent = PendingIntent.getActivity(
                    this@PlayerService,
                    0,
                    Intent(this@PlayerService, BrowserActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    },
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )

                val notification = NotificationCompat.Builder(this@PlayerService, KEEPALIVE_CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_music)
                    .setContentTitle("正在后台播放")
                    .setOngoing(true)
                    .setSilent(true)
                    .setShowWhen(false)
                    .setPriority(NotificationCompat.PRIORITY_MIN)
                    .setContentIntent(contentIntent)
                    .build()

                return MediaNotification(KEEPALIVE_NOTIFICATION_ID, notification)
            }

            override fun handleCustomCommand(
                session: MediaSession,
                action: String,
                extras: Bundle
            ): Boolean = false
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            PlayerMediaNotificationProvider.ACTION_CYCLE_PLAY_ORDER -> {
                mediaSession?.player?.let { cyclePlayOrder(it) }
            }
            ACTION_UPDATE_AUDIO_FOCUS -> {
                val player = mediaSession?.player as? ExoPlayer
                if (player != null) {
                    val audioAttributes = AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                        .build()
                    player.setAudioAttributes(audioAttributes, !configManager.isParallelAudioPlayback())
                }
            }
        }
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaSession?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        artworkScope.cancel()
        handler.removeCallbacks(saveProgressRunnable)
        handler.removeCallbacks(notificationProgressRunnable)
        handler.removeCallbacks(recoveryRunnable)
        handler.removeCallbacks(bufferingWatchdog)
        mediaSession?.run {
            savePlaybackState(player)
            player.release()
            release()
        }
        mediaSession = null
        audioEqualizer.detach()
        super.onDestroy()
    }

    // ==================== Playback Recovery ====================

    /**
     * 播放出错（多为网络中断/超时）后延迟重试。仅在用户要求播放时进行，
     * 且限制重试次数，避免无限循环。
     */
    private fun schedulePlaybackRecovery() {
        val player = mediaSession?.player ?: return
        if (!player.playWhenReady || player.mediaItemCount == 0) return
        if (playbackRecoveryAttempts >= MAX_PLAYBACK_RECOVERY_ATTEMPTS) return
        handler.removeCallbacks(recoveryRunnable)
        handler.postDelayed(recoveryRunnable, PLAYBACK_RECOVERY_DELAY_MS)
    }

    private fun retryPlayback() {
        val player = mediaSession?.player ?: return
        if (!player.playWhenReady || player.mediaItemCount == 0) return
        // 只处理真正停止的状态；缓冲中或已恢复时交给正常流程
        if (player.playbackState != Player.STATE_IDLE) return
        playbackRecoveryAttempts++
        try {
            player.prepare()
        } catch (_: Exception) {
            // 忽略，下一次状态回调仍会触发重试
        }
    }

    private fun scheduleBufferingWatchdog() {
        val player = mediaSession?.player
        lastWatchdogBufferedPosMs = player?.bufferedPosition ?: -1L
        lastWatchdogMediaItemIndex = player?.currentMediaItemIndex ?: -1
        handler.removeCallbacks(bufferingWatchdog)
        handler.postDelayed(bufferingWatchdog, STUCK_BUFFERING_TIMEOUT_MS)
    }

    /**
     * 卡在缓冲状态超过阈值且缓冲位置毫无进展时，重建播放列表并重新准备媒体源；
     * 若缓冲位置仍在持续增长（如慢网速加载高码率 FLAC），则顺延超时避免打断下载。
     */
    private fun recoverStuckBuffering() {
        val player = mediaSession?.player ?: return
        if (!player.playWhenReady || player.mediaItemCount == 0) return
        if (player.playbackState != Player.STATE_BUFFERING) return
        if (playbackRecoveryAttempts >= MAX_PLAYBACK_RECOVERY_ATTEMPTS) return

        val currentIdx = player.currentMediaItemIndex
        val currentBuffered = player.bufferedPosition
        if (currentIdx == lastWatchdogMediaItemIndex &&
            lastWatchdogBufferedPosMs >= 0L &&
            currentBuffered > lastWatchdogBufferedPosMs
        ) {
            lastWatchdogBufferedPosMs = currentBuffered
            handler.postDelayed(bufferingWatchdog, STUCK_BUFFERING_TIMEOUT_MS)
            return
        }

        playbackRecoveryAttempts++
        val index = player.currentMediaItemIndex.coerceAtLeast(0)
        val position = player.currentPosition.coerceAtLeast(0L)
        val items = (0 until player.mediaItemCount).map { player.getMediaItemAt(it) }
        try {
            player.setMediaItems(items, index, position)
            player.prepare()
        } catch (_: Exception) {
            // 忽略，下一次状态回调仍会触发重试
        }
    }

    /**
     * 处理通知栏“播放顺序”按钮：顺序 → 列表循环 → 单曲循环 → 随机 → 顺序。
     */
    private fun cyclePlayOrder(player: Player) {
        try {
            when {
                player.shuffleModeEnabled -> {
                    player.shuffleModeEnabled = false
                    player.repeatMode = Player.REPEAT_MODE_OFF
                }
                player.repeatMode == Player.REPEAT_MODE_ONE -> {
                    player.shuffleModeEnabled = true
                    player.repeatMode = Player.REPEAT_MODE_ALL
                }
                player.repeatMode == Player.REPEAT_MODE_ALL -> {
                    player.repeatMode = Player.REPEAT_MODE_ONE
                }
                else -> {
                    player.repeatMode = Player.REPEAT_MODE_ALL
                }
            }
        } catch (_: Exception) {
            // 忽略不支持该命令的播放器状态
        }
    }

    private fun resetPlaybackRecovery() {
        playbackRecoveryAttempts = 0
        handler.removeCallbacks(recoveryRunnable)
        handler.removeCallbacks(bufferingWatchdog)
    }

    // ==================== Artwork ====================

    /**
     * 为当前曲目补充封面：
     * - 本地 content/file：读取音频内嵌封面；
     * - WebDAV / CUE：查找同目录 cover/folder/front/album 图片。
     */
    private fun requestArtwork(player: Player) {
        val index = player.currentMediaItemIndex
        val mediaItem = player.currentMediaItem ?: return
        if (mediaItem.mediaMetadata.artworkData != null) return
        val key = artworkKey(mediaItem) ?: return

        var shouldLoad = false
        var cached: ByteArray? = null
        synchronized(artworkCache) {
            if (artworkCache.containsKey(key)) {
                cached = artworkCache[key]
            } else if (artworkLoading.add(key)) {
                shouldLoad = true
            }
        }

        if (!shouldLoad) {
            cached?.let { applyArtwork(player, index, key, it) }
            return
        }

        artworkScope.launch {
            val bytes = try {
                loadArtwork(mediaItem, key)
            } catch (_: Exception) {
                null
            }
            handler.post {
                synchronized(artworkCache) {
                    artworkCache[key] = bytes
                    artworkLoading.remove(key)
                }
                if (bytes != null) {
                    val currentPlayer = mediaSession?.player ?: return@post
                    applyArtwork(currentPlayer, index, key, bytes)
                }
            }
        }
    }

    private fun artworkKey(mediaItem: MediaItem): String? {
        val mediaId = mediaItem.mediaId
        if (mediaId.startsWith("content://") || mediaId.startsWith("file://")) {
            return "local:$mediaId"
        }
        val directory = if (mediaId.isNotEmpty() && mediaId.contains('/')) {
            FileUtils.getDirectoryPath(mediaId)
        } else {
            mediaItem.mediaMetadata.extras
                ?.getString(PlayerViewModel.KEY_DIRECTORY_PATH)
                .orEmpty()
        }
        return directory.takeIf { it.isNotEmpty() }?.let { "remote:$it" }
    }

    private suspend fun loadArtwork(mediaItem: MediaItem, key: String): ByteArray? {
        val mediaId = mediaItem.mediaId
        val rawBytes = if (mediaId.startsWith("content://") || mediaId.startsWith("file://")) {
            extractEmbeddedArtwork(Uri.parse(mediaId))
        } else {
            loadRemoteCover(key.removePrefix("remote:"))
        }
        return ArtworkUtils.compressArtwork(rawBytes)
    }

    private fun extractEmbeddedArtwork(uri: Uri): ByteArray? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(this, uri)
            retriever.embeddedPicture
        } catch (_: Exception) {
            null
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
                // 忽略
            }
        }
    }

    private fun prewarmAlistRawUrls(player: Player) {
        val currentConfig = configManager.getConfig()
        if (!currentConfig.isAlist) return
        val configuredHost = currentConfig.url.toHttpUrlOrNull()?.host ?: return
        val currentIndex = player.currentMediaItemIndex
        if (currentIndex < 0 || currentIndex >= player.mediaItemCount) return

        val candidateUris = ArrayList<String>(2)
        player.getMediaItemAt(currentIndex).localConfiguration?.uri?.toString()?.let { candidateUris.add(it) }
        val nextIndex = currentIndex + 1
        if (nextIndex < player.mediaItemCount) {
            player.getMediaItemAt(nextIndex).localConfiguration?.uri?.toString()?.let { candidateUris.add(it) }
        }
        val distinctHttpUrls = candidateUris
            .distinct()
            .mapNotNull { it.toHttpUrlOrNull() }
            .filter {
                it.host.equals(configuredHost, ignoreCase = true) &&
                    it.encodedPath.startsWith("/d/")
            }
        if (distinctHttpUrls.isEmpty()) return

        artworkScope.launch {
            for (httpUrl in distinctHttpUrls) {
                runCatching { alistClient.resolveRawUrlForDirectUrl(httpUrl) }
            }
        }
    }

    private suspend fun loadRemoteCover(directory: String): ByteArray? {
        val files = repository.listFiles(directory).getOrNull() ?: return null
        val cover = files
            .filter {
                it.isImage &&
                    it.nameWithoutExtension.lowercase(Locale.ROOT) in coverNames &&
                    (it.size <= 0L || it.size <= MAX_REMOTE_COVER_BYTES)
            }
            .sortedBy { it.name.lowercase(Locale.ROOT) }
            .firstOrNull() ?: return null
        val bytes = repository.downloadFile(cover.path).getOrNull() ?: return null
        if (bytes.size > MAX_REMOTE_COVER_BYTES) return null
        return bytes
    }

    private fun applyArtwork(
        player: Player,
        mediaItemIndex: Int,
        key: String,
        bytes: ByteArray
    ) {
        if (player.currentMediaItemIndex != mediaItemIndex) return
        val mediaItem = player.currentMediaItem ?: return
        if (artworkKey(mediaItem) != key) return
        if (mediaItem.mediaMetadata.artworkData != null) return

        val metadata = mediaItem.mediaMetadata.buildUpon()
            .setArtworkData(bytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            .build()
        val updated = mediaItem.buildUpon()
            .setMediaMetadata(metadata)
            .build()
        try {
            player.replaceMediaItem(mediaItemIndex, updated)
        } catch (_: Exception) {
            // 封面更新失败不影响播放
        }
    }

    // ==================== FLAC Metadata ====================

    /**
     * 仅异步提取当前曲目及下一首非 CUE FLAC 的内嵌标签，避免列表较大时并发拉取文件头
     * 抢占正在播放的音频流带宽与主线程刷新。
     */
    private fun requestFlacMetadata(player: Player) {
        val count = player.mediaItemCount
        if (count == 0) return

        val currentIdx = player.currentMediaItemIndex
        val targetIndices = buildList {
            if (currentIdx in 0 until count) add(currentIdx)
            val nextIdx = currentIdx + 1
            if (nextIdx in 0 until count) add(nextIdx)
        }

        for (index in targetIndices) {
            val mediaItem = player.getMediaItemAt(index)
            if (isCueClippedItem(mediaItem)) continue
            if (mediaItem.mediaMetadata.extras?.getBoolean(KEY_FLAC_METADATA_RESOLVED, false) == true) continue

            val key = flacMetadataKey(mediaItem) ?: continue

            var shouldLoad = false
            var hasCached = false
            var cached: FlacMetadata? = null
            synchronized(flacMetadataCache) {
                if (flacMetadataCache.containsKey(key)) {
                    hasCached = true
                    cached = flacMetadataCache[key]
                } else if (flacMetadataLoading.add(key)) {
                    shouldLoad = true
                }
            }

            if (hasCached) {
                applyFlacMetadata(player, index, key, cached)
                continue
            }

            if (!shouldLoad) continue

            artworkScope.launch {
                val metadata = flacMetadataSemaphore.withPermit {
                    try {
                        loadFlacMetadata(mediaItem, key)
                    } catch (_: Exception) {
                        null
                    }
                }
                handler.post {
                    synchronized(flacMetadataCache) {
                        flacMetadataCache[key] = metadata
                        flacMetadataLoading.remove(key)
                    }
                    val currentPlayer = mediaSession?.player ?: return@post
                    for (i in 0 until currentPlayer.mediaItemCount) {
                        val item = currentPlayer.getMediaItemAt(i)
                        if (flacMetadataKey(item) == key) {
                            applyFlacMetadata(currentPlayer, i, key, metadata)
                        }
                    }
                }
            }
        }
    }

    private fun isCueClippedItem(mediaItem: MediaItem): Boolean {
        val clip = mediaItem.clippingConfiguration
        return clip.startPositionMs > 0L || clip.endPositionMs != C.TIME_END_OF_SOURCE
    }

    private fun flacMetadataKey(mediaItem: MediaItem): String? {
        val mediaId = mediaItem.mediaId
        val uriStr = mediaItem.localConfiguration?.uri?.toString().orEmpty()
        val mimeType = mediaItem.localConfiguration?.mimeType.orEmpty()
        val title = mediaItem.mediaMetadata.title?.toString().orEmpty()

        val isFlac = mimeType.contains("flac", ignoreCase = true) ||
            mediaId.lowercase(Locale.ROOT).endsWith(".flac") ||
            uriStr.lowercase(Locale.ROOT).endsWith(".flac") ||
            title.lowercase(Locale.ROOT).endsWith(".flac")

        if (mediaId.startsWith("content://") || mediaId.startsWith("file://")) {
            return if (isFlac || mediaItem.mediaMetadata.artist.isNullOrEmpty()) "local:$mediaId" else null
        }
        if (mediaId.isNotEmpty() && isFlac) {
            return "remote:$mediaId"
        }
        return null
    }

    private suspend fun loadFlacMetadata(mediaItem: MediaItem, key: String): FlacMetadata? {
        if (key.startsWith("local:")) {
            val uri = Uri.parse(key.removePrefix("local:"))
            return FlacCueExtractor.extractLocalMetadata(this, uri)
        }
        val remotePath = key.removePrefix("remote:")
        return repository.loadFlacMetadata(remotePath).getOrNull()
    }

    private fun applyFlacMetadata(
        player: Player,
        mediaItemIndex: Int,
        key: String,
        metadata: FlacMetadata?
    ) {
        if (mediaItemIndex !in 0 until player.mediaItemCount) return
        val mediaItem = player.getMediaItemAt(mediaItemIndex)
        if (flacMetadataKey(mediaItem) != key) return
        if (mediaItem.mediaMetadata.extras?.getBoolean(KEY_FLAC_METADATA_RESOLVED, false) == true) return

        val metaBuilder = mediaItem.mediaMetadata.buildUpon()
        if (metadata != null) {
            if (metadata.title.isNotBlank()) {
                metaBuilder.setTitle(metadata.title)
            }
            if (metadata.artist.isNotBlank()) {
                metaBuilder.setArtist(metadata.artist)
            }
            if (metadata.album.isNotBlank() && mediaItem.mediaMetadata.albumTitle.isNullOrEmpty()) {
                metaBuilder.setAlbumTitle(metadata.album)
            }
        }
        val newExtras = Bundle(mediaItem.mediaMetadata.extras ?: Bundle()).apply {
            putBoolean(KEY_FLAC_METADATA_RESOLVED, true)
        }
        metaBuilder.setExtras(newExtras)

        val updated = mediaItem.buildUpon()
            .setMediaMetadata(metaBuilder.build())
            .build()
        try {
            player.replaceMediaItem(mediaItemIndex, updated)
        } catch (_: Exception) {
            // 元数据更新失败不影响播放
        }
        libraryManager.updateTrackMetadata(
            key = TrackRecord.buildKey(updated),
            title = metadata?.title,
            artist = metadata?.artist,
            albumTitle = metadata?.album,
            metadataResolved = true
        )
    }

    private fun savePlaybackState(player: Player, includeQueue: Boolean = false) {
        if (includeQueue) {
            saveQueueState(player)
        }

        val mediaItem = player.currentMediaItem ?: return
        val playbackKey = mediaItem.toPlaybackKey()
        if (playbackKey.isBlank()) return

        val position = player.currentPosition.coerceAtLeast(0L)
        configManager.saveAudioPlaybackPosition(playbackKey, position)
    }

    private fun saveQueueState(player: Player) {
        if (player.mediaItemCount == 0) {
            lastSavedQueueSignature = 0
            configManager.clearAudioQueueState()
            return
        }

        val currentIndex = player.currentMediaItemIndex.coerceAtLeast(0)
        val items = buildList(player.mediaItemCount) {
            for (index in 0 until player.mediaItemCount) {
                add(player.getMediaItemAt(index).toSavedAudioItem())
            }
        }
        val signature = items.hashCode() * 31 + currentIndex
        if (signature == lastSavedQueueSignature) return
        lastSavedQueueSignature = signature

        artworkScope.launch {
            configManager.saveAudioQueueState(
                items = items,
                currentIndex = currentIndex
            )
        }
    }

    private fun restoreQueueState(player: ExoPlayer) {
        val queueState = configManager.getAudioQueueState() ?: return
        if (queueState.items.isEmpty()) return

        val mediaItems = queueState.items.map { it.toMediaItem() }
        val currentIndex = queueState.currentIndex.coerceIn(0, mediaItems.lastIndex)
        val currentItem = mediaItems[currentIndex]
        val savedPosition = configManager.getAudioPlaybackPosition(currentItem.toPlaybackKey())

        skipNextAutomaticPositionRestore = savedPosition > 0L
        player.setMediaItems(mediaItems, currentIndex, savedPosition)
        player.prepare()
    }

    private fun restoreSavedPositionForCurrentItem(player: Player) {
        val mediaItem = player.currentMediaItem ?: return
        if (player.currentPosition > POSITION_RESTORE_MAX_CURRENT_MS) return

        val savedPosition = configManager.getAudioPlaybackPosition(mediaItem.toPlaybackKey())
        if (savedPosition <= 0L) return

        // 上次播放停在结尾附近时不再恢复，避免切轨后立刻结束、来回跳转
        val duration = player.duration
        if (duration > 0L && savedPosition >= duration - POSITION_RESTORE_END_MARGIN_MS) {
            configManager.clearAudioPlaybackPosition(mediaItem.toPlaybackKey())
            return
        }

        player.seekTo(savedPosition)
    }

    private fun clearCompletedPositionForCurrentItem(player: Player) {
        val mediaItem = player.currentMediaItem ?: return
        if (player.playbackState == Player.STATE_ENDED) {
            configManager.clearAudioPlaybackPosition(mediaItem.toPlaybackKey())
        }
    }

    private fun clearCompletedPositionForIndex(player: Player, mediaItemIndex: Int) {
        if (mediaItemIndex !in 0 until player.mediaItemCount) return
        val mediaItem = player.getMediaItemAt(mediaItemIndex)
        configManager.clearAudioPlaybackPosition(mediaItem.toPlaybackKey())
    }

    private fun MediaItem.toSavedAudioItem(): ConfigManager.SavedAudioItem {
        val clip = clippingConfiguration
        return ConfigManager.SavedAudioItem(
            mediaId = mediaId,
            uri = localConfiguration?.uri?.toString().orEmpty(),
            title = mediaMetadata.title?.toString().orEmpty(),
            artist = mediaMetadata.artist?.toString().orEmpty(),
            albumTitle = mediaMetadata.albumTitle?.toString().orEmpty(),
            trackNumber = mediaMetadata.trackNumber,
            clipStartMs = clip.startPositionMs,
            clipEndMs = clip.endPositionMs,
            directoryPath = mediaMetadata.extras
                ?.getString(PlayerViewModel.KEY_DIRECTORY_PATH)
                .orEmpty()
        )
    }

    private fun ConfigManager.SavedAudioItem.toMediaItem(): MediaItem {
        val builder = MediaItem.Builder()
            .setMediaId(mediaId)
            .setUri(uri)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setArtist(artist)
                    .setAlbumTitle(albumTitle)
                    .apply {
                        trackNumber?.let { setTrackNumber(it) }
                        if (directoryPath.isNotEmpty()) {
                            setExtras(Bundle().apply {
                                putString(PlayerViewModel.KEY_DIRECTORY_PATH, directoryPath)
                            })
                        }
                    }
                    .build()
            )

        if (clipStartMs > 0L || clipEndMs != C.TIME_END_OF_SOURCE) {
            val clippingBuilder = MediaItem.ClippingConfiguration.Builder()
                .setStartPositionMs(clipStartMs.coerceAtLeast(0L))
            if (clipEndMs != C.TIME_END_OF_SOURCE) {
                clippingBuilder.setEndPositionMs(clipEndMs)
            }
            builder.setClippingConfiguration(clippingBuilder.build())
        }

        return builder.build()
    }

    private fun MediaItem.toPlaybackKey(): String {
        val clip = clippingConfiguration
        val base = if (mediaId.isNotBlank()) mediaId else localConfiguration?.uri?.toString().orEmpty()
        return listOf(base, clip.startPositionMs.toString(), clip.endPositionMs.toString()).joinToString("|")
    }

    companion object {
        const val ACTION_UPDATE_AUDIO_FOCUS = "com.tlmc.player.ACTION_UPDATE_AUDIO_FOCUS"
        private const val MEDIA_NOTIFICATION_CHANNEL_ID = "tlmc_media_playback"
        private const val KEEPALIVE_CHANNEL_ID = "tlmc_keepalive"
        private const val KEEPALIVE_NOTIFICATION_ID = 1002
        private const val SAVE_PROGRESS_INTERVAL_MS = 5_000L
        private const val NOTIFICATION_PROGRESS_INTERVAL_MS = 1_000L
        private const val POSITION_RESTORE_MAX_CURRENT_MS = 1_000L
        private const val POSITION_RESTORE_END_MARGIN_MS = 5_000L
        private const val MAX_PLAYBACK_RECOVERY_ATTEMPTS = 3
        private const val PLAYBACK_RECOVERY_DELAY_MS = 1_500L
        private const val STUCK_BUFFERING_TIMEOUT_MS = 35_000L
        private const val KEY_FLAC_METADATA_RESOLVED = "tlmc_flac_metadata_resolved"
        private const val MAX_REMOTE_COVER_BYTES = 3L * 1024L * 1024L
    }
}

