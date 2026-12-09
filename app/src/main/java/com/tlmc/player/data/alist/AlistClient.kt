package com.tlmc.player.data.alist

import android.webkit.CookieManager
import com.tlmc.player.data.model.WebDavFile
import com.tlmc.player.data.remote.RemoteFileClient
import com.tlmc.player.data.repository.ConfigManager
import com.tlmc.player.util.ChineseComparator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.CancellationException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.OutputStream
import java.time.OffsetDateTime
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AlistClient @Inject constructor(
    private val okHttpClient: OkHttpClient,
    private val configManager: ConfigManager,
    private val webViewBridge: AlistWebViewBridge
) : RemoteFileClient {

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val RAW_URL_TTL_MS = 10 * 60 * 1000L
        private const val WEBVIEW_FALLBACK_TTL_MS = 5 * 60 * 1000L
    }

    private data class CachedRawUrl(
        val url: String,
        val expiresAtMs: Long
    )

    private val signCache = ConcurrentHashMap<String, String>()
    private val rawUrlCache = ConcurrentHashMap<String, CachedRawUrl>()
    private val inFlightRawUrls = ConcurrentHashMap<String, CompletableDeferred<String?>>()
    private val rawUrlScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // 仅在 OkHttp 实测被 CF 拦截后短期记忆降级到 WebView，过期后重新探测 OkHttp
    private val webViewApiHosts = ConcurrentHashMap<String, Long>()
    private val tokenMutex = Mutex()

    @Volatile
    private var cachedToken: String? = null

    @Volatile
    private var cachedTokenKey: String? = null

    private val hostAwareClient: OkHttpClient by lazy {
        okHttpClient.newBuilder()
            .addNetworkInterceptor { chain ->
                val request = chain.request()
                val builder = request.newBuilder()
                applyHostHeaders(builder, request.url)
                chain.proceed(builder.build())
            }
            .build()
    }

    fun clearSessionCache() {
        signCache.clear()
        rawUrlCache.clear()
        inFlightRawUrls.clear()
        webViewApiHosts.clear()
        cachedToken = null
        cachedTokenKey = null
        webViewBridge.resetOrigin()
    }

    fun onWebViewVerified(url: String) {
        val normalized = url.trimEnd('/')
        if (normalized.isNotEmpty()) {
            // 验证通过后清除降级标记，优先让多线程 OkHttp 尝试并发请求
            webViewApiHosts.remove(normalized)
        }
        webViewBridge.resetOrigin()
    }

    fun getCachedToken(): String? {
        val config = configManager.getConfig()
        val key = tokenCacheKey(config.url, config.username, config.password)
        return if (cachedTokenKey == key) cachedToken else null
    }

    private fun tokenCacheKey(url: String, username: String, password: String): String {
        return "${url.trimEnd('/')}|$username|$password"
    }

    private fun normalizePath(path: String): String {
        val trimmed = path.trim()
        if (trimmed.isEmpty() || trimmed == "/") return "/"
        val withLeading = if (trimmed.startsWith("/")) trimmed else "/$trimmed"
        return withLeading.trimEnd('/').ifEmpty { "/" }
    }

    private fun baseUrl(): String {
        return configManager.getConfig().url.trimEnd('/')
    }

    private fun configuredHost(): String? {
        return baseUrl().toHttpUrlOrNull()?.host
    }

    private fun applyHostHeaders(builder: Request.Builder, targetUrl: HttpUrl) {
        val alistHost = configuredHost() ?: return
        if (!targetUrl.host.equals(alistHost, ignoreCase = true)) {
            return
        }

        val origin = baseUrl()
        builder.header("Origin", origin)
        builder.header("Referer", "$origin/")
        builder.header("Accept", "application/json, text/plain, */*")

        val cookie = runCatching {
            CookieManager.getInstance().getCookie(targetUrl.toString())
        }.getOrNull()
        if (!cookie.isNullOrBlank()) {
            builder.header("Cookie", cookie)
        }

        val userAgent = configManager.getWebViewUserAgent()
        if (!userAgent.isNullOrBlank()) {
            builder.header("User-Agent", userAgent)
        }

        val token = getCachedToken()
        if (!token.isNullOrBlank()) {
            builder.header("Authorization", token)
        }
    }

    private fun isCloudflareChallenge(response: Response, bodyText: String?): Boolean {
        if (response.code != 403 && response.code != 503) return false
        val mitigated = response.header("cf-mitigated")
        val isCfMitigated = mitigated != null && mitigated.equals("challenge", ignoreCase = true)
        val hasChallengeMarker = bodyText != null && (
            bodyText.contains("_cf_chl_opt", ignoreCase = true) ||
                bodyText.contains("Just a moment", ignoreCase = true) ||
                bodyText.contains("cf-browser-verification", ignoreCase = true)
            )
        return isCfMitigated || hasChallengeMarker
    }

    private fun throwIfCloudflareChallenge(response: Response, bodyText: String? = null) {
        if (isCloudflareChallenge(response, bodyText)) {
            throw CloudflareChallengeException(baseUrl())
        }
    }

    private suspend fun postApiJson(endpointPath: String, payload: String): JSONObject {
        val origin = baseUrl()
        val token = getCachedToken()

        val fallbackUntil = webViewApiHosts[origin]
        if (fallbackUntil != null && fallbackUntil > System.currentTimeMillis()) {
            val bridgeResp = try {
                webViewBridge.postJson(origin, endpointPath, payload, token)
            } catch (e: CloudflareChallengeException) {
                webViewApiHosts.remove(origin)
                throw e
            }
            if (bridgeResp.status !in 200..299) {
                throw Exception("HTTP ${bridgeResp.status}")
            }
            return JSONObject(bridgeResp.body)
        }

        val url = "$origin$endpointPath"
        val request = Request.Builder()
            .url(url)
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        var cfDetected = false
        hostAwareClient.newCall(request).execute().use { response ->
            val bodyStr = response.body?.string().orEmpty()
            if (isCloudflareChallenge(response, bodyStr)) {
                cfDetected = true
            } else {
                if (!response.isSuccessful) {
                    throw Exception("HTTP ${response.code}: ${response.message}")
                }
                return JSONObject(bodyStr)
            }
        }

        if (cfDetected) {
            val existingCookie = runCatching {
                CookieManager.getInstance().getCookie(origin)
            }.getOrNull()
            if (!existingCookie.isNullOrBlank()) {
                webViewApiHosts[origin] = System.currentTimeMillis() + WEBVIEW_FALLBACK_TTL_MS
                val bridgeResp = try {
                    webViewBridge.postJson(origin, endpointPath, payload, token)
                } catch (e: CloudflareChallengeException) {
                    webViewApiHosts.remove(origin)
                    throw e
                }
                if (bridgeResp.status !in 200..299) {
                    throw Exception("HTTP ${bridgeResp.status}")
                }
                return JSONObject(bridgeResp.body)
            }
            throw CloudflareChallengeException(origin)
        }

        throw Exception("Unknown AList API error")
    }

    private suspend fun ensureToken(forceRefresh: Boolean = false): String? {
        val config = configManager.getConfig()
        if (config.username.isBlank() || config.password.isBlank()) {
            return null
        }

        val key = tokenCacheKey(config.url, config.username, config.password)
        if (!forceRefresh && cachedTokenKey == key && !cachedToken.isNullOrBlank()) {
            return cachedToken
        }

        return tokenMutex.withLock {
            if (!forceRefresh && cachedTokenKey == key && !cachedToken.isNullOrBlank()) {
                return@withLock cachedToken
            }

            val payload = JSONObject().apply {
                put("username", config.username)
                put("password", config.password)
            }.toString()

            val json = postApiJson("/api/auth/login", payload)
            val code = json.optInt("code", -1)
            if (code != 200) {
                val msg = json.optString("message", "登录失败")
                throw Exception("AList 登录失败: $msg")
            }
            val token = json.optJSONObject("data")?.optString("token").orEmpty()
            if (token.isNotBlank()) {
                cachedToken = token
                cachedTokenKey = key
                token
            } else {
                null
            }
        }
    }

    override suspend fun listFiles(path: String): Result<List<WebDavFile>> = withContext(Dispatchers.IO) {
        runCatching {
            val normalizedPath = normalizePath(path)
            ensureToken(forceRefresh = false)

            var json = executeFsList(normalizedPath)
            var code = json.optInt("code", -1)
            if (code == 401) {
                val config = configManager.getConfig()
                if (config.username.isNotBlank() && config.password.isNotBlank()) {
                    ensureToken(forceRefresh = true)
                    json = executeFsList(normalizedPath)
                    code = json.optInt("code", -1)
                }
            }

            if (code != 200) {
                val message = json.optString("message", "HTTP/API error $code")
                throw Exception("AList 错误 ($code): $message")
            }

            val data = json.optJSONObject("data") ?: return@runCatching emptyList()
            val contentArray = data.optJSONArray("content") ?: return@runCatching emptyList()
            val files = ArrayList<WebDavFile>(contentArray.length())

            for (i in 0 until contentArray.length()) {
                val item = contentArray.optJSONObject(i) ?: continue
                val name = item.optString("name")
                if (name.isEmpty()) continue

                val isDir = item.optBoolean("is_dir", false)
                val size = item.optLong("size", 0L)
                val sign = item.optString("sign", "")
                val modifiedStr = item.optString("modified", "")

                val fullPath = if (normalizedPath == "/") {
                    "/$name"
                } else {
                    "$normalizedPath/$name"
                }

                if (sign.isNotEmpty()) {
                    signCache[fullPath] = sign
                }

                val lastModified = parseIsoDate(modifiedStr)
                files.add(
                    WebDavFile(
                        name = name,
                        path = fullPath,
                        isDirectory = isDir,
                        size = size,
                        contentType = "",
                        lastModified = lastModified
                    )
                )
            }

            files.sortedWith(
                compareByDescending<WebDavFile> { it.isDirectory }
                    .thenBy(ChineseComparator.create()) { it.name }
            )
        }
    }

    private suspend fun executeFsList(normalizedPath: String): JSONObject {
        val payload = JSONObject().apply {
            put("path", normalizedPath)
            put("password", "")
            put("page", 1)
            put("per_page", 0)
            put("refresh", false)
        }.toString()

        return postApiJson("/api/fs/list", payload)
    }

    private fun parseIsoDate(raw: String): Date? {
        if (raw.isBlank()) return null
        return runCatching {
            Date.from(OffsetDateTime.parse(raw).toInstant())
        }.getOrNull()
    }

    override fun getAuthenticatedUrl(path: String): String {
        val normalizedPath = normalizePath(path)
        val baseHttpUrl = baseUrl().toHttpUrlOrNull()
            ?: return "${baseUrl()}/d$normalizedPath"

        val builder = baseHttpUrl.newBuilder()
            .addPathSegment("d")

        val trimmed = normalizedPath.trimStart('/')
        if (trimmed.isNotEmpty()) {
            trimmed.split('/').forEach { segment ->
                if (segment.isNotEmpty()) {
                    builder.addPathSegment(segment)
                }
            }
        }

        val sign = signCache[normalizedPath]
        if (!sign.isNullOrBlank()) {
            builder.addQueryParameter("sign", sign)
        }

        return builder.build().toString()
    }

    private suspend fun fetchFileInfo(path: String): String? {
        val normalizedPath = normalizePath(path)
        val payload = JSONObject().apply {
            put("path", normalizedPath)
            put("password", "")
        }.toString()

        val json = runCatching { postApiJson("/api/fs/get", payload) }.getOrNull() ?: return null
        if (json.optInt("code", -1) != 200) {
            return null
        }
        val data = json.optJSONObject("data") ?: return null
        val sign = data.optString("sign", "")
        if (sign.isNotBlank()) {
            signCache[normalizedPath] = sign
        }
        val rawUrl = data.optString("raw_url", "").takeIf { it.isNotBlank() }
        if (rawUrl != null) {
            rawUrlCache[normalizedPath] = CachedRawUrl(
                url = rawUrl,
                expiresAtMs = System.currentTimeMillis() + RAW_URL_TTL_MS
            )
        }
        return rawUrl
    }

    suspend fun resolveRawUrl(path: String, forceRefresh: Boolean = false): String? {
        val normalizedPath = normalizePath(path)
        if (!forceRefresh) {
            val cached = rawUrlCache[normalizedPath]
            if (cached != null && cached.expiresAtMs > System.currentTimeMillis()) {
                return cached.url
            }
        } else {
            rawUrlCache.remove(normalizedPath)
        }

        val newDeferred = CompletableDeferred<String?>()
        val existing = inFlightRawUrls.putIfAbsent(normalizedPath, newDeferred)
        if (existing != null) {
            return existing.await()
        }

        rawUrlScope.launch {
            try {
                ensureToken(forceRefresh = false)
                val url = fetchFileInfo(normalizedPath)
                newDeferred.complete(url)
            } catch (_: Throwable) {
                newDeferred.complete(null)
            } finally {
                inFlightRawUrls.remove(normalizedPath, newDeferred)
            }
        }
        return newDeferred.await()
    }

    suspend fun resolveRawUrlForDirectUrl(url: HttpUrl): String? {
        val segments = url.pathSegments
        if (segments.size < 2 || segments.first() != "d") return null
        val decodedPath = "/" + segments.drop(1).filter { it.isNotEmpty() }.joinToString("/")
        return resolveRawUrl(decodedPath)
    }

    private suspend fun resolveTargetUrl(path: String, forceRefresh: Boolean = false): String {
        return resolveRawUrl(path, forceRefresh) ?: getAuthenticatedUrl(path)
    }

    override suspend fun downloadFile(path: String): Result<ByteArray> = withContext(Dispatchers.IO) {
        runCatching {
            ensureToken(forceRefresh = false)
            val targetUrl = resolveTargetUrl(path, forceRefresh = false)
            val request = Request.Builder().url(targetUrl).get().build()

            var shouldFallbackToWebView = false
            hostAwareClient.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    return@runCatching response.body?.bytes() ?: ByteArray(0)
                }
                if (response.code == 403 || response.code == 503) {
                    val errBody = response.body?.string()
                    if (isCloudflareChallenge(response, errBody)) {
                        shouldFallbackToWebView = true
                    } else {
                        val refreshedUrl = resolveTargetUrl(path, forceRefresh = true)
                        if (refreshedUrl != targetUrl) {
                            val retryReq = Request.Builder().url(refreshedUrl).get().build()
                            hostAwareClient.newCall(retryReq).execute().use { retryResp ->
                                if (retryResp.isSuccessful) {
                                    return@runCatching retryResp.body?.bytes() ?: ByteArray(0)
                                }
                                if (isCloudflareChallenge(retryResp, retryResp.body?.string())) {
                                    shouldFallbackToWebView = true
                                } else {
                                    throw Exception("HTTP ${retryResp.code}: ${retryResp.message}")
                                }
                            }
                        } else {
                            throw Exception("HTTP ${response.code}: ${response.message}")
                        }
                    }
                } else {
                    throw Exception("HTTP ${response.code}: ${response.message}")
                }
            }

            if (shouldFallbackToWebView) {
                return@runCatching webViewBridge.fetchBytes(
                    baseUrl = baseUrl(),
                    targetUrl = getAuthenticatedUrl(path),
                    rangeHeader = null,
                    authToken = getCachedToken()
                )
            }
            ByteArray(0)
        }
    }

    override suspend fun downloadFileRange(
        path: String,
        startByte: Long,
        endByteInclusive: Long
    ): Result<ByteArray> = withContext(Dispatchers.IO) {
        runCatching {
            ensureToken(forceRefresh = false)
            val targetUrl = resolveTargetUrl(path, forceRefresh = false)
            val rangeHeader = "bytes=$startByte-$endByteInclusive"
            val request = Request.Builder()
                .url(targetUrl)
                .get()
                .header("Range", rangeHeader)
                .build()

            var shouldFallbackToWebView = false
            hostAwareClient.newCall(request).execute().use { response ->
                if (response.isSuccessful || response.code == 206) {
                    return@runCatching readUpToMaxBytes(response, startByte, endByteInclusive)
                }
                if (response.code == 403 || response.code == 503) {
                    val errBody = response.body?.string()
                    if (isCloudflareChallenge(response, errBody)) {
                        shouldFallbackToWebView = true
                    } else {
                        val refreshedUrl = resolveTargetUrl(path, forceRefresh = true)
                        if (refreshedUrl != targetUrl) {
                            val retryReq = Request.Builder()
                                .url(refreshedUrl)
                                .get()
                                .header("Range", rangeHeader)
                                .build()
                            hostAwareClient.newCall(retryReq).execute().use { retryResp ->
                                if (retryResp.isSuccessful || retryResp.code == 206) {
                                    return@runCatching readUpToMaxBytes(retryResp, startByte, endByteInclusive)
                                }
                                if (isCloudflareChallenge(retryResp, retryResp.body?.string())) {
                                    shouldFallbackToWebView = true
                                } else {
                                    throw Exception("HTTP ${retryResp.code}: ${retryResp.message}")
                                }
                            }
                        } else {
                            throw Exception("HTTP ${response.code}: ${response.message}")
                        }
                    }
                } else {
                    throw Exception("HTTP ${response.code}: ${response.message}")
                }
            }

            if (shouldFallbackToWebView) {
                return@runCatching webViewBridge.fetchBytes(
                    baseUrl = baseUrl(),
                    targetUrl = getAuthenticatedUrl(path),
                    rangeHeader = rangeHeader,
                    authToken = getCachedToken()
                )
            }
            ByteArray(0)
        }
    }

    private fun readUpToMaxBytes(
        response: Response,
        startByte: Long,
        endByteInclusive: Long
    ): ByteArray {
        val maxLen = (endByteInclusive - startByte + 1).toInt().coerceAtLeast(1)
        val stream = response.body?.byteStream() ?: return ByteArray(0)
        val buffer = ByteArray(maxLen)
        var totalRead = 0
        stream.use { input ->
            while (totalRead < maxLen) {
                val read = input.read(buffer, totalRead, maxLen - totalRead)
                if (read <= 0) break
                totalRead += read
            }
        }
        return if (totalRead == maxLen) buffer else buffer.copyOf(totalRead)
    }

    override suspend fun downloadToStream(
        path: String,
        outputStream: OutputStream,
        onProgress: ((downloadedBytes: Long, totalBytes: Long) -> Unit)?
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            currentCoroutineContext().ensureActive()
            ensureToken(forceRefresh = false)
            val targetUrl = resolveTargetUrl(path, forceRefresh = false)
            val request = Request.Builder().url(targetUrl).get().build()

            val call = hostAwareClient.newCall(request)
            val cancelHandle = currentCoroutineContext().job.invokeOnCompletion {
                call.cancel()
            }
            try {
                call.execute().use { response ->
                    if (response.isSuccessful) {
                        copyStreamCancellable(response, outputStream, onProgress)
                        return@withContext Result.success(Unit)
                    }
                    if (response.code == 403 || response.code == 503) {
                        val errBody = response.body?.string()
                        throwIfCloudflareChallenge(response, errBody)
                    }
                    if (response.code != 401 && response.code != 403) {
                        throw Exception("HTTP ${response.code}: ${response.message}")
                    }
                }
            } finally {
                cancelHandle.dispose()
            }

            currentCoroutineContext().ensureActive()
            val retryUrl = resolveTargetUrl(path, forceRefresh = true)
            val retryRequest = Request.Builder().url(retryUrl).get().build()
            val retryCall = hostAwareClient.newCall(retryRequest)
            val retryCancelHandle = currentCoroutineContext().job.invokeOnCompletion {
                retryCall.cancel()
            }
            try {
                retryCall.execute().use { retryResponse ->
                    if (!retryResponse.isSuccessful) {
                        val errBody = if (retryResponse.code == 403 || retryResponse.code == 503) {
                            retryResponse.body?.string()
                        } else {
                            null
                        }
                        throwIfCloudflareChallenge(retryResponse, errBody)
                        throw Exception("HTTP ${retryResponse.code}: ${retryResponse.message}")
                    }
                    copyStreamCancellable(retryResponse, outputStream, onProgress)
                }
            } finally {
                retryCancelHandle.dispose()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    private suspend fun copyStreamCancellable(
        response: Response,
        outputStream: OutputStream,
        onProgress: ((downloadedBytes: Long, totalBytes: Long) -> Unit)?
    ) {
        val ctx = currentCoroutineContext()
        val body = response.body ?: return
        val totalBytes = body.contentLength()
        var downloadedBytes = 0L
        var lastReportAt = 0L
        body.byteStream().use { input ->
            outputStream.use { output ->
                val buffer = ByteArray(8192)
                while (true) {
                    ctx.ensureActive()
                    val read = input.read(buffer)
                    if (read <= 0) break
                    output.write(buffer, 0, read)
                    downloadedBytes += read
                    if (onProgress != null) {
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (now - lastReportAt >= 500L) {
                            lastReportAt = now
                            onProgress(downloadedBytes, totalBytes)
                        }
                    }
                }
                onProgress?.invoke(downloadedBytes, totalBytes)
            }
        }
    }

    override fun getOkHttpClientWithAuth(): OkHttpClient {
        return hostAwareClient
    }
}
