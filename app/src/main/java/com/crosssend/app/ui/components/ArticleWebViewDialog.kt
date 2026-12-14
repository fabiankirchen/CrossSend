package com.crosssend.app.ui.components

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.BackEventCompat
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.ui.platform.LocalView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.net.toUri
import com.crosssend.app.CrossSendApp
import com.crosssend.app.R
import com.crosssend.app.converter.DocumentProcessor
import com.crosssend.app.converter.EInkImageOptimizer
import com.crosssend.app.converter.WebPageXtchRenderer
import com.crosssend.app.util.SafeLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import org.json.JSONTokener
import java.io.ByteArrayInputStream
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun ArticleWebViewDialog(
    initialUrl: String,
    onDismiss: () -> Unit,
    onImportArticle: (html: String, finalUrl: String) -> Unit,
    modifier: Modifier = Modifier,
    initialTitle: String? = null,
    isOriginalLayoutSession: Boolean = false
) {
    val context = LocalContext.current
    val stripTracking = remember(context) {
        (context.applicationContext as? CrossSendApp)?.settingsRepository?.settings?.value?.stripTrackingParams ?: true
    }
    val normalizedInitialUrl = remember(initialUrl, stripTracking) {
        val trimmed = initialUrl.trim()
        if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            DocumentProcessor.normalizeExternalHttpsUrl(trimmed, stripTracking = stripTracking)
        } else {
            trimmed
        }
    }
    var webView by remember { mutableStateOf<WebView?>(null) }
    var currentUrl by androidx.compose.runtime.saveable.rememberSaveable(normalizedInitialUrl) { mutableStateOf(normalizedInitialUrl) }
    var pageTitle by androidx.compose.runtime.saveable.rememberSaveable(initialTitle) { mutableStateOf(initialTitle ?: "") }
    var isLoading by remember { mutableStateOf(true) }
    var loadProgress by remember { mutableFloatStateOf(0f) }
    var isImporting by remember { mutableStateOf(false) }
    var canGoBack by remember { mutableStateOf(false) }
    val prefs = remember(context) { context.getSharedPreferences("crosssend_prefs", Context.MODE_PRIVATE) }
    val useDarkWebMode = remember(context) {
        WebPageXtchRenderer.getWebColorScheme(context) == WebPageXtchRenderer.WebColorScheme.DARK
    }
    val allowThirdPartyCookies = remember {
        prefs.getBoolean("allow_third_party_cookies", false)
    }
    val isDisposed = remember { AtomicBoolean(false) }

    DisposableEffect(Unit) {
        onDispose {
            isDisposed.set(true)
            try {
                CookieManager.getInstance().flush()
            } catch (_: Exception) {}
            webView?.apply {
                stopLoading()
                loadUrl("about:blank")
                clearHistory()
                removeAllViews()
                destroy()
            }
            webView = null
        }
    }

    Dialog(
        onDismissRequest = {
            if (webView?.canGoBack() == true) {
                webView?.goBack()
            } else {
                onDismiss()
            }
        },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            dismissOnBackPress = !canGoBack
        )
    ) {
        val dialogView = LocalView.current
        DisposableEffect(dialogView) {
            val window = (dialogView.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window
            window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            onDispose {
                window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
        PredictiveBackHandler(enabled = canGoBack) { progress: Flow<BackEventCompat> ->
            try {
                progress.collect { }
                val wv = webView
                if (wv?.canGoBack() == true) {
                    wv.goBack()
                    canGoBack = wv.canGoBack()
                } else {
                    canGoBack = false
                    onDismiss()
                }
            } catch (_: CancellationException) {
            }
        }
        Scaffold(
            modifier = modifier.imePadding(),
            topBar = {
                Column {
                    TopAppBar(
                        title = {
                            Column {
                                Text(
                                    text = if (pageTitle.isNotBlank()) pageTitle else (initialTitle ?: stringResource(R.string.webview_default_title)),
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = currentUrl,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        },
                        navigationIcon = {
                            IconButton(
                                onClick = onDismiss,
                                shapes = IconButtonDefaults.shapes()
                            ) {
                                Icon(Icons.Default.Close, contentDescription = stringResource(R.string.webview_close))
                            }
                        },
                        actions = {
                            IconButton(
                                onClick = {
                                    val targetUrl = DocumentProcessor.normalizeExternalHttpsUrl(
                                        webView?.url ?: currentUrl,
                                        stripTracking = false
                                    )
                                    if (EInkImageOptimizer.isSafeHttpsExternalUrl(targetUrl)) {
                                        try {
                                            val intent = Intent(Intent.ACTION_VIEW, targetUrl.toUri())
                                            context.startActivity(intent)
                                        } catch (_: Exception) {}
                                    }
                                },
                                shapes = IconButtonDefaults.shapes()
                            ) {
                                Icon(
                                    imageVector = Icons.Default.OpenInBrowser,
                                    contentDescription = stringResource(R.string.webview_open_in_browser)
                                )
                            }
                            Button(
                                onClick = {
                                    isImporting = true
                                    webView?.evaluateJavascript(
                                        "(function() { var h = document.documentElement ? document.documentElement.outerHTML : ''; return h.length > 15000000 ? h.slice(0, 15000000) : h; })();"
                                    ) { rawResult ->
                                        if (isDisposed.get()) return@evaluateJavascript
                                        isImporting = false
                                        val html = try {
                                            if (rawResult != null && rawResult != "null") {
                                                JSONTokener(rawResult).nextValue().toString()
                                            } else ""
                                        } catch (_: Exception) {
                                            rawResult ?: ""
                                        }
                                        try {
                                            CookieManager.getInstance().flush()
                                        } catch (_: Exception) {}
                                        if (html.isNotBlank() || isOriginalLayoutSession) {
                                            onImportArticle(html, webView?.url ?: currentUrl)
                                        }
                                    }
                                },
                                enabled = !isImporting,
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier.padding(end = 8.dp)
                            ) {
                                if (isImporting) {
                                    LoadingIndicator(
                                        modifier = Modifier.size(16.dp),
                                        color = MaterialTheme.colorScheme.onPrimary
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                } else {
                                    Icon(
                                        Icons.Default.Download,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                }
                                Text(
                                    text = stringResource(
                                        if (isOriginalLayoutSession) R.string.webview_rerender_xtch_button
                                        else R.string.webview_import_button
                                    ),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        },
                        colors = TopAppBarDefaults.topAppBarColors(
                            containerColor = MaterialTheme.colorScheme.surface
                        ),
                        windowInsets = TopAppBarDefaults.windowInsets.union(
                            WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)
                        )
                    )

                    if (isLoading) {
                        LinearWavyProgressIndicator(
                            progress = { loadProgress },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        ) { paddingValues ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(paddingValues)
            ) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        WebView(WebPageXtchRenderer.createWebViewThemeContext(ctx, useDarkWebMode)).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                            setBackgroundColor(
                                if (useDarkWebMode) android.graphics.Color.BLACK else android.graphics.Color.WHITE
                            )
                            settings.apply {
                                javaScriptEnabled = true
                                domStorageEnabled = true
                                mediaPlaybackRequiresUserGesture = false
                                allowFileAccess = false
                                allowContentAccess = false
                                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                setSupportMultipleWindows(false)
                                useWideViewPort = true
                                loadWithOverviewMode = true
                                setSupportZoom(true)
                                builtInZoomControls = true
                                displayZoomControls = false
                                cacheMode = WebSettings.LOAD_DEFAULT
                                setGeolocationEnabled(false)
                                safeBrowsingEnabled = true
                                userAgentString = WebPageXtchRenderer.buildMobileUserAgent(ctx)
                                WebPageXtchRenderer.applyWebViewColorScheme(this, useDarkWebMode)
                            }

                            val cookieManager = CookieManager.getInstance()
                            cookieManager.setAcceptCookie(true)
                            cookieManager.setAcceptThirdPartyCookies(this, allowThirdPartyCookies)
                            val dnsNegativeCache = ConcurrentHashMap<String, Long>()
                            val dnsNegativeTtlMs = 15_000L

                            webViewClient = object : WebViewClient() {
                                private fun emptyNoContentResponse(): WebResourceResponse {
                                    return WebResourceResponse(
                                        "text/plain",
                                        "utf-8",
                                        204,
                                        "No Content",
                                        emptyMap(),
                                        ByteArrayInputStream(ByteArray(0))
                                    )
                                }

                                private fun forbiddenResponse(): WebResourceResponse {
                                    return WebResourceResponse(
                                        "text/plain",
                                        "utf-8",
                                        403,
                                        "Forbidden",
                                        emptyMap(),
                                        ByteArrayInputStream(ByteArray(0))
                                    )
                                }

                                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                    val reqUrlStr = request?.url?.toString() ?: return true
                                    return !EInkImageOptimizer.isSafeHttpsExternalUrl(reqUrlStr)
                                }

                                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                                    val reqUri = request?.url ?: return forbiddenResponse()
                                    val scheme = reqUri.scheme?.lowercase(Locale.ROOT) ?: return forbiddenResponse()
                                    val reqUrlStr = reqUri.toString()
                                    if (scheme == "data" || scheme == "blob" || reqUrlStr == "about:blank") {
                                        return null
                                    }
                                    if (!EInkImageOptimizer.isSafeHttpsExternalUrl(reqUrlStr)) {
                                        SafeLogger.w("ArticleWebView", "Blocked unsafe subresource: ${SafeLogger.redactUrl(reqUrlStr)}")
                                        return forbiddenResponse()
                                    }
                                    val host = reqUri.host ?: return forbiddenResponse()
                                    if (WebPageXtchRenderer.isTrackerHost(host)) {
                                        return emptyNoContentResponse()
                                    }
                                    val nowMs = System.currentTimeMillis()
                                    val blockedAt = dnsNegativeCache[host]
                                    if (blockedAt != null && nowMs - blockedAt <= dnsNegativeTtlMs) {
                                        return forbiddenResponse()
                                    }
                                    return try {
                                        EInkImageOptimizer.ssrfSafeDns.lookup(host)
                                        null
                                    } catch (e: Exception) {
                                        dnsNegativeCache[host] = nowMs
                                        SafeLogger.w("ArticleWebView", "Blocked DNS for host=${SafeLogger.redactHost(host)}", e)
                                        forbiddenResponse()
                                    }
                                }

                                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                    super.onPageStarted(view, url, favicon)
                                    isLoading = true
                                    canGoBack = view?.canGoBack() == true
                                    url?.let { currentUrl = it }
                                    view?.evaluateJavascript(
                                        "(function(){try{" +
                                            "var blocked=function(){throw new Error('Blocked');};" +
                                            "Object.defineProperty(window,'WebSocket',{value:blocked,configurable:false,writable:false});" +
                                            "Object.defineProperty(window,'RTCPeerConnection',{value:blocked,configurable:false,writable:false});" +
                                            "Object.defineProperty(window,'webkitRTCPeerConnection',{value:blocked,configurable:false,writable:false});" +
                                        "}catch(e){}})();",
                                        null
                                    )
                                }

                                override fun onRenderProcessGone(
                                    view: WebView?,
                                    detail: RenderProcessGoneDetail?
                                ): Boolean {
                                    isLoading = false
                                    isImporting = false
                                    if (webView === view) {
                                        webView = null
                                    }
                                    view?.apply {
                                        stopLoading()
                                        removeAllViews()
                                        destroy()
                                    }
                                    onDismiss()
                                    return true
                                }

                                override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                                    super.doUpdateVisitedHistory(view, url, isReload)
                                    canGoBack = view?.canGoBack() == true
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    super.onPageFinished(view, url)
                                    isLoading = false
                                    canGoBack = view?.canGoBack() == true
                                    url?.let { currentUrl = it }
                                    view?.title?.let { if (it.isNotBlank()) pageTitle = it }
                                    try {
                                        CookieManager.getInstance().flush()
                                    } catch (_: Exception) {}
                                    view?.postDelayed({
                                        if (isDisposed.get()) return@postDelayed
                                        view.evaluateJavascript(
                                            """
                                            (function() {
                                                try {
                                                    var html = document.documentElement;
                                                    var body = document.body;
                                                    var hcs = html ? window.getComputedStyle(html) : null;
                                                    var bcs = body ? window.getComputedStyle(body) : null;
                                                    var isLocked = (hcs && (hcs.overflowY === 'hidden' || hcs.position === 'fixed')) ||
                                                        (bcs && (bcs.overflowY === 'hidden' || bcs.position === 'fixed'));
                                                    if (!isLocked) return;
                                                    var hasVisibleModal = false;
                                                    var modals = document.querySelectorAll('[role="dialog"], [aria-modal="true"], iframe');
                                                    for (var i = 0; i < modals.length; i++) {
                                                        var m = modals[i];
                                                        var mcs = window.getComputedStyle(m);
                                                        if (mcs.display === 'none' || mcs.visibility === 'hidden') continue;
                                                        var mr = m.getBoundingClientRect();
                                                        if (m.tagName === 'IFRAME') {
                                                            if (mr.width >= 200 && mr.height >= 150) {
                                                                hasVisibleModal = true;
                                                                break;
                                                            }
                                                        } else if (mr.width >= 150 && mr.height >= 120) {
                                                            hasVisibleModal = true;
                                                            break;
                                                        }
                                                    }
                                                    if (hasVisibleModal) return;
                                                    var lockRe = /(?:^|\s)(sp-message-open|swg-disable-scroll|fides-no-scroll|no-?scroll|scroll-?lock[\w-]*|modal-open|overflow-hidden|is-locked)(?=\s|$)/gi;
                                                    [html, body].forEach(function(n) {
                                                        if (!n) return;
                                                        if (typeof n.className === 'string' && lockRe.test(n.className)) {
                                                            n.className = n.className.replace(lockRe, ' ').replace(/\s+/g, ' ').trim();
                                                        }
                                                        var ncs = window.getComputedStyle(n);
                                                        if (ncs.overflowY === 'hidden') n.style.setProperty('overflow-y', 'auto', 'important');
                                                        if (ncs.position === 'fixed') n.style.setProperty('position', 'static', 'important');
                                                    });
                                                } catch (e) {}
                                            })();
                                            """.trimIndent(),
                                            null
                                        )
                                    }, 1500L)
                                }
                            }

                            webChromeClient = object : WebChromeClient() {
                                override fun onPermissionRequest(request: android.webkit.PermissionRequest?) {
                                    request?.deny()
                                }

                                override fun onGeolocationPermissionsShowPrompt(
                                    origin: String?,
                                    callback: android.webkit.GeolocationPermissions.Callback?
                                ) {
                                    callback?.invoke(origin, false, false)
                                }

                                override fun onJsAlert(
                                    view: WebView?,
                                    url: String?,
                                    message: String?,
                                    result: JsResult?
                                ): Boolean {
                                    result?.cancel()
                                    return true
                                }

                                override fun onJsConfirm(
                                    view: WebView?,
                                    url: String?,
                                    message: String?,
                                    result: JsResult?
                                ): Boolean {
                                    result?.cancel()
                                    return true
                                }

                                override fun onJsPrompt(
                                    view: WebView?,
                                    url: String?,
                                    message: String?,
                                    defaultValue: String?,
                                    result: JsPromptResult?
                                ): Boolean {
                                    result?.cancel()
                                    return true
                                }

                                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                    loadProgress = newProgress / 100f
                                    if (newProgress >= 100) {
                                        isLoading = false
                                    }
                                }

                                override fun onReceivedTitle(view: WebView?, title: String?) {
                                    super.onReceivedTitle(view, title)
                                    title?.let { if (it.isNotBlank()) pageTitle = it }
                                }
                            }

                            if (EInkImageOptimizer.isSafeHttpsExternalUrl(normalizedInitialUrl)) {
                                post {
                                    if (!isDisposed.get()) {
                                        loadUrl(normalizedInitialUrl)
                                    }
                                }
                            } else {
                                isLoading = false
                            }
                            webView = this
                        }
                    }
                )
            }
        }
    }
}
