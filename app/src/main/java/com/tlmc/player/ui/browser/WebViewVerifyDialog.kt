package com.tlmc.player.ui.browser

import android.annotation.SuppressLint
import android.content.Context
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.ProgressBar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.tlmc.player.data.repository.ConfigManager

@SuppressLint("SetJavaScriptEnabled")
internal fun showCloudflareVerifyDialog(
    context: Context,
    url: String,
    configManager: ConfigManager,
    onVerified: () -> Unit
) {
    val cookieManager = CookieManager.getInstance().apply {
        setAcceptCookie(true)
    }

    val progressBar = ProgressBar(
        context,
        null,
        android.R.attr.progressBarStyleHorizontal
    ).apply {
        isIndeterminate = false
        max = 100
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    val webViewHeight = (context.resources.displayMetrics.heightPixels * 0.72f).toInt()
    val webView = WebView(context).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            webViewHeight
        )
        cookieManager.setAcceptThirdPartyCookies(this, true)
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
        configManager.setWebViewUserAgent(settings.userAgentString)

        webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                progressBar.progress = newProgress
            }
        }
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                return false
            }

            override fun onPageFinished(view: WebView?, loadedUrl: String?) {
                cookieManager.flush()
            }
        }
        loadUrl(url)
    }

    val container = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        addView(progressBar)
        addView(webView)
    }

    val dialog = MaterialAlertDialogBuilder(context)
        .setTitle("网页验证（完成后点下方按钮）")
        .setView(container)
        .setPositiveButton("完成验证并刷新") { _, _ ->
            configManager.setWebViewUserAgent(webView.settings.userAgentString)
            cookieManager.flush()
            onVerified()
        }
        .setNegativeButton("取消", null)
        .create()

    dialog.setOnDismissListener {
        webView.stopLoading()
        webView.destroy()
    }

    dialog.show()
}
