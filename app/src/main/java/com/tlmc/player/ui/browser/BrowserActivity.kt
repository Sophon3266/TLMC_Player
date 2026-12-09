package com.tlmc.player.ui.browser

import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputLayout
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import com.tlmc.player.BuildConfig
import com.tlmc.player.R
import com.tlmc.player.data.model.PlayMode
import com.tlmc.player.data.model.ServerConfig
import com.tlmc.player.data.model.ServerType
import com.tlmc.player.data.model.TrackRecord
import com.tlmc.player.data.model.WebDavFile
import com.tlmc.player.data.repository.ConfigManager
import com.tlmc.player.data.repository.LibraryManager
import com.tlmc.player.data.repository.OfflineManager
import com.tlmc.player.databinding.ActivityBrowserBinding
import com.tlmc.player.ui.gallery.GalleryActivity
import com.tlmc.player.ui.library.LibraryActivity
import com.tlmc.player.ui.player.PlayerActivity
import com.tlmc.player.ui.player.PlayerService
import com.tlmc.player.ui.text.TextActivity
import com.tlmc.player.util.ArtworkUtils
import com.tlmc.player.util.FileUtils
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class BrowserActivity : AppCompatActivity() {

    private lateinit var binding: ActivityBrowserBinding
    private val viewModel: BrowserViewModel by viewModels()
    private lateinit var fileAdapter: FileAdapter

    @Inject
    lateinit var configManager: ConfigManager

    @Inject
    lateinit var libraryManager: LibraryManager

    @Inject
    lateinit var offlineManager: OfflineManager

    @Inject
    lateinit var folderCoverLoader: FolderCoverLoader

    private var lastDownloadActive = false
    private var pendingOfflinePathText: TextView? = null
    private var activePlaylistDialogRefresh: (() -> Unit)? = null

    private val openOfflineTree = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (_: SecurityException) {
                // 忽略部分提供方不支持持久化权限
            }
            migrateAndSwitchOfflineLocation(uri.toString()) {
                pendingOfflinePathText?.text = offlineManager.getOfflineLocationDisplay()
            }
        }
    }

    // Mini Player
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var mediaController: MediaController? = null
    private val handler = Handler(Looper.getMainLooper())
    private val updateProgressRunnable = object : Runnable {
        override fun run() {
            updateMiniPlayer()
            handler.postDelayed(this, 500)
        }
    }
    private var pendingMediaItem: MediaItem? = null
    private var pendingLocalMediaItems: List<MediaItem> = emptyList()
    private var currentPlayMode: PlayMode = PlayMode.SEQUENTIAL

    private val openLocalAudio = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris -> handleLocalAudioSelected(uris) }
    private var isMiniPlayerSeeking = false

    // Search dialog references
    private var searchDialog: AlertDialog? = null
    private var searchResultAdapter: SearchResultAdapter? = null
    private var searchProgressBar: ProgressBar? = null
    private var searchStatusText: TextView? = null

    // Fast scroll
    private var isDraggingScrollbar = false
    private var pendingDownloadFile: WebDavFile? = null

    companion object {
        const val EXTRA_NAVIGATE_PATH = "extra_navigate_path"
        private const val REQUEST_STORAGE_PERMISSION = 103
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityBrowserBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setSupportActionBar(binding.toolbar)
        setupRecyclerView()
        setupFastScroller()
        setupSwipeRefresh()
        setupMiniPlayer()
        observeViewModel()
        requestNotificationPermission()

        if (savedInstanceState == null) {
            val navigatePath = intent.getStringExtra(EXTRA_NAVIGATE_PATH)
            viewModel.loadDirectory(navigatePath ?: "/")
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // 当 BrowserActivity 被 CLEAR_TOP+SINGLE_TOP 复用时，导航到指定目录
        val navigatePath = intent.getStringExtra(EXTRA_NAVIGATE_PATH)
        if (navigatePath != null) {
            viewModel.loadDirectory(navigatePath)
        }
    }

    override fun onStart() {
        super.onStart()
        connectToPlayerService()
    }

    override fun onStop() {
        super.onStop()
        handler.removeCallbacks(updateProgressRunnable)
        controllerFuture?.let { MediaController.releaseFuture(it) }
        mediaController = null
    }

    @Deprecated("Deprecated in API")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_STORAGE_PERMISSION) {
            if (grantResults.isNotEmpty() && grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                pendingDownloadFile?.let { startDownload(it) }
            } else {
                Toast.makeText(this, "需要存储权限才能下载文件", Toast.LENGTH_SHORT).show()
            }
            pendingDownloadFile = null
        }
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 100)
        }
    }

    // ==================== RecyclerView ====================

    private fun setupRecyclerView() {
        fileAdapter = FileAdapter(
            folderCoverLoader = folderCoverLoader,
            coroutineScope = lifecycleScope,
            onFileClick = { file -> onFileClicked(file) },
            onFileLongClick = { file -> onFileLongClicked(file) }
        )
        applyViewMode(configManager.isGridView())
        binding.recyclerView.adapter = fileAdapter
    }

    private fun applyViewMode(isGrid: Boolean) {
        fileAdapter.isGridMode = isGrid
        binding.recyclerView.layoutManager = if (isGrid) {
            val spanCount = if (resources.configuration.screenWidthDp >= 600) 3 else 2
            GridLayoutManager(this@BrowserActivity, spanCount)
        } else {
            LinearLayoutManager(this@BrowserActivity)
        }
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun setupFastScroller() {
        // Set thumb height to 5% of screen height
        binding.fastScrollThumb.post {
            val screenHeight = resources.displayMetrics.heightPixels
            val thumbHeight = (screenHeight * 0.05f).toInt()
            binding.fastScrollThumb.layoutParams = binding.fastScrollThumb.layoutParams.apply {
                height = thumbHeight
            }
            updateFastScrollThumb()
        }

        // Update thumb position on scroll and throttle cover fetching while flinging
        binding.recyclerView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                when (newState) {
                    RecyclerView.SCROLL_STATE_SETTLING -> {
                        fileAdapter.isScrollThrottled = true
                    }
                    RecyclerView.SCROLL_STATE_IDLE -> {
                        fileAdapter.isScrollThrottled = false
                        fileAdapter.loadVisibleCovers(recyclerView)
                    }
                }
            }

            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (!isDraggingScrollbar) {
                    updateFastScrollThumb()
                }
            }
        })

        // Handle drag on track area
        binding.fastScrollTrack.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    isDraggingScrollbar = true
                    fileAdapter.isScrollThrottled = true
                    binding.fastScrollThumb.isPressed = true
                    binding.swipeRefresh.isEnabled = false
                    handleScrollbarDrag(event.y)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    handleScrollbarDrag(event.y)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isDraggingScrollbar = false
                    fileAdapter.isScrollThrottled = false
                    fileAdapter.loadVisibleCovers(binding.recyclerView)
                    binding.fastScrollThumb.isPressed = false
                    binding.swipeRefresh.isEnabled = true
                    true
                }
                else -> false
            }
        }
    }

    private fun updateFastScrollThumb() {
        val rv = binding.recyclerView
        val range = rv.computeVerticalScrollRange()
        val extent = rv.computeVerticalScrollExtent()

        if (range <= extent) {
            binding.fastScrollThumb.visibility = View.INVISIBLE
            return
        }

        binding.fastScrollThumb.visibility = View.VISIBLE
        val offset = rv.computeVerticalScrollOffset()
        val trackHeight = binding.fastScrollTrack.height
        val thumbHeight = binding.fastScrollThumb.height
        val maxThumbTop = trackHeight - thumbHeight
        if (maxThumbTop > 0) {
            val fraction = offset.toFloat() / (range - extent).toFloat()
            binding.fastScrollThumb.translationY = fraction * maxThumbTop
        }
    }

    private fun handleScrollbarDrag(touchY: Float) {
        val trackHeight = binding.fastScrollTrack.height
        val thumbHeight = binding.fastScrollThumb.height
        val maxThumbTop = trackHeight - thumbHeight
        if (maxThumbTop <= 0) return

        val thumbTop = (touchY - thumbHeight / 2f).coerceIn(0f, maxThumbTop.toFloat())
        val fraction = thumbTop / maxThumbTop

        binding.fastScrollThumb.translationY = thumbTop

        val itemCount = binding.recyclerView.adapter?.itemCount ?: 0
        if (itemCount > 0) {
            val targetPosition = (fraction * (itemCount - 1)).toInt().coerceIn(0, itemCount - 1)
            (binding.recyclerView.layoutManager as? LinearLayoutManager)
                ?.scrollToPositionWithOffset(targetPosition, 0)
        }
    }

    private fun setupSwipeRefresh() {
        binding.swipeRefresh.setOnRefreshListener {
            viewModel.refresh()
        }
    }

    // ==================== ViewModel Observation ====================

    private fun observeViewModel() {
        viewModel.files.observe(this) { files ->
            fileAdapter.submitList(files)
            binding.emptyView.visibility = if (files.isEmpty()) View.VISIBLE else View.GONE
        }

        viewModel.isLoading.observe(this) { isLoading ->
            binding.swipeRefresh.isRefreshing = isLoading
            binding.progressBar.visibility = if (isLoading && fileAdapter.itemCount == 0) View.VISIBLE else View.GONE
        }

        viewModel.currentPath.observe(this) { path ->
            val sourceName = viewModel.getConfig().displayName
            supportActionBar?.subtitle = if (path == "/") "$sourceName · Root" else "$sourceName · $path"
            updateBreadcrumb(path)
        }

        viewModel.error.observe(this) { error ->
            error?.let {
                Toast.makeText(this, it, Toast.LENGTH_LONG).show()
                viewModel.clearError()
            }
        }

        viewModel.cloudflareChallengeUrl.observe(this) { challengeUrl ->
            challengeUrl?.let { url ->
                viewModel.clearCloudflareChallenge()
                MaterialAlertDialogBuilder(this)
                    .setTitle("需要网页验证")
                    .setMessage("当前在线播放源触发了 Cloudflare 人机验证，请在内置浏览器完成验证后继续。")
                    .setPositiveButton("去验证") { _, _ ->
                        showCloudflareVerifyDialog(this, url, configManager) {
                            viewModel.onWebViewVerified(url)
                            viewModel.refresh()
                        }
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        }

        viewModel.directoryFiles.observe(this) { /* Keep synced for CUE lookup */ }

        viewModel.downloadResult.observe(this) { result ->
            result?.let {
                it.onSuccess { path ->
                    Toast.makeText(this, "已下载到 $path", Toast.LENGTH_SHORT).show()
                }.onFailure { e ->
                    Toast.makeText(this, "下载失败: ${e.message}", Toast.LENGTH_LONG).show()
                }
                viewModel.clearDownloadResult()
            }
        }

        offlineManager.downloadProgress.observe(this) { progress ->
            if (lastDownloadActive && !progress.active) {
                if (progress.error != null) {
                    Toast.makeText(this, "离线下载失败: ${progress.error}", Toast.LENGTH_LONG).show()
                } else if (progress.total > 0) {
                    Toast.makeText(
                        this,
                        "「${progress.albumName}」离线下载完成 (${progress.completed}/${progress.total})",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            lastDownloadActive = progress.active
        }

        // Search observers (always active, update dialog views if showing)
        viewModel.searchResults.observe(this) { results ->
            searchResultAdapter?.submitList(results.toList())
        }

        viewModel.isSearching.observe(this) { isSearching ->
            searchProgressBar?.visibility = if (isSearching) View.VISIBLE else View.GONE
        }

        viewModel.searchStatus.observe(this) { status ->
            searchStatusText?.let { tv ->
                if (status.isNullOrEmpty()) {
                    tv.visibility = View.GONE
                } else {
                    tv.visibility = View.VISIBLE
                    tv.text = status
                }
            }
        }
    }

    // ==================== Breadcrumb Navigation ====================

    private fun updateBreadcrumb(path: String) {
        binding.breadcrumbContainer.removeAllViews()

        // Root chip
        addBreadcrumbChip("根目录", "/")

        if (path != "/" && path.isNotEmpty()) {
            val segments = path.trimStart('/').trimEnd('/').split("/")
            var accumulated = ""
            for (segment in segments) {
                accumulated += "/$segment"
                addBreadcrumbSeparator()
                addBreadcrumbChip(segment, accumulated)
            }
        }

        // Scroll to end
        binding.breadcrumbScroll.post {
            binding.breadcrumbScroll.fullScroll(HorizontalScrollView.FOCUS_RIGHT)
        }
    }

    private fun addBreadcrumbChip(label: String, path: String) {
        val chip = Chip(this).apply {
            text = label
            isClickable = true
            isCheckable = false
            textSize = 13f
            chipMinHeight = 32f * resources.displayMetrics.density
            setEnsureMinTouchTargetSize(false)
            setOnClickListener {
                viewModel.loadDirectory(path)
            }
        }
        binding.breadcrumbContainer.addView(chip)
    }

    private fun addBreadcrumbSeparator() {
        val separator = TextView(this).apply {
            text = "›"
            textSize = 18f
            setTextColor(getColor(R.color.md_theme_onSurfaceVariant))
            val px = (4 * resources.displayMetrics.density).toInt()
            setPadding(px, 0, px, 0)
            gravity = Gravity.CENTER
        }
        binding.breadcrumbContainer.addView(separator)
    }

    // ==================== File Click Handlers ====================

    private fun onFileClicked(file: WebDavFile) {
        when {
            file.isDirectory -> viewModel.loadDirectory(file.path)
            file.isAudio -> handleAudioFileClick(file)
            file.isCue -> openPlayerFromCue(file)
            file.isImage -> openGallery(file)
            file.isText -> openText(file)
            else -> Toast.makeText(this, "不支持的文件类型: ${file.extension}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun handleAudioFileClick(file: WebDavFile) {
        val controller = mediaController

        // Check if this file is already in the playlist (only auto-switch if not a single unsplit FLAC)
        if (controller != null && controller.mediaItemCount > 0) {
            val fileUrl = viewModel.getFileUrl(file.path)
            for (i in 0 until controller.mediaItemCount) {
                val item = controller.getMediaItemAt(i)
                val itemUri = item.localConfiguration?.uri?.toString() ?: ""
                val isUnsplitFlac = file.extension == "flac" &&
                    item.clippingConfiguration.endPositionMs == androidx.media3.common.C.TIME_END_OF_SOURCE
                if (itemUri == fileUrl && !isUnsplitFlac) {
                    // Already in playlist, just switch to it
                    controller.seekTo(i, 0)
                    if (controller.playbackState == Player.STATE_IDLE) {
                        controller.prepare()
                    }
                    controller.play()
                    updateMiniPlayerVisibility()
                    updateMiniPlayerInfo()
                    Toast.makeText(this, "切换到: ${file.name}", Toast.LENGTH_SHORT).show()
                    return
                }
            }
        }

        // Not in playlist, ask user what to do
        val audioFiles = viewModel.directoryFiles.value?.filter { it.isAudio } ?: emptyList()
        if (audioFiles.size > 1) {
            val options = arrayOf("仅播放此曲", "播放文件夹全部音频 (${audioFiles.size}首)")
            MaterialAlertDialogBuilder(this)
                .setTitle(file.name)
                .setItems(options) { _, which ->
                    when (which) {
                        0 -> playSingleOrEmbeddedCue(file)
                        1 -> playFolderAudioFiles(file, audioFiles)
                    }
                }
                .show()
        } else {
            playSingleOrEmbeddedCue(file)
        }
    }

    private fun playSingleOrEmbeddedCue(file: WebDavFile) {
        if (file.extension == "flac") {
            val hasExternalCue = viewModel.directoryFiles.value?.any {
                it.isCue && it.nameWithoutExtension == file.nameWithoutExtension
            } == true
            if (!hasExternalCue) {
                Toast.makeText(this, "正在检测 FLAC 内嵌分轨...", Toast.LENGTH_SHORT).show()
                lifecycleScope.launch {
                    val embeddedCue = viewModel.loadEmbeddedFlacCue(file.path)
                    if (embeddedCue != null && embeddedCue.tracks.size > 1) {
                        MaterialAlertDialogBuilder(this@BrowserActivity)
                            .setTitle(file.name)
                            .setMessage("检测到 FLAC 内嵌 CUESHEET（共 ${embeddedCue.tracks.size} 首曲目）")
                            .setPositiveButton("分轨播放") { _, _ ->
                                openPlayerFromEmbeddedFlacCue(file)
                            }
                            .setNegativeButton("整轨播放") { _, _ ->
                                playSingleFile(file)
                            }
                            .show()
                    } else {
                        playSingleFile(file)
                    }
                }
                return
            }
        }
        playSingleFile(file)
    }

    private fun openPlayerFromEmbeddedFlacCue(flacFile: WebDavFile) {
        val intent = Intent(this, PlayerActivity::class.java).apply {
            putExtra(PlayerActivity.EXTRA_FILE_PATH, flacFile.path)
            putExtra(PlayerActivity.EXTRA_FILE_NAME, flacFile.name)
            putExtra(PlayerActivity.EXTRA_USE_EMBEDDED_CUE, true)
            putExtra(PlayerActivity.EXTRA_DIRECTORY_PATH, viewModel.currentPath.value ?: "/")
        }
        startActivity(intent)
    }

    private fun playSingleFile(file: WebDavFile) {
        val mediaItem = buildMediaItemForFile(file)
        val controller = mediaController
        if (controller != null) {
            controller.addMediaItem(mediaItem)
            val newIndex = controller.mediaItemCount - 1
            controller.seekTo(newIndex, 0)
            if (controller.playbackState == Player.STATE_IDLE) {
                controller.prepare()
            }
            controller.play()
            updateMiniPlayerVisibility()
            updateMiniPlayerInfo()
        } else {
            pendingMediaItem = mediaItem
            connectToPlayerService()
        }
    }

    private fun playFolderAudioFiles(clickedFile: WebDavFile, audioFiles: List<WebDavFile>) {
        val mediaItems = audioFiles.map { buildMediaItemForFile(it) }
        val clickedIndex = audioFiles.indexOf(clickedFile).coerceAtLeast(0)

        val controller = mediaController
        if (controller != null) {
            // Append all to existing playlist
            val startIndex = controller.mediaItemCount
            controller.addMediaItems(mediaItems)
            controller.seekTo(startIndex + clickedIndex, 0)
            if (controller.playbackState == Player.STATE_IDLE) {
                controller.prepare()
            }
            controller.play()
            updateMiniPlayerVisibility()
            updateMiniPlayerInfo()
            Toast.makeText(this, "已添加 ${audioFiles.size} 首到播放列表", Toast.LENGTH_SHORT).show()
        } else {
            // No controller yet; set items as pending and connect
            pendingMediaItem = mediaItems[clickedIndex]
            connectToPlayerService()
        }
    }

    private fun buildMediaItemForFile(file: WebDavFile): MediaItem {
        val url = viewModel.getFileUrl(file.path)
        return MediaItem.Builder()
            .setMediaId(file.path)
            .setUri(url)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(file.name)
                    .build()
            )
            .build()
    }

    private fun onFileLongClicked(file: WebDavFile): Boolean {
        if (file.isDirectory) {
            val options = arrayOf(
                "文件夹信息",
                "批量离线下载",
                "收藏此目录全部音频",
                "添加到自定义歌单"
            )
            MaterialAlertDialogBuilder(this)
                .setTitle(file.name)
                .setItems(options) { _, which ->
                    when (which) {
                        0 -> showFileInfo(file)
                        1 -> {
                            Toast.makeText(this, "开始离线下载「${file.name}」...", Toast.LENGTH_SHORT).show()
                            offlineManager.downloadDirectory(file)
                        }
                        2 -> batchFavoriteDirectory(file)
                        3 -> batchAddDirectoryToPlaylist(file)
                    }
                }
                .show()
        } else if (file.isCue || file.extension == "flac") {
            val options = arrayOf("文件信息", "预览并选择曲目", "添加到播放列表", "立即播放", "下载到本地")
            MaterialAlertDialogBuilder(this)
                .setTitle(file.name)
                .setItems(options) { _, which ->
                    when (which) {
                        0 -> showFileInfo(file)
                        1 -> previewAndSelectCueTracks(file)
                        2 -> addToPlaylist(file)
                        3 -> {
                            if (file.isCue) openPlayerFromCue(file) else playSingleOrEmbeddedCue(file)
                        }
                        4 -> downloadFile(file)
                    }
                }
                .show()
        } else if (file.isAudio) {
            val options = arrayOf("文件信息", "添加到播放列表", "立即播放", "下载到本地")
            MaterialAlertDialogBuilder(this)
                .setTitle(file.name)
                .setItems(options) { _, which ->
                    when (which) {
                        0 -> showFileInfo(file)
                        1 -> addToPlaylist(file)
                        2 -> playSingleOrEmbeddedCue(file)
                        3 -> downloadFile(file)
                    }
                }
                .show()
        } else {
            val options = arrayOf("文件信息", "下载到本地")
            MaterialAlertDialogBuilder(this)
                .setTitle(file.name)
                .setItems(options) { _, which ->
                    when (which) {
                        0 -> showFileInfo(file)
                        1 -> downloadFile(file)
                    }
                }
                .show()
        }
        return true
    }

    private fun downloadFile(file: WebDavFile) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            if (checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                pendingDownloadFile = file
                requestPermissions(
                    arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE),
                    REQUEST_STORAGE_PERMISSION
                )
                return
            }
        }
        startDownload(file)
    }

    private fun startDownload(file: WebDavFile) {
        Toast.makeText(this, "正在下载 ${file.name}...", Toast.LENGTH_SHORT).show()
        viewModel.downloadFileToLocal(file, this)
    }

    private fun previewAndSelectCueTracks(file: WebDavFile) {
        val loadingDialog = MaterialAlertDialogBuilder(this)
            .setTitle(file.name)
            .setMessage("正在解析曲目列表...")
            .setCancelable(false)
            .show()

        lifecycleScope.launch {
            val result = viewModel.loadCueTrackRecords(
                file = file,
                directoryFiles = viewModel.directoryFiles.value.orEmpty(),
                directoryPath = viewModel.currentPath.value ?: "/"
            )
            loadingDialog.dismiss()
            if (isFinishing || isDestroyed) return@launch

            result.onFailure { e ->
                Toast.makeText(this@BrowserActivity, "解析失败: ${e.message}", Toast.LENGTH_LONG).show()
            }.onSuccess { tracks ->
                if (tracks.isEmpty()) {
                    Toast.makeText(
                        this@BrowserActivity,
                        if (file.isCue) "CUE 文件中没有曲目" else "该 FLAC 没有内嵌 CUE 曲目列表",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@onSuccess
                }

                val labels = tracks.mapIndexed { idx, track ->
                    val num = track.trackNumber ?: (idx + 1)
                    if (track.artist.isNotEmpty()) {
                        "%02d. %s - %s".format(num, track.title, track.artist)
                    } else {
                        "%02d. %s".format(num, track.title)
                    }
                }.toTypedArray()
                val checked = BooleanArray(tracks.size) { false }

                MaterialAlertDialogBuilder(this@BrowserActivity)
                    .setTitle("${file.nameWithoutExtension} (${tracks.size} 首)")
                    .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                        checked[which] = isChecked
                    }
                    .setPositiveButton("播放所选") { _, _ ->
                        val selected = tracks.filterIndexed { index, _ -> checked[index] }
                        if (selected.isEmpty()) {
                            Toast.makeText(this@BrowserActivity, "请至少选择一首曲目", Toast.LENGTH_SHORT).show()
                        } else {
                            playTrackRecords(selected, 0)
                        }
                    }
                    .setNeutralButton("更多操作") { _, _ ->
                        val selected = tracks.filterIndexed { index, _ -> checked[index] }
                        if (selected.isEmpty()) {
                            Toast.makeText(this@BrowserActivity, "请至少选择一首曲目", Toast.LENGTH_SHORT).show()
                            return@setNeutralButton
                        }
                        val actions = arrayOf("加入播放列表", "红心收藏所选", "添加到自定义歌单")
                        MaterialAlertDialogBuilder(this@BrowserActivity)
                            .setTitle("已选 ${selected.size} 首曲目")
                            .setItems(actions) { _, which ->
                                when (which) {
                                    0 -> {
                                        val controller = mediaController
                                        if (controller != null) {
                                            controller.addMediaItems(selected.map { it.toMediaItem() })
                                            if (controller.playbackState == Player.STATE_IDLE) {
                                                controller.prepare()
                                            }
                                            updateMiniPlayerVisibility()
                                            Toast.makeText(
                                                this@BrowserActivity,
                                                "已添加 ${selected.size} 首到播放列表",
                                                Toast.LENGTH_SHORT
                                            ).show()
                                        } else {
                                            playTrackRecords(selected, 0)
                                        }
                                    }
                                    1 -> PlaylistBatchHelper.favoriteTracks(
                                        this@BrowserActivity,
                                        libraryManager,
                                        selected
                                    )
                                    2 -> PlaylistBatchHelper.showAddTracksToPlaylistDialog(
                                        this@BrowserActivity,
                                        libraryManager,
                                        selected,
                                        "将所选 ${selected.size} 首添加到歌单"
                                    )
                                }
                            }
                            .setNegativeButton("取消", null)
                            .show()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        }
    }

    private fun showFileInfo(file: WebDavFile) {
        MaterialAlertDialogBuilder(this)
            .setTitle(file.name)
            .setMessage("大小: ${FileUtils.formatFileSize(file.size)}\n路径: ${file.path}")
            .setPositiveButton("确定", null)
            .show()
    }

    // ==================== Player Navigation ====================

    private fun openPlayerFromCue(cueFile: WebDavFile) {
        val intent = Intent(this, PlayerActivity::class.java).apply {
            putExtra(PlayerActivity.EXTRA_CUE_PATH, cueFile.path)
            putExtra(PlayerActivity.EXTRA_FILE_NAME, cueFile.name)
            putExtra(PlayerActivity.EXTRA_DIRECTORY_PATH, viewModel.currentPath.value ?: "/")
        }
        startActivity(intent)
    }

    private fun openGallery(file: WebDavFile) {
        val mediaFiles = viewModel.directoryFiles.value
            ?.filter { it.isImage }
            ?.sortedBy { it.name }
            ?: emptyList()

        if (mediaFiles.isEmpty()) {
            Toast.makeText(this, "文件夹中没有图片", Toast.LENGTH_SHORT).show()
            return
        }

        val paths = ArrayList(mediaFiles.map { it.path })
        val names = ArrayList(mediaFiles.map { it.name })
        val initialIndex = mediaFiles.indexOfFirst { it.path == file.path }.coerceAtLeast(0)

        val intent = Intent(this, GalleryActivity::class.java).apply {
            putStringArrayListExtra(GalleryActivity.EXTRA_FILE_PATHS, paths)
            putStringArrayListExtra(GalleryActivity.EXTRA_FILE_NAMES, names)
            putExtra(GalleryActivity.EXTRA_INITIAL_INDEX, initialIndex)
        }
        startActivity(intent)
    }

    private fun openText(file: WebDavFile) {
        val intent = Intent(this, TextActivity::class.java).apply {
            putExtra(TextActivity.EXTRA_FILE_PATH, file.path)
            putExtra(TextActivity.EXTRA_FILE_NAME, file.name)
        }
        startActivity(intent)
    }

    // ==================== Mini Player ====================

    private fun connectToPlayerService() {
        try {
            val sessionToken = SessionToken(this, ComponentName(this, PlayerService::class.java))
            controllerFuture = MediaController.Builder(this, sessionToken).buildAsync().also { future ->
                future.addListener({
                    try {
                        mediaController = future.get()
                        onControllerConnected()
                    } catch (_: Exception) {
                        // Service not running yet
                        runOnUiThread { binding.miniPlayerCard.visibility = View.GONE }
                    }
                }, MoreExecutors.directExecutor())
            }
        } catch (_: Exception) {
            binding.miniPlayerCard.visibility = View.GONE
        }
    }

    private fun onControllerConnected() {
        mediaController?.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                runOnUiThread { updateMiniPlayerControls() }
            }

            override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
                runOnUiThread { activePlaylistDialogRefresh?.invoke() }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                runOnUiThread {
                    updateMiniPlayerInfo()
                    activePlaylistDialogRefresh?.invoke()
                }
            }

            override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
                runOnUiThread {
                    updateMiniPlayerInfo()
                    activePlaylistDialogRefresh?.invoke()
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                runOnUiThread { updateMiniPlayerVisibility() }
            }

            override fun onRepeatModeChanged(repeatMode: Int) {
                runOnUiThread { syncPlayModeFromController() }
            }

            override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
                runOnUiThread { syncPlayModeFromController() }
            }
        })

        // Process pending item
        pendingMediaItem?.let { item ->
            mediaController?.let { controller ->
                controller.addMediaItem(item)
                if (controller.playbackState == Player.STATE_IDLE) {
                    controller.prepare()
                }
                runOnUiThread {
                    Toast.makeText(this, "已添加到播放列表", Toast.LENGTH_SHORT).show()
                }
            }
            pendingMediaItem = null
        }

        if (pendingLocalMediaItems.isNotEmpty()) {
            val items = pendingLocalMediaItems
            pendingLocalMediaItems = emptyList()
            runOnUiThread {
                mediaController?.let { playLocalMediaItems(it, items) }
            }
        }

        runOnUiThread {
            updateMiniPlayerVisibility()
            updateMiniPlayerInfo()
            updateMiniPlayerControls()
            syncPlayModeFromController()
        }
        handler.post(updateProgressRunnable)
    }

    private fun setupMiniPlayer() {
        binding.miniPlayerPlayPause.setOnClickListener {
            mediaController?.let { controller ->
                if (controller.isPlaying) {
                    controller.pause()
                } else {
                    if (controller.playbackState == Player.STATE_IDLE) {
                        controller.prepare()
                    }
                    controller.play()
                }
            }
        }

        binding.miniPlayerPrev.setOnClickListener {
            mediaController?.let { controller ->
                controller.seekToPreviousMediaItem()
                if (controller.playbackState == Player.STATE_IDLE) {
                    controller.prepare()
                }
            }
        }

        binding.miniPlayerNext.setOnClickListener {
            mediaController?.let { controller ->
                controller.seekToNextMediaItem()
                if (controller.playbackState == Player.STATE_IDLE) {
                    controller.prepare()
                }
            }
        }

        binding.miniPlayerPlaylist.setOnClickListener {
            showPlaylistDialog()
        }

        binding.miniPlayerPlayMode.setOnClickListener {
            togglePlayMode()
        }

        binding.miniPlayerProgress.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                // No-op, update is handled in onStopTrackingTouch
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isMiniPlayerSeeking = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isMiniPlayerSeeking = false
                seekBar?.let { sb ->
                    mediaController?.let { controller ->
                        val duration = controller.duration
                        if (duration > 0) {
                            val seekPosition = (sb.progress.toLong() * duration) / 1000L
                            controller.seekTo(seekPosition)
                        }
                    }
                }
            }
        })

        binding.miniPlayerInfo.setOnClickListener {
            // Tap track info area to open full PlayerActivity
            mediaController?.let { controller ->
                if (controller.mediaItemCount > 0) {
                    val intent = Intent(this, PlayerActivity::class.java)
                    startActivity(intent)
                }
            }
        }
    }

    private fun updateMiniPlayerVisibility() {
        val controller = mediaController
        if (controller != null && controller.mediaItemCount > 0) {
            binding.miniPlayerCard.visibility = View.VISIBLE
        } else {
            binding.miniPlayerCard.visibility = View.GONE
        }
    }

    private fun updateMiniPlayerInfo() {
        val controller = mediaController ?: return
        val mediaItem = controller.currentMediaItem
        val artist = mediaItem?.mediaMetadata?.artist?.toString() ?: ""
        binding.miniPlayerTitle.text = mediaItem?.mediaMetadata?.title?.toString() ?: "未知曲目"
        binding.miniPlayerTitle.isSelected = true
        binding.miniPlayerArtist.text = artist
        binding.miniPlayerArtist.visibility = if (artist.isNotEmpty()) View.VISIBLE else View.GONE
        binding.miniPlayerArtist.isSelected = true

        val artwork = ArtworkUtils.decodeArtwork(mediaItem?.mediaMetadata?.artworkData)
        if (artwork != null) {
            binding.miniPlayerArtwork.setImageBitmap(artwork)
            binding.miniPlayerArtwork.visibility = View.VISIBLE
        } else {
            binding.miniPlayerArtwork.setImageDrawable(null)
            binding.miniPlayerArtwork.visibility = View.GONE
        }
    }

    private fun updateMiniPlayerControls() {
        val controller = mediaController ?: return
        binding.miniPlayerPlayPause.setImageResource(
            if (controller.isPlaying) R.drawable.ic_pause else R.drawable.ic_play
        )
    }

    private fun updateMiniPlayer() {
        val controller = mediaController ?: return
        val duration = controller.duration
        if (duration > 0 && !isMiniPlayerSeeking) {
            val progress = (controller.currentPosition * 1000 / duration).toInt()
            binding.miniPlayerProgress.progress = progress
        }
        updateMiniPlayerVisibility()
    }

    // ==================== Playlist Management ====================

    private fun addToPlaylist(file: WebDavFile) {
        val mediaItem = buildMediaItemForFile(file)

        val controller = mediaController
        if (controller != null) {
            controller.addMediaItem(mediaItem)
            if (controller.playbackState == Player.STATE_IDLE) {
                controller.prepare()
            }
            Toast.makeText(this, "已添加: ${file.name}", Toast.LENGTH_SHORT).show()
            updateMiniPlayerVisibility()
        } else {
            // Controller not connected, save pending item and try connecting
            pendingMediaItem = mediaItem
            connectToPlayerService()
            Toast.makeText(this, "正在连接播放器...", Toast.LENGTH_SHORT).show()
        }
    }

    // ==================== Local Audio ====================

    private fun handleLocalAudioSelected(uris: List<Uri>) {
        if (uris.isEmpty()) return

        val items = uris.map { uri ->
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: SecurityException) {
                // 某些文件提供方不支持持久化授权，本次会话内仍可播放
            }
            buildLocalMediaItem(uri)
        }

        val controller = mediaController
        if (controller == null) {
            pendingLocalMediaItems = pendingLocalMediaItems + items
            connectToPlayerService()
            Toast.makeText(this, "正在连接播放器...", Toast.LENGTH_SHORT).show()
            return
        }
        playLocalMediaItems(controller, items)
    }

    private fun buildLocalMediaItem(uri: Uri): MediaItem {
        val displayName = queryDisplayName(uri)
            ?: uri.lastPathSegment
            ?: "本地音频"
        return MediaItem.Builder()
            .setMediaId(uri.toString())
            .setUri(uri)
            .setMimeType(
                contentResolver.getType(uri)?.takeIf { it.startsWith("audio/") }
            )
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(displayName)
                    .build()
            )
            .build()
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (cursor.moveToFirst() && index >= 0) cursor.getString(index) else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun playLocalMediaItems(controller: MediaController, items: List<MediaItem>) {
        if (items.isEmpty()) return
        val startIndex = controller.mediaItemCount
        controller.addMediaItems(items)
        controller.seekTo(startIndex, 0)
        if (controller.playbackState == Player.STATE_IDLE) {
            controller.prepare()
        }
        controller.play()
        updateMiniPlayerVisibility()
        updateMiniPlayerInfo()
        Toast.makeText(this, "已添加 ${items.size} 个本地音频", Toast.LENGTH_SHORT).show()
    }

    internal fun playTrackRecords(records: List<TrackRecord>, startIndex: Int = 0) {
        if (records.isEmpty()) return
        playMediaItemsDirectly(records.map { it.toMediaItem() }, startIndex)
    }

    private fun collectControllerTracks(controller: MediaController): List<TrackRecord> {
        return buildList {
            for (i in 0 until controller.mediaItemCount) {
                TrackRecord.fromMediaItem(controller.getMediaItemAt(i))?.let(::add)
            }
        }
    }

    private fun batchFavoriteDirectory(dir: WebDavFile) {
        runWithDirectoryTracks(dir) { tracks ->
            PlaylistBatchHelper.favoriteTracks(this@BrowserActivity, libraryManager, tracks)
        }
    }

    private fun batchAddDirectoryToPlaylist(dir: WebDavFile) {
        runWithDirectoryTracks(dir) { tracks ->
            PlaylistBatchHelper.showAddTracksToPlaylistDialog(
                this@BrowserActivity,
                libraryManager,
                tracks,
                "将「${dir.name}」添加到歌单"
            )
        }
    }

    private fun runWithDirectoryTracks(
        dir: WebDavFile,
        onReady: (List<TrackRecord>) -> Unit
    ) {
        var job: kotlinx.coroutines.Job? = null
        val progressDialog = MaterialAlertDialogBuilder(this)
            .setTitle(dir.name)
            .setMessage("正在扫描目录中的音频曲目...")
            .setNegativeButton("取消") { _, _ -> job?.cancel() }
            .setOnCancelListener { job?.cancel() }
            .create()
        progressDialog.show()

        job = lifecycleScope.launch {
            try {
                val tracks = viewModel.collectDirectoryAudioRecords(dir)
                if (progressDialog.isShowing) progressDialog.dismiss()
                if (!isFinishing && !isDestroyed) {
                    onReady(tracks)
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
                if (progressDialog.isShowing) progressDialog.dismiss()
            } catch (e: Exception) {
                if (progressDialog.isShowing) progressDialog.dismiss()
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(
                        this@BrowserActivity,
                        "扫描目录失败: ${e.message}",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    internal fun playMediaItemsDirectly(items: List<MediaItem>, startIndex: Int = 0) {
        if (items.isEmpty()) return
        val safeIndex = startIndex.coerceIn(0, items.lastIndex)
        val controller = mediaController
        if (controller == null) {
            pendingLocalMediaItems = items
            connectToPlayerService()
            Toast.makeText(this, "正在连接播放器...", Toast.LENGTH_SHORT).show()
            return
        }
        controller.setMediaItems(items, safeIndex, 0L)
        controller.prepare()
        controller.play()
        updateMiniPlayerVisibility()
        updateMiniPlayerInfo()
    }

    private fun showPlaylistDialog() {
        val controller = mediaController ?: return

        val dialogView = layoutInflater.inflate(R.layout.dialog_playlist, null)
        val recyclerView = dialogView.findViewById<RecyclerView>(R.id.playlistRecyclerView)
        val emptyView = dialogView.findViewById<TextView>(R.id.playlistEmpty)

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("播放列表 (${controller.mediaItemCount})")
            .setView(dialogView)
            .setPositiveButton("关闭", null)
            .create()

        val playlistAdapter = BrowserPlaylistAdapter(
            onItemClick = { index ->
                controller.seekTo(index, 0)
                if (controller.playbackState == Player.STATE_IDLE) {
                    controller.prepare()
                }
                controller.play()
                dialog.dismiss()
            },
            onRemoveClick = { index ->
                controller.removeMediaItem(index)
                refreshPlaylistDialog(controller, recyclerView, emptyView)
                dialog.setTitle("播放列表 (${controller.mediaItemCount})")
                updateMiniPlayerVisibility()
            },
            onMoveUp = { index ->
                if (index > 0) {
                    controller.moveMediaItem(index, index - 1)
                    refreshPlaylistDialog(controller, recyclerView, emptyView)
                    dialog.setTitle("播放列表 (${controller.mediaItemCount})")
                }
            },
            onMoveDown = { index ->
                if (index < controller.mediaItemCount - 1) {
                    controller.moveMediaItem(index, index + 1)
                    refreshPlaylistDialog(controller, recyclerView, emptyView)
                    dialog.setTitle("播放列表 (${controller.mediaItemCount})")
                }
            }
        )

        recyclerView.apply {
            layoutManager = LinearLayoutManager(this@BrowserActivity)
            adapter = playlistAdapter
        }

        val clearButton = dialogView.findViewById<Button>(R.id.clearPlaylistButton)
        clearButton.setOnClickListener {
            AlertDialog.Builder(this@BrowserActivity)
                .setTitle("清空播放列表")
                .setMessage("确定要清空全部歌曲吗？")
                .setPositiveButton("确定") { _, _ ->
                    controller.clearMediaItems()
                    refreshPlaylistDialog(controller, recyclerView, emptyView)
                    dialog.setTitle("播放列表 (${controller.mediaItemCount})")
                    updateMiniPlayerVisibility()
                }
                .setNegativeButton("取消", null)
                .show()
        }

        val favoriteAllButton = dialogView.findViewById<Button>(R.id.favoriteAllButton)
        favoriteAllButton.setOnClickListener {
            val tracks = collectControllerTracks(controller)
            PlaylistBatchHelper.favoriteTracks(this@BrowserActivity, libraryManager, tracks)
        }

        val addAllToPlaylistButton = dialogView.findViewById<Button>(R.id.addAllToPlaylistButton)
        addAllToPlaylistButton.setOnClickListener {
            val tracks = collectControllerTracks(controller)
            PlaylistBatchHelper.showAddTracksToPlaylistDialog(
                this@BrowserActivity,
                libraryManager,
                tracks,
                "将当前播放列表添加到歌单"
            )
        }

        activePlaylistDialogRefresh = {
            refreshPlaylistDialog(controller, recyclerView, emptyView)
            dialog.setTitle("播放列表 (${controller.mediaItemCount})")
        }
        dialog.setOnDismissListener {
            activePlaylistDialogRefresh = null
        }

        refreshPlaylistDialog(controller, recyclerView, emptyView)
        dialog.show()
    }

    private fun refreshPlaylistDialog(controller: MediaController, recyclerView: RecyclerView, emptyView: TextView) {
        val itemCount = controller.mediaItemCount
        val items = mutableListOf<PlaylistItem>()
        for (i in 0 until itemCount) {
            val mediaItem = controller.getMediaItemAt(i)
            val clip = mediaItem.clippingConfiguration
            val itemKey = mediaItem.mediaId.ifEmpty {
                "${mediaItem.localConfiguration?.uri}|${clip.startPositionMs}|${clip.endPositionMs}|${mediaItem.mediaMetadata.title}"
            }
            items.add(
                PlaylistItem(
                    index = i,
                    title = mediaItem.mediaMetadata.title?.toString() ?: "未知",
                    artist = mediaItem.mediaMetadata.artist?.toString() ?: "",
                    isCurrent = i == controller.currentMediaItemIndex,
                    mediaId = itemKey,
                    canMoveUp = i > 0,
                    canMoveDown = i < itemCount - 1
                )
            )
        }

        if (items.isEmpty()) {
            emptyView.visibility = View.VISIBLE
            recyclerView.visibility = View.GONE
        } else {
            emptyView.visibility = View.GONE
            recyclerView.visibility = View.VISIBLE
        }

        (recyclerView.adapter as? BrowserPlaylistAdapter)?.submitList(items)
    }

    // ==================== Play Mode ====================

    private fun togglePlayMode() {
        currentPlayMode = currentPlayMode.next()
        applyPlayModeToController()
        updatePlayModeIcon()
        val modeName = when (currentPlayMode) {
            PlayMode.SEQUENTIAL -> "顺序播放"
            PlayMode.REPEAT_ALL -> "列表循环"
            PlayMode.REPEAT_ONE -> "单曲循环"
            PlayMode.SHUFFLE -> "随机播放"
        }
        Toast.makeText(this, modeName, Toast.LENGTH_SHORT).show()
    }

    private fun applyPlayModeToController() {
        mediaController?.let { controller ->
            when (currentPlayMode) {
                PlayMode.SEQUENTIAL -> {
                    controller.repeatMode = Player.REPEAT_MODE_OFF
                    controller.shuffleModeEnabled = false
                }
                PlayMode.REPEAT_ALL -> {
                    controller.repeatMode = Player.REPEAT_MODE_ALL
                    controller.shuffleModeEnabled = false
                }
                PlayMode.REPEAT_ONE -> {
                    controller.repeatMode = Player.REPEAT_MODE_ONE
                    controller.shuffleModeEnabled = false
                }
                PlayMode.SHUFFLE -> {
                    controller.repeatMode = Player.REPEAT_MODE_ALL
                    controller.shuffleModeEnabled = true
                }
            }
        }
    }

    private fun syncPlayModeFromController() {
        mediaController?.let { controller ->
            currentPlayMode = when {
                controller.shuffleModeEnabled -> PlayMode.SHUFFLE
                controller.repeatMode == Player.REPEAT_MODE_ONE -> PlayMode.REPEAT_ONE
                controller.repeatMode == Player.REPEAT_MODE_ALL -> PlayMode.REPEAT_ALL
                else -> PlayMode.SEQUENTIAL
            }
            updatePlayModeIcon()
        }
    }

    private fun updatePlayModeIcon() {
        val iconRes = when (currentPlayMode) {
            PlayMode.SEQUENTIAL -> R.drawable.ic_sequential
            PlayMode.REPEAT_ALL -> R.drawable.ic_repeat
            PlayMode.REPEAT_ONE -> R.drawable.ic_repeat_one
            PlayMode.SHUFFLE -> R.drawable.ic_shuffle
        }
        binding.miniPlayerPlayMode.setImageResource(iconRes)
    }

    // ==================== Search ====================

    private fun showSearchDialog() {
        val dialogView = layoutInflater.inflate(R.layout.dialog_search, null)
        val searchInput = dialogView.findViewById<EditText>(R.id.searchInput)
        searchProgressBar = dialogView.findViewById(R.id.searchProgress)
        searchStatusText = dialogView.findViewById(R.id.searchStatus)
        val resultsRecyclerView = dialogView.findViewById<RecyclerView>(R.id.searchResultsRecyclerView)

        searchResultAdapter = SearchResultAdapter(
            onResultClick = { file ->
                if (file.isDirectory) {
                    viewModel.loadDirectory(file.path)
                } else {
                    onFileClicked(file)
                }
                searchDialog?.dismiss()
            },
            onNavigateClick = { file ->
                val parentPath = FileUtils.getDirectoryPath(file.path)
                viewModel.loadDirectory(if (parentPath.isEmpty()) "/" else parentPath)
                searchDialog?.dismiss()
            }
        )

        resultsRecyclerView.apply {
            layoutManager = LinearLayoutManager(this@BrowserActivity)
            adapter = searchResultAdapter
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("搜索文件")
            .setView(dialogView)
            .setPositiveButton("搜索", null) // Override below to prevent auto-dismiss
            .setNegativeButton("取消") { _, _ ->
                viewModel.cancelSearch()
            }
            .setOnDismissListener {
                searchResultAdapter = null
                searchProgressBar = null
                searchStatusText = null
                searchDialog = null
            }
            .create()

        searchDialog = dialog

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val query = searchInput.text.toString().trim()
                if (query.isNotEmpty()) {
                    viewModel.searchFiles(query)
                } else {
                    Toast.makeText(this, "请输入搜索关键词", Toast.LENGTH_SHORT).show()
                }
            }
        }

        // Handle keyboard search action
        searchInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                val query = searchInput.text.toString().trim()
                if (query.isNotEmpty()) {
                    viewModel.searchFiles(query)
                }
                true
            } else false
        }

        dialog.show()
        searchInput.requestFocus()
    }

    // ==================== Menu ====================

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_browser, menu)
        menu.findItem(R.id.action_view_mode)?.setIcon(
            if (configManager.isGridView()) R.drawable.ic_view_list else R.drawable.ic_view_grid
        )
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_search -> {
                showSearchDialog()
                true
            }
            R.id.action_view_mode -> {
                val nextGrid = !configManager.isGridView()
                configManager.setGridView(nextGrid)
                applyViewMode(nextGrid)
                invalidateOptionsMenu()
                true
            }
            R.id.action_library -> {
                startActivity(
                    Intent(this, LibraryActivity::class.java).putExtra(
                        LibraryActivity.EXTRA_INITIAL_TAB,
                        LibraryActivity.TAB_FAVORITES
                    )
                )
                true
            }
            R.id.action_offline_library -> {
                startActivity(
                    Intent(this, LibraryActivity::class.java).putExtra(
                        LibraryActivity.EXTRA_INITIAL_TAB,
                        LibraryActivity.TAB_OFFLINE
                    )
                )
                true
            }
            R.id.action_open_local -> {
                openLocalAudio.launch(arrayOf("audio/*"))
                true
            }
            R.id.action_switch_source -> {
                showSwitchSourceDialog()
                true
            }
            R.id.action_settings -> {
                showSettingsDialog()
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    private fun showSwitchSourceDialog() {
        val currentConfig = viewModel.getConfig()
        val presets = ServerConfig.PRESETS
        val labels = presets.map { preset ->
            "${preset.displayName} (${preset.url})"
        }.toTypedArray()

        val checkedIndex = presets.indexOfFirst {
            it.type == currentConfig.type &&
                it.url.trimEnd('/').equals(currentConfig.url.trimEnd('/'), ignoreCase = true)
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("切换在线播放源")
            .setSingleChoiceItems(labels, checkedIndex) { dialog, which ->
                val selected = presets[which]
                dialog.dismiss()
                folderCoverLoader.clearMemoryCache()
                viewModel.switchSource(selected)
                Toast.makeText(this, "已切换到 ${selected.displayName}", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("高级设置") { _, _ ->
                showSettingsDialog()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showSettingsDialog() {
        val dialogView = layoutInflater.inflate(R.layout.dialog_settings, null)
        val config = viewModel.getConfig()

        val btnPresetWebDav = dialogView.findViewById<Button>(R.id.btnPresetWebDav)
        val btnPresetAlist = dialogView.findViewById<Button>(R.id.btnPresetAlist)
        val rgServerType = dialogView.findViewById<RadioGroup>(R.id.rgServerType)
        val rbWebDav = dialogView.findViewById<RadioButton>(R.id.rbWebDav)
        val rbAlist = dialogView.findViewById<RadioButton>(R.id.rbAlist)
        val tilUsername = dialogView.findViewById<TextInputLayout>(R.id.tilUsername)
        val tilPassword = dialogView.findViewById<TextInputLayout>(R.id.tilPassword)
        val urlEdit = dialogView.findViewById<EditText>(R.id.editUrl)
        val usernameEdit = dialogView.findViewById<EditText>(R.id.editUsername)
        val passwordEdit = dialogView.findViewById<EditText>(R.id.editPassword)
        val btnWebViewVerify = dialogView.findViewById<Button>(R.id.btnWebViewVerify)
        val parallelSwitch = dialogView.findViewById<MaterialSwitch>(R.id.switchParallelPlayback)
        val offlinePathText = dialogView.findViewById<TextView>(R.id.tvOfflinePath)
        val changeOfflinePathBtn = dialogView.findViewById<Button>(R.id.btnChangeOfflinePath)
        val storageBtn = dialogView.findViewById<Button>(R.id.btnStorageManagement)

        var selectedName = config.name

        fun updateTypeUi(isAlist: Boolean) {
            tilUsername.hint = if (isAlist) "用户名（游客模式可留空）" else "用户名"
            tilPassword.hint = if (isAlist) "密码（游客模式可留空）" else "密码"
            btnWebViewVerify.visibility = if (isAlist) View.VISIBLE else View.GONE
        }

        if (config.isAlist) {
            rbAlist.isChecked = true
        } else {
            rbWebDav.isChecked = true
        }
        updateTypeUi(config.isAlist)

        urlEdit.setText(config.url)
        usernameEdit.setText(config.username)
        passwordEdit.setText(config.password)
        parallelSwitch.isChecked = configManager.isParallelAudioPlayback()
        offlinePathText.text = offlineManager.getOfflineLocationDisplay()
        pendingOfflinePathText = offlinePathText

        rgServerType.setOnCheckedChangeListener { _, checkedId ->
            updateTypeUi(checkedId == R.id.rbAlist)
        }

        btnPresetWebDav.setOnClickListener {
            val preset = ServerConfig.PRESET_WEBDAV
            selectedName = preset.name
            rbWebDav.isChecked = true
            urlEdit.setText(preset.url)
            usernameEdit.setText(preset.username)
            passwordEdit.setText(preset.password)
        }

        btnPresetAlist.setOnClickListener {
            val preset = ServerConfig.PRESET_ALIST
            selectedName = preset.name
            rbAlist.isChecked = true
            urlEdit.setText(preset.url)
            usernameEdit.setText(preset.username)
            passwordEdit.setText(preset.password)
        }

        btnWebViewVerify.setOnClickListener {
            val targetUrl = urlEdit.text.toString().trim().ifEmpty { ServerConfig.PRESET_ALIST.url }
            showCloudflareVerifyDialog(this, targetUrl, configManager) {
                viewModel.onWebViewVerified(targetUrl)
                Toast.makeText(this, "网页验证信息已保存", Toast.LENGTH_SHORT).show()
            }
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("设置")
            .setView(dialogView)
            .setPositiveButton("保存") { _, _ ->
                val newType = if (rbAlist.isChecked) ServerType.ALIST else ServerType.WEBDAV
                val newUrl = urlEdit.text.toString().trim()
                val newUsername = usernameEdit.text.toString().trim()
                val newPassword = passwordEdit.text.toString().trim()
                val resolvedName = ServerConfig.PRESETS.firstOrNull {
                    it.type == newType && it.url.trimEnd('/').equals(newUrl.trimEnd('/'), ignoreCase = true)
                }?.name ?: if (newType == config.type && newUrl == config.url) selectedName else ""

                val newConfig = ServerConfig(
                    url = newUrl,
                    username = newUsername,
                    password = newPassword,
                    type = newType,
                    name = resolvedName
                )
                val serverChanged = newConfig != config

                val parallelEnabled = parallelSwitch.isChecked
                configManager.setParallelAudioPlayback(parallelEnabled)
                startService(
                    Intent(this, PlayerService::class.java).apply {
                        action = PlayerService.ACTION_UPDATE_AUDIO_FOCUS
                    }
                )

                if (serverChanged) {
                    folderCoverLoader.clearMemoryCache()
                    viewModel.switchSource(newConfig)
                } else {
                    viewModel.saveConfig(newConfig)
                }
            }
            .setNegativeButton("取消", null)
            .create()

        changeOfflinePathBtn.setOnClickListener {
            showOfflineLocationDialog {
                offlinePathText.text = offlineManager.getOfflineLocationDisplay()
            }
        }

        storageBtn.setOnClickListener {
            dialog.dismiss()
            showStorageDialog()
        }

        dialog.setOnDismissListener {
            pendingOfflinePathText = null
        }

        dialog.show()
    }

    private fun showOfflineLocationDialog(onUpdated: () -> Unit) {
        val defaultDir = offlineManager.getDefaultOfflineRootDir().absolutePath
        val externalDir = offlineManager.getExternalAppOfflineDir()?.absolutePath
        val options = buildList {
            add("应用内部存储（默认）\n$defaultDir")
            if (externalDir != null) {
                add("应用外部存储（文件管理器可见）\n$externalDir")
            }
            add("自定义路径（通过系统文件页面选择）")
        }.toTypedArray()

        MaterialAlertDialogBuilder(this)
            .setTitle("选择离线文件位置")
            .setItems(options) { _, which ->
                when {
                    which == 0 -> migrateAndSwitchOfflineLocation(null, onUpdated)
                    externalDir != null && which == 1 -> migrateAndSwitchOfflineLocation(externalDir, onUpdated)
                    else -> openOfflineTree.launch(null)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun migrateAndSwitchOfflineLocation(newLocation: String?, onUpdated: () -> Unit) {
        val oldLocation = configManager.getOfflineDirPath()
        Toast.makeText(this, "正在迁移离线文件...", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val result = offlineManager.migrateOfflineFiles(oldLocation, newLocation)
            result.onSuccess { movedCount ->
                configManager.setOfflineDirPath(newLocation)
                onUpdated()
                val msg = if (movedCount > 0) {
                    "离线位置已更新，已迁移 $movedCount 个文件"
                } else {
                    "离线位置已更新"
                }
                Toast.makeText(this@BrowserActivity, msg, Toast.LENGTH_SHORT).show()
            }.onFailure { e ->
                Toast.makeText(
                    this@BrowserActivity,
                    "迁移失败: ${e.message ?: "无法写入目标位置"}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    @Deprecated("Deprecated in API")
    override fun onBackPressed() {
        if (!viewModel.navigateUp()) {
            super.onBackPressed()
        }
    }
}

