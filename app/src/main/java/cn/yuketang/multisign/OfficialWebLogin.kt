package cn.yuketang.multisign

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.http.SslError
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import java.io.ByteArrayInputStream

@Composable
internal fun OfficialWebLoginDialog(
    login: WebLoginState,
    onSave: (attemptId: String, cookieHeader: String) -> Unit,
    onCancel: () -> Unit
) {
    key(login.attemptId, login.region) {
        val page = remember { OfficialLoginPage(login.region) }
        Dialog(
            onDismissRequest = onCancel,
            properties = DialogProperties(
                dismissOnBackPress = !login.verifying,
                dismissOnClickOutside = false,
                securePolicy = SecureFlagPolicy.SecureOn,
                usePlatformDefaultWidth = false,
                decorFitsSystemWindows = false
            )
        ) {
            Surface(Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "官方网页登录",
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        TextButton(onClick = onCancel, enabled = !login.verifying) { Text("关闭") }
                        Button(
                            onClick = {
                                if (!login.verifying) {
                                    page.readCookieHeader()?.let { onSave(login.attemptId, it) }
                                }
                            },
                            enabled = page.ready && !login.verifying
                        ) { Text("保存会话") }
                    }
                    Column(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            "${login.region.label} · ${login.region.host}",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        if (login.accountId != null) {
                            Text(
                                "账号：${login.accountTitle}",
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (page.pageError == null) {
                            Text(
                                "在下方选择「账号密码登录」，手动输入账号密码并完成网页验证码。",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        val saveError = page.saveError
                        val status = saveError ?: login.status.ifBlank { "登录成功后，点击「保存会话」。" }
                        if (page.pageError == null || login.verifying || login.error) {
                            Text(
                                status,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (saveError != null || login.error) MaterialTheme.colorScheme.error
                                    else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    if ((!page.ready && page.pageError == null) || login.verifying) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                        AndroidView(
                            factory = { context -> FrameLayout(context).also(page::open) },
                            modifier = Modifier.fillMaxSize(),
                            onRelease = { page.close() }
                        )
                        page.pageError?.let {
                            Text(it, Modifier.padding(24.dp), color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }
    }
}

private const val BLOCKED_WEB_NAVIGATION = "已阻止跳转到所选分区之外的网页。请关闭后重试。"
private const val WEB_PAGE_FAILED = "无法加载官方登录页。请检查网络，关闭后重试。"
private const val WEB_VIEW_UNAVAILABLE = "无法启动内置网页登录。请检查系统 WebView 是否已启用并更新，再关闭重试。"

private class OfficialLoginPage(private val region: Region) {
    var ready by mutableStateOf(false)
        private set
    var pageError by mutableStateOf<String?>(null)
        private set
    var saveError by mutableStateOf<String?>(null)
        private set

    private var webView: WebView? = null
    private var closed = false

    fun open(host: FrameLayout) {
        if (!region.matchesWebOrigin(region.officialWebLoginUrl) || !region.matchesWebOrigin(region.webCookieUrl)) {
            pageError = BLOCKED_WEB_NAVIGATION
            return
        }
        OfficialLoginWebData.clear { cleared ->
            if (!closed) {
                if (cleared) load(host) else pageError = WEB_VIEW_UNAVAILABLE
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled") // The official page and its embedded CAPTCHA need JS.
    private fun load(host: FrameLayout) {
        try {
            WebView.setWebContentsDebuggingEnabled(false)
            val view = WebView(host.context).also { webView = it }
            view.isSaveEnabled = false
            view.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                view.importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
            }
            view.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                safeBrowsingEnabled = true
                setGeolocationEnabled(false)
                javaScriptCanOpenWindowsAutomatically = false
                // Route new-window requests to the Chrome client, whose default is to reject them.
                setSupportMultipleWindows(true)
                cacheMode = WebSettings.LOAD_NO_CACHE
            }
            view.webViewClient = client
            view.webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest) = request.deny()
            }
            CookieManager.getInstance().apply {
                setAcceptCookie(true)
                setAcceptThirdPartyCookies(view, false)
            }
            view.clearCache(true)
            host.addView(
                view,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            )
            view.loadUrl(region.officialWebLoginUrl)
        } catch (_: RuntimeException) {
            pageError = WEB_VIEW_UNAVAILABLE
            destroyWebView()
        }
    }

    fun readCookieHeader(): String? {
        val view = webView ?: return null
        if (!ready || pageError != null) return null
        if (view.url?.let { region.matchesWebOrigin(it) } != true) {
            fail(view, BLOCKED_WEB_NAVIGATION)
            return null
        }
        // Read only on explicit Save; the native validator determines whether login succeeded.
        val header = try {
            CookieManager.getInstance().getCookie(region.webCookieUrl)
        } catch (_: RuntimeException) {
            saveError = "无法读取网页登录会话。请关闭后重试。"
            return null
        }
        saveError = if (header.isNullOrBlank()) "未找到会话。请先在官方网页完成登录，再保存。" else null
        return header?.takeIf { it.isNotBlank() }
    }

    fun close() {
        if (closed) return
        closed = true
        destroyWebView()
        OfficialLoginWebData.clear()
    }

    private fun destroyWebView(rendererGone: Boolean = false) {
        val view = webView ?: return
        webView = null
        if (!rendererGone) {
            runCatching { view.stopLoading() }
            runCatching { view.clearCache(true) }
        }
        (view.parent as? ViewGroup)?.removeView(view)
        runCatching { view.destroy() }
    }

    private fun fail(view: WebView, message: String) {
        if (webView !== view || pageError != null) return
        ready = false
        pageError = message
        view.visibility = View.INVISIBLE
        runCatching { view.stopLoading() }
    }

    private val client = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            if (webView !== view || pageError != null) return true
            if (!request.isForMainFrame) {
                // Allow embedded HTTPS CAPTCHA frames but not external intents or app schemes.
                val url = request.url
                return !url.scheme.equals("https", ignoreCase = true) && url.toString() != "about:blank"
            }
            if (region.matchesWebOrigin(request.url.toString())) return false
            fail(view, BLOCKED_WEB_NAVIGATION)
            return true
        }

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            // The navigation override does not see POSTs. Check main-frame requests here too.
            if (!request.isForMainFrame || region.matchesWebOrigin(request.url.toString())) return null
            view.post { fail(view, BLOCKED_WEB_NAVIGATION) }
            return WebResourceResponse(
                "text/plain", "UTF-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(byteArrayOf())
            )
        }

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            if (webView !== view || pageError != null) return
            ready = false
            saveError = null
            if (!region.matchesWebOrigin(url)) fail(view, BLOCKED_WEB_NAVIGATION)
        }

        override fun onPageCommitVisible(view: WebView, url: String) {
            if (webView !== view || pageError != null) return
            if (region.matchesWebOrigin(url)) ready = true else fail(view, BLOCKED_WEB_NAVIGATION)
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) fail(view, WEB_PAGE_FAILED)
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            if (request.isForMainFrame) fail(view, WEB_PAGE_FAILED)
        }

        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            handler.cancel()
            fail(view, "网页证书验证失败。请关闭后重试。")
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            if (webView === view) {
                ready = false
                pageError = WEB_PAGE_FAILED
                destroyWebView(rendererGone = true)
            }
            return true
        }
    }
}

// This login is the app's only WebView. Serialize cookie wipes on the UI thread so
// reopening (or rotation) waits for the previous dialog's cookie cleanup.
private object OfficialLoginWebData {
    private val waiters = mutableListOf<(Boolean) -> Unit>()
    private var clearing = false
    private var clearAgain = false

    fun clear(onCleared: ((Boolean) -> Unit)? = null) {
        if (onCleared != null) waiters += onCleared
        if (clearing) {
            clearAgain = true
        } else {
            clearing = true
            clearOnce()
        }
    }

    private fun clearOnce() {
        clearAgain = false
        val storageResetRequested = runCatching { WebStorage.getInstance().deleteAllData() }.isSuccess
        try {
            val cookies = CookieManager.getInstance()
            cookies.removeAllCookies {
                // False means there were no cookies to remove; the wipe still completed.
                val flushed = runCatching { cookies.flush() }.isSuccess
                complete(storageResetRequested && flushed)
            }
        } catch (_: RuntimeException) {
            complete(false)
        }
    }

    private fun complete(success: Boolean) {
        if (clearAgain) {
            clearOnce()
            return
        }
        clearing = false
        val callbacks = waiters.toList()
        waiters.clear()
        callbacks.forEach { it(success) }
    }
}
