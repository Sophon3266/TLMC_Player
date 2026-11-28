package com.tlmc.player.util

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream

object ArtworkUtils {

    private const val MAX_SESSION_ARTWORK_DIMENSION = 512

    /**
     * 将 MediaMetadata.artworkData 解码为 Bitmap；数据缺失或损坏时返回 null。
     */
    fun decodeArtwork(data: ByteArray?): Bitmap? {
        if (data == null || data.isEmpty()) return null
        return try {
            BitmapFactory.decodeByteArray(data, 0, data.size)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 将封面压缩至 [maxDimension]×[maxDimension] 以内并编码为 JPEG，
     * 避免 MediaSession 跨进程传输过大封面触发 TransactionTooLargeException
     * 或导致华为播控中心不显示封面。
     */
    fun compressArtwork(
        data: ByteArray?,
        maxDimension: Int = MAX_SESSION_ARTWORK_DIMENSION,
        quality: Int = 85
    ): ByteArray? {
        if (data == null || data.isEmpty()) return null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
            val srcWidth = bounds.outWidth
            val srcHeight = bounds.outHeight
            if (srcWidth <= 0 || srcHeight <= 0) return null

            var sampleSize = 1
            while (srcWidth / (sampleSize * 2) >= maxDimension &&
                srcHeight / (sampleSize * 2) >= maxDimension
            ) {
                sampleSize *= 2
            }

            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val decoded = BitmapFactory.decodeByteArray(data, 0, data.size, decodeOpts) ?: return null
            val scaled = if (decoded.width > maxDimension || decoded.height > maxDimension) {
                val scale = maxDimension.toFloat() / maxOf(decoded.width, decoded.height).toFloat()
                val targetW = (decoded.width * scale).toInt().coerceAtLeast(1)
                val targetH = (decoded.height * scale).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(decoded, targetW, targetH, true).also {
                    if (it !== decoded) decoded.recycle()
                }
            } else {
                decoded
            }

            try {
                ByteArrayOutputStream().use { out ->
                    scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
                    out.toByteArray()
                }
            } finally {
                scaled.recycle()
            }
        } catch (_: Exception) {
            null
        }
    }
}
