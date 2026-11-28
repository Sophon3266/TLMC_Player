package com.tlmc.player.ui.browser

import android.content.Context
import android.graphics.Bitmap
import android.util.LruCache
import com.tlmc.player.data.model.WebDavFile
import com.tlmc.player.data.repository.OfflineManager
import com.tlmc.player.data.repository.WebDavRepository
import com.tlmc.player.util.ArtworkUtils
import com.tlmc.player.util.TiffDecoder
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 异步加载并缓存 WebDAV 专辑目录封面与单张图片缩略图。
 */
@Singleton
class FolderCoverLoader @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repository: WebDavRepository,
    private val offlineManager: OfflineManager
) {
    companion object {
        private val COVER_PRIORITY = listOf("folder", "album", "cover", "front", "albumart", "artwork")
        private const val NO_COVER_SENTINEL = "__NO_COVER__"
        private const val MAX_CONCURRENT_LOOKUPS = 6
        private const val THUMBNAIL_MAX_DIMENSION = 320

        /**
         * 从目录文件列表中按优先级查找常见专辑封面图片（folder/album/cover 等）。
         */
        fun findPreferredCover(files: List<WebDavFile>): WebDavFile? {
            val images = files.filter { !it.isDirectory && it.isImage }
            if (images.isEmpty()) return null
            for (name in COVER_PRIORITY) {
                val match = images.firstOrNull {
                    it.nameWithoutExtension.equals(name, ignoreCase = true)
                }
                if (match != null) return match
            }
            return null
        }
    }

    private val memoryCache = LruCache<String, String>(512)
    private val imageMemoryCache = LruCache<String, String>(512)
    private val inFlightImages = ConcurrentHashMap<String, CompletableDeferred<File?>>()
    private val semaphore = Semaphore(MAX_CONCURRENT_LOOKUPS)

    suspend fun getCoverFile(dirPath: String): File? {
        val cached = memoryCache.get(dirPath)
        if (cached == NO_COVER_SENTINEL) return null
        if (cached != null) {
            val file = File(cached)
            if (file.exists()) return file
        }

        val diskFile = File(offlineManager.getFolderCoverCacheDir(), "${md5(dirPath)}.img")
        if (diskFile.exists() && diskFile.length() > 0) {
            memoryCache.put(dirPath, diskFile.absolutePath)
            return diskFile
        }

        val noCoverMarker = File(offlineManager.getFolderCoverCacheDir(), "${md5(dirPath)}.none")
        if (noCoverMarker.exists()) {
            memoryCache.put(dirPath, NO_COVER_SENTINEL)
            return null
        }

        return withContext(Dispatchers.IO) {
            semaphore.withPermit {
                // 二次检查，避免并发重复请求
                if (diskFile.exists() && diskFile.length() > 0) {
                    memoryCache.put(dirPath, diskFile.absolutePath)
                    return@withPermit diskFile
                }

                val entries = repository.listFiles(dirPath).getOrNull() ?: return@withPermit null
                val coverEntry = findPreferredCover(entries)
                    ?: entries.firstOrNull { file -> !file.isDirectory && file.isImage }

                if (coverEntry == null) {
                    try {
                        noCoverMarker.createNewFile()
                    } catch (_: Exception) {
                        // 忽略标记写入失败
                    }
                    memoryCache.put(dirPath, NO_COVER_SENTINEL)
                    return@withPermit null
                }

                val bytes = repository.downloadFile(coverEntry.path).getOrNull()
                val thumbBytes = encodeThumbnail(bytes, coverEntry.path)
                if (thumbBytes != null && thumbBytes.isNotEmpty()) {
                    try {
                        diskFile.writeBytes(thumbBytes)
                        memoryCache.put(dirPath, diskFile.absolutePath)
                        return@withPermit diskFile
                    } catch (_: Exception) {
                        return@withPermit null
                    }
                }
                null
            }
        }
    }

    /**
     * 下载并生成指定 WebDAV 图片文件的缩略图缓存文件（同路径并发请求自动去重，支持 TIFF）。
     */
    suspend fun getImageThumbnailFile(imagePath: String): File? {
        val cached = imageMemoryCache.get(imagePath)
        if (cached == NO_COVER_SENTINEL) return null
        if (cached != null) {
            val file = File(cached)
            if (file.exists()) return file
        }

        val diskFile = File(offlineManager.getFolderCoverCacheDir(), "thumb_${md5(imagePath)}.jpg")
        if (diskFile.exists() && diskFile.length() > 0) {
            imageMemoryCache.put(imagePath, diskFile.absolutePath)
            return diskFile
        }

        val newDeferred = CompletableDeferred<File?>()
        val existing = inFlightImages.putIfAbsent(imagePath, newDeferred)
        if (existing != null) {
            return existing.await()
        }

        return try {
            val result = withContext(Dispatchers.IO) {
                semaphore.withPermit {
                    if (diskFile.exists() && diskFile.length() > 0) {
                        imageMemoryCache.put(imagePath, diskFile.absolutePath)
                        return@withPermit diskFile
                    }
                    val bytes = repository.downloadFile(imagePath).getOrNull()
                    val thumbBytes = encodeThumbnail(bytes, imagePath)
                    if (thumbBytes != null && thumbBytes.isNotEmpty()) {
                        try {
                            diskFile.writeBytes(thumbBytes)
                            imageMemoryCache.put(imagePath, diskFile.absolutePath)
                            return@withPermit diskFile
                        } catch (_: Exception) {
                            return@withPermit null
                        }
                    }
                    null
                }
            }
            newDeferred.complete(result)
            result
        } catch (t: Throwable) {
            newDeferred.complete(null)
            throw t
        } finally {
            inFlightImages.remove(imagePath, newDeferred)
        }
    }

    private fun encodeThumbnail(rawBytes: ByteArray?, path: String): ByteArray? {
        if (rawBytes == null || rawBytes.isEmpty()) return null
        ArtworkUtils.compressArtwork(rawBytes, maxDimension = THUMBNAIL_MAX_DIMENSION, quality = 82)
            ?.let { return it }

        val lower = path.lowercase(Locale.ROOT)
        if (lower.endsWith(".tif") || lower.endsWith(".tiff") || TiffDecoder.looksLikeTiff(rawBytes)) {
            val tiffBitmap = try {
                TiffDecoder.decode(rawBytes)
            } catch (_: Exception) {
                null
            } ?: return null

            val scaled = if (tiffBitmap.width > THUMBNAIL_MAX_DIMENSION || tiffBitmap.height > THUMBNAIL_MAX_DIMENSION) {
                val scale = THUMBNAIL_MAX_DIMENSION.toFloat() / maxOf(tiffBitmap.width, tiffBitmap.height).toFloat()
                val targetW = (tiffBitmap.width * scale).toInt().coerceAtLeast(1)
                val targetH = (tiffBitmap.height * scale).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(tiffBitmap, targetW, targetH, true).also {
                    if (it !== tiffBitmap) tiffBitmap.recycle()
                }
            } else {
                tiffBitmap
            }

            return try {
                ByteArrayOutputStream().use { out ->
                    scaled.compress(Bitmap.CompressFormat.JPEG, 82, out)
                    out.toByteArray()
                }
            } catch (_: Exception) {
                null
            } finally {
                scaled.recycle()
            }
        }
        return null
    }

    fun clearMemoryCache() {
        memoryCache.evictAll()
        imageMemoryCache.evictAll()
    }

    private fun md5(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }
}
