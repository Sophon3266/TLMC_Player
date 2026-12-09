package com.tlmc.player.data.remote

import com.tlmc.player.data.model.WebDavFile
import okhttp3.OkHttpClient
import java.io.OutputStream

interface RemoteFileClient {
    suspend fun listFiles(path: String): Result<List<WebDavFile>>
    suspend fun downloadFile(path: String): Result<ByteArray>
    suspend fun downloadFileRange(
        path: String,
        startByte: Long,
        endByteInclusive: Long
    ): Result<ByteArray>
    suspend fun downloadToStream(
        path: String,
        outputStream: OutputStream,
        onProgress: ((downloadedBytes: Long, totalBytes: Long) -> Unit)? = null
    ): Result<Unit>
    fun getAuthenticatedUrl(path: String): String
    fun getOkHttpClientWithAuth(): OkHttpClient
}
