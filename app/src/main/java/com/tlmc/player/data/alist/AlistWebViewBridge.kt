package com.tlmc.player.data.alist

import android.annotation.SuppressLint
import android.content.Context
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import com.tlmc.player.data.repository.ConfigManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AlistWebViewBridge @Inject constructor(
    @ApplicationContext private val context: Context,
    private val configManager: ConfigManager
) {
    data class BridgeResponse(
        val status: Int,
        val body: String
    )

    private val initMutex = Mutex()
    private val pendingTextRequests = ConcurrentHashMap<String, CompletableDeferred<BridgeResponse>>()

    @Volatile
    private var webView: WebView? = null

    @Volatile
    private var loadedOrigin: String? = null

    @Volatile
    private var pageLoadDeferred: CompletableDeferred<Unit>? = null

    private inner class JsBridge {
        @JavascriptInterface
        fun onTextResult(requestId: String, status: Int, body: String) {
            pendingTextRequests.remove(requestId)?.complete(BridgeResponse(status, body))
        }

        @JavascriptInterface
        fun onError(requestId: String, error: String) {
            pendingTextRequests.remove(requestId)?.completeExceptionally(
                Exception("WebView fetch failed: $error")
            )
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun ensureOriginLoaded(baseUrl: String): WebView = initMutex.withLock {
        val normalizedOrigin = baseUrl.trimEnd('/')
        val existing = webView
        if (existing != null && loadedOrigin.equals(normalizedOrigin, ignoreCase = true)) {
            return@withLock existing
        }

        val deferred = CompletableDeferred<Unit>()
        pageLoadDeferred = deferred

        val wv = withContext(Dispatchers.Main) {
            val instance = existing ?: WebView(context).apply {
                val wv = this
                CookieManager.getInstance().apply {
                    setAcceptCookie(true)
                    setAcceptThirdPartyCookies(wv, true)
                }
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                addJavascriptInterface(JsBridge(), "TlmcAlistBridge")
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        CookieManager.getInstance().flush()
                        pageLoadDeferred?.complete(Unit)
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?
                    ) {
                        if (request?.isForMainFrame == true) {
                            pageLoadDeferred?.completeExceptionally(
                                Exception(error?.description?.toString() ?: "WebView load error")
                            )
                        }
                    }
                }
            }
            webView = instance
            configManager.setWebViewUserAgent(instance.settings.userAgentString)
            instance.loadUrl("$normalizedOrigin/")
            instance
        }

        try {
            withTimeout(20_000L) {
                deferred.await()
            }
            loadedOrigin = normalizedOrigin
        } finally {
            if (pageLoadDeferred === deferred) {
                pageLoadDeferred = null
            }
        }
        wv
    }

    fun resetOrigin() {
        loadedOrigin = null
    }

    suspend fun postJson(
        baseUrl: String,
        endpointPath: String,
        jsonBody: String,
        authToken: String? = null
    ): BridgeResponse {
        val wv = ensureOriginLoaded(baseUrl)
        val requestId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<BridgeResponse>()
        pendingTextRequests[requestId] = deferred

        val quotedId = JSONObject.quote(requestId)
        val quotedPath = JSONObject.quote(endpointPath)
        val quotedBody = JSONObject.quote(jsonBody)
        val headersJson = JSONObject().apply {
            put("Content-Type", "application/json")
            put("Accept", "application/json, text/plain, */*")
            if (!authToken.isNullOrBlank()) {
                put("Authorization", authToken)
            }
        }.toString()

        val js = """
            (function() {
                fetch($quotedPath, {
                    method: 'POST',
                    credentials: 'include',
                    headers: $headersJson,
                    body: $quotedBody
                }).then(async function(resp) {
                    var text = await resp.text();
                    TlmcAlistBridge.onTextResult($quotedId, resp.status, text);
                }).catch(function(err) {
                    TlmcAlistBridge.onError($quotedId, String(err));
                });
            })();
        """.trimIndent()

        withContext(Dispatchers.Main) {
            wv.evaluateJavascript(js, null)
        }

        val response = try {
            withTimeout(30_000L) {
                deferred.await()
            }
        } finally {
            pendingTextRequests.remove(requestId)
        }

        if (isCloudflareChallengeBody(response.status, response.body)) {
            resetOrigin()
            throw CloudflareChallengeException(baseUrl.trimEnd('/'))
        }

        return response
    }

    suspend fun fetchBytes(
        baseUrl: String,
        targetUrl: String,
        rangeHeader: String? = null,
        authToken: String? = null
    ): ByteArray {
        val wv = ensureOriginLoaded(baseUrl)
        val requestId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<BridgeResponse>()
        pendingTextRequests[requestId] = deferred

        val quotedId = JSONObject.quote(requestId)
        val quotedUrl = JSONObject.quote(targetUrl)
        val headersJson = JSONObject().apply {
            if (!rangeHeader.isNullOrBlank()) {
                put("Range", rangeHeader)
            }
            if (!authToken.isNullOrBlank()) {
                put("Authorization", authToken)
            }
        }.toString()

        val js = """
            (function() {
                fetch($quotedUrl, {
                    method: 'GET',
                    credentials: 'include',
                    headers: $headersJson
                }).then(async function(resp) {
                    if (!resp.ok && resp.status !== 206) {
                        var errText = await resp.text();
                        TlmcAlistBridge.onTextResult($quotedId, resp.status, errText);
                        return;
                    }
                    var blob = await resp.blob();
                    var reader = new FileReader();
                    reader.onloadend = function() {
                        var dataUrl = reader.result || '';
                        var commaIdx = dataUrl.indexOf(',');
                        var base64 = commaIdx >= 0 ? dataUrl.substring(commaIdx + 1) : '';
                        TlmcAlistBridge.onTextResult($quotedId, resp.status, base64);
                    };
                    reader.onerror = function() {
                        TlmcAlistBridge.onError($quotedId, 'FileReader failed: ' + String(reader.error));
                    };
                    reader.readAsDataURL(blob);
                }).catch(function(err) {
                    TlmcAlistBridge.onError($quotedId, String(err));
                });
            })();
        """.trimIndent()

        withContext(Dispatchers.Main) {
            wv.evaluateJavascript(js, null)
        }

        val response = try {
            withTimeout(30_000L) {
                deferred.await()
            }
        } finally {
            pendingTextRequests.remove(requestId)
        }

        if (isCloudflareChallengeBody(response.status, response.body)) {
            resetOrigin()
            throw CloudflareChallengeException(baseUrl.trimEnd('/'))
        }

        if (response.status !in 200..299) {
            throw Exception("HTTP ${response.status}")
        }

        return Base64.decode(response.body, Base64.DEFAULT)
    }

    private fun isCloudflareChallengeBody(status: Int, body: String): Boolean {
        if (status != 403 && status != 503) return false
        return body.contains("_cf_chl_opt", ignoreCase = true) ||
            body.contains("Just a moment", ignoreCase = true) ||
            body.contains("cf-browser-verification", ignoreCase = true)
    }
}
