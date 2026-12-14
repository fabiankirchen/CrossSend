package com.crosssend.app.ui.screens

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.net.toUri
import com.crosssend.app.CrossSendApp
import com.crosssend.app.R
import com.crosssend.app.converter.DocumentProcessor
import com.crosssend.app.network.LocalDeviceHostValidator
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.TimeUnit

private const val MAX_WEB_UI_RESPONSE_BYTES = 10L * 1024L * 1024L
private const val BLOCK_WEBRTC_SHIM_JS =
    "(function(){try{" +
        "var blocked=function(){throw new Error('WebRTC disabled');};" +
        "Object.defineProperty(window,'RTCPeerConnection',{value:blocked,configurable:false,writable:false});" +
        "Object.defineProperty(window,'webkitRTCPeerConnection',{value:blocked,configurable:false,writable:false});" +
    "}catch(e){}})();"

private class BoundedResponseInputStream(
    private val response: Response,
    private val maxBytes: Long
) : InputStream() {
    private val delegate = response.body!!.byteStream()
    private var bytesRead = 0L

    override fun read(): Int {
        val value = delegate.read()
        if (value != -1) {
            bytesRead++
            if (bytesRead > maxBytes) {
                throw IOException("Response exceeds $maxBytes byte limit")
            }
        }
        return value
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val count = delegate.read(b, off, len)
        if (count > 0) {
            bytesRead += count
            if (bytesRead > maxBytes) {
                throw IOException("Response exceeds $maxBytes byte limit")
            }
        }
        return count
    }

    override fun close() {
        try {
            delegate.close()
        } finally {
            response.close()
        }
    }
}

/**
 * Displays the reader's built-in local Web UI inside a restricted WebView that confines
 * navigation and sub-resource fetches to the verified local CrossPoint device origin.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun DeviceWebUiSubpage(
    webUiUrl: String,
    modifier: Modifier = Modifier,
    onWebViewCreated: (WebView?) -> Unit = {}
) {
    val context = LocalContext.current
    val app = CrossSendApp.instance
    val connectivityManager = remember(context) {
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    }
    val validatedWebUiUrl = remember(webUiUrl) {
        LocalDeviceHostValidator.normalizeLocalDeviceUrlFast(webUiUrl)
    }
    var isLoading by remember { mutableStateOf(validatedWebUiUrl != null) }
    var loadBlocked by remember(validatedWebUiUrl) { mutableStateOf(validatedWebUiUrl == null) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var pendingFileCallback by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }
    var processBoundToAp by remember { mutableStateOf(false) }

    val fileChooserLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uris = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
            ?.filter { DocumentProcessor.isSafeSharedUri(context, it) }
            ?.toTypedArray()
            ?.takeIf { it.isNotEmpty() }
        pendingFileCallback?.onReceiveValue(uris)
        pendingFileCallback = null
    }

    DisposableEffect(webUiUrl) {
        val apNet = app.wifiManager.getApNetwork()
        processBoundToAp = if (apNet != null) {
            runCatching { connectivityManager.bindProcessToNetwork(apNet) }.getOrDefault(false)
        } else {
            false
        }
        onDispose {
            pendingFileCallback?.onReceiveValue(null)
            pendingFileCallback = null
            if (processBoundToAp) {
                runCatching { connectivityManager.bindProcessToNetwork(null) }
                processBoundToAp = false
            }
            onWebViewCreated(null)
            webViewRef?.apply {
                stopLoading()
                clearHistory()
                loadUrl("about:blank")
                removeAllViews()
                destroy()
            }
            webViewRef = null
        }
    }

    Box(modifier = modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
        if (validatedWebUiUrl == null || loadBlocked) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = androidx.compose.ui.platform.LocalResources.current.getString(R.string.device_error_invalid_address),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error
                )
            }
        } else {
        key(validatedWebUiUrl) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    WebView(ctx).apply {
                        webViewRef = this
                        onWebViewCreated(this)
                        val cookieManager = CookieManager.getInstance()
                        cookieManager.setAcceptCookie(true)
                        cookieManager.setAcceptThirdPartyCookies(this, false)
                        val origin = validatedWebUiUrl.toUri().let { u ->
                            if (!u.scheme.isNullOrBlank() && !u.host.isNullOrBlank()) {
                                val portSuffix = if (u.port != -1) ":${u.port}" else ""
                                "${u.scheme}://${u.host}$portSuffix"
                            } else {
                                null
                            }
                        }
                        if (origin != null) {
                            cookieManager.setCookie(origin, "cpPlugins=1; path=/")
                            cookieManager.flush()
                        }
                        settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            allowFileAccess = false
                            allowContentAccess = false
                            setGeolocationEnabled(false)
                            safeBrowsingEnabled = true
                            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                            setSupportMultipleWindows(false)
                            loadWithOverviewMode = true
                            useWideViewPort = true
                        }
                        webChromeClient = object : WebChromeClient() {
                            override fun onPermissionRequest(request: PermissionRequest?) {
                                request?.deny()
                            }

                            override fun onGeolocationPermissionsShowPrompt(
                                origin: String?,
                                callback: GeolocationPermissions.Callback?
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

                            override fun onShowFileChooser(
                                webView: WebView?,
                                filePathCallback: ValueCallback<Array<Uri>>?,
                                fileChooserParams: FileChooserParams?
                            ): Boolean {
                                pendingFileCallback?.onReceiveValue(null)
                                pendingFileCallback = filePathCallback
                                val intent = fileChooserParams?.createIntent() ?: return false.also {
                                    pendingFileCallback = null
                                }
                                return try {
                                    fileChooserLauncher.launch(intent)
                                    true
                                } catch (_: Exception) {
                                    pendingFileCallback?.onReceiveValue(null)
                                    pendingFileCallback = null
                                    false
                                }
                            }
                        }
                        webViewClient = object : WebViewClient() {
                            @Volatile
                            private var cachedClientInitialized = false
                            @Volatile
                            private var cachedApNet: Network? = null
                            @Volatile
                            private var cachedLocalClient: OkHttpClient? = null
                            private val localClientLock = Any()
                            private val targetUri = try { validatedWebUiUrl.toUri() } catch (_: Exception) { null }
                            private val targetScheme = targetUri?.scheme?.lowercase(Locale.ROOT)
                            private val targetHost = targetUri?.host?.lowercase(Locale.ROOT)?.removeSurrounding("[", "]")
                            private val targetPort = targetUri?.let { uri ->
                                if (uri.port != -1) uri.port else if (uri.scheme.equals("https", ignoreCase = true)) 443 else 80
                            } ?: -1

                            private fun normalizedPort(uri: Uri): Int {
                                if (uri.port != -1) return uri.port
                                return if (uri.scheme.equals("https", ignoreCase = true)) 443 else 80
                            }

                            private fun syntheticErrorResponse(code: Int, reason: String): WebResourceResponse {
                                return WebResourceResponse(
                                    "text/plain",
                                    "UTF-8",
                                    code,
                                    reason,
                                    emptyMap(),
                                    ByteArrayInputStream(ByteArray(0))
                                )
                            }

                            private fun isHopByHopHeader(name: String): Boolean {
                                val lower = name.lowercase(Locale.ROOT)
                                return lower == "host" ||
                                    lower == "connection" ||
                                    lower == "keep-alive" ||
                                    lower.startsWith("proxy-") ||
                                    lower == "te" ||
                                    lower == "trailers" ||
                                    lower == "transfer-encoding" ||
                                    lower == "upgrade"
                            }

                            private fun isResponseHeaderBlocked(name: String): Boolean {
                                val lower = name.lowercase(Locale.ROOT)
                                return isHopByHopHeader(lower) ||
                                    lower == "content-security-policy" ||
                                    lower == "content-security-policy-report-only"
                            }

                            private fun isScriptCapableDocumentMime(mimeType: String): Boolean {
                                return mimeType.equals("text/html", ignoreCase = true) ||
                                    mimeType.equals("application/xhtml+xml", ignoreCase = true) ||
                                    mimeType.equals("image/svg+xml", ignoreCase = true) ||
                                    mimeType.equals("text/xml", ignoreCase = true) ||
                                    mimeType.equals("application/xml", ignoreCase = true)
                            }
                            private fun isSameLocalDeviceOrigin(uri: Uri, apNet: Network?): Boolean {
                                val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()
                                val reqHost = uri.host?.lowercase(Locale.ROOT)?.removeSurrounding("[", "]")
                                val reqPort = normalizedPort(uri)
                                val baseHost = targetHost
                                return (scheme == "http" || scheme == "https") &&
                                    (targetScheme == null || scheme == targetScheme) &&
                                    baseHost != null &&
                                    targetPort > 0 &&
                                    reqHost == baseHost &&
                                    reqPort == targetPort &&
                                    LocalDeviceHostValidator.isLocalDeviceHost(baseHost, apNet)
                            }

                            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                val reqUri = request?.url ?: return true
                                val apNet = app.wifiManager.getApNetwork()
                                return !isSameLocalDeviceOrigin(reqUri, apNet)
                            }

                            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                super.onPageStarted(view, url, favicon)
                                isLoading = true
                                view?.evaluateJavascript(BLOCK_WEBRTC_SHIM_JS, null)
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                super.onPageFinished(view, url)
                                isLoading = false
                                view?.evaluateJavascript(BLOCK_WEBRTC_SHIM_JS, null)
                            }

                            override fun onRenderProcessGone(
                                view: WebView?,
                                detail: RenderProcessGoneDetail?
                            ): Boolean {
                                isLoading = false
                                loadBlocked = true
                                if (webViewRef === view) {
                                    webViewRef = null
                                }
                                view?.apply {
                                    stopLoading()
                                    removeAllViews()
                                    destroy()
                                }
                                return true
                            }

                            override fun shouldInterceptRequest(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): WebResourceResponse? {
                                if (request == null) return null
                                val scheme = request.url.scheme?.lowercase(Locale.ROOT).orEmpty()
                                if (scheme == "data" || scheme == "blob") {
                                    return super.shouldInterceptRequest(view, request)
                                }
                                val apNet = app.wifiManager.getApNetwork()
                                if (!isSameLocalDeviceOrigin(request.url, apNet)) {
                                    return syntheticErrorResponse(403, "Forbidden")
                                }

                                val method = request.method.uppercase(Locale.ROOT)
                                if (method == "GET" || method == "HEAD") {
                                    return try {
                                        val client = synchronized(localClientLock) {
                                            val existing = cachedLocalClient
                                            if (cachedClientInitialized && cachedApNet == apNet && existing != null) {
                                                existing
                                            } else {
                                                app.wifiManager.localDeviceBaseClient.newBuilder()
                                                    .followRedirects(false)
                                                    .followSslRedirects(false)
                                                    .apply {
                                                        if (apNet != null) {
                                                            socketFactory(apNet.socketFactory)
                                                            dns(LocalDeviceHostValidator.createLocalDeviceOnlyDns(apNet))
                                                        }
                                                    }
                                                    .connectTimeout(5, TimeUnit.SECONDS)
                                                    .readTimeout(10, TimeUnit.SECONDS)
                                                    .build().also {
                                                        cachedApNet = apNet
                                                        cachedLocalClient = it
                                                        cachedClientInitialized = true
                                                    }
                                            }
                                        }

                                        val reqBuilder = Request.Builder()
                                            .url(request.url.toString())
                                            .method(method, null)

                                        request.requestHeaders?.forEach { (k, v) ->
                                            if (!isHopByHopHeader(k)) {
                                                reqBuilder.addHeader(k, v)
                                            }
                                        }

                                        val resp = client.newCall(reqBuilder.build()).execute()
                                        try {
                                            if (resp.isRedirect) {
                                                val location = resp.header("Location")
                                                val resolved = location?.let { resp.request.url.resolve(it) }?.toString()?.toUri()
                                                if (resolved != null && isSameLocalDeviceOrigin(resolved, apNet)) {
                                                    val redirectHeaders = mutableMapOf<String, String>()
                                                    for (i in 0 until resp.headers.size) {
                                                        val hName = resp.headers.name(i)
                                                        if (!isResponseHeaderBlocked(hName) && !hName.equals("location", ignoreCase = true)) {
                                                            redirectHeaders[hName] = resp.headers.value(i)
                                                        }
                                                    }
                                                    redirectHeaders["Location"] = resolved.toString()
                                                    val code = resp.code
                                                    val msg = if (resp.message.isBlank()) "Redirect" else resp.message
                                                    resp.close()
                                                    return WebResourceResponse(
                                                        "text/plain",
                                                        "UTF-8",
                                                        code,
                                                        msg,
                                                        redirectHeaders,
                                                        ByteArrayInputStream(ByteArray(0))
                                                    )
                                                }
                                                resp.close()
                                                return syntheticErrorResponse(403, "Forbidden")
                                            }
                                            if (resp.isSuccessful && resp.body != null) {
                                                val contentTypeHeader = resp.header("Content-Type") ?: "text/html"
                                                val mimeType = contentTypeHeader.substringBefore(';').trim()
                                                val encoding = if (contentTypeHeader.contains("charset=", ignoreCase = true)) {
                                                    contentTypeHeader.substringAfter("charset=", "UTF-8").substringBefore(';').trim()
                                                } else {
                                                    "UTF-8"
                                                }
                                                val headersMap = mutableMapOf<String, String>()
                                                for (i in 0 until resp.headers.size) {
                                                    val hName = resp.headers.name(i)
                                                    if (!isResponseHeaderBlocked(hName)) {
                                                        headersMap[hName] = resp.headers.value(i)
                                                    }
                                                }
                                                if (isScriptCapableDocumentMime(mimeType)) {
                                                    val hostToken = targetHost?.let { host ->
                                                        if (host.contains(":")) "[$host]" else host
                                                    } ?: "localhost"
                                                    val wsPort = app.wifiManager.getDiscoveredWsPort(validatedWebUiUrl) ?: 81
                                                    headersMap["Content-Security-Policy"] =
                                                        "default-src 'self'; " +
                                                        "script-src 'self' 'unsafe-inline' 'unsafe-eval'; " +
                                                        "style-src 'self' 'unsafe-inline'; " +
                                                        "img-src 'self' data: blob:; " +
                                                        "font-src 'self' data:; " +
                                                        "connect-src 'self' ws://$hostToken:$wsPort wss://$hostToken:$wsPort; " +
                                                        "object-src 'none'; " +
                                                        "base-uri 'self'; " +
                                                        "form-action 'self'; " +
                                                        "frame-ancestors 'none'"
                                                }
                                                WebResourceResponse(
                                                    mimeType,
                                                    encoding,
                                                    resp.code,
                                                    if (resp.message.isBlank()) "OK" else resp.message,
                                                    headersMap,
                                                    BoundedResponseInputStream(resp, MAX_WEB_UI_RESPONSE_BYTES)
                                                )
                                            } else {
                                                resp.close()
                                                syntheticErrorResponse(502, "Bad Gateway")
                                            }
                                        } catch (e: Exception) {
                                            resp.close()
                                            throw e
                                        }
                                    } catch (_: UnknownHostException) {
                                        syntheticErrorResponse(403, "Forbidden")
                                    } catch (_: SecurityException) {
                                        syntheticErrorResponse(403, "Forbidden")
                                    } catch (_: Exception) {
                                        syntheticErrorResponse(502, "Bad Gateway")
                                    }
                                }
                                return super.shouldInterceptRequest(view, request)
                            }
                        }
                        loadUrl(validatedWebUiUrl)
                    }
                }
            )
        }
        }

        if (isLoading) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.5f)),
                contentAlignment = Alignment.Center
            ) {
                LoadingIndicator(modifier = Modifier.size(36.dp))
            }
        }
    }
}
