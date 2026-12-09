package com.tlmc.player.ui.browser

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tlmc.player.data.alist.CloudflareChallengeException
import com.tlmc.player.data.model.ServerConfig
import com.tlmc.player.data.model.TrackRecord
import com.tlmc.player.data.model.WebDavFile
import com.tlmc.player.data.model.toTrackRecords
import com.tlmc.player.data.repository.ConfigManager
import com.tlmc.player.data.repository.LibraryManager
import com.tlmc.player.data.repository.OfflineManager
import com.tlmc.player.data.repository.WebDavRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import javax.inject.Inject
import kotlinx.coroutines.currentCoroutineContext

@HiltViewModel
class BrowserViewModel @Inject constructor(
    private val repository: WebDavRepository,
    private val configManager: ConfigManager,
    private val libraryManager: LibraryManager,
    private val offlineManager: OfflineManager
) : ViewModel() {

    private val _files = MutableLiveData<List<WebDavFile>>(emptyList())
    val files: LiveData<List<WebDavFile>> = _files

    private val _directoryFiles = MutableLiveData<List<WebDavFile>>(emptyList())
    val directoryFiles: LiveData<List<WebDavFile>> = _directoryFiles

    private val _isLoading = MutableLiveData(false)
    val isLoading: LiveData<Boolean> = _isLoading

    private val _currentPath = MutableLiveData("/")
    val currentPath: LiveData<String> = _currentPath

    private val _error = MutableLiveData<String?>()
    val error: LiveData<String?> = _error

    private val _cloudflareChallengeUrl = MutableLiveData<String?>()
    val cloudflareChallengeUrl: LiveData<String?> = _cloudflareChallengeUrl

    private val pathHistory = mutableListOf<String>()

    // Search
    private val _searchResults = MutableLiveData<List<WebDavFile>>(emptyList())
    val searchResults: LiveData<List<WebDavFile>> = _searchResults

    private val _isSearching = MutableLiveData(false)
    val isSearching: LiveData<Boolean> = _isSearching

    private val _searchStatus = MutableLiveData<String?>()
    val searchStatus: LiveData<String?> = _searchStatus

    // Download
    private val _downloadResult = MutableLiveData<Result<String>?>()
    val downloadResult: LiveData<Result<String>?> = _downloadResult

    private var searchJob: Job? = null

    companion object {
        private const val MAX_SEARCH_RESULTS = 200
        private const val MAX_CONCURRENT_REQUESTS = 32
        private const val MAX_ALIST_CONCURRENT_REQUESTS = 5
    }

    fun loadDirectory(path: String, forceRefresh: Boolean = false) {
        viewModelScope.launch {
            _isLoading.value = true
            _error.value = null

            val result = repository.listFiles(path, forceRefresh = forceRefresh)
            result.onSuccess { files ->
                _files.value = files
                _directoryFiles.value = files
                if (_currentPath.value != path) {
                    _currentPath.value?.let { pathHistory.add(it) }
                }
                _currentPath.value = path
            }.onFailure { e ->
                if (e is CloudflareChallengeException) {
                    _cloudflareChallengeUrl.value = e.challengeUrl
                } else {
                    _error.value = "加载失败: ${e.message}"
                }
            }

            _isLoading.value = false
        }
    }

    fun refresh() {
        _currentPath.value?.let { loadDirectory(it, forceRefresh = true) }
    }

    fun navigateUp(): Boolean {
        if (pathHistory.isNotEmpty()) {
            val previousPath = pathHistory.removeAt(pathHistory.size - 1)
            _currentPath.value = previousPath
            viewModelScope.launch {
                _isLoading.value = true
                val result = repository.listFiles(previousPath)
                result.onSuccess { files ->
                    _files.value = files
                    _directoryFiles.value = files
                }.onFailure { e ->
                    if (e is CloudflareChallengeException) {
                        _cloudflareChallengeUrl.value = e.challengeUrl
                    } else {
                        _error.value = "加载失败: ${e.message}"
                    }
                }
                _isLoading.value = false
            }
            return true
        }

        val currentPath = _currentPath.value ?: return false
        if (currentPath != "/" && currentPath.isNotEmpty()) {
            val parentPath = com.tlmc.player.util.FileUtils.getParentPath(currentPath)
            loadDirectory(parentPath)
            return true
        }

        return false
    }

    // ==================== Search ====================

    fun searchFiles(query: String) {
        searchJob?.cancel()
        searchJob = null
        _searchResults.value = emptyList()
        _isSearching.value = true
        _searchStatus.value = "正在搜索..."

        val basePath = _currentPath.value ?: "/"
        val maxConcurrent = if (configManager.getConfig().isAlist) {
            MAX_ALIST_CONCURRENT_REQUESTS
        } else {
            MAX_CONCURRENT_REQUESTS
        }
        val job = viewModelScope.launch {
            val results = mutableListOf<WebDavFile>()
            val semaphore = Semaphore(maxConcurrent)
            try {
                searchRecursiveParallel(basePath, query.lowercase(), results, semaphore)
                _searchStatus.value = "搜索完成，找到 ${results.size} 个结果"
            } catch (e: kotlinx.coroutines.CancellationException) {
                _searchStatus.value = "搜索已取消，找到 ${results.size} 个结果"
                throw e
            } catch (e: Exception) {
                _searchStatus.value = "搜索出错: ${e.message}"
            } finally {
                _isSearching.value = false
            }
        }
        searchJob = job
    }

    private suspend fun searchRecursiveParallel(
        path: String,
        query: String,
        results: MutableList<WebDavFile>,
        semaphore: Semaphore
    ) {
        // Use currentCoroutineContext().ensureActive() to check the CURRENT coroutine's state,
        // not the searchJob field which may point to an old cancelled job.
        currentCoroutineContext().ensureActive()
        if (results.size >= MAX_SEARCH_RESULTS) return

        val fileList = semaphore.withPermit {
            repository.listFiles(path).getOrNull()
        } ?: return

        val subdirs = mutableListOf<WebDavFile>()

        for (file in fileList) {
            currentCoroutineContext().ensureActive()
            if (results.size >= MAX_SEARCH_RESULTS) {
                _searchStatus.value = "已达到最大结果数 ($MAX_SEARCH_RESULTS)"
                return
            }

            if (file.name.lowercase().contains(query)) {
                results.add(file)
                _searchResults.value = results.toList()
            }

            if (file.isDirectory) {
                subdirs.add(file)
            }
        }

        // Search subdirectories in parallel for significant speedup
        if (subdirs.isNotEmpty()) {
            _searchStatus.value = "正在搜索 (已找到 ${results.size} 个)"
            coroutineScope {
                for (dir in subdirs) {
                    launch {
                        searchRecursiveParallel(dir.path, query, results, semaphore)
                    }
                }
            }
        }
    }

    fun cancelSearch() {
        searchJob?.cancel()
        searchJob = null
        _isSearching.value = false
    }

    // ==================== Utility ====================

    fun downloadFileToLocal(file: WebDavFile, context: android.content.Context) {
        val appContext = context.applicationContext
        var createdUri: android.net.Uri? = null
        var createdLocalFile: java.io.File? = null

        lateinit var downloadJob: Job
        downloadJob = viewModelScope.launch(Dispatchers.IO) {
            com.tlmc.player.util.DownloadNotificationHelper.showProgress(
                context = appContext,
                notificationId = com.tlmc.player.util.DownloadNotificationHelper.NOTIFICATION_ID_SINGLE,
                title = "正在下载：${file.name}",
                content = "下载中...",
                progress = 0,
                max = 0,
                indeterminate = true
            )
            try {
                val outputStream: java.io.OutputStream = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                    val contentValues = android.content.ContentValues().apply {
                        put(android.provider.MediaStore.Downloads.DISPLAY_NAME, file.name)
                        put(android.provider.MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
                        put(android.provider.MediaStore.Downloads.RELATIVE_PATH, "Download/TLMC")
                    }
                    val uri = appContext.contentResolver.insert(
                        android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, contentValues
                    ) ?: run {
                        _downloadResult.postValue(Result.failure(Exception("无法创建下载文件")))
                        return@launch
                    }
                    createdUri = uri
                    appContext.contentResolver.openOutputStream(uri)
                        ?: run {
                            runCatching { appContext.contentResolver.delete(uri, null, null) }
                            _downloadResult.postValue(Result.failure(Exception("无法打开输出流")))
                            return@launch
                        }
                } else {
                    val dir = java.io.File(
                        android.os.Environment.getExternalStoragePublicDirectory(
                            android.os.Environment.DIRECTORY_DOWNLOADS
                        ), "TLMC"
                    )
                    if (!dir.exists()) dir.mkdirs()
                    val localFile = java.io.File(dir, file.name)
                    createdLocalFile = localFile
                    java.io.FileOutputStream(localFile)
                }

                var lastSampleBytes = 0L
                var lastSampleTimeMs = android.os.SystemClock.elapsedRealtime()
                val result = repository.downloadFileToStream(
                    path = file.path,
                    outputStream = outputStream
                ) { downloaded, streamTotal ->
                    val now = android.os.SystemClock.elapsedRealtime()
                    val deltaMs = (now - lastSampleTimeMs).coerceAtLeast(1L)
                    val deltaBytes = (downloaded - lastSampleBytes).coerceAtLeast(0L)
                    val speed = deltaBytes * 1000L / deltaMs
                    lastSampleBytes = downloaded
                    lastSampleTimeMs = now

                    val total = if (streamTotal > 0L) streamTotal else file.size
                    val percent = if (total > 0L) {
                        ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                    } else {
                        0
                    }
                    val transferInfo = com.tlmc.player.util.DownloadNotificationHelper.formatTransferContent(
                        downloadedBytes = downloaded,
                        totalBytes = total,
                        speedBytesPerSec = speed
                    )
                    com.tlmc.player.util.DownloadNotificationHelper.showProgress(
                        context = appContext,
                        notificationId = com.tlmc.player.util.DownloadNotificationHelper.NOTIFICATION_ID_SINGLE,
                        title = "正在下载：${file.name}",
                        content = transferInfo,
                        progress = percent,
                        max = 100,
                        indeterminate = total <= 0L,
                        expandedText = "文件：${file.name}\n进度：$percent% · $transferInfo"
                    )
                }
                runCatching { outputStream.close() }

                result.onSuccess {
                    com.tlmc.player.util.DownloadNotificationHelper.showCompleted(
                        context = appContext,
                        notificationId = com.tlmc.player.util.DownloadNotificationHelper.NOTIFICATION_ID_SINGLE,
                        title = "下载完成：${file.name}",
                        content = "已保存到 Download/TLMC/${file.name}"
                    )
                    _downloadResult.postValue(Result.success("Download/TLMC/${file.name}"))
                }.onFailure { e ->
                    createdUri?.let { runCatching { appContext.contentResolver.delete(it, null, null) } }
                    createdLocalFile?.let { runCatching { if (it.exists()) it.delete() } }
                    com.tlmc.player.util.DownloadNotificationHelper.showCompleted(
                        context = appContext,
                        notificationId = com.tlmc.player.util.DownloadNotificationHelper.NOTIFICATION_ID_SINGLE,
                        title = "下载失败：${file.name}",
                        content = e.message ?: "下载失败"
                    )
                    _downloadResult.postValue(Result.failure(e))
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                createdUri?.let { runCatching { appContext.contentResolver.delete(it, null, null) } }
                createdLocalFile?.let { runCatching { if (it.exists()) it.delete() } }
                com.tlmc.player.util.DownloadNotificationHelper.cancel(
                    appContext,
                    com.tlmc.player.util.DownloadNotificationHelper.NOTIFICATION_ID_SINGLE
                )
                throw e
            } catch (e: Exception) {
                createdUri?.let { runCatching { appContext.contentResolver.delete(it, null, null) } }
                createdLocalFile?.let { runCatching { if (it.exists()) it.delete() } }
                com.tlmc.player.util.DownloadNotificationHelper.showCompleted(
                    context = appContext,
                    notificationId = com.tlmc.player.util.DownloadNotificationHelper.NOTIFICATION_ID_SINGLE,
                    title = "下载失败：${file.name}",
                    content = e.message ?: "下载失败"
                )
                _downloadResult.postValue(Result.failure(e))
            } finally {
                offlineManager.clearSingleDownload(downloadJob)
            }
        }
        offlineManager.registerSingleDownload(downloadJob) {
            createdUri?.let { runCatching { appContext.contentResolver.delete(it, null, null) } }
            createdLocalFile?.let { runCatching { if (it.exists()) it.delete() } }
        }
    }

    fun clearDownloadResult() {
        _downloadResult.value = null
    }

    fun getFileUrl(path: String): String {
        return repository.getFileUrl(path)
    }

    suspend fun loadEmbeddedFlacCue(flacPath: String): com.tlmc.player.data.model.CueSheet? {
        return repository.loadEmbeddedFlacCueSheet(flacPath).getOrNull()
    }

    suspend fun loadCueTrackRecords(
        file: WebDavFile,
        directoryFiles: List<WebDavFile>,
        directoryPath: String
    ): Result<List<TrackRecord>> {
        return if (file.isCue) {
            repository.loadCueSheet(file.path).map { cueSheet ->
                if (cueSheet.tracks.isEmpty()) return@map emptyList()
                val audioFiles = directoryFiles.filter { !it.isDirectory && it.isAudio }
                val matchedAudio = audioFiles.firstOrNull {
                    it.name.equals(cueSheet.file, ignoreCase = true)
                } ?: audioFiles.firstOrNull {
                    it.nameWithoutExtension.equals(file.nameWithoutExtension, ignoreCase = true)
                } ?: audioFiles.singleOrNull()
                val audioPath = matchedAudio?.path
                    ?: "${directoryPath.trimEnd('/')}/${cueSheet.file}"
                cueSheet.toTrackRecords(
                    audioUri = repository.getFileUrl(audioPath),
                    keyPrefix = audioPath,
                    directoryPath = directoryPath,
                    fallbackAlbumTitle = file.nameWithoutExtension
                )
            }
        } else if (file.extension == "flac") {
            repository.loadEmbeddedFlacCueSheet(file.path).map { cueSheet ->
                if (cueSheet == null || cueSheet.tracks.isEmpty()) {
                    emptyList()
                } else {
                    cueSheet.toTrackRecords(
                        audioUri = repository.getFileUrl(file.path),
                        keyPrefix = file.path,
                        directoryPath = directoryPath,
                        fallbackAlbumTitle = file.nameWithoutExtension
                    )
                }
            }
        } else {
            Result.success(emptyList())
        }
    }

    suspend fun collectDirectoryAudioRecords(dir: WebDavFile): List<com.tlmc.player.data.model.TrackRecord> {
        val visited = HashSet<String>()
        return collectDirectoryAudioRecordsInternal(dir.path, dir.name, visited, depth = 0)
    }

    private suspend fun collectDirectoryAudioRecordsInternal(
        dirPath: String,
        dirName: String,
        visited: MutableSet<String>,
        depth: Int
    ): List<com.tlmc.player.data.model.TrackRecord> = coroutineScope {
        if (depth > 3 || !visited.add(dirPath)) return@coroutineScope emptyList()
        val entries = repository.listFiles(dirPath).getOrNull() ?: return@coroutineScope emptyList()
        val audioFiles = entries.filter { !it.isDirectory && it.isAudio }
        val cueFiles = entries.filter { !it.isDirectory && it.isCue }
        val subDirs = entries.filter { it.isDirectory }
        val result = mutableListOf<com.tlmc.player.data.model.TrackRecord>()
        val coveredAudioPaths = HashSet<String>()

        for (cueFile in cueFiles) {
            val cueSheet = repository.loadCueSheet(cueFile.path).getOrNull() ?: continue
            if (cueSheet.tracks.isEmpty()) continue
            val matchedAudio = audioFiles.firstOrNull {
                it.name.equals(cueSheet.file, ignoreCase = true)
            } ?: audioFiles.firstOrNull {
                it.nameWithoutExtension.equals(cueFile.nameWithoutExtension, ignoreCase = true)
            } ?: audioFiles.singleOrNull()
            if (matchedAudio != null) {
                coveredAudioPaths.add(matchedAudio.path)
                val url = repository.getFileUrl(matchedAudio.path)
                result.addAll(
                    cueSheet.toTrackRecords(
                        audioUri = url,
                        keyPrefix = matchedAudio.path,
                        directoryPath = dirPath,
                        fallbackAlbumTitle = dirName
                    )
                )
            }
        }

        val semaphore = Semaphore(4)
        val remainingAudioRecords = audioFiles
            .filter { it.path !in coveredAudioPaths }
            .map { audio ->
                async {
                    val url = repository.getFileUrl(audio.path)
                    var title = audio.nameWithoutExtension.ifEmpty { audio.name }
                    var artist = ""
                    var albumTitle = dirName
                    var metadataResolved = false
                    if (audio.extension == "flac") {
                        val headerResult = semaphore.withPermit {
                            repository.loadFlacCueAndMetadata(audio.path)
                        }
                        val (embedded, flacMeta) = headerResult.getOrNull() ?: (null to null)
                        if (embedded != null && embedded.tracks.size > 1) {
                            return@async embedded.toTrackRecords(
                                audioUri = url,
                                keyPrefix = audio.path,
                                directoryPath = dirPath,
                                fallbackAlbumTitle = dirName
                            )
                        }
                        if (flacMeta != null) {
                            if (flacMeta.title.isNotBlank()) title = flacMeta.title
                            if (flacMeta.artist.isNotBlank()) artist = flacMeta.artist
                            if (flacMeta.album.isNotBlank()) albumTitle = flacMeta.album
                        }
                        metadataResolved = headerResult.isSuccess
                    }
                    listOf(
                        com.tlmc.player.data.model.TrackRecord(
                            key = audio.path,
                            mediaId = audio.path,
                            uri = url,
                            title = title,
                            artist = artist,
                            albumTitle = albumTitle,
                            directoryPath = dirPath,
                            metadataResolved = metadataResolved
                        )
                    )
                }
            }
            .awaitAll()
            .flatten()

        result.addAll(remainingAudioRecords)

        for (subDir in subDirs) {
            result.addAll(
                collectDirectoryAudioRecordsInternal(
                    dirPath = subDir.path,
                    dirName = subDir.name,
                    visited = visited,
                    depth = depth + 1
                )
            )
        }

        result
    }

    fun getConfig(): ServerConfig = configManager.getConfig()

    fun saveConfig(config: ServerConfig) {
        configManager.saveConfig(config)
    }

    fun switchSource(config: ServerConfig) {
        configManager.saveConfig(config)
        repository.clearSourceCaches()
        libraryManager.reloadForCurrentSource()
        pathHistory.clear()
        _files.value = emptyList()
        _directoryFiles.value = emptyList()
        _currentPath.value = "/"
        loadDirectory("/")
    }

    fun clearCloudflareChallenge() {
        _cloudflareChallengeUrl.value = null
    }

    fun onWebViewVerified(url: String) {
        repository.onWebViewVerified(url)
    }

    fun clearError() {
        _error.value = null
    }
}

