package com.tlmc.player.data.repository

import android.content.Context
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.tlmc.player.data.model.CustomPlaylist
import com.tlmc.player.data.model.ServerConfig
import com.tlmc.player.data.model.ServerType
import com.tlmc.player.data.model.TrackRecord
import dagger.hilt.android.qualifiers.ApplicationContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 本地音乐库管理：负责红心收藏、自定义歌单与最近播放历史的持久化。
 */
@Singleton
class LibraryManager @Inject constructor(
    @ApplicationContext context: Context,
    private val configManager: ConfigManager
) {
    companion object {
        private const val FILE_NAME = "tlmc_library.json"
        private const val MAX_HISTORY_SIZE = 100
    }

    private val appContext = context.applicationContext
    private val lock = Any()
    private var storageFile: File = resolveStorageFile(configManager.getConfig())

    private var favoritesList = mutableListOf<TrackRecord>()
    private var playlistsList = mutableListOf<CustomPlaylist>()
    private var historyList = mutableListOf<TrackRecord>()

    private val _favorites = MutableLiveData<List<TrackRecord>>(emptyList())
    val favorites: LiveData<List<TrackRecord>> = _favorites

    private val _playlists = MutableLiveData<List<CustomPlaylist>>(emptyList())
    val playlists: LiveData<List<CustomPlaylist>> = _playlists

    private val _history = MutableLiveData<List<TrackRecord>>(emptyList())
    val history: LiveData<List<TrackRecord>> = _history

    init {
        synchronized(lock) {
            loadFromDiskLocked()
        }
        publishAll()
    }

    fun reloadForCurrentSource() {
        var changed = false
        synchronized(lock) {
            val targetFile = resolveStorageFile(configManager.getConfig())
            if (targetFile.absolutePath != storageFile.absolutePath) {
                storageFile = targetFile
                favoritesList = mutableListOf()
                playlistsList = mutableListOf()
                historyList = mutableListOf()
                loadFromDiskLocked()
                changed = true
            }
        }
        if (changed) {
            publishAll()
        }
    }

    private fun resolveStorageFile(config: ServerConfig): File {
        val normalizedUrl = config.url.trim().trimEnd('/').lowercase(Locale.ROOT)
        if (config.type == ServerType.WEBDAV &&
            (normalizedUrl.isEmpty() || normalizedUrl == "https://dav.thdisc.com")
        ) {
            return File(appContext.filesDir, FILE_NAME)
        }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("${config.type.name}|$normalizedUrl".toByteArray(Charsets.UTF_8))
        val shortHash = digest.take(8).joinToString("") { "%02x".format(it) }
        return File(appContext.filesDir, "tlmc_library_$shortHash.json")
    }

    fun isFavorite(key: String): Boolean {
        if (key.isBlank()) return false
        synchronized(lock) {
            return favoritesList.any { it.key == key }
        }
    }

    /** 切换红心收藏状态，返回切换后的收藏状态。 */
    fun toggleFavorite(track: TrackRecord): Boolean {
        val nowFavorite: Boolean
        synchronized(lock) {
            val existingIndex = favoritesList.indexOfFirst { it.key == track.key }
            if (existingIndex >= 0) {
                favoritesList.removeAt(existingIndex)
                nowFavorite = false
            } else {
                favoritesList.add(0, track.copy(timestampMs = System.currentTimeMillis()))
                nowFavorite = true
            }
            saveToDiskLocked()
        }
        publishAll()
        return nowFavorite
    }

    fun removeFavorite(key: String) {
        synchronized(lock) {
            if (favoritesList.removeAll { it.key == key }) {
                saveToDiskLocked()
            }
        }
        publishAll()
    }

    fun moveFavorite(fromIndex: Int, toIndex: Int) {
        synchronized(lock) {
            if (fromIndex !in favoritesList.indices || toIndex !in favoritesList.indices || fromIndex == toIndex) {
                return
            }
            val item = favoritesList.removeAt(fromIndex)
            favoritesList.add(toIndex, item)
            saveToDiskLocked()
        }
        publishAll()
    }

    /** 批量添加到红心收藏，返回新加入的曲目数量。 */
    fun addFavorites(tracks: List<TrackRecord>): Int {
        if (tracks.isEmpty()) return 0
        var addedCount = 0
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val existingKeys = favoritesList.mapTo(HashSet()) { it.key }
            val toAdd = mutableListOf<TrackRecord>()
            for (track in tracks) {
                if (existingKeys.add(track.key)) {
                    toAdd.add(track.copy(timestampMs = now))
                    addedCount++
                }
            }
            if (toAdd.isNotEmpty()) {
                favoritesList.addAll(0, toAdd)
                saveToDiskLocked()
            }
        }
        if (addedCount > 0) publishAll()
        return addedCount
    }

    fun getFavorites(): List<TrackRecord> = synchronized(lock) { favoritesList.toList() }

    fun getPlaylists(): List<CustomPlaylist> = synchronized(lock) { playlistsList.toList() }

    fun createPlaylist(name: String): CustomPlaylist {
        val trimmed = name.trim().ifEmpty { "未命名歌单" }
        val playlist = CustomPlaylist(
            id = UUID.randomUUID().toString(),
            name = trimmed,
            tracks = emptyList()
        )
        synchronized(lock) {
            playlistsList.add(0, playlist)
            saveToDiskLocked()
        }
        publishAll()
        return playlist
    }

    fun deletePlaylist(playlistId: String) {
        synchronized(lock) {
            if (playlistsList.removeAll { it.id == playlistId }) {
                saveToDiskLocked()
            }
        }
        publishAll()
    }

    fun movePlaylist(fromIndex: Int, toIndex: Int) {
        synchronized(lock) {
            if (fromIndex !in playlistsList.indices || toIndex !in playlistsList.indices || fromIndex == toIndex) {
                return
            }
            val item = playlistsList.removeAt(fromIndex)
            playlistsList.add(toIndex, item)
            saveToDiskLocked()
        }
        publishAll()
    }

    fun moveTrackInPlaylist(playlistId: String, fromIndex: Int, toIndex: Int) {
        synchronized(lock) {
            val pIdx = playlistsList.indexOfFirst { it.id == playlistId }
            if (pIdx < 0) return
            val tracks = playlistsList[pIdx].tracks.toMutableList()
            if (fromIndex !in tracks.indices || toIndex !in tracks.indices || fromIndex == toIndex) {
                return
            }
            val item = tracks.removeAt(fromIndex)
            tracks.add(toIndex, item)
            playlistsList[pIdx] = playlistsList[pIdx].copy(tracks = tracks)
            saveToDiskLocked()
        }
        publishAll()
    }

    fun renamePlaylist(playlistId: String, newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) return
        synchronized(lock) {
            val index = playlistsList.indexOfFirst { it.id == playlistId }
            if (index >= 0) {
                playlistsList[index] = playlistsList[index].copy(name = trimmed)
                saveToDiskLocked()
            }
        }
        publishAll()
    }

    /** 将曲目添加到指定歌单（若已存在则不重复添加），返回是否成功添加。 */
    fun addTrackToPlaylist(playlistId: String, track: TrackRecord): Boolean {
        return addTracksToPlaylist(playlistId, listOf(track)) > 0
    }

    /** 批量将曲目添加到指定歌单（自动去重），返回新加入的曲目数量。 */
    fun addTracksToPlaylist(playlistId: String, tracks: List<TrackRecord>): Int {
        if (tracks.isEmpty()) return 0
        var addedCount = 0
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val index = playlistsList.indexOfFirst { it.id == playlistId }
            if (index < 0) return 0
            val current = playlistsList[index]
            val existingKeys = current.tracks.mapTo(HashSet()) { it.key }
            val toAdd = mutableListOf<TrackRecord>()
            for (track in tracks) {
                if (existingKeys.add(track.key)) {
                    toAdd.add(track.copy(timestampMs = now))
                    addedCount++
                }
            }
            if (toAdd.isNotEmpty()) {
                playlistsList[index] = current.copy(tracks = current.tracks + toAdd)
                saveToDiskLocked()
            }
        }
        if (addedCount > 0) publishAll()
        return addedCount
    }

    fun removeTrackFromPlaylist(playlistId: String, trackKey: String) {
        synchronized(lock) {
            val index = playlistsList.indexOfFirst { it.id == playlistId }
            if (index < 0) return
            val current = playlistsList[index]
            val updated = current.tracks.filterNot { it.key == trackKey }
            if (updated.size != current.tracks.size) {
                playlistsList[index] = current.copy(tracks = updated)
                saveToDiskLocked()
            }
        }
        publishAll()
    }

    fun recordHistory(track: TrackRecord) {
        synchronized(lock) {
            historyList.removeAll { it.key == track.key }
            historyList.add(0, track.copy(timestampMs = System.currentTimeMillis()))
            if (historyList.size > MAX_HISTORY_SIZE) {
                historyList = historyList.take(MAX_HISTORY_SIZE).toMutableList()
            }
            saveToDiskLocked()
        }
        publishAll()
    }

    fun clearHistory() {
        synchronized(lock) {
            historyList.clear()
            saveToDiskLocked()
        }
        publishAll()
    }

    fun getHistory(): List<TrackRecord> = synchronized(lock) { historyList.toList() }

    /**
     * 更新已保存曲目的内嵌元数据（如单轨 FLAC 的曲名、艺术家、专辑名）并标记为已解析。
     */
    fun updateTrackMetadata(
        key: String,
        title: String? = null,
        artist: String? = null,
        albumTitle: String? = null,
        metadataResolved: Boolean = true
    ): Boolean {
        if (key.isBlank()) return false
        var changed = false

        fun TrackRecord.applyUpdate(): TrackRecord {
            val newTitle = title?.trim()?.takeIf { it.isNotEmpty() } ?: this.title
            val newArtist = artist?.trim()?.takeIf { it.isNotEmpty() } ?: this.artist
            val newAlbum = if (this.albumTitle.isBlank()) {
                albumTitle?.trim()?.takeIf { it.isNotEmpty() } ?: this.albumTitle
            } else {
                this.albumTitle
            }
            val newResolved = this.metadataResolved || metadataResolved
            if (newTitle == this.title &&
                newArtist == this.artist &&
                newAlbum == this.albumTitle &&
                newResolved == this.metadataResolved
            ) {
                return this
            }
            changed = true
            return copy(
                title = newTitle,
                artist = newArtist,
                albumTitle = newAlbum,
                metadataResolved = newResolved
            )
        }

        synchronized(lock) {
            for (i in favoritesList.indices) {
                if (favoritesList[i].key == key) {
                    favoritesList[i] = favoritesList[i].applyUpdate()
                }
            }
            for (pIdx in playlistsList.indices) {
                val playlist = playlistsList[pIdx]
                var playlistChanged = false
                val updatedTracks = playlist.tracks.map { track ->
                    if (track.key == key) {
                        val updated = track.applyUpdate()
                        if (updated !== track) playlistChanged = true
                        updated
                    } else {
                        track
                    }
                }
                if (playlistChanged) {
                    playlistsList[pIdx] = playlist.copy(tracks = updatedTracks)
                }
            }
            for (i in historyList.indices) {
                if (historyList[i].key == key) {
                    historyList[i] = historyList[i].applyUpdate()
                }
            }
            if (changed) {
                saveToDiskLocked()
            }
        }
        if (changed) {
            publishAll()
        }
        return changed
    }

    private fun loadFromDiskLocked() {
        if (!storageFile.exists()) {
            return
        }
        try {
            val root = JSONObject(storageFile.readText())
            favoritesList = parseTrackArray(root.optJSONArray("favorites"))
            historyList = parseTrackArray(root.optJSONArray("history"))
            val playlistsArr = root.optJSONArray("playlists") ?: JSONArray()
            playlistsList = buildList {
                for (i in 0 until playlistsArr.length()) {
                    playlistsArr.optJSONObject(i)?.let { CustomPlaylist.fromJson(it)?.let(::add) }
                }
            }.toMutableList()
        } catch (_: Exception) {
            favoritesList = mutableListOf()
            playlistsList = mutableListOf()
            historyList = mutableListOf()
        }
    }

    private fun parseTrackArray(array: JSONArray?): MutableList<TrackRecord> {
        if (array == null) return mutableListOf()
        return buildList {
            for (i in 0 until array.length()) {
                array.optJSONObject(i)?.let { TrackRecord.fromJson(it)?.let(::add) }
            }
        }.toMutableList()
    }

    private fun saveToDiskLocked() {
        try {
            val root = JSONObject().apply {
                put("favorites", JSONArray().apply { favoritesList.forEach { put(it.toJson()) } })
                put("playlists", JSONArray().apply { playlistsList.forEach { put(it.toJson()) } })
                put("history", JSONArray().apply { historyList.forEach { put(it.toJson()) } })
            }
            storageFile.writeText(root.toString())
        } catch (_: Exception) {
            // 忽略磁盘写入异常
        }
    }

    private fun publishAll() {
        _favorites.postValue(synchronized(lock) { favoritesList.toList() })
        _playlists.postValue(synchronized(lock) { playlistsList.toList() })
        _history.postValue(synchronized(lock) { historyList.toList() })
    }
}
