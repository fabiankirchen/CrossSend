package com.crosssend.app.converter

import android.annotation.SuppressLint
import android.app.Presentation
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.core.content.edit
import androidx.core.graphics.createBitmap
import androidx.core.graphics.get
import androidx.core.net.toUri
import com.crosssend.app.CrossSendApp
import com.crosssend.app.util.DateUtils
import com.crosssend.app.util.SafeLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.math.roundToInt

data class XtchRenderResult(
    val pageCount: Int,
    val title: String?,
    val excerpt: String?,
    val colorCoverFile: File?,
    val leadImageUrl: String? = null,
    val publishedDate: Date? = null,
    val author: String? = null
)

internal enum class BoxKind {
    TEXT_LINE,
    HARD_MEDIA,
    SOFT_CONTAINER,
    HEADING_KEEP,
    WIDOW_ORPHAN
}

internal data class LayoutBox(
    val top: Int,
    val bottom: Int,
    val isKeepBlock: Boolean = false,
    val isSoftKeepBlock: Boolean = false,
    val kind: BoxKind = when {
        !isKeepBlock -> BoxKind.TEXT_LINE
        isSoftKeepBlock -> BoxKind.SOFT_CONTAINER
        else -> BoxKind.HARD_MEDIA
    }
)

internal data class BgLayer(
    val top: Int,
    val bottom: Int,
    val left: Int,
    val right: Int,
    val isRoot: Boolean = false
)

internal data class MediaRect(
    val top: Int,
    val bottom: Int,
    val left: Int,
    val right: Int
)

/**
 * Renders live web pages in a hardware-backed offscreen VirtualDisplay Chromium WebView
 * sized to the target CrossPoint reader's aspect ratio, computes DOM-aware page breaks,
 * and encodes every page into 2-bit grayscale XTH blobs inside an .xtch file.
 */
object WebPageXtchRenderer {
    private const val TAG = "WebPageXtchRenderer"
    private const val MAX_PAGES = 120
    private const val CSS_MOBILE_WIDTH = 360f
    private const val MIN_MOBILE_CSS_WIDTH = 320f
    private const val MAX_MOBILE_CSS_WIDTH = 480f
    private val CHROME_MAJOR_REGEX = Regex("""Chrome/(\d+)""")
    const val MOBILE_USER_AGENT_PUBLIC =
        "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    @Volatile
    private var cachedMobileUserAgent: String? = null

    internal fun buildReducedMobileUserAgentFromDefault(defaultUa: String?): String {
        val major = defaultUa
            ?.let { CHROME_MAJOR_REGEX.find(it)?.groupValues?.getOrNull(1)?.toIntOrNull() }
            ?.takeIf { it in 90..999 }
            ?: return MOBILE_USER_AGENT_PUBLIC
        return "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$major.0.0.0 Mobile Safari/537.36"
    }

    fun buildMobileUserAgent(context: Context): String {
        cachedMobileUserAgent?.let { return it }
        val defaultUa = try {
            WebSettings.getDefaultUserAgent(context)
        } catch (_: Throwable) {
            null
        }
        val reduced = buildReducedMobileUserAgentFromDefault(defaultUa)
        cachedMobileUserAgent = reduced
        return reduced
    }
    private const val PREF_WEB_ZOOM = "xtch_web_zoom_percent"
    private const val PREF_LIGHTEN_DARK = "xtch_lighten_dark_pages"
    private const val PREF_SHOW_PAGE_NUMBERS = "xtch_show_page_numbers"
    private const val PREF_XTCH_FOOTER_STYLE = "xtch_footer_style"
    private const val PREF_WEB_COLOR_SCHEME = "xtch_web_color_scheme"
    private val renderMutex = Mutex()

    enum class XtchFooterStyle(val prefValue: String) {
        OFF("off"),
        PROGRESS_BAR("progress_bar"),
        PAGE_NUMBERS("page_numbers"),
        BOTH("both");

        companion object {
            fun fromPrefValue(value: String?): XtchFooterStyle? =
                entries.firstOrNull { it.prefValue.equals(value, ignoreCase = true) }
        }
    }

    enum class WebColorScheme(val prefValue: String) {
        LIGHT("light"),
        DARK("dark");

        companion object {
            fun fromPrefValue(value: String?): WebColorScheme =
                entries.firstOrNull { it.prefValue.equals(value, ignoreCase = true) } ?: LIGHT
        }
    }

    internal fun computeContentCropWidth(
        viewW: Int,
        actualCssW: Int,
        cssW: Int,
        cssToViewScale: Float,
        measuredDpr: Float
    ): Int {
        if (viewW <= 0 || measuredDpr <= 0.5f || actualCssW !in 180..(cssW + 24)) {
            return viewW
        }
        val rawRight = (actualCssW * cssToViewScale).roundToInt()
        val minCrop = (viewW * 0.45f).roundToInt()
        val maxCrop = (viewW * 0.97f).roundToInt()
        return if (rawRight in minCrop until maxCrop) rawRight else viewW
    }

    private val FOOTER_BOLD_TYPEFACE: android.graphics.Typeface by lazy {
        android.graphics.Typeface.create(android.graphics.Typeface.SANS_SERIF, android.graphics.Typeface.BOLD)
    }

    internal data class ZoomViewportConfig(
        val cssWidth: Float,
        val textZoomPercent: Int
    )

    internal fun computeZoomViewportConfig(zoomPercent: Int): ZoomViewportConfig {
        val clampedZoom = zoomPercent.coerceIn(75, 140)
        val desiredCssW = CSS_MOBILE_WIDTH * 100f / clampedZoom.toFloat()
        val effectiveCssW = desiredCssW.coerceIn(MIN_MOBILE_CSS_WIDTH, MAX_MOBILE_CSS_WIDTH)
        val layoutScale = CSS_MOBILE_WIDTH / effectiveCssW
        val residualTextZoom = (clampedZoom.toFloat() / layoutScale).roundToInt().coerceIn(85, 130)
        return ZoomViewportConfig(
            cssWidth = effectiveCssW,
            textZoomPercent = residualTextZoom
        )
    }

    fun getWebZoomPercent(context: Context): Int {
        return context.getSharedPreferences("crosspoint_prefs", Context.MODE_PRIVATE)
            .getInt(PREF_WEB_ZOOM, 100)
            .coerceIn(75, 140)
    }

    fun setWebZoomPercent(context: Context, percent: Int) {
        context.getSharedPreferences("crosspoint_prefs", Context.MODE_PRIVATE)
            .edit {
                putInt(PREF_WEB_ZOOM, percent.coerceIn(75, 140))
            }
    }

    fun isLightenDarkPagesEnabled(context: Context): Boolean {
        return context.getSharedPreferences("crosspoint_prefs", Context.MODE_PRIVATE)
            .getBoolean(PREF_LIGHTEN_DARK, true)
    }

    fun setLightenDarkPagesEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences("crosspoint_prefs", Context.MODE_PRIVATE)
            .edit {
                putBoolean(PREF_LIGHTEN_DARK, enabled)
            }
    }

    fun getFooterStyle(context: Context): XtchFooterStyle {
        val prefs = context.getSharedPreferences("crosspoint_prefs", Context.MODE_PRIVATE)
        val raw = prefs.getString(PREF_XTCH_FOOTER_STYLE, null)
        XtchFooterStyle.fromPrefValue(raw)?.let { return it }
        return if (prefs.getBoolean(PREF_SHOW_PAGE_NUMBERS, false)) {
            XtchFooterStyle.PROGRESS_BAR
        } else {
            XtchFooterStyle.OFF
        }
    }

    fun setFooterStyle(context: Context, style: XtchFooterStyle) {
        context.getSharedPreferences("crosspoint_prefs", Context.MODE_PRIVATE)
            .edit {
                putString(PREF_XTCH_FOOTER_STYLE, style.prefValue)
                putBoolean(PREF_SHOW_PAGE_NUMBERS, style != XtchFooterStyle.OFF)
            }
    }

    fun isPageNumbersEnabled(context: Context): Boolean {
        return getFooterStyle(context) != XtchFooterStyle.OFF
    }

    fun setPageNumbersEnabled(context: Context, enabled: Boolean) {
        setFooterStyle(context, if (enabled) XtchFooterStyle.PROGRESS_BAR else XtchFooterStyle.OFF)
    }

    fun getWebColorScheme(context: Context): WebColorScheme {
        val raw = context.getSharedPreferences("crosspoint_prefs", Context.MODE_PRIVATE)
            .getString(PREF_WEB_COLOR_SCHEME, WebColorScheme.LIGHT.prefValue)
        return WebColorScheme.fromPrefValue(raw)
    }

    fun setWebColorScheme(context: Context, scheme: WebColorScheme) {
        context.getSharedPreferences("crosspoint_prefs", Context.MODE_PRIVATE)
            .edit {
                putString(PREF_WEB_COLOR_SCHEME, scheme.prefValue)
            }
    }

    fun createWebViewThemeContext(baseContext: Context, useDarkMode: Boolean): Context {
        val themeRes = if (useDarkMode) {
            android.R.style.Theme_Material_NoActionBar
        } else {
            android.R.style.Theme_Material_Light_NoActionBar
        }
        val wrapped = ContextThemeWrapper(baseContext, themeRes)
        val baseUiMode = baseContext.resources.configuration.uiMode
        val nightFlag = if (useDarkMode) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        val overrideConfig = Configuration().apply {
            uiMode = (baseUiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or nightFlag
        }
        wrapped.applyOverrideConfiguration(overrideConfig)
        return wrapped
    }

    fun applyWebViewColorScheme(settings: WebSettings, useDarkMode: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            settings.isAlgorithmicDarkeningAllowed = useDarkMode
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            @Suppress("DEPRECATION")
            settings.forceDark = if (useDarkMode) {
                WebSettings.FORCE_DARK_ON
            } else {
                WebSettings.FORCE_DARK_OFF
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun renderUrlToXtch(
        context: Context,
        url: String,
        outputFile: File,
        title: String,
        author: String?,
        existingCoverFile: File? = null
    ): XtchRenderResult? {
        val normalizedUrl = DocumentProcessor.normalizeExternalHttpsUrl(
            url,
            stripTracking = CrossSendApp.instance.settingsRepository.settings.value.stripTrackingParams
        )
        require(EInkImageOptimizer.isSafeHttpsExternalUrl(normalizedUrl)) {
            "Blocked unsafe URL for XTCH render: ${com.crosssend.app.util.SafeLogger.redactUrl(normalizedUrl)}"
        }
        return renderMutex.withLock {
        val (targetW, targetH) = EInkImageOptimizer.getTargetScreenDimensions(context)
        val zoomPercent = getWebZoomPercent(context)
        val zoomConfig = computeZoomViewportConfig(zoomPercent)
        val lightenDark = isLightenDarkPagesEnabled(context)
        val footerStyle = getFooterStyle(context)
        val showFooter = footerStyle != XtchFooterStyle.OFF
        val webColorScheme = getWebColorScheme(context)
        val useDarkWebMode = webColorScheme == WebColorScheme.DARK
        val effectiveLightenDark = if (useDarkWebMode) false else lightenDark
        val pageBaseColor = if (useDarkWebMode) Color.BLACK else Color.WHITE
        val topMarginTargetPx = (targetH * 0.0225f).roundToInt().coerceIn(8, 24)
        val bottomMarginTargetPx = when (footerStyle) {
            XtchFooterStyle.OFF -> (targetH * 0.0175f).roundToInt().coerceIn(6, 20)
            XtchFooterStyle.PROGRESS_BAR -> (targetH * 0.024f).roundToInt().coerceIn(18, 26)
            XtchFooterStyle.PAGE_NUMBERS,
            XtchFooterStyle.BOTH -> (targetH * 0.036f).roundToInt().coerceIn(28, 38)
        }
        val usableTargetH = (targetH - topMarginTargetPx - bottomMarginTargetPx).coerceAtLeast(100)
        val deviceFallbackLang = java.util.Locale.getDefault().language.ifBlank { "en" }

        val parsedHost = normalizedUrl.toUri().host.orEmpty()
        withContext(Dispatchers.IO) {
            if (parsedHost.isNotBlank()) {
                EInkImageOptimizer.ssrfSafeDns.lookup(parsedHost)
            }
        }

        val pageStreamFile = File.createTempFile("xtch_stream_", ".bin", context.cacheDir)
        val pageOffsets = mutableListOf<Long>()
        val pageSizes = mutableListOf<Int>()
        val pageFooterBgColors = mutableListOf<Int>()
        var pageTitle: String? = null
        var excerpt: String? = null
        var leadImageUrl: String? = null
        var leadImageDataUrl: String? = null
        var heroFallbackCoverFile: File? = null
        var publishedDate: Date? = null
        var extractedAuthor: String? = null

        try {
            val rendered = withTimeoutOrNull(75_000L) {
                withContext(Dispatchers.Main) {
            val activeActivity = if (CrossSendApp.instance.isAppInForeground) {
                CrossSendApp.instance.currentActivityRef?.get()?.takeIf {
                    !it.isFinishing && !it.isDestroyed
                }
            } else {
                null
            }
            val decorView = activeActivity?.window?.decorView as? ViewGroup
            val hostContext = activeActivity ?: context.applicationContext

            val metrics = hostContext.resources.displayMetrics
            val effectiveCssWidth = zoomConfig.cssWidth
            val virtualDensity = (targetW.toFloat() / effectiveCssWidth).coerceAtLeast(1f)
            val virtualDensityDpi = (virtualDensity * 160f).roundToInt().coerceIn(120, 480)

            val cssW = effectiveCssWidth.roundToInt()
            val cssH = (effectiveCssWidth * usableTargetH.toFloat() / targetW.toFloat()).roundToInt().coerceAtLeast(200)
            var viewW = targetW
            var viewH = usableTargetH

            var imageReader: ImageReader? = null
            var virtualDisplay: VirtualDisplay? = null
            var presentation: Presentation? = null
            var fallbackContainer: FrameLayout? = null
            var webView: WebView? = null
            val frameSignal = AtomicReference<CompletableDeferred<Unit>?>(null)

            fun createConfiguredWebView(wvContext: Context): WebView {
                return WebView(createWebViewThemeContext(wvContext, useDarkWebMode)).apply {
                    setBackgroundColor(pageBaseColor)
                    isVerticalScrollBarEnabled = false
                    isHorizontalScrollBarEnabled = false
                    try {
                        val allowThirdPartyCookies = hostContext
                            .getSharedPreferences("crosssend_prefs", Context.MODE_PRIVATE)
                            .getBoolean("allow_third_party_cookies", false)
                        CookieManager.getInstance().setAcceptCookie(true)
                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, allowThirdPartyCookies)
                    } catch (_: Exception) {}
                    settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        loadsImagesAutomatically = true
                        allowFileAccess = false
                        allowContentAccess = false
                        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                        setSupportMultipleWindows(false)
                        useWideViewPort = false
                        loadWithOverviewMode = false
                        textZoom = zoomConfig.textZoomPercent
                        cacheMode = WebSettings.LOAD_DEFAULT
                        setGeolocationEnabled(false)
                        safeBrowsingEnabled = true
                        userAgentString = buildMobileUserAgent(wvContext)
                        mediaPlaybackRequiresUserGesture = false
                        applyWebViewColorScheme(this, useDarkWebMode)
                    }
                    onResume()
                }
            }

            fun attachVirtualDisplay(
                widthPx: Int,
                heightPx: Int,
                dpi: Int,
                usePresentationContextForWebView: Boolean
            ): Boolean {
                var localReader: ImageReader? = null
                var localVd: VirtualDisplay? = null
                var localPres: Presentation? = null
                var localWv: WebView? = null
                return try {
                    val dm = hostContext.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                        ?: return false
                    localReader = ImageReader.newInstance(widthPx, heightPx, PixelFormat.RGBA_8888, 2)
                    localReader.setOnImageAvailableListener({ r ->
                        if (frameSignal.get() != null) {
                            frameSignal.getAndSet(null)?.complete(Unit)
                        } else {
                            // Drain unrequested frames cleanly so BufferQueue never stalls
                            try {
                                r.acquireLatestImage()?.close()
                            } catch (_: Exception) {}
                        }
                    }, Handler(Looper.getMainLooper()))
                    localVd = dm.createVirtualDisplay(
                        "CrossSendXtchRender",
                        widthPx,
                        heightPx,
                        dpi,
                        localReader.surface,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                    )
                    val presentationThemeRes = if (useDarkWebMode) {
                        android.R.style.Theme_Material_NoActionBar
                    } else {
                        android.R.style.Theme_Material_Light_NoActionBar
                    }
                    localPres = Presentation(hostContext, localVd.display, presentationThemeRes)
                    localWv = createConfiguredWebView(if (usePresentationContextForWebView) localPres.context else hostContext)
                    val root = FrameLayout(localPres.context).apply {
                        setBackgroundColor(pageBaseColor)
                        addView(localWv, FrameLayout.LayoutParams(widthPx, heightPx))
                    }
                    localPres.setContentView(root)
                    localPres.show()
                    imageReader = localReader
                    virtualDisplay = localVd
                    presentation = localPres
                    webView = localWv
                    true
                } catch (t: Throwable) {
                    SafeLogger.w(TAG, "VirtualDisplay setup failed (${widthPx}x$heightPx @ ${dpi}dpi)", t)
                    try {
                        localWv?.let { (it.parent as? ViewGroup)?.removeView(it) }
                    } catch (_: Exception) {}
                    try { localPres?.dismiss() } catch (_: Exception) {}
                    try {
                        localWv?.stopLoading()
                        localWv?.destroy()
                    } catch (_: Exception) {}
                    try { localVd?.release() } catch (_: Exception) {}
                    try { localReader?.close() } catch (_: Exception) {}
                    webView = null
                    presentation = null
                    virtualDisplay = null
                    imageReader = null
                    false
                }
            }

            fun releaseVirtualDisplayAndWebView() {
                try { webView?.stopLoading() } catch (_: Exception) {}
                try {
                    webView?.let { (it.parent as? ViewGroup)?.removeView(it) }
                } catch (_: Exception) {}
                try { presentation?.dismiss() } catch (_: Exception) {}
                try { webView?.destroy() } catch (_: Exception) {}
                try { virtualDisplay?.release() } catch (_: Exception) {}
                try { imageReader?.close() } catch (_: Exception) {}
                webView = null
                presentation = null
                virtualDisplay = null
                imageReader = null
            }

            var renderContextMode = "detached"
            try {
                // Prefer a 1:1 VirtualDisplay sized to targetW x usableTargetH with Presentation context;
                // verify Chromium actually honors the virtual display's density (some Android builds lock
                // WebView DPR to the primary display, which would otherwise shrink CSS viewport to ~160px).
                var presentationAttached = attachVirtualDisplay(
                    widthPx = viewW,
                    heightPx = viewH,
                    dpi = virtualDensityDpi,
                    usePresentationContextForWebView = true
                )
                if (presentationAttached) {
                    renderContextMode = "virtualDisplay"
                    val probeWv = webView!!
                    val initWidthSpec = View.MeasureSpec.makeMeasureSpec(viewW, View.MeasureSpec.EXACTLY)
                    val initHeightSpec = View.MeasureSpec.makeMeasureSpec(viewH, View.MeasureSpec.EXACTLY)
                    probeWv.measure(initWidthSpec, initHeightSpec)
                    probeWv.layout(0, 0, viewW, viewH)
                    awaitAnimationFrames(probeWv)

                    val metricsProbe = evaluateJsString(
                        probeWv,
                        "JSON.stringify({dpr: Number(window.devicePixelRatio || 0), w: Math.round(window.innerWidth || 0)})"
                    )
                    var actualDpr = 0f
                    var actualInnerW = 0
                    if (!metricsProbe.isNullOrBlank()) {
                        try {
                            val mJson = JSONObject(metricsProbe)
                            actualDpr = mJson.optDouble("dpr", 0.0).toFloat()
                            actualInnerW = mJson.optInt("w", 0)
                        } catch (_: Exception) {}
                    }
                    val honoredVirtualDensity = actualDpr > 0.5f &&
                        kotlin.math.abs(actualDpr - virtualDensity) <= 0.08f &&
                        (actualInnerW <= 0 || actualInnerW in (cssW - 4)..(cssW + 4))

                    if (!honoredVirtualDensity) {
                        val effectiveDensity = minOf(
                            if (actualDpr > 0.5f) actualDpr else metrics.density.coerceAtLeast(1f),
                            3.0f
                        )
                        val effectiveDpi = (effectiveDensity * 160f).roundToInt().coerceAtLeast(160)
                        SafeLogger.d(
                            TAG,
                            "WebView ignored 1:1 VirtualDisplay density (dpr=$actualDpr, innerW=$actualInnerW, expected=$virtualDensity); switching to ${effectiveDensity}x supersampled viewport"
                        )
                        releaseVirtualDisplayAndWebView()
                        viewW = (cssW * effectiveDensity).roundToInt().coerceAtLeast(targetW)
                        viewH = (cssH * effectiveDensity).roundToInt().coerceAtLeast(usableTargetH)
                        presentationAttached = attachVirtualDisplay(
                            widthPx = viewW,
                            heightPx = viewH,
                            dpi = effectiveDpi,
                            usePresentationContextForWebView = false
                        )
                        renderContextMode = if (presentationAttached) "virtualDisplay" else "detached"
                    }
                }

                if (!presentationAttached && decorView != null) {
                    val fallbackDensity = metrics.density.coerceAtLeast(1f)
                    viewW = (cssW * fallbackDensity).roundToInt().coerceAtLeast(targetW)
                    viewH = (cssH * fallbackDensity).roundToInt().coerceAtLeast(usableTargetH)
                    val wv = createConfiguredWebView(hostContext)
                    val container = FrameLayout(hostContext).apply {
                        layoutParams = ViewGroup.LayoutParams(viewW, viewH)
                        translationZ = -1f
                        addView(wv, FrameLayout.LayoutParams(viewW, viewH))
                    }
                    decorView.addView(container, 0)
                    fallbackContainer = container
                    webView = wv
                    renderContextMode = "decorView"
                } else if (!presentationAttached && webView == null) {
                    val fallbackDensity = metrics.density.coerceAtLeast(1f)
                    viewW = (cssW * fallbackDensity).roundToInt().coerceAtLeast(targetW)
                    viewH = (cssH * fallbackDensity).roundToInt().coerceAtLeast(usableTargetH)
                    webView = createConfiguredWebView(hostContext)
                }

                val activeWebView = webView ?: return@withContext false

                val widthSpec = View.MeasureSpec.makeMeasureSpec(viewW, View.MeasureSpec.EXACTLY)
                val heightSpec = View.MeasureSpec.makeMeasureSpec(viewH, View.MeasureSpec.EXACTLY)
                activeWebView.measure(widthSpec, heightSpec)
                activeWebView.layout(0, 0, viewW, viewH)

                val pageLoaded = CompletableDeferred<Boolean>()
                val currentProgress = AtomicInteger(0)
                val renderProcessGone = AtomicBoolean(false)
                val dnsNegativeCache = ConcurrentHashMap<String, Long>()
                val dnsNegativeTtlMs = 15_000L
                activeWebView.webChromeClient = object : WebChromeClient() {
                    override fun onPermissionRequest(request: PermissionRequest?) {
                        request?.deny()
                    }

                    override fun onGeolocationPermissionsShowPrompt(
                        origin: String?,
                        callback: GeolocationPermissions.Callback?
                    ) {
                        callback?.invoke(origin, false, false)
                    }

                    override fun onProgressChanged(view: WebView?, newProgress: Int) {
                        currentProgress.set(newProgress)
                        val curUrl = view?.url
                        if (newProgress >= 96 && !curUrl.isNullOrBlank() && curUrl != "about:blank" && !pageLoaded.isCompleted) {
                            pageLoaded.complete(true)
                        }
                    }
                }
                activeWebView.webViewClient = object : WebViewClient() {
                    private val dnsPositiveCache = ConcurrentHashMap<String, Long>()
                    private val dnsPositiveTtlMs = 15_000L

                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                        val reqUrl = request?.url?.toString() ?: return true
                        return !EInkImageOptimizer.isSafeHttpsExternalUrl(reqUrl)
                    }

                    override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                        val reqUri = request?.url ?: return forbiddenResponse()
                        val scheme = reqUri.scheme?.lowercase(Locale.ROOT) ?: return forbiddenResponse()
                        val reqUrlStr = reqUri.toString()
                        if (scheme == "data" || scheme == "blob" || reqUrlStr == "about:blank") {
                            return null
                        }
                        if (!EInkImageOptimizer.isSafeHttpsExternalUrl(reqUrlStr)) {
                            SafeLogger.w(TAG, "Blocked unsafe subresource: ${SafeLogger.redactUrl(reqUrlStr)}")
                            return forbiddenResponse()
                        }
                        val host = reqUri.host ?: return forbiddenResponse()
                        if (isTrackerHost(host)) {
                            return emptyNoContentResponse()
                        }
                        val nowMs = System.currentTimeMillis()
                        val blockedAt = dnsNegativeCache[host]
                        if (blockedAt != null && nowMs - blockedAt <= dnsNegativeTtlMs) {
                            return forbiddenResponse()
                        }
                        val allowedAt = dnsPositiveCache[host]
                        if (allowedAt != null && nowMs - allowedAt <= dnsPositiveTtlMs) {
                            return null
                        }
                        return try {
                            EInkImageOptimizer.ssrfSafeDns.lookup(host)
                            dnsPositiveCache[host] = nowMs
                            null
                        } catch (e: Exception) {
                            dnsNegativeCache[host] = nowMs
                            SafeLogger.w(TAG, "Blocked DNS for host=${SafeLogger.redactHost(host)}", e)
                            forbiddenResponse()
                        }
                    }

                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                        super.onPageStarted(view, url, favicon)
                        view?.evaluateJavascript(
                            "(function(){try{window.WebSocket=function(){throw new Error('Blocked');};" +
                                "window.RTCPeerConnection=function(){throw new Error('Blocked');};" +
                                "window.webkitRTCPeerConnection=window.RTCPeerConnection;}catch(e){}})();",
                            null
                        )
                    }

                    override fun onPageFinished(view: WebView?, loadedUrl: String?) {
                        if (loadedUrl != null && loadedUrl != "about:blank" && currentProgress.get() >= 50 && !pageLoaded.isCompleted) {
                            pageLoaded.complete(true)
                        }
                    }

                    override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                        SafeLogger.w(TAG, "WebView render process gone (didCrash=${detail?.didCrash()}); aborting render")
                        renderProcessGone.set(true)
                        if (!pageLoaded.isCompleted) {
                            pageLoaded.complete(false)
                        }
                        return true
                    }
                }

                val safeHost = normalizedUrl.toUri().host ?: "(unknown)"
                val isDetachedMode = renderContextMode == "detached"
                SafeLogger.d(TAG, "Loading page ($renderContextMode, ${viewW}x$viewH px, target ${targetW}x$targetH) from host=$safeHost")
                activeWebView.settings.useWideViewPort = true
                activeWebView.settings.loadWithOverviewMode = false
                activeWebView.loadUrl(normalizedUrl)
                val loadedOk = withTimeoutOrNull(18_000L) { pageLoaded.await() }
                if (renderProcessGone.get() || loadedOk == false) {
                    return@withContext false
                }
                evaluateJsString(
                    activeWebView,
                    buildPreparePageJs(cssW, cssH, effectiveLightenDark, deviceFallbackLang, darkMode = useDarkWebMode, freezeMedia = false)
                )
                awaitAnimationFrames(activeWebView, isDetachedMode)
                waitForWebAssets(activeWebView, isAborted = { renderProcessGone.get() })
                if (renderProcessGone.get()) {
                    return@withContext false
                }
                evaluateJsString(
                    activeWebView,
                    buildPreparePageJs(cssW, cssH, effectiveLightenDark, deviceFallbackLang, darkMode = useDarkWebMode, freezeMedia = true)
                )
                if (waitForFrozenVideoImages(activeWebView, isAborted = { renderProcessGone.get() })) {
                    if (renderProcessGone.get()) {
                        return@withContext false
                    }
                    evaluateJsString(
                        activeWebView,
                        buildPreparePageJs(cssW, cssH, effectiveLightenDark, deviceFallbackLang, darkMode = useDarkWebMode, freezeMedia = true)
                    )
                }
                awaitAnimationFrames(activeWebView, isDetachedMode)
                awaitVisualState(activeWebView, isDetachedMode)
                delay(240L)
                if (renderProcessGone.get()) {
                    return@withContext false
                }

                val layoutJsonStr = evaluateJsString(
                    activeWebView,
                    buildPrepareAndMeasureJs(cssW, cssH)
                )

                val parsedBoxes = mutableListOf<LayoutBox>()
                val parsedBgLayers = mutableListOf<BgLayer>()
                val parsedMediaRects = mutableListOf<MediaRect>()
                var measuredCssH = cssH
                var actualCssW = cssW
                var measuredDpr = 0f
                var measuredVvScale = 1f
                var measuredViewportCssW = 0f
                var layoutPlan: PageLayoutPlan? = null
                val staticCuts = mutableListOf<Pair<Int, Int>>()
                if (!layoutJsonStr.isNullOrBlank()) {
                    withContext(Dispatchers.Default) {
                        try {
                            val json = JSONObject(layoutJsonStr)
                            pageTitle = json.optString("title").takeIf { it.isNotBlank() }
                            excerpt = json.optString("excerpt").takeIf { it.isNotBlank() }
                            leadImageUrl = json.optString("leadImage")
                                .takeIf { it.isNotBlank() && EInkImageOptimizer.isSafeHttpsExternalUrl(it) }
                            leadImageDataUrl = json.optString("leadImageDataUrl")
                                .takeIf { it.startsWith("data:image/", ignoreCase = true) && it.length <= 400_000 }
                            publishedDate = json.optString("publishedDate")
                                .takeIf { it.isNotBlank() }
                                ?.let { DateUtils.parseDate(it) }
                            extractedAuthor = json.optString("author").takeIf { it.isNotBlank() }
                            measuredCssH = json.optInt("pageCssH", cssH).coerceAtLeast(100)
                            actualCssW = json.optInt("pageCssW", cssW).coerceAtLeast(100)
                            measuredDpr = json.optDouble("dpr", 0.0).toFloat()
                            measuredVvScale = json.optDouble("vvScale", 1.0).toFloat().let { if (it in 0.25f..4f) it else 1f }
                            measuredViewportCssW = json.optDouble("viewportCssW", 0.0).toFloat()
                            val totalCssH = json.optInt("totalHeight", measuredCssH).coerceAtLeast(measuredCssH)
                            val firstContentTop = json.optInt("firstContentTop", 0).coerceAtLeast(0)

                            val rawBoxes = json.optJSONArray("boxes") ?: JSONArray()
                            for (i in 0 until rawBoxes.length()) {
                                val b = rawBoxes.optJSONArray(i) ?: continue
                                val t = b.optInt(0, 0)
                                val bot = b.optInt(1, 0)
                                val rawKind = b.optInt(2, 0)
                                if (bot > t) {
                                    val boxKind = when (rawKind) {
                                        1 -> BoxKind.HARD_MEDIA
                                        2 -> BoxKind.SOFT_CONTAINER
                                        3 -> BoxKind.HEADING_KEEP
                                        4 -> BoxKind.WIDOW_ORPHAN
                                        else -> BoxKind.TEXT_LINE
                                    }
                                    parsedBoxes.add(
                                        LayoutBox(
                                            top = t,
                                            bottom = bot,
                                            isKeepBlock = (boxKind != BoxKind.TEXT_LINE),
                                            isSoftKeepBlock = (boxKind == BoxKind.SOFT_CONTAINER),
                                            kind = boxKind
                                        )
                                    )
                                }
                            }

                            val rawBgLayers = json.optJSONArray("bgLayers") ?: JSONArray()
                            for (i in 0 until rawBgLayers.length()) {
                                val bl = rawBgLayers.optJSONArray(i) ?: continue
                                val t = bl.optInt(0, 0)
                                val bot = bl.optInt(1, 0)
                                val l = bl.optInt(2, 0)
                                val r = bl.optInt(3, 0)
                                val root = bl.optInt(4, 0) == 1
                                if (bot > t && r > l) {
                                    parsedBgLayers.add(BgLayer(top = t, bottom = bot, left = l, right = r, isRoot = root))
                                }
                            }

                            val rawMediaRects = json.optJSONArray("mediaRects") ?: JSONArray()
                            for (i in 0 until rawMediaRects.length()) {
                                val mr = rawMediaRects.optJSONArray(i) ?: continue
                                val t = mr.optInt(0, 0)
                                val bot = mr.optInt(1, 0)
                                val l = mr.optInt(2, 0)
                                val r = mr.optInt(3, 0)
                                if (bot > t && r > l) {
                                    parsedMediaRects.add(MediaRect(top = t, bottom = bot, left = l, right = r))
                                }
                            }

                            if (parsedBoxes.isNotEmpty()) {
                                layoutPlan = preparePageLayoutPlan(
                                    totalHeight = totalCssH,
                                    pageHeight = measuredCssH,
                                    firstContentTop = firstContentTop,
                                    rawBoxes = parsedBoxes
                                )
                            } else {
                                val ranges = json.optJSONArray("pages") ?: JSONArray()
                                for (i in 0 until minOf(ranges.length(), MAX_PAGES)) {
                                    val pair = ranges.optJSONArray(i) ?: continue
                                    val startCssY = pair.optInt(0, 0)
                                    val endCssY = pair.optInt(1, startCssY + measuredCssH)
                                    if (endCssY > startCssY) {
                                        staticCuts.add(startCssY to endCssY)
                                    }
                                }
                            }
                        } catch (e: Exception) {
                            SafeLogger.w(TAG, "Failed to parse layout cuts JSON", e)
                        }
                    }
                }

                if (layoutPlan == null && staticCuts.isEmpty()) {
                    staticCuts.add(0 to measuredCssH)
                }

                activeWebView.measure(widthSpec, heightSpec)
                activeWebView.layout(0, 0, viewW, viewH)
                delay(160L)

                val cssToViewScale = if (measuredDpr > 0.5f) {
                    measuredDpr * measuredVvScale
                } else {
                    viewW.toFloat() / actualCssW.toFloat()
                }
                val cropSrcW = computeContentCropWidth(
                    viewW = viewW,
                    actualCssW = actualCssW,
                    cssW = cssW,
                    cssToViewScale = cssToViewScale,
                    measuredDpr = measuredDpr
                )
                val effectiveViewportCssW = if (cropSrcW < viewW) {
                    actualCssW.toFloat()
                } else {
                    measuredViewportCssW.takeIf { it >= 100f } ?: actualCssW.toFloat()
                }
                SafeLogger.d(
                    TAG,
                    "Layout metrics: view=${viewW}x$viewH, css=${actualCssW}x$measuredCssH, vpW=$measuredViewportCssW, dpr=$measuredDpr, vvScale=$measuredVvScale, cropSrcW=$cropSrcW"
                )
                val viewBitmap = createBitmap(viewW, viewH)
                val viewCanvas = Canvas(viewBitmap)
                val pageBitmap = createBitmap(targetW, targetH)
                val pageCanvas = Canvas(pageBitmap)
                val downsamplePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                val xthScratch = withContext(Dispatchers.Default) {
                    XtcBuilder.XthScratchBuffers(targetW * targetH, targetW)
                }
                var areaSrcBuf: IntArray? = null
                var areaHorizBuf: IntArray? = null
                var areaDstBuf: IntArray? = null
                val paddedBitmapScratch = arrayOfNulls<Bitmap>(1)
                var hasNonBlankPage = false
                var scrollOverlaysHiddenOnce = false

                val pageStreamOut = withContext(Dispatchers.IO) {
                    BufferedOutputStream(FileOutputStream(pageStreamFile))
                }
                try {
                    var currentCssY = layoutPlan?.initialStartY?.toFloat() ?: 0f
                    var plannedCuts = if (layoutPlan != null) {
                        withContext(Dispatchers.Default) {
                            computeOptimalPageCuts(layoutPlan, measuredCssH, layoutPlan.initialStartY, MAX_PAGES)
                        }
                    } else {
                        emptyList()
                    }
                    var plannedIdx = 0
                    var pageIndex = 0
                    while (pageIndex < MAX_PAGES) {
                        if (renderProcessGone.get()) break
                        val plannedEndCssY: Float
                        val isLastPage: Boolean
                        if (layoutPlan != null) {
                            val yInt = kotlin.math.floor(currentCssY).toInt().coerceAtLeast(0)
                            if (yInt >= layoutPlan.effectiveTotalH) break
                            if (pageIndex > 0 && layoutPlan.contentBottom > 0 && yInt >= layoutPlan.contentBottom &&
                                !layoutPlan.validBoxes.any { it.bottom > yInt + 2 && it.top < layoutPlan.effectiveTotalH }
                            ) {
                                break
                            }
                            if (plannedIdx >= plannedCuts.size ||
                                kotlin.math.abs(yInt - plannedCuts[plannedIdx].first) > 10 ||
                                (plannedCuts[plannedIdx].second - yInt) > measuredCssH
                            ) {
                                plannedCuts = withContext(Dispatchers.Default) {
                                    computeOptimalPageCuts(
                                        plan = layoutPlan,
                                        pageHeight = measuredCssH,
                                        startY = yInt,
                                        maxPages = (MAX_PAGES - pageIndex).coerceAtLeast(1)
                                    )
                                }
                                plannedIdx = 0
                            }
                            if (plannedIdx >= plannedCuts.size) break
                            val planned = plannedCuts[plannedIdx++]
                            plannedEndCssY = planned.second.toFloat().coerceAtLeast(currentCssY + 16f)
                            isLastPage = plannedIdx >= plannedCuts.size &&
                                (planned.second >= layoutPlan.effectiveTotalH ||
                                    (layoutPlan.contentBottom > 0 && planned.second >= layoutPlan.contentBottom))
                        } else {
                            if (pageIndex >= staticCuts.size) break
                            val range = staticCuts[pageIndex]
                            currentCssY = range.first.toFloat()
                            plannedEndCssY = range.second.toFloat()
                            isLastPage = (pageIndex == staticCuts.lastIndex)
                        }

                        val scrollYPx = kotlin.math.floor(currentCssY * cssToViewScale).toInt().coerceAtLeast(0)
                        val sliceExpectsContent = withContext(Dispatchers.Default) {
                            parsedBoxes.any { it.bottom > currentCssY + 4f && it.top < plannedEndCssY - 4f }
                        }

                        val reader = imageReader
                        var frameSignalForPage: CompletableDeferred<Unit>? = null
                        if (reader != null) {
                            drainImageReader(reader)
                            frameSignalForPage = CompletableDeferred()
                            frameSignal.set(frameSignalForPage)
                        }

                        activeWebView.scrollTo(0, scrollYPx)
                        activeWebView.invalidate()
                        presentation?.window?.decorView?.postInvalidate()
                        awaitAnimationFrames(activeWebView, isDetachedMode)
                        awaitVisualState(activeWebView, isDetachedMode)

                        if (scrollYPx > 0 && !scrollOverlaysHiddenOnce) {
                            scrollOverlaysHiddenOnce = true
                            val hidOverlays = evaluateJsString(activeWebView, buildHideScrollOverlaysJs()) == "1"
                            if (hidOverlays) {
                                if (reader != null) {
                                    drainImageReader(reader)
                                    frameSignalForPage = CompletableDeferred()
                                    frameSignal.set(frameSignalForPage)
                                    activeWebView.invalidate()
                                    presentation?.window?.decorView?.postInvalidate()
                                }
                                awaitAnimationFrames(activeWebView, isDetachedMode)
                                awaitVisualState(activeWebView, isDetachedMode)
                            }
                        }

                        var actualScrollCssY = evaluateJsString(activeWebView, "String(window.scrollY || window.pageYOffset || 0)")
                            ?.toFloatOrNull()
                            ?: (activeWebView.scrollY.toFloat() / cssToViewScale)

                        val needsCorrectiveScroll = actualScrollCssY > currentCssY + 0.75f ||
                            (actualScrollCssY < currentCssY - 1.5f && activeWebView.scrollY == scrollYPx) ||
                            actualScrollCssY < currentCssY - 4f
                        if (needsCorrectiveScroll) {
                            val correctedScrollYPx = (scrollYPx + ((currentCssY - actualScrollCssY) * cssToViewScale).roundToInt())
                                .coerceAtLeast(0)
                            if (reader != null) {
                                drainImageReader(reader)
                                frameSignalForPage = CompletableDeferred()
                                frameSignal.set(frameSignalForPage)
                            }
                            activeWebView.scrollTo(0, correctedScrollYPx)
                            val targetCssInt = currentCssY.roundToInt().coerceAtLeast(0)
                            evaluateJsString(
                                activeWebView,
                                "(function(){ try { window.scrollTo({ top: $targetCssInt, left: 0, behavior: 'instant' }); } catch(e) { window.scrollTo(0, $targetCssInt); } if (document.documentElement) document.documentElement.scrollTop = $targetCssInt; if (document.body) document.body.scrollTop = $targetCssInt; })();"
                            )
                            activeWebView.invalidate()
                            presentation?.window?.decorView?.postInvalidate()
                            awaitAnimationFrames(activeWebView, isDetachedMode)
                            awaitVisualState(activeWebView, isDetachedMode)
                            actualScrollCssY = evaluateJsString(activeWebView, "String(window.scrollY || window.pageYOffset || 0)")
                                ?.toFloatOrNull()
                                ?: (activeWebView.scrollY.toFloat() / cssToViewScale)
                        }
                        if (pageIndex > 0 && (currentCssY - actualScrollCssY) >= (measuredCssH - 8f)) {
                            SafeLogger.w(TAG, "Stopping pagination at page ${pageIndex + 1}: viewport stuck at y=$actualScrollCssY (target=$currentCssY)")
                            break
                        }

                        var capturedFromSurface = false
                        if (reader != null && frameSignalForPage != null) {
                            withTimeoutOrNull(450L) { frameSignalForPage.await() }
                            frameSignal.compareAndSet(frameSignalForPage, null)
                            delay(85L)
                            val image = try {
                                reader.acquireLatestImage()
                            } catch (_: Exception) {
                                null
                            }
                            if (image != null) {
                                try {
                                    capturedFromSurface = withContext(Dispatchers.Default) {
                                        copyImageToBitmap(image, viewBitmap, viewW, viewH, paddedBitmapScratch)
                                    }
                                } finally {
                                    image.close()
                                }
                            }
                            if (capturedFromSurface && sliceExpectsContent && withContext(Dispatchers.Default) {
                                    countNonWhitePixelsSampled(viewBitmap, useDarkWebMode) == 0
                                }
                            ) {
                                // Compositor tile may still have been blank on first frame; wait briefly and retry
                                activeWebView.invalidate()
                                presentation?.window?.decorView?.postInvalidate()
                                awaitAnimationFrames(activeWebView)
                                delay(160L)
                                val retryImage = try {
                                    reader.acquireLatestImage()
                                } catch (_: Exception) {
                                    null
                                }
                                if (retryImage != null) {
                                    try {
                                        withContext(Dispatchers.Default) {
                                            copyImageToBitmap(retryImage, viewBitmap, viewW, viewH, paddedBitmapScratch)
                                        }
                                    } finally {
                                        retryImage.close()
                                    }
                                }
                            }
                        } else {
                            delay(if (pageIndex == 0) 180L else 100L)
                        }

                        if (!capturedFromSurface) {
                            viewCanvas.drawColor(pageBaseColor)
                            activeWebView.draw(viewCanvas)
                            actualScrollCssY = activeWebView.scrollY.toFloat() / cssToViewScale
                        }

                        val srcTopViewPx = ((currentCssY - actualScrollCssY) * cssToViewScale)
                            .roundToInt()
                            .coerceIn(0, (viewH - 1).coerceAtLeast(0))
                        val plannedBotViewPx = ((plannedEndCssY - actualScrollCssY) * cssToViewScale)
                            .roundToInt()
                            .coerceIn(srcTopViewPx + 1, viewH)

                        val cutInsideMedia = parsedMediaRects.any {
                            it.top < plannedEndCssY - 2f && it.bottom > plannedEndCssY + 2f
                        }
                        val finalBotViewPx = if (!isLastPage && layoutPlan != null && !cutInsideMedia) {
                            withContext(Dispatchers.Default) {
                                refineCutRowOnBitmap(
                                    bitmap = viewBitmap,
                                    srcTopPx = srcTopViewPx,
                                    plannedBotPx = plannedBotViewPx,
                                    cssToViewScale = cssToViewScale
                                )
                            }
                        } else {
                            plannedBotViewPx
                        }
                        val actualEndCssY = if (finalBotViewPx != plannedBotViewPx) {
                            actualScrollCssY + (finalBotViewPx.toFloat() / cssToViewScale)
                        } else {
                            plannedEndCssY
                        }

                        val visibleViewH = (finalBotViewPx - srcTopViewPx).coerceIn(1, viewH - srcTopViewPx)
                        val visibleTargetH = if (cropSrcW < viewW) {
                            ((visibleViewH.toFloat() / cropSrcW.toFloat()) * targetW.toFloat())
                                .roundToInt()
                                .coerceIn(1, usableTargetH)
                        } else {
                            ((visibleViewH.toFloat() / viewH.toFloat()) * usableTargetH)
                                .roundToInt()
                                .coerceIn(1, usableTargetH)
                        }

                        pageCanvas.drawColor(pageBaseColor)
                        val startCssInt = currentCssY.roundToInt()
                        val endCssInt = actualEndCssY.roundToInt()
                        val topBands = matchingBgBandsForEdge(
                            cutY = startCssInt,
                            isTopEdge = true,
                            pageHeight = measuredCssH,
                            bgLayers = parsedBgLayers
                        )
                        val botBands = matchingBgBandsForEdge(
                            cutY = endCssInt,
                            isTopEdge = false,
                            pageHeight = measuredCssH,
                            bgLayers = parsedBgLayers
                        )
                        if (cropSrcW == targetW && visibleViewH == visibleTargetH) {
                            withContext(Dispatchers.Default) {
                                paintContinuingMarginBackgrounds(
                                    pageCanvas = pageCanvas,
                                    viewBitmap = viewBitmap,
                                    bands = topBands,
                                    srcRowY = (srcTopViewPx + 1).coerceAtMost(finalBotViewPx - 1),
                                    marginTopPx = 0,
                                    marginBottomPx = topMarginTargetPx,
                                    actualCssW = actualCssW,
                                    viewW = cropSrcW,
                                    targetW = targetW
                                )
                                paintContinuingMarginBackgrounds(
                                    pageCanvas = pageCanvas,
                                    viewBitmap = viewBitmap,
                                    bands = botBands,
                                    srcRowY = (finalBotViewPx - 2).coerceAtLeast(srcTopViewPx),
                                    marginTopPx = topMarginTargetPx + visibleTargetH,
                                    marginBottomPx = targetH,
                                    actualCssW = actualCssW,
                                    viewW = cropSrcW,
                                    targetW = targetW
                                )
                                pageCanvas.drawBitmap(
                                    viewBitmap,
                                    Rect(0, srcTopViewPx, cropSrcW, finalBotViewPx),
                                    Rect(0, topMarginTargetPx, targetW, topMarginTargetPx + visibleTargetH),
                                    null
                                )
                            }
                        } else if (cropSrcW > targetW || visibleViewH > visibleTargetH) {
                            val srcNeeded = cropSrcW * visibleViewH
                            val srcBuf = areaSrcBuf?.takeIf { it.size >= srcNeeded }
                                ?: IntArray(srcNeeded).also { areaSrcBuf = it }
                            val horizNeeded = targetW * visibleViewH
                            val horizBuf = areaHorizBuf?.takeIf { it.size >= horizNeeded }
                                ?: IntArray(horizNeeded).also { areaHorizBuf = it }
                            val dstNeeded = targetW * visibleTargetH
                            val dstBuf = areaDstBuf?.takeIf { it.size >= dstNeeded }
                                ?: IntArray(dstNeeded).also { areaDstBuf = it }

                            withContext(Dispatchers.Default) {
                                paintContinuingMarginBackgrounds(
                                    pageCanvas = pageCanvas,
                                    viewBitmap = viewBitmap,
                                    bands = topBands,
                                    srcRowY = (srcTopViewPx + 1).coerceAtMost(finalBotViewPx - 1),
                                    marginTopPx = 0,
                                    marginBottomPx = topMarginTargetPx,
                                    actualCssW = actualCssW,
                                    viewW = cropSrcW,
                                    targetW = targetW
                                )
                                paintContinuingMarginBackgrounds(
                                    pageCanvas = pageCanvas,
                                    viewBitmap = viewBitmap,
                                    bands = botBands,
                                    srcRowY = (finalBotViewPx - 2).coerceAtLeast(srcTopViewPx),
                                    marginTopPx = topMarginTargetPx + visibleTargetH,
                                    marginBottomPx = targetH,
                                    actualCssW = actualCssW,
                                    viewW = cropSrcW,
                                    targetW = targetW
                                )
                                viewBitmap.getPixels(srcBuf, 0, cropSrcW, 0, srcTopViewPx, cropSrcW, visibleViewH)
                                downsampleAreaArgb(
                                    srcPixels = srcBuf,
                                    srcWidth = cropSrcW,
                                    srcHeight = visibleViewH,
                                    dstWidth = targetW,
                                    dstHeight = visibleTargetH,
                                    scratchHoriz = horizBuf,
                                    scratchOut = dstBuf
                                )
                                pageBitmap.setPixels(dstBuf, 0, targetW, 0, topMarginTargetPx, targetW, visibleTargetH)
                            }
                        } else {
                            withContext(Dispatchers.Default) {
                                paintContinuingMarginBackgrounds(
                                    pageCanvas = pageCanvas,
                                    viewBitmap = viewBitmap,
                                    bands = topBands,
                                    srcRowY = (srcTopViewPx + 1).coerceAtMost(finalBotViewPx - 1),
                                    marginTopPx = 0,
                                    marginBottomPx = topMarginTargetPx,
                                    actualCssW = actualCssW,
                                    viewW = cropSrcW,
                                    targetW = targetW
                                )
                                paintContinuingMarginBackgrounds(
                                    pageCanvas = pageCanvas,
                                    viewBitmap = viewBitmap,
                                    bands = botBands,
                                    srcRowY = (finalBotViewPx - 2).coerceAtLeast(srcTopViewPx),
                                    marginTopPx = topMarginTargetPx + visibleTargetH,
                                    marginBottomPx = targetH,
                                    actualCssW = actualCssW,
                                    viewW = cropSrcW,
                                    targetW = targetW
                                )
                                pageCanvas.drawBitmap(
                                    viewBitmap,
                                    Rect(0, srcTopViewPx, cropSrcW, finalBotViewPx),
                                    Rect(0, topMarginTargetPx, targetW, topMarginTargetPx + visibleTargetH),
                                    downsamplePaint
                                )
                            }
                        }

                        val sampledNonWhite = if (isDetachedMode || pageIndex == 0 || isLastPage || pageIndex == MAX_PAGES - 1 ||
                            (pageSizes.isNotEmpty() && !sliceExpectsContent)
                        ) {
                            withContext(Dispatchers.Default) {
                                countNonWhitePixelsSampled(pageBitmap, useDarkWebMode)
                            }
                        } else {
                            -1
                        }
                        if (pageSizes.isNotEmpty() && !sliceExpectsContent && sampledNonWhite == 0) {
                            SafeLogger.d(TAG, "Skipping blank page ${pageIndex + 1} (no expected content and 0 foreground pixels)")
                            if (isLastPage) break
                            currentCssY = maxOf(actualEndCssY, currentCssY + 16f)
                            pageIndex++
                            continue
                        }
                        if (sampledNonWhite > 0) {
                            hasNonBlankPage = true
                        }

                        if (showFooter) {
                            val sampleY = (targetH - bottomMarginTargetPx / 2).coerceIn(0, targetH - 1)
                            val xs = intArrayOf(
                                (targetW / 4).coerceIn(0, targetW - 1),
                                (targetW / 2).coerceIn(0, targetW - 1),
                                ((targetW * 3) / 4).coerceIn(0, targetW - 1)
                            )
                            val lumas = IntArray(3) { sIdx ->
                                val px = pageBitmap[xs[sIdx], sampleY]
                                (77 * Color.red(px) + 150 * Color.green(px) + 29 * Color.blue(px)) shr 8
                            }
                            lumas.sort()
                            val medianLuma = lumas[1]
                            val snappedBg = when {
                                medianLuma >= 210 -> Color.WHITE
                                medianLuma >= 110 -> Color.rgb(170, 170, 170)
                                else -> Color.BLACK
                            }
                            pageFooterBgColors.add(snappedBg)
                        }

                        if (pageIndex == 0 || isLastPage || pageIndex == MAX_PAGES - 1) {
                            SafeLogger.d(TAG, "Page ${pageIndex + 1} drawn (surface=$capturedFromSurface, nonWhite=$sampledNonWhite)")
                        }

                        if (pageIndex == 0 && existingCoverFile == null && heroFallbackCoverFile == null && parsedMediaRects.isNotEmpty() && effectiveViewportCssW > 0f && viewH > 0) {
                            val bestHero = parsedMediaRects
                                .filter { it.top < actualEndCssY && it.bottom > currentCssY }
                                .mapNotNull { mr ->
                                    val lPx = ((mr.left.toFloat() / effectiveViewportCssW) * cropSrcW).roundToInt().coerceIn(0, cropSrcW)
                                    val rPx = ((mr.right.toFloat() / effectiveViewportCssW) * cropSrcW).roundToInt().coerceIn(0, cropSrcW)
                                    val tPx = ((mr.top.toFloat() - actualScrollCssY) * cssToViewScale).roundToInt().coerceIn(srcTopViewPx, finalBotViewPx)
                                    val bPx = ((mr.bottom.toFloat() - actualScrollCssY) * cssToViewScale).roundToInt().coerceIn(srcTopViewPx, finalBotViewPx)
                                    val rw = rPx - lPx
                                    val rh = bPx - tPx
                                    if (rw >= (cropSrcW * 0.45f).toInt() && rh >= (viewH * 0.14f).toInt()) {
                                        Rect(lPx, tPx, rPx, bPx)
                                    } else null
                                }
                                .maxByOrNull { it.width() * it.height() }
                            if (bestHero != null) {
                                heroFallbackCoverFile = withContext(Dispatchers.IO) {
                                    saveHeroFallbackCrop(context, viewBitmap, bestHero)
                                }
                            }
                        }

                        val pagePhotoRects = if (parsedMediaRects.isNotEmpty() && effectiveViewportCssW > 0f && viewH > 0) {
                            withContext(Dispatchers.Default) {
                                parsedMediaRects.mapNotNull { mr ->
                                    if (mr.bottom <= currentCssY || mr.top >= actualEndCssY) {
                                        null
                                    } else {
                                        val lPx = ((mr.left.toFloat() / effectiveViewportCssW) * targetW).roundToInt().coerceIn(0, targetW)
                                        val rPx = ((mr.right.toFloat() / effectiveViewportCssW) * targetW).roundToInt().coerceIn(0, targetW)
                                        val relTopView = ((maxOf(mr.top.toFloat(), currentCssY) - currentCssY) * cssToViewScale)
                                        val relBotView = ((minOf(mr.bottom.toFloat(), actualEndCssY) - currentCssY) * cssToViewScale)
                                        val tPx = (topMarginTargetPx + (relTopView / viewH.toFloat()) * usableTargetH)
                                            .roundToInt().coerceIn(topMarginTargetPx, topMarginTargetPx + visibleTargetH)
                                        val bPx = (topMarginTargetPx + (relBotView / viewH.toFloat()) * usableTargetH)
                                            .roundToInt().coerceIn(topMarginTargetPx, topMarginTargetPx + visibleTargetH)
                                        if (rPx > lPx && bPx > tPx) Rect(lPx, tPx, rPx, bPx) else null
                                    }
                                }
                            }
                        } else emptyList()

                        val pageSize = withContext(Dispatchers.Default) {
                            val xthBlob = XtcBuilder.bitmapToXthPage(pageBitmap, pagePhotoRects, xthScratch)
                            withContext(Dispatchers.IO) {
                                pageStreamOut.write(xthBlob)
                            }
                            xthBlob.size
                        }
                        val nextOffset = if (pageOffsets.isEmpty()) 0L else pageOffsets.last() + pageSizes.last().toLong()
                        pageOffsets.add(nextOffset)
                        pageSizes.add(pageSize)

                        if (isLastPage) break
                        currentCssY = maxOf(actualEndCssY, currentCssY + 16f)
                        pageIndex++
                    }
                } finally {
                    withContext(Dispatchers.IO + NonCancellable) {
                        try {
                            pageStreamOut.flush()
                        } catch (_: Exception) {}
                        try {
                            pageStreamOut.close()
                        } catch (_: Exception) {}
                    }
                    frameSignal.set(null)
                    paddedBitmapScratch[0]?.let { if (!it.isRecycled) it.recycle() }
                    paddedBitmapScratch[0] = null
                    viewBitmap.recycle()
                    pageBitmap.recycle()
                }
                if (isDetachedMode && pageSizes.isNotEmpty() && !hasNonBlankPage) {
                    SafeLogger.e(TAG, "Aborting XTCH render (detached): all ${pageSizes.size} captured page(s) are blank")
                    return@withContext false
                }
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val safeHost = SafeLogger.redactHost(normalizedUrl.toUri().host)
                SafeLogger.e(TAG, "WebView XTCH render failed for host=$safeHost", e)
                false
            } finally {
                try { webView?.stopLoading() } catch (_: Exception) {}
                try {
                    webView?.let { (it.parent as? ViewGroup)?.removeView(it) }
                } catch (_: Exception) {}
                try { presentation?.dismiss() } catch (_: Exception) {}
                try {
                    fallbackContainer?.let { container ->
                        (container.parent as? ViewGroup)?.removeView(container)
                    }
                } catch (_: Exception) {}
                try { webView?.destroy() } catch (_: Exception) {}
                try { virtualDisplay?.release() } catch (_: Exception) {}
                try { imageReader?.close() } catch (_: Exception) {}
            }
                }
            } ?: false

            if (!rendered || pageSizes.isEmpty()) {
                try { heroFallbackCoverFile?.delete() } catch (_: Exception) {}
                return null
            }

            if (showFooter && pageSizes.size > 1) {
                withContext(Dispatchers.IO) {
                    stampFooterOnXthStreamFile(
                        pageStreamFile = pageStreamFile,
                        pageOffsets = pageOffsets,
                        pageSizes = pageSizes,
                        pageFooterBgColors = pageFooterBgColors,
                        targetW = targetW,
                        targetH = targetH,
                        bottomMarginTargetPx = bottomMarginTargetPx,
                        footerStyle = footerStyle
                    )
                }
            }

            var downloadedOptCover: OptimizedImage? = null
            var resultColorCoverFile: File? = null
            var buildSucceeded = false
            val resolvedLeadUrl = leadImageUrl
            val resolvedLeadDataUrl = leadImageDataUrl
            val resolvedHeroFallback = heroFallbackCoverFile
            try {
                var coverBlob: ByteArray? = null
                val coverSourceFile: File? = when {
                    existingCoverFile != null && existingCoverFile.exists() && existingCoverFile.canRead() -> existingCoverFile
                    !resolvedLeadUrl.isNullOrBlank() -> {
                        downloadedOptCover = try {
                            ((context.applicationContext as? CrossSendApp)?.imageOptimizer ?: EInkImageOptimizer(context)).optimizeImage(
                                imageUrl = resolvedLeadUrl,
                                index = 0,
                                isCover = true,
                                maxDimOverride = maxOf(targetW, targetH),
                                jpegQualityOverride = 82
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }
                        resultColorCoverFile = downloadedOptCover?.colorCoverFile?.takeIf { it.exists() }
                        downloadedOptCover?.localFile?.takeIf { it.exists() }?.let { local ->
                            if (resultColorCoverFile == null) local else resultColorCoverFile
                        } ?: decodeDataUrlCoverToTempFile(context, resolvedLeadDataUrl)?.also {
                            resultColorCoverFile = it
                        } ?: resolvedHeroFallback?.takeIf { it.exists() }?.also {
                            resultColorCoverFile = it
                        }
                    }
                    !resolvedLeadDataUrl.isNullOrBlank() -> {
                        decodeDataUrlCoverToTempFile(context, resolvedLeadDataUrl)?.also {
                            resultColorCoverFile = it
                        } ?: resolvedHeroFallback?.takeIf { it.exists() }?.also {
                            resultColorCoverFile = it
                        }
                    }
                    resolvedHeroFallback != null && resolvedHeroFallback.exists() -> {
                        resultColorCoverFile = resolvedHeroFallback
                        resolvedHeroFallback
                    }
                    else -> null
                }
                if (coverSourceFile != null && coverSourceFile.exists()) {
                    coverBlob = withContext(Dispatchers.Default) {
                        buildEInkCoverXthPage(coverSourceFile, targetW, targetH)
                    }
                }
                downloadedOptCover?.localFile?.let { local ->
                    if (local != resultColorCoverFile) {
                        try { local.delete() } catch (_: Exception) {}
                    }
                }

                val leadingCover = coverBlob?.takeIf { it.isNotEmpty() }
                val totalPageCount = pageSizes.size + if (leadingCover != null) 1 else 0

                val effectiveTitle = title.ifBlank { pageTitle ?: "Article" }
                val effectiveAuthor = author?.takeIf { it.isNotBlank() } ?: extractedAuthor
                val built = withContext(Dispatchers.IO) {
                    XtcBuilder.buildXtchFromPageFile(
                        outputFile = outputFile,
                        title = effectiveTitle,
                        author = effectiveAuthor,
                        pageBlobFile = pageStreamFile,
                        pageSizes = pageSizes,
                        width = targetW,
                        height = targetH,
                        leadingPageBlob = leadingCover
                    )
                }
                if (!built) {
                    return null
                }

                buildSucceeded = true
                SafeLogger.d(TAG, "Successfully built XTCH (${outputFile.length()} bytes, $totalPageCount pages)")
                return XtchRenderResult(
                    pageCount = totalPageCount,
                    title = effectiveTitle,
                    excerpt = excerpt,
                    colorCoverFile = resultColorCoverFile,
                    leadImageUrl = resolvedLeadUrl,
                    publishedDate = publishedDate,
                    author = effectiveAuthor
                )
            } finally {
                if (!buildSucceeded) {
                    try { resultColorCoverFile?.delete() } catch (_: Exception) {}
                }
                if (resolvedHeroFallback != null && resolvedHeroFallback !== resultColorCoverFile) {
                    try { resolvedHeroFallback.delete() } catch (_: Exception) {}
                }
                downloadedOptCover?.localFile?.let { local ->
                    if (local != resultColorCoverFile) {
                        try { local.delete() } catch (_: Exception) {}
                    }
                }
            }
        } finally {
            try { pageStreamFile.delete() } catch (_: Exception) {}
        }
        }
    }

    private fun saveHeroFallbackCrop(context: Context, viewBitmap: Bitmap, rect: Rect): File? {
        return try {
            val left = rect.left.coerceIn(0, viewBitmap.width - 1)
            val top = rect.top.coerceIn(0, viewBitmap.height - 1)
            val right = rect.right.coerceIn(left + 1, viewBitmap.width)
            val bottom = rect.bottom.coerceIn(top + 1, viewBitmap.height)
            val w = right - left
            val h = bottom - top
            if (w < 40 || h < 40) return null
            val cropped = Bitmap.createBitmap(viewBitmap, left, top, w, h)
            try {
                val outFile = File.createTempFile("xtch_cover_src_", ".jpg", context.cacheDir)
                FileOutputStream(outFile).use { out ->
                    cropped.compress(Bitmap.CompressFormat.JPEG, 85, out)
                }
                outFile
            } finally {
                if (!cropped.isRecycled) cropped.recycle()
            }
        } catch (e: Exception) {
            SafeLogger.w(TAG, "Failed to save hero fallback crop", e)
            null
        }
    }

    private fun decodeDataUrlCoverToTempFile(context: Context, dataUrl: String?): File? {
        if (dataUrl.isNullOrBlank() || !dataUrl.startsWith("data:image/", ignoreCase = true)) return null
        val commaIdx = dataUrl.indexOf(',')
        if (commaIdx <= 0 || commaIdx >= dataUrl.length - 1) return null
        return try {
            val header = dataUrl.substring(0, commaIdx)
            if (!header.contains(";base64", ignoreCase = true)) return null
            val rawBytes = android.util.Base64.decode(dataUrl.substring(commaIdx + 1), android.util.Base64.DEFAULT)
            if (rawBytes.isEmpty()) return null
            val boundsOpts = android.graphics.BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            android.graphics.BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, boundsOpts)
            val srcW = boundsOpts.outWidth
            val srcH = boundsOpts.outHeight
            if (!EInkImageOptimizer.isAllowedImageDimensions(srcW, srcH)) {
                return null
            }
            val (targetW, targetH) = EInkImageOptimizer.getTargetScreenDimensions(context)
            val sampleSize = EInkImageOptimizer.computeBoundedSampleSize(srcW, srcH, targetW, targetH)
            val decodeOpts = android.graphics.BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val bmp = android.graphics.BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decodeOpts) ?: return null
            try {
                val outFile = File.createTempFile("xtch_cover_src_", ".jpg", context.cacheDir)
                FileOutputStream(outFile).use { out ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
                }
                outFile
            } finally {
                if (!bmp.isRecycled) bmp.recycle()
            }
        } catch (e: Exception) {
            SafeLogger.w(TAG, "Failed to decode data URL cover", e)
            null
        }
    }

    internal fun createEInkCoverBitmap(source: Bitmap, targetW: Int, targetH: Int): Bitmap {
        val result = createBitmap(targetW, targetH)
        val canvas = Canvas(result)
        canvas.drawColor(Color.WHITE)
        val scale = maxOf(
            targetW.toFloat() / source.width.coerceAtLeast(1),
            targetH.toFloat() / source.height.coerceAtLeast(1)
        )
        val drawnW = source.width * scale
        val drawnH = source.height * scale
        val left = (targetW - drawnW) / 2f
        val top = (targetH - drawnH) / 2f
        val destRect = android.graphics.RectF(left, top, left + drawnW, top + drawnH)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(source, null, destRect, paint)
        return result
    }

    private fun buildEInkCoverXthPage(coverFile: File, targetW: Int, targetH: Int): ByteArray? {
        var decoded: Bitmap? = null
        var coverBmp: Bitmap? = null
        return try {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(coverFile.absolutePath, bounds)
            if (!EInkImageOptimizer.isAllowedImageDimensions(bounds.outWidth, bounds.outHeight)) return null
            val maxTarget = maxOf(targetW, targetH)
            val inSample = EInkImageOptimizer.computeBoundedSampleSize(bounds.outWidth, bounds.outHeight, maxTarget, maxTarget)
            val opts = android.graphics.BitmapFactory.Options().apply {
                inSampleSize = inSample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            decoded = android.graphics.BitmapFactory.decodeFile(coverFile.absolutePath, opts) ?: return null
            coverBmp = createEInkCoverBitmap(decoded, targetW, targetH)
            XtcBuilder.bitmapToXthPage(coverBmp, listOf(Rect(0, 0, targetW, targetH)))
        } catch (e: Exception) {
            SafeLogger.w(TAG, "Failed to encode XTCH cover page", e)
            null
        } finally {
            if (coverBmp != null && !coverBmp.isRecycled) coverBmp.recycle()
            if (decoded != null && !decoded.isRecycled) decoded.recycle()
        }
    }

    private fun drainImageReader(reader: ImageReader) {
        while (true) {
            val img = try {
                reader.acquireNextImage()
            } catch (_: Exception) {
                null
            } ?: break
            img.close()
        }
    }

    private fun copyImageToBitmap(
        image: Image,
        dest: Bitmap,
        width: Int,
        height: Int,
        paddedScratch: Array<Bitmap?>? = null
    ): Boolean {
        return try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            buffer.rewind()
            val pixelStride = plane.pixelStride.coerceAtLeast(4)
            val rowStride = plane.rowStride
            val rowPixels = rowStride / pixelStride
            if (rowPixels == width && pixelStride == 4) {
                dest.copyPixelsFromBuffer(buffer)
                return true
            }
            val paddedWidth = maxOf(width, rowPixels)
            val reusable = paddedScratch?.get(0)?.takeIf {
                !it.isRecycled && it.width == paddedWidth && it.height == height
            }
            val paddedBitmap = reusable ?: createBitmap(paddedWidth, height).also { created ->
                if (paddedScratch != null) {
                    paddedScratch[0]?.let { old -> if (!old.isRecycled) old.recycle() }
                    paddedScratch[0] = created
                }
            }
            try {
                paddedBitmap.copyPixelsFromBuffer(buffer)
                val c = Canvas(dest)
                c.drawBitmap(paddedBitmap, Rect(0, 0, width, height), Rect(0, 0, width, height), null)
            } finally {
                if (paddedScratch == null) {
                    paddedBitmap.recycle()
                }
            }
            true
        } catch (e: Exception) {
            SafeLogger.w(TAG, "copyImageToBitmap failed", e)
            false
        }
    }

    private suspend fun awaitAnimationFrames(webView: WebView, isDetached: Boolean = false) {
        if (isDetached) return
        withTimeoutOrNull(250L) {
            repeat(2) {
                kotlinx.coroutines.suspendCancellableCoroutine<Unit> { cont ->
                    webView.postOnAnimation {
                        if (cont.isActive) cont.resume(Unit)
                    }
                }
            }
        }
    }

    private suspend fun awaitVisualState(webView: WebView, isDetached: Boolean = false) {
        if (isDetached) return
        withTimeoutOrNull(400L) {
            kotlinx.coroutines.suspendCancellableCoroutine<Unit> { cont ->
                try {
                    webView.postVisualStateCallback(System.nanoTime(), object : WebView.VisualStateCallback() {
                        override fun onComplete(requestId: Long) {
                            if (cont.isActive) cont.resume(Unit)
                        }
                    })
                } catch (_: Exception) {
                    if (cont.isActive) cont.resume(Unit)
                }
            }
        }
    }

    private suspend fun waitForWebAssets(webView: WebView, isAborted: () -> Boolean = { false }) {
        if (isAborted()) return
        // Trigger lazy-loaded images and web fonts so they receive real dimensions before pagination measurement
        val activateLazyJs = """
            (function() {
                try {
                    window.__xtchFontsReady = false;
                    if (document.fonts && document.fonts.ready) {
                        document.fonts.ready.then(function() { window.__xtchFontsReady = true; })
                            .catch(function() { window.__xtchFontsReady = true; });
                    } else {
                        window.__xtchFontsReady = true;
                    }
                    var imgs = Array.prototype.slice.call(document.images || []);
                    for (var i = 0; i < imgs.length; i++) {
                        var img = imgs[i];
                        img.loading = 'eager';
                        img.decoding = 'sync';
                        img.removeAttribute('loading');
                        var dataSrc = img.getAttribute('data-src') || img.getAttribute('data-lazy-src') || img.getAttribute('data-original');
                        if (dataSrc && (!img.getAttribute('src') || img.getAttribute('src').indexOf('data:') === 0)) {
                            img.setAttribute('src', dataSrc);
                        }
                        var dataSrcset = img.getAttribute('data-srcset');
                        if (dataSrcset && !img.getAttribute('srcset')) {
                            img.setAttribute('srcset', dataSrcset);
                        }
                    }
                    var sources = Array.prototype.slice.call(document.querySelectorAll('picture source[data-srcset]'));
                    for (var s = 0; s < sources.length; s++) {
                        if (!sources[s].getAttribute('srcset')) {
                            sources[s].setAttribute('srcset', sources[s].getAttribute('data-srcset'));
                        }
                    }
                    var vids = Array.prototype.slice.call(document.querySelectorAll('video'));
                    for (var vi = 0; vi < vids.length; vi++) {
                        var v = vids[vi];
                        var vr = v.getBoundingClientRect();
                        if (vr.width >= 60 && vr.height >= 40 && !v.getAttribute('poster')) {
                            if (v.readyState < 2) {
                                v.muted = true;
                                v.playsInline = true;
                                v.preload = 'auto';
                                try {
                                    var playRes = v.play();
                                    if (playRes && playRes.catch) playRes.catch(function(){});
                                } catch (ePlay) {}
                            }
                            if (v.readyState >= 1 && isFinite(v.duration) && v.duration > 0.6 && v.currentTime < 0.25) {
                                try {
                                    v.currentTime = Math.min(v.duration * 0.35, 1.5);
                                } catch (eSeek) {}
                            }
                        }
                    }
                } catch (e) {}
            })();
        """.trimIndent()
        evaluateJsString(webView, activateLazyJs)

        // Warmup scroll sweep so IntersectionObserver lazy sections and deferred images hydrate before layout measurement
        for (frac in floatArrayOf(0.25f, 0.55f, 0.85f, 0f)) {
            if (isAborted()) return
            evaluateJsString(
                webView,
                "(function(){ var h = Math.max(document.documentElement.scrollHeight||0, document.body?document.body.scrollHeight:0); var y = Math.floor(h * $frac); try { window.scrollTo({ top: y, left: 0, behavior: 'instant' }); } catch (e) { window.scrollTo(0, y); } })();"
            )
            delay(140L)
        }
        if (isAborted()) return
        evaluateJsString(webView, activateLazyJs)

        val js = """
            (function() {
                try {
                    var bodyLen = (document.body && document.body.innerText) ? document.body.innerText.trim().length : 0;
                    var imgs = Array.prototype.slice.call(document.images || []);
                    var pending = imgs.filter(function(i) {
                        var hasSrc = !!(i.currentSrc || i.getAttribute('src'));
                        if (!hasSrc || i.complete !== false) return false;
                        if (i.closest && i.closest('[hidden], [aria-hidden="true"]')) return false;
                        var cs = window.getComputedStyle(i);
                        if (cs.display === 'none' || cs.visibility === 'hidden') return false;
                        var r = i.getBoundingClientRect();
                        if ((r.width > 0 && r.width <= 3) || (r.height > 0 && r.height <= 3)) return false;
                        return true;
                    }).length;
                    var fontsOk = (window.__xtchFontsReady === true) || !document.fonts || document.fonts.status === 'loaded';
                    return (bodyLen > 40 && pending === 0 && fontsOk) ? "1" : "0";
                } catch (e) { return "1"; }
            })();
        """.trimIndent()
        for (attempt in 0 until 12) {
            if (isAborted()) return
            val res = evaluateJsString(webView, js)
            if (res == "1") break
            delay(250L)
        }
    }

    private suspend fun waitForFrozenVideoImages(webView: WebView, isAborted: () -> Boolean = { false }): Boolean {
        if (isAborted()) return false
        val hasStills = evaluateJsString(
            webView,
            "(function(){ return document.querySelectorAll('img.__xtch_video_still').length > 0 ? '1' : '0'; })();"
        ) == "1"
        if (!hasStills) return false
        val checkJs = """
            (function() {
                try {
                    var imgs = Array.prototype.slice.call(document.querySelectorAll('img.__xtch_video_still'));
                    var allDone = true;
                    for (var i = 0; i < imgs.length; i++) {
                        var im = imgs[i];
                        if (!im.complete) {
                            allDone = false;
                            continue;
                        }
                        if (im.naturalWidth === 0 && im.dataset && im.dataset.xtchFallbackSrc) {
                            im.src = im.dataset.xtchFallbackSrc;
                            delete im.dataset.xtchFallbackSrc;
                            allDone = false;
                        }
                    }
                    return allDone ? "1" : "0";
                } catch (e) { return "1"; }
            })();
        """.trimIndent()
        for (attempt in 0 until 16) {
            if (isAborted()) return true
            val done = evaluateJsString(webView, checkJs)
            if (done == "1") break
            delay(150L)
        }
        return true
    }

    private suspend fun evaluateJsString(webView: WebView, script: String): String? {
        return withTimeoutOrNull(15_000L) {
            kotlinx.coroutines.suspendCancellableCoroutine { cont ->
                webView.evaluateJavascript(script) { raw ->
                    val decoded = try {
                        if (raw == null || raw == "null") null
                        else JSONTokener(raw).nextValue()?.toString()
                    } catch (_: Exception) {
                        raw
                    }
                    if (cont.isActive) cont.resume(decoded)
                }
            }
        }
    }

    private fun countNonWhitePixelsSampled(bitmap: Bitmap, isDarkBackground: Boolean = false): Int {
        var count = 0
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return 0
        val stepX = maxOf(1, w / 48)
        val stepY = maxOf(1, h / 80)
        val rowPixels = IntArray(w)
        var y = 0
        while (y < h) {
            bitmap.getPixels(rowPixels, 0, w, 0, y, w, 1)
            var x = 0
            while (x < w) {
                val c = rowPixels[x]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val hasForeground = if (isDarkBackground) {
                    r > 10 || g > 10 || b > 10
                } else {
                    r < 245 || g < 245 || b < 245
                }
                if (hasForeground) count++
                x += stepX
            }
            y += stepY
        }
        return count
    }

    private val TRACKER_HOST_SUFFIXES = setOf(
        "doubleclick.net",
        "googlesyndication.com",
        "google-analytics.com",
        "googletagmanager.com",
        "googleadservices.com",
        "facebook.net",
        "connect.facebook.net",
        "pixel.facebook.com",
        "scorecardresearch.com",
        "quantserve.com",
        "taboola.com",
        "outbrain.com",
        "criteo.com",
        "adnxs.com",
        "rubiconproject.com",
        "pubmatic.com",
        "amazon-adsystem.com",
        "hotjar.com",
        "segment.io",
        "mixpanel.com",
        "amplitude.com",
        "newrelic.com",
        "sentry.io",
        "chartbeat.com",
        "omtrdc.net"
    )

    internal fun isTrackerHost(host: String): Boolean {
        val clean = host.trim().lowercase(Locale.ROOT)
        if (clean.isEmpty()) return false
        return TRACKER_HOST_SUFFIXES.any { suffix -> clean == suffix || clean.endsWith(".$suffix") }
    }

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

    private fun buildHideScrollOverlaysJs(): String {
        return """
            (function() {
                try {
                    var vh = window.innerHeight || 600;
                    var els = document.querySelectorAll('*');
                    var changed = false;
                    for (var i = 0; i < els.length; i++) {
                        var el = els[i];
                        var tag = (el.tagName || '').toLowerCase();
                        if (tag === 'html' || tag === 'body') continue;
                        var cs = window.getComputedStyle(el);
                        if (cs.position === 'fixed') {
                            var fr = el.getBoundingClientRect();
                            if (fr.height < vh * 0.70) {
                                if (cs.visibility !== 'hidden' || parseFloat(cs.opacity || '1') > 0.01) {
                                    changed = true;
                                }
                                el.style.setProperty('visibility', 'hidden', 'important');
                                el.style.setProperty('opacity', '0', 'important');
                                el.style.setProperty('pointer-events', 'none', 'important');
                            }
                        } else if (cs.position === 'sticky') {
                            var sr = el.getBoundingClientRect();
                            if (sr.height < vh * 0.40 && (sr.top <= 16 || sr.bottom >= vh - 16)) {
                                changed = true;
                                // Un-stick without collapsing flow height so measured Y-coordinates never shift
                                el.style.setProperty('position', 'relative', 'important');
                                el.style.setProperty('top', 'auto', 'important');
                                el.style.setProperty('bottom', 'auto', 'important');
                            }
                        }
                    }
                    return changed ? "1" : "0";
                } catch (e) { return "0"; }
            })();
        """.trimIndent()
    }

    internal fun buildPreparePageJs(
        fallbackCssW: Int,
        fallbackCssH: Int,
        lightenDark: Boolean,
        fallbackLang: String = "en",
        darkMode: Boolean = false,
        freezeMedia: Boolean = true
    ): String {
        val safeFallbackLang = fallbackLang.trim()
            .replace('_', '-')
            .filter { it in 'a'..'z' || it in 'A'..'Z' || it == '-' }
            .take(10)
            .ifBlank { "en" }
        val colorSchemeCssRule = if (!darkMode) ":root { color-scheme: light only !important; } " else ""
        return """
            (function() {
                try {
                    var rawViewportW = window.innerWidth || 0;
                    var actualViewportW = Math.floor(rawViewportW);
                    var pageW = (actualViewportW >= 180 && actualViewportW <= ($fallbackCssW + 16)) ? actualViewportW : $fallbackCssW;
                    var pageH = $fallbackCssH;

                    var metaVp = document.querySelector('meta[name="viewport"]');
                    if (!metaVp) {
                        metaVp = document.createElement('meta');
                        metaVp.setAttribute('name', 'viewport');
                        if (document.head) document.head.appendChild(metaVp);
                    }
                    if (metaVp) {
                        metaVp.setAttribute('content', 'width=' + pageW + ', initial-scale=1.0, minimum-scale=1.0, maximum-scale=1.0, user-scalable=no');
                    }

                    ${if (!darkMode) """
                    if (!document.getElementById('__xtch_cs_meta')) {
                        var metaCs = document.createElement('meta');
                        metaCs.id = '__xtch_cs_meta';
                        metaCs.setAttribute('name', 'color-scheme');
                        metaCs.setAttribute('content', 'light only');
                        if (document.head) document.head.appendChild(metaCs);
                    }
                    """ else ""}

                    if (document.body && !document.documentElement.dataset.xtchBodyMarginChecked) {
                        document.documentElement.dataset.xtchBodyMarginChecked = '1';
                        var initBodyCs = window.getComputedStyle(document.body);
                        var origML = Math.min(16, Math.round(parseFloat(initBodyCs.marginLeft) || 0));
                        var origMR = Math.min(16, Math.round(parseFloat(initBodyCs.marginRight) || 0));
                        var origPL = parseFloat(initBodyCs.paddingLeft) || 0;
                        var origPR = parseFloat(initBodyCs.paddingRight) || 0;
                        if (origML >= 4 && origPL < 4) {
                            document.body.style.setProperty('padding-left', origML + 'px', 'important');
                        }
                        if (origMR >= 4 && origPR < 4) {
                            document.body.style.setProperty('padding-right', origMR + 'px', 'important');
                        }
                    }

                    if (!document.documentElement.getAttribute('lang') || !document.documentElement.getAttribute('lang').trim()) {
                        var metaLang = document.querySelector('meta[http-equiv="content-language"], meta[property="og:locale"]');
                        var detectedLang = (metaLang && metaLang.content) ? metaLang.content.trim().replace('_', '-').split(',')[0].trim() : '';
                        document.documentElement.setAttribute('lang', /^[a-zA-Z]{2,3}(?:-[a-zA-Z0-9]{2,4})?$/.test(detectedLang) ? detectedLang : '$safeFallbackLang');
                    }

                    if (!document.getElementById('__xtch_style')) {
                        var style = document.createElement('style');
                        style.id = '__xtch_style';
                        style.textContent =
                            '$colorSchemeCssRule' +
                            'html { position: static !important; width: ' + pageW + 'px !important; max-width: ' + pageW + 'px !important; ' +
                            'height: auto !important; min-height: 0 !important; max-height: none !important; ' +
                            'overflow-x: clip !important; overflow-y: visible !important; overflow-anchor: none !important; ' +
                            'scroll-behavior: auto !important; scroll-snap-type: none !important; ' +
                            'margin: 0 !important; padding: 0 !important; box-sizing: border-box !important; } ' +
                            'body { position: static !important; width: ' + pageW + 'px !important; max-width: ' + pageW + 'px !important; ' +
                            'height: auto !important; min-height: 0 !important; max-height: none !important; ' +
                            'overflow-x: clip !important; overflow-y: visible !important; overflow-anchor: none !important; ' +
                            'scroll-behavior: auto !important; scroll-snap-type: none !important; ' +
                            'margin: 0 !important; box-sizing: border-box !important; -webkit-font-smoothing: antialiased !important; } ' +
                            'main, article, section, header, nav, footer, aside, figure, blockquote, pre, ul, ol, p, h1, h2, h3, h4, h5, h6 { ' +
                            'max-width: 100% !important; box-sizing: border-box !important; } ' +
                            'main, article, header, nav { overflow-x: clip !important; } ' +
                            'body, p, li, dt, dd, blockquote, figcaption, h1, h2, h3, h4, h5, h6, a, code, td, th, div, span { ' +
                            'overflow-wrap: break-word !important; word-wrap: break-word !important; } ' +
                            'pre { white-space: pre-wrap !important; overflow-wrap: anywhere !important; } ' +
                            'p, li, dt, dd, blockquote, figcaption, td, th, h1, h2, h3, h4, h5, h6 { ' +
                            'hyphens: auto !important; -webkit-hyphens: auto !important; hyphenate-limit-chars: 6 3 2; } ' +
                            'code, pre, kbd, samp, var { hyphens: none !important; -webkit-hyphens: none !important; } ' +
                            'img, svg, video, iframe, table { max-width: 100% !important; } ' +
                            'img:not([class*="fill"]):not([style*="height: 100%"]):not([style*="height:100%"]), video { height: auto; } ' +
                            '[data-xtch-annotated-graphic="1"] * { hyphens: none !important; -webkit-hyphens: none !important; } ' +
                            '*::-webkit-scrollbar { display: none !important; }';
                        (document.head || document.documentElement).appendChild(style);
                    }

                    function isClippedHorizontallyByAncestor(el) {
                        var cur = el ? el.parentElement : null;
                        while (cur && cur !== document.body && cur !== document.documentElement) {
                            var acs = window.getComputedStyle(cur);
                            var ovX = acs.overflowX || acs.overflow || '';
                            if (ovX === 'hidden' || ovX === 'clip' || ovX === 'auto' || ovX === 'scroll') {
                                var ar = cur.getBoundingClientRect();
                                if (ar.width > 16 && ar.right <= pageW + 2 && ar.left >= -2) {
                                    return true;
                                }
                            }
                            cur = cur.parentElement;
                        }
                        return false;
                    }

                    var freezeVideosForPrint = function() {
                        try {
                            var vids = Array.prototype.slice.call(document.querySelectorAll('video'));
                            for (var vi = 0; vi < vids.length; vi++) {
                                var v = vids[vi];
                                if (v.dataset && v.dataset.xtchVideoFrozen === '1') continue;
                                var vcs = window.getComputedStyle(v);
                                if (vcs.display === 'none' || vcs.visibility === 'hidden') continue;
                                var vr = v.getBoundingClientRect();
                                if (vr.width < 24 || vr.height < 24) continue;
                                try { v.pause(); } catch (eP) {}
                                v.removeAttribute('controls');

                                var posterAttr = v.getAttribute('poster') || v.getAttribute('data-poster') || '';
                                var posterUrl = '';
                                if (posterAttr) {
                                    try {
                                        var resolvedPoster = new URL(posterAttr.trim(), window.location.href).href;
                                        if (resolvedPoster.indexOf('https://') === 0 || resolvedPoster.indexOf('http://') === 0) {
                                            posterUrl = resolvedPoster;
                                        }
                                    } catch (ePos) {}
                                }

                                var canvasSrc = '';
                                var nonUniformRatio = 1.0;
                                if (v.readyState >= 2 && v.videoWidth > 0 && v.videoHeight > 0) {
                                    try {
                                        var cw = Math.min(720, Math.max(120, Math.round(v.videoWidth)));
                                        var ch = Math.max(80, Math.round(cw * (v.videoHeight / Math.max(1, v.videoWidth))));
                                        var cv = document.createElement('canvas');
                                        cv.width = cw;
                                        cv.height = ch;
                                        var ctx = cv.getContext('2d');
                                        if (ctx) {
                                            ctx.drawImage(v, 0, 0, cw, ch);
                                            canvasSrc = cv.toDataURL('image/jpeg', 0.88);
                                            try {
                                                var sampleCv = document.createElement('canvas');
                                                sampleCv.width = 32;
                                                sampleCv.height = 32;
                                                var sCtx = sampleCv.getContext('2d');
                                                if (sCtx) {
                                                    sCtx.drawImage(cv, 0, 0, 32, 32);
                                                    var pxData = sCtx.getImageData(0, 0, 32, 32).data;
                                                    var r0 = pxData[0], g0 = pxData[1], b0 = pxData[2];
                                                    var diffCount = 0;
                                                    var totalSamples = 0;
                                                    for (var syIdx = 0; syIdx < 32; syIdx += 2) {
                                                        for (var sxIdx = 0; sxIdx < 32; sxIdx += 2) {
                                                            var off = (syIdx * 32 + sxIdx) * 4;
                                                            totalSamples++;
                                                            if (Math.abs(pxData[off] - r0) > 28 ||
                                                                Math.abs(pxData[off + 1] - g0) > 28 ||
                                                                Math.abs(pxData[off + 2] - b0) > 28) {
                                                                diffCount++;
                                                            }
                                                        }
                                                    }
                                                    if (totalSamples > 0) {
                                                        nonUniformRatio = diffCount / totalSamples;
                                                    }
                                                }
                                            } catch (eSample) {}
                                        }
                                    } catch (eCanvas) {
                                        canvasSrc = '';
                                    }
                                }

                                var stillSrc = '';
                                var fallbackSrc = '';
                                if (posterUrl && (!canvasSrc || (v.currentTime || 0) < 0.4 || nonUniformRatio < 0.18)) {
                                    stillSrc = posterUrl;
                                    if (canvasSrc) fallbackSrc = canvasSrc;
                                } else if (canvasSrc) {
                                    stillSrc = canvasSrc;
                                    if (posterUrl) fallbackSrc = posterUrl;
                                } else if (posterUrl) {
                                    stillSrc = posterUrl;
                                }

                                if (stillSrc) {
                                    v.dataset.xtchVideoFrozen = '1';
                                    var stillImg = document.createElement('img');
                                    stillImg.className = '__xtch_video_still';
                                    stillImg.alt = v.getAttribute('aria-label') || 'Video frame';
                                    stillImg.loading = 'eager';
                                    stillImg.decoding = 'sync';
                                    stillImg.src = stillSrc;
                                    if (fallbackSrc) {
                                        stillImg.dataset.xtchFallbackSrc = fallbackSrc;
                                    }
                                    if (vcs.position === 'absolute') {
                                        stillImg.style.setProperty('display', 'block', 'important');
                                        stillImg.style.setProperty('position', 'absolute', 'important');
                                        stillImg.style.setProperty('top', vcs.top, 'important');
                                        stillImg.style.setProperty('left', vcs.left, 'important');
                                        stillImg.style.setProperty('width', Math.round(vr.width) + 'px', 'important');
                                        stillImg.style.setProperty('height', Math.round(vr.height) + 'px', 'important');
                                        stillImg.style.setProperty('max-width', '100%', 'important');
                                        stillImg.style.setProperty('object-fit', (vcs.objectFit && vcs.objectFit !== 'fill') ? vcs.objectFit : 'cover', 'important');
                                    } else {
                                        stillImg.style.setProperty('display', 'block', 'important');
                                        stillImg.style.setProperty('width', '100%', 'important');
                                        stillImg.style.setProperty('max-width', '100%', 'important');
                                        stillImg.style.setProperty('height', 'auto', 'important');
                                        stillImg.style.setProperty('object-fit', 'contain', 'important');
                                        stillImg.style.setProperty('margin-left', 'auto', 'important');
                                        stillImg.style.setProperty('margin-right', 'auto', 'important');
                                    }
                                    if (v.parentElement) {
                                        v.parentElement.insertBefore(stillImg, v);
                                        var overlayCtrls = v.parentElement.querySelectorAll('button[aria-label*="play" i], [class*="play-button" i], [class*="vjs-big-play" i], [class*="jw-controls" i], [class*="plyr__controls" i]');
                                        for (var oci = 0; oci < overlayCtrls.length; oci++) {
                                            overlayCtrls[oci].style.setProperty('display', 'none', 'important');
                                        }
                                    }
                                    v.style.setProperty('display', 'none', 'important');
                                    if (vr.width >= pageW * 0.45 && vr.height >= 100) {
                                        if (stillSrc.indexOf('data:image/') === 0 && !window.__xtchHeroStillDataUrl) {
                                            window.__xtchHeroStillDataUrl = stillSrc;
                                        } else if (stillSrc.indexOf('http') === 0 && !window.__xtchHeroStillUrl) {
                                            window.__xtchHeroStillUrl = stillSrc;
                                        }
                                    }
                                }
                            }
                        } catch (eVid) {}
                    };
                    if (${if (freezeMedia) "true" else "false"}) {
                        freezeVideosForPrint();
                    }

                    var annotatedRoots = [];
                    var relCandidates = document.querySelectorAll('div, section, figure');
                    for (var ari = 0; ari < relCandidates.length; ari++) {
                        var arEl = relCandidates[ari];
                        var arTag = (arEl.tagName || '').toLowerCase();
                        if (arTag === 'body' || arTag === 'html' || arTag === 'main' || arTag === 'article') continue;
                        var arCs = window.getComputedStyle(arEl);
                        if (arCs.position !== 'relative' || arCs.display === 'none' || arCs.visibility === 'hidden') continue;
                        var arRect = arEl.getBoundingClientRect();
                        if (arRect.width < 120 || arRect.height < 80) continue;
                        var bgMedia = arEl.querySelector('img, svg');
                        if (!bgMedia) continue;
                        var bgRect = bgMedia.getBoundingClientRect();
                        if (bgRect.width < 100 || bgRect.height < 80) continue;
                        var hasAbsHeading = false;
                        var absTextCount = 0;
                        var absChildren = arEl.querySelectorAll('div, span, p');
                        for (var aci = 0; aci < absChildren.length; aci++) {
                            var abEl = absChildren[aci];
                            var abCs = window.getComputedStyle(abEl);
                            if (abCs.position === 'absolute' && (abEl.innerText || '').trim().length > 0) {
                                if (abEl.querySelector('h1, h2')) {
                                    hasAbsHeading = true;
                                    break;
                                }
                                absTextCount++;
                                if (absTextCount >= 2) break;
                            }
                        }
                        if (absTextCount >= 2 && !hasAbsHeading) {
                            arEl.dataset.xtchAnnotatedGraphic = '1';
                            annotatedRoots.push(arEl);
                        }
                    }

                    function isInsideAnnotatedGraphic(el) {
                        if (!el) return false;
                        if (el.dataset && el.dataset.xtchAnnotatedGraphic === '1') return true;
                        return !!(el.closest && el.closest('[data-xtch-annotated-graphic="1"]'));
                    }

                    var floatEls = document.querySelectorAll('aside, div, section');
                    for (var fli = 0; fli < floatEls.length; fli++) {
                        var flEl = floatEls[fli];
                        var flCs = window.getComputedStyle(flEl);
                        if (flCs.float === 'left' || flCs.float === 'right') {
                            var flR = flEl.getBoundingClientRect();
                            if (flR.width >= pageW * 0.45 && !flEl.closest('figure')) {
                                flEl.style.setProperty('float', 'none', 'important');
                                flEl.style.setProperty('width', '100%', 'important');
                                flEl.style.setProperty('max-width', '100%', 'important');
                                flEl.style.setProperty('margin-left', '0px', 'important');
                                flEl.style.setProperty('margin-right', '0px', 'important');
                            }
                        }
                    }

                    var clampTargets = document.querySelectorAll('main, article, section, header, footer, aside, div, p, h1, h2, h3, h4, h5, h6, figure, blockquote, pre, ul, ol, li, dl, dt, dd, span, a, code, figcaption, label, button, img, picture, svg, video, table, td, th');
                    for (var ci = 0; ci < clampTargets.length; ci++) {
                        var celClamp = clampTargets[ci];
                        if (isClippedHorizontallyByAncestor(celClamp)) continue;
                        var crClamp = celClamp.getBoundingClientRect();
                        var ccsClamp = null;
                        var inAnnotated = isInsideAnnotatedGraphic(celClamp);
                        if (crClamp.width > 2 && crClamp.height > 2 && (crClamp.right > pageW + 1 || crClamp.left < -1)) {
                            ccsClamp = window.getComputedStyle(celClamp);
                            if (ccsClamp.display !== 'none' && ccsClamp.visibility !== 'hidden') {
                                var tagClamp = (celClamp.tagName || '').toLowerCase();
                                var isAbsAnnotated = inAnnotated && ccsClamp.position === 'absolute';
                                if (!isAbsAnnotated) {
                                    if ((parseFloat(ccsClamp.marginLeft) || 0) < 0) {
                                        celClamp.style.setProperty('margin-left', '0px', 'important');
                                    }
                                    if ((parseFloat(ccsClamp.marginRight) || 0) < 0) {
                                        celClamp.style.setProperty('margin-right', '0px', 'important');
                                    }
                                    if (crClamp.left < -1 && ccsClamp.position === 'relative' && (parseFloat(ccsClamp.left) || 0) < 0) {
                                        celClamp.style.setProperty('left', '0px', 'important');
                                    }
                                    if (ccsClamp.whiteSpace === 'nowrap') {
                                        celClamp.style.setProperty('white-space', 'normal', 'important');
                                    } else if (ccsClamp.whiteSpace === 'pre') {
                                        celClamp.style.setProperty('white-space', 'pre-wrap', 'important');
                                    }
                                }
                                celClamp.style.setProperty('box-sizing', 'border-box', 'important');
                                celClamp.style.setProperty('min-width', '0px', 'important');
                                celClamp.style.setProperty('max-width', '100%', 'important');
                                if (tagClamp === 'svg') {
                                    celClamp.style.setProperty('height', 'auto', 'important');
                                } else if (tagClamp === 'img' && ccsClamp.position !== 'absolute' &&
                                    ccsClamp.objectFit !== 'cover' && ccsClamp.objectFit !== 'contain' &&
                                    celClamp.naturalWidth > 0 && celClamp.naturalHeight > 0) {
                                    var natRatio = celClamp.naturalWidth / celClamp.naturalHeight;
                                    var renRatio = crClamp.width / Math.max(1, crClamp.height);
                                    if (Math.abs(natRatio - renRatio) / Math.max(0.1, natRatio) > 0.12) {
                                        celClamp.style.setProperty('height', 'auto', 'important');
                                    }
                                }
                                if (tagClamp === 'table' && crClamp.right > pageW + 1) {
                                    celClamp.style.setProperty('table-layout', 'fixed', 'important');
                                    celClamp.style.setProperty('width', '100%', 'important');
                                }
                                if (crClamp.right > pageW + 1 && !isAbsAnnotated) {
                                    var pClamp = celClamp.parentElement;
                                    if (pClamp && pClamp !== document.body && pClamp !== document.documentElement) {
                                        var pCsClamp = window.getComputedStyle(pClamp);
                                        if (pCsClamp.display === 'flex' || pCsClamp.display === 'inline-flex') {
                                            pClamp.style.setProperty('flex-wrap', 'wrap', 'important');
                                            celClamp.style.setProperty('flex-shrink', '1', 'important');
                                        } else if ((pCsClamp.display === 'grid' || pCsClamp.display === 'inline-grid') && pClamp.scrollWidth > pageW + 2) {
                                            pClamp.style.setProperty('grid-template-columns', 'minmax(0, 1fr)', 'important');
                                        }
                                    }
                                }
                            }
                        }
                        var tagVertClamp = (celClamp.tagName || '').toLowerCase();
                        if (/^(h[1-6]|p|li|dt|dd|figcaption|blockquote|div|span|a)$/.test(tagVertClamp) && crClamp.height >= 12 && crClamp.width >= 40) {
                            if (!ccsClamp) ccsClamp = window.getComputedStyle(celClamp);
                            if (ccsClamp.display !== 'none' && ccsClamp.visibility !== 'hidden' &&
                                (ccsClamp.overflowY === 'hidden' || ccsClamp.overflowY === 'clip') &&
                                ccsClamp.textOverflow !== 'ellipsis' &&
                                (!ccsClamp.webkitLineClamp || ccsClamp.webkitLineClamp === 'none')) {
                                if (celClamp.scrollHeight > celClamp.clientHeight + 2 && celClamp.scrollHeight <= celClamp.clientHeight * 1.6) {
                                    var vertTxtLen = (celClamp.innerText || '').trim().length;
                                    if (vertTxtLen > 0 && vertTxtLen <= 400) {
                                        celClamp.style.setProperty('height', 'auto', 'important');
                                        celClamp.style.setProperty('max-height', 'none', 'important');
                                        celClamp.style.setProperty('overflow-y', 'visible', 'important');
                                    }
                                }
                            }
                        }
                    }

                    function parseRgbaColor(str) {
                        if (!str || str === 'transparent') return null;
                        var m = str.match(/rgba?\(\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)(?:\s*,\s*([\d.]+))?\s*\)/);
                        if (!m) return null;
                        var a = (m[4] !== undefined) ? parseFloat(m[4]) : 1.0;
                        if (isNaN(a)) a = 1.0;
                        return [+m[1], +m[2], +m[3], a];
                    }
                    function rgbLuma(r, g, b) {
                        return 0.299 * r + 0.587 * g + 0.114 * b;
                    }
                    function parseGradientLuma(bgImgStr) {
                        if (!bgImgStr || bgImgStr === 'none' || bgImgStr.indexOf('url(') !== -1) return null;
                        if (bgImgStr.indexOf('gradient(') === -1) return null;
                        // Gradients with transparent stops (e.g. CSS underlines or fade scrims) are not opaque box fills
                        if (/\btransparent\b/i.test(bgImgStr) || /rgba\(\s*\d+\s*,\s*\d+\s*,\s*\d+\s*,\s*0(?:\.0+)?\s*\)/.test(bgImgStr)) {
                            return null;
                        }
                        var re = /rgba?\(\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)(?:\s*,\s*([\d.]+))?\s*\)/g;
                        var match;
                        var sum = 0;
                        var alphaSum = 0;
                        var count = 0;
                        while ((match = re.exec(bgImgStr)) !== null) {
                            var a = (match[4] !== undefined) ? parseFloat(match[4]) : 1.0;
                            if (isNaN(a)) a = 1.0;
                            alphaSum += a;
                            var r = +match[1] * a + 255 * (1 - a);
                            var g = +match[2] * a + 255 * (1 - a);
                            var b = +match[3] * a + 255 * (1 - a);
                            sum += rgbLuma(r, g, b);
                            count++;
                        }
                        if (count === 0 || (alphaSum / count) < 0.5) return null;
                        return sum / count;
                    }

                    // Universal, conservative pruning of global footers and trailing recommendation/comment widgets
                    try {
                        var nonContentAttrRe = /(?:^|[-_\s])(related|recommend\w*|recirc\w*|more-in|more-from|more-stories|more-articles|read-next|up-next|keep-reading|editors?-picks?|most-popular|most-read|trending|comments?|disqus|outbrain|taboola|newsletter|subscribe-box|site-footer|page-footer|global-footer|share-tools|social-share)(?=$|[-_\s])/i;
                        var strongNonContentAttrRe = /(?:^|[-_\s])(comments?|disqus|newsletter|subscribe-box|site-footer|page-footer|global-footer|share-tools|social-share|outbrain|taboola|recirc\w*)(?=$|[-_\s])/i;
                        var recHeadingRe = /^(?:more\s+(?:in|from|on|stories|articles|like\s+this)|related(?:\s+(?:articles|stories|posts|topics|content))?|recommended(?:\s+for\s+you)?|read\s+next|up\s+next|keep\s+reading|most\s+(?:popular|read)|trending(?:\s+now)?|editors?['’]?\s*picks?|comments?|join\s+the\s+conversation|mehr\s+(?:zum\s+thema|dazu|artikel|beitr[äa]ge)|das\s+k[öo]nnte\s+sie\s+auch\s+interessieren|weitere\s+(?:artikel|beitr[äa]ge|meldungen)|verwandte\s+(?:artikel|themen)|lesenswert|meistgelesen|kommentare?)\b/i;
                        var strongRecHeadingRe = /^(?:comments?|kommentare?|join\s+the\s+conversation)\b/i;
                        var wikiKeepHeadingRe = /^(?:see\s+also|references|further\s+reading|external\s+links|siehe\s+auch|einzelnachweise|weblinks)\b/i;

                        function getSemanticAttrString(el) {
                            return [
                                el.id || '',
                                typeof el.className === 'string' ? el.className : '',
                                el.getAttribute ? (el.getAttribute('data-testid') || '') : '',
                                el.getAttribute ? (el.getAttribute('aria-label') || '') : '',
                                el.getAttribute ? (el.getAttribute('role') || '') : ''
                            ].join(' ');
                        }

                        function measureProseStats(rootEl) {
                            var totalText = (rootEl.innerText || '').trim();
                            var totalLen = totalText.length;
                            var links = rootEl.querySelectorAll('a');
                            var linkTextLen = 0;
                            var longLinkCount = 0;
                            for (var li = 0; li < links.length; li++) {
                                var lt = (links[li].innerText || '').trim().length;
                                if (lt > 0) {
                                    linkTextLen += lt;
                                    if (lt >= 15) longLinkCount++;
                                }
                            }
                            var pEls = rootEl.querySelectorAll('p');
                            var nonLinkPChars = 0;
                            for (var pi = 0; pi < pEls.length; pi++) {
                                var pEl = pEls[pi];
                                var pTotal = (pEl.innerText || '').trim().length;
                                if (pTotal === 0) continue;
                                var pLinks = pEl.querySelectorAll('a');
                                var pLinkLen = 0;
                                for (var pli = 0; pli < pLinks.length; pli++) {
                                    pLinkLen += (pLinks[pli].innerText || '').trim().length;
                                }
                                nonLinkPChars += Math.max(0, pTotal - pLinkLen);
                            }
                            return {
                                totalTextLen: totalLen,
                                nonLinkTotalChars: Math.max(0, totalLen - linkTextLen),
                                linkTextLen: linkTextLen,
                                nonLinkPChars: nonLinkPChars,
                                linkCount: links.length,
                                longLinkCount: longLinkCount,
                                linkDensity: totalLen > 0 ? (linkTextLen / totalLen) : 0
                            };
                        }

                        function getFirstHeadingText(el) {
                            var h = el.querySelector('h2, h3, h4, h5, h6');
                            if (!h) return '';
                            var txt = (h.innerText || '').trim();
                            return txt.length <= 70 ? txt : '';
                        }

                        var docStats = document.body ? measureProseStats(document.body) : { nonLinkPChars: 0 };
                        var docPChars = docStats.nonLinkPChars;

                        // Rule A: Global footer landmarks (<footer> / [role="contentinfo"])
                        var footerNodes = document.querySelectorAll('footer, [role="contentinfo"]');
                        for (var fi = 0; fi < footerNodes.length; fi++) {
                            var fEl = footerNodes[fi];
                            var fRole = (fEl.getAttribute && fEl.getAttribute('role') || '').toLowerCase();
                            if (fEl.closest && fEl.closest('article') && fRole !== 'contentinfo') continue;
                            if (fEl.querySelector('main, article, h1')) continue;
                            var fStats = measureProseStats(fEl);
                            if (docPChars > 0 && fStats.nonLinkPChars > docPChars * 0.40) continue;
                            fEl.style.setProperty('display', 'none', 'important');
                        }

                        // Identify unambiguous single primary <article>
                        var articleNodes = document.querySelectorAll('article');
                        var bestArticle = null;
                        var bestArticleStats = null;
                        for (var ai = 0; ai < articleNodes.length; ai++) {
                            var aEl = articleNodes[ai];
                            if (aEl.parentElement && aEl.parentElement.closest && aEl.parentElement.closest('article, nav, aside, footer')) continue;
                            var aCs = window.getComputedStyle(aEl);
                            if (aCs.display === 'none' || aCs.visibility === 'hidden') continue;
                            var aStats = measureProseStats(aEl);
                            if (!bestArticleStats || aStats.nonLinkPChars > bestArticleStats.nonLinkPChars) {
                                bestArticle = aEl;
                                bestArticleStats = aStats;
                            }
                        }

                        var primaryArticle = null;
                        var primaryRect = null;
                        if (bestArticle && bestArticleStats &&
                            (bestArticleStats.nonLinkPChars >= 450 || bestArticleStats.nonLinkTotalChars >= 600) &&
                            (docPChars === 0 || bestArticleStats.nonLinkPChars >= docPChars * 0.50)) {
                            primaryArticle = bestArticle;
                            primaryRect = primaryArticle.getBoundingClientRect();
                        }

                        // Rule B: Trailing non-article siblings strictly after primary <article>
                        if (primaryArticle && primaryRect) {
                            var curAnc = primaryArticle;
                            while (curAnc && curAnc !== document.body && curAnc !== document.documentElement) {
                                var sib = curAnc.nextElementSibling;
                                while (sib) {
                                    var nextSib = sib.nextElementSibling;
                                    var sCs = window.getComputedStyle(sib);
                                    if (sCs.display !== 'none' && sCs.visibility !== 'hidden') {
                                        var sRect = sib.getBoundingClientRect();
                                        if (sRect.top >= primaryRect.bottom - 16 && !sib.querySelector('h1, main')) {
                                            var sStats = measureProseStats(sib);
                                            if (!(sStats.nonLinkPChars >= 500 && sStats.linkDensity < 0.30)) {
                                                var sTag = (sib.tagName || '').toLowerCase();
                                                var sRole = (sib.getAttribute && sib.getAttribute('role') || '').toLowerCase();
                                                var sAttrs = getSemanticAttrString(sib);
                                                var sHeading = getFirstHeadingText(sib);
                                                var isLandmark = sTag === 'footer' || sTag === 'aside' || sTag === 'nav' ||
                                                    sRole === 'contentinfo' || sRole === 'complementary' || sRole === 'navigation';
                                                var isLinkHeavy = (sStats.linkDensity >= 0.38 && sStats.linkCount >= 2) ||
                                                    (sStats.longLinkCount >= 2 && sStats.nonLinkPChars < 350);
                                                var isRecHeading = sHeading && !wikiKeepHeadingRe.test(sHeading) && recHeadingRe.test(sHeading);
                                                if (isLandmark || isLinkHeavy || nonContentAttrRe.test(sAttrs) || isRecHeading) {
                                                    sib.style.setProperty('display', 'none', 'important');
                                                }
                                            }
                                        }
                                    }
                                    sib = nextSib;
                                }
                                curAnc = curAnc.parentElement;
                            }
                        }

                        // Rule C: Trailing recommendation/comment/newsletter modules inside <article> or <main>
                        var scopeRoot = primaryArticle || document.querySelector('main') || document.body;
                        if (scopeRoot) {
                            var scopeRect = scopeRoot.getBoundingClientRect();
                            var lastProseBottom = -1e9;
                            var scopePs = scopeRoot.querySelectorAll('p');
                            for (var spi = 0; spi < scopePs.length; spi++) {
                                var spEl = scopePs[spi];
                                var spTotal = (spEl.innerText || '').trim().length;
                                if (spTotal < 80) continue;
                                var spLinks = spEl.querySelectorAll('a');
                                var spLinkLen = 0;
                                for (var spli = 0; spli < spLinks.length; spli++) {
                                    spLinkLen += (spLinks[spli].innerText || '').trim().length;
                                }
                                if ((spTotal - spLinkLen) >= 80) {
                                    var spBot = spEl.getBoundingClientRect().bottom;
                                    if (spBot > lastProseBottom) lastProseBottom = spBot;
                                }
                            }
                            var modCands = scopeRoot.querySelectorAll('section, aside, div, nav, footer');
                            for (var mi = 0; mi < modCands.length; mi++) {
                                var mEl = modCands[mi];
                                if (mEl.style.display === 'none') continue;
                                var mCs = window.getComputedStyle(mEl);
                                if (mCs.display === 'none' || mCs.visibility === 'hidden') continue;
                                if (mEl.querySelector('h1, main, article')) continue;
                                if (mEl.closest && mEl.closest('figure, blockquote, pre, table')) continue;
                                var mRect = mEl.getBoundingClientRect();
                                var inLowerHalf = primaryRect
                                    ? (mRect.top >= primaryRect.top + primaryRect.height * 0.45)
                                    : (mRect.top > pageH * 0.75);
                                var nearOrAfterProseEnd = lastProseBottom > -1e8 && mRect.top >= lastProseBottom - 24;
                                if (!inLowerHalf && !nearOrAfterProseEnd) continue;
                                var mStats = measureProseStats(mEl);
                                if (mStats.nonLinkPChars >= 400) continue;
                                var mAttrs = getSemanticAttrString(mEl);
                                var mHeading = getFirstHeadingText(mEl);
                                var mTag = (mEl.tagName || '').toLowerCase();
                                var mRole = (mEl.getAttribute && mEl.getAttribute('role') || '').toLowerCase();
                                var attrMatch = nonContentAttrRe.test(mAttrs) && (mStats.linkCount >= 2 || strongNonContentAttrRe.test(mAttrs));
                                var headingMatch = mHeading && !wikiKeepHeadingRe.test(mHeading) && recHeadingRe.test(mHeading) &&
                                    (mStats.linkCount >= 2 || strongRecHeadingRe.test(mHeading));
                                var compMatch = (mTag === 'aside' || mRole === 'complementary') &&
                                    nearOrAfterProseEnd && mStats.linkCount >= 2 && mStats.linkDensity >= 0.40;
                                if (attrMatch || headingMatch || compMatch) {
                                    mEl.style.setProperty('display', 'none', 'important');
                                }
                            }
                        }
                    } catch (eTail) {}

                    var allElsPre = document.querySelectorAll('*');
                    if (!document.documentElement.dataset.xtchOrigScanned) {
                        document.documentElement.dataset.xtchOrigScanned = '1';
                        for (var pIdx = 0; pIdx < allElsPre.length; pIdx++) {
                            var pel = allElsPre[pIdx];
                            var pcs = window.getComputedStyle(pel);
                            var ptc = parseRgbaColor(pcs.color);
                            if (ptc && ptc[3] >= 0.35 && rgbLuma(ptc[0], ptc[1], ptc[2]) > 165) {
                                pel.dataset.xtchOrigLightText = '1';
                            }
                            if (pcs.backgroundImage && pcs.backgroundImage !== 'none' && pcs.backgroundImage.indexOf('url(') !== -1) {
                                pel.dataset.xtchHasBgUrl = '1';
                            }
                        }
                    }

                    var lightenDarkEnabled = ${if (lightenDark) "true" else "false"};
                    function countDirectNonSpaceChars(node) {
                        var len = 0;
                        for (var cn = node.firstChild; cn; cn = cn.nextSibling) {
                            if (cn.nodeType === 3 && cn.nodeValue) {
                                len += cn.nodeValue.replace(/\s+/g, '').length;
                            }
                        }
                        return len;
                    }
                    function hasContainerOrigLightText(el, isFullPageWrapper) {
                        if (!el) return false;
                        if (isFullPageWrapper && lightenDarkEnabled) return false;
                        var elHasLight = !!(el.dataset && el.dataset.xtchOrigLightText === '1');
                        var directOnEl = countDirectNonSpaceChars(el);
                        if (elHasLight && directOnEl > 0) return true;
                        var lightChars = elHasLight ? directOnEl : 0;
                        var totalChars = directOnEl;
                        var textEls = el.querySelectorAll('p, h1, h2, h3, h4, h5, h6, span, a, li, code, pre, div, strong, em, label, button, b, i, small, td, th, figcaption, blockquote, dt, dd');
                        for (var ti = 0; ti < textEls.length; ti++) {
                            var tel = textEls[ti];
                            if (tel.style && tel.style.display === 'none') continue;
                            var tcs = window.getComputedStyle(tel);
                            if (tcs.display === 'none' || tcs.visibility === 'hidden') continue;
                            var tbg = parseRgbaColor(tcs.backgroundColor);
                            if (tbg && tbg[3] >= 0.15) continue;
                            var hasOpaqueMidParent = false;
                            var anc = tel.parentElement;
                            while (anc && anc !== el) {
                                var abg = parseRgbaColor(window.getComputedStyle(anc).backgroundColor);
                                if (abg && abg[3] >= 0.15) {
                                    hasOpaqueMidParent = true;
                                    break;
                                }
                                anc = anc.parentElement;
                            }
                            if (hasOpaqueMidParent) continue;
                            var directLen = countDirectNonSpaceChars(tel);
                            if (directLen === 0) continue;
                            totalChars += directLen;
                            if (tel.dataset && tel.dataset.xtchOrigLightText === '1') {
                                lightChars += directLen;
                            }
                        }
                        if (totalChars === 0) return elHasLight;
                        return lightChars > totalChars * 0.5;
                    }

                    ${if (lightenDark) """
                    try {
                        if (!document.documentElement.dataset.xtchInverted) {
                            function parseOpaqueLuma(bgStr) {
                                var c = parseRgbaColor(bgStr);
                                if (!c || c[3] < 0.5) return null;
                                return rgbLuma(c[0], c[1], c[2]);
                            }
                            var bodyLuma = document.body ? parseOpaqueLuma(window.getComputedStyle(document.body).backgroundColor) : null;
                            var rootLuma = parseOpaqueLuma(window.getComputedStyle(document.documentElement).backgroundColor);
                            var effectiveLuma = (bodyLuma !== null) ? bodyLuma : rootLuma;
                            if (effectiveLuma !== null && effectiveLuma < 128) {
                                document.documentElement.dataset.xtchInverted = '1';
                                document.documentElement.style.setProperty('background', '#000000', 'important');
                                document.documentElement.style.setProperty('filter', 'invert(1) hue-rotate(180deg)', 'important');
                            }
                        }
                        if (document.documentElement.dataset.xtchInverted === '1') {
                            var mediaReinv = document.querySelectorAll('img, video, canvas');
                            for (var j = 0; j < mediaReinv.length; j++) {
                                var melInv = mediaReinv[j];
                                if (melInv.parentElement && melInv.parentElement.closest && melInv.parentElement.closest('[data-xtch-media-reinv="1"]')) {
                                    continue;
                                }
                                melInv.dataset.xtchMediaReinv = '1';
                                melInv.style.setProperty('filter', 'invert(1) hue-rotate(180deg)', 'important');
                            }
                        }
                    } catch (e2) {}
                    """ else """
                    try {
                        var bodyCNoInv = document.body ? parseRgbaColor(window.getComputedStyle(document.body).backgroundColor) : null;
                        var rootCNoInv = parseRgbaColor(window.getComputedStyle(document.documentElement).backgroundColor);
                        var effPageBgNoInv = (bodyCNoInv && bodyCNoInv[3] >= 0.5) ? bodyCNoInv : rootCNoInv;
                        if (effPageBgNoInv && effPageBgNoInv[3] >= 0.5 && rgbLuma(effPageBgNoInv[0], effPageBgNoInv[1], effPageBgNoInv[2]) < 128) {
                            if (document.body && hasContainerOrigLightText(document.body, true)) {
                                if (rgbLuma(effPageBgNoInv[0], effPageBgNoInv[1], effPageBgNoInv[2]) < 110) {
                                    document.body.style.setProperty('background-color', '#000000', 'important');
                                }
                                document.body.classList.add('__xtch_dark_bg');
                            }
                        }
                    } catch (e2) {}
                    """}

                    var isInverted = document.documentElement.dataset.xtchInverted === '1';
                    var textHex = isInverted ? '#ffffff' : '#000000';
                    var darkBgTextHex = isInverted ? '#000000' : '#ffffff';
                    var lightBgTextHex = isInverted ? '#ffffff' : '#000000';
                    var textStyle = document.getElementById('__xtch_text_style');
                    if (!textStyle) {
                        textStyle = document.createElement('style');
                        textStyle.id = '__xtch_text_style';
                        (document.head || document.documentElement).appendChild(textStyle);
                    }
                    textStyle.textContent =
                        'body, p, li, dt, dd, blockquote, figcaption, td, th, article, section, main, ' +
                        'h1, h2, h3, h4, h5, h6, span, a, strong, em, b, i, small, time, label, ' +
                        'code, pre, cite, q, mark, summary { ' +
                        'color: ' + textHex + ' !important; -webkit-text-fill-color: ' + textHex + ' !important; ' +
                        'text-shadow: none !important; ' +
                        'mask-image: none !important; -webkit-mask-image: none !important; } ' +
                        'div, button, address, caption, legend, del, ins, sub, sup, abbr, dfn, kbd, samp, var { ' +
                        'color: ' + textHex + ' !important; -webkit-text-fill-color: ' + textHex + ' !important; ' +
                        'text-shadow: none !important; } ' +
                        '.__xtch_dark_bg, .__xtch_dark_bg * { ' +
                        'color: ' + darkBgTextHex + ' !important; -webkit-text-fill-color: ' + darkBgTextHex + ' !important; text-shadow: none !important; } ' +
                        '.__xtch_light_bg, .__xtch_light_bg *, .__xtch_dark_bg .__xtch_light_bg, .__xtch_dark_bg .__xtch_light_bg * { ' +
                        'color: ' + lightBgTextHex + ' !important; -webkit-text-fill-color: ' + lightBgTextHex + ' !important; text-shadow: none !important; } ' +
                        '.__xtch_light_bg .__xtch_dark_bg, .__xtch_light_bg .__xtch_dark_bg *, ' +
                        '.__xtch_dark_bg .__xtch_light_bg .__xtch_dark_bg, .__xtch_dark_bg .__xtch_light_bg .__xtch_dark_bg * { ' +
                        'color: ' + darkBgTextHex + ' !important; -webkit-text-fill-color: ' + darkBgTextHex + ' !important; text-shadow: none !important; }';

                    if (document.body) { void document.body.offsetHeight; }

                    // Unlock scroll-locked root/body (CMP/modal classes & inline locks) and inner full-viewport scroll wrappers
                    try {
                        var lockClsRe = /(?:^|\s)(sp-message-open|swg-disable-scroll|fides-no-scroll|no-?scroll|scroll-?lock[\w-]*|modal-open|overflow-hidden|is-locked)(?=\s|$)/gi;
                        var rootNodes = [document.documentElement, document.body];
                        for (var rni = 0; rni < rootNodes.length; rni++) {
                            var rn = rootNodes[rni];
                            if (!rn) continue;
                            if (typeof rn.className === 'string' && lockClsRe.test(rn.className)) {
                                rn.className = rn.className.replace(lockClsRe, ' ').replace(/\s+/g, ' ').trim();
                            }
                            rn.style.setProperty('position', 'static', 'important');
                            rn.style.setProperty('top', 'auto', 'important');
                            rn.style.setProperty('left', 'auto', 'important');
                            rn.style.setProperty('overflow-x', 'clip', 'important');
                            rn.style.setProperty('overflow-y', rni === 0 ? 'auto' : 'visible', 'important');
                            rn.style.setProperty('height', 'auto', 'important');
                            rn.style.setProperty('max-height', 'none', 'important');
                        }
                        var mainAnchor = document.querySelector('main, article, h1');
                        var ancScroll = mainAnchor ? mainAnchor.parentElement : null;
                        while (ancScroll && ancScroll !== document.body && ancScroll !== document.documentElement) {
                            var asc = window.getComputedStyle(ancScroll);
                            if ((asc.overflowY === 'auto' || asc.overflowY === 'scroll' || asc.overflowY === 'hidden') &&
                                ancScroll.scrollHeight > ancScroll.clientHeight + 80 &&
                                ancScroll.getBoundingClientRect().height <= pageH * 1.15) {
                                ancScroll.style.setProperty('height', 'auto', 'important');
                                ancScroll.style.setProperty('max-height', 'none', 'important');
                                ancScroll.style.setProperty('overflow-y', 'visible', 'important');
                            }
                            ancScroll = ancScroll.parentElement;
                        }
                    } catch (eScrollUnlock) {}

                    // Hide collapsed interactive dropdowns/menus/dialogs (e.g. aria-expanded="false" controlled popovers)
                    try {
                        var triggers = document.querySelectorAll('[aria-expanded="false"][aria-controls]');
                        for (var tri = 0; tri < triggers.length; tri++) {
                            var ctrlIds = (triggers[tri].getAttribute('aria-controls') || '').trim().split(/\s+/);
                            for (var cii = 0; cii < ctrlIds.length; cii++) {
                                if (!ctrlIds[cii]) continue;
                                var targetMenu = document.getElementById(ctrlIds[cii]);
                                if (targetMenu) {
                                    var tmCs = window.getComputedStyle(targetMenu);
                                    var tmRole = (targetMenu.getAttribute('role') || '').toLowerCase();
                                    if (tmCs.position === 'absolute' || tmCs.position === 'fixed' ||
                                        tmRole === 'menu' || tmRole === 'listbox' || tmRole === 'dialog') {
                                        targetMenu.style.setProperty('display', 'none', 'important');
                                    }
                                }
                            }
                        }
                        var hiddenOverlays = document.querySelectorAll('[role="menu"], [role="dialog"][aria-hidden="true"], [aria-hidden="true"]');
                        for (var hoi = 0; hoi < hiddenOverlays.length; hoi++) {
                            var hoEl = hiddenOverlays[hoi];
                            if (hoEl.tagName === 'BODY' || hoEl.tagName === 'HTML') continue;
                            var hoCs = window.getComputedStyle(hoEl);
                            var hoRole = (hoEl.getAttribute('role') || '').toLowerCase();
                            var hoOp = parseFloat(hoCs.opacity || '1');
                            if (hoRole === 'menu' && (hoCs.position === 'absolute' || hoCs.position === 'fixed')) {
                                hoEl.style.setProperty('display', 'none', 'important');
                            } else if (hoEl.getAttribute('aria-hidden') === 'true' &&
                                (hoCs.position === 'absolute' || hoCs.position === 'fixed') &&
                                ((!isNaN(hoOp) && hoOp <= 0.05) || hoCs.visibility === 'hidden')) {
                                hoEl.style.setProperty('display', 'none', 'important');
                            }
                        }
                        var readableEls = document.querySelectorAll('p, li, dt, dd, blockquote, figcaption, h1, h2, h3, h4, h5, h6, span, a');
                        for (var rbi = 0; rbi < readableEls.length; rbi++) {
                            var rbEl = readableEls[rbi];
                            if (isInsideAnnotatedGraphic(rbEl)) continue;
                            var rbCs = window.getComputedStyle(rbEl);
                            var rbOp = parseFloat(rbCs.opacity || '1');
                            if (!isNaN(rbOp) && rbOp >= 0.35 && rbOp < 0.95) {
                                rbEl.style.setProperty('opacity', '1', 'important');
                            }
                        }
                    } catch (eOv) {}

                    var defaultPageRgb = isInverted ? [0, 0, 0] : [255, 255, 255];
                    function findNearestOpaqueRgb(node) {
                        var cur = node ? node.parentElement : null;
                        while (cur && cur !== document.documentElement) {
                            var c = parseRgbaColor(window.getComputedStyle(cur).backgroundColor);
                            if (c && c[3] >= 0.85) return [c[0], c[1], c[2]];
                            cur = cur.parentElement;
                        }
                        return defaultPageRgb;
                    }

                    var bannerRe = /(cookie|consent|onetrust|didomi|gdpr|cmp-|CybotCookiebot|privacy-banner|modal-backdrop|paywall-overlay|interstitial|sticky-nav|floating-nav|smartbanner|app-banner|install-banner|donate-banner|frb-nag|mw-dismissable-notice|site-notice|app-promo|sp_message|sp-message|sourcepoint|fides|qc-cmp|truste|trustarc|usercentrics|swg-dialog|exit-intent|newsletter-modal|kiosq|paywall-locker)/i;
                    var adSlotRe = /(^|[-_\s])(ad-slot|adslot|advert|leaderboard|dfp-ad|taboola|outbrain|ad-banner|bordeaux-slot|place-ad|ad-unit|sponsor-wrapper)([-_\s]|$)/i;
                    var appPromptBtnRe = /(installieren|install app|open in app|get the app|download app)/i;
                    var appTextRe = /(has an app|mobile app|our free app|wikipedia-app|app gibt)/i;
                    var allEls = document.querySelectorAll('*');
                    for (var i = 0; i < allEls.length; i++) {
                        var el = allEls[i];
                        var tag = (el.tagName || '').toLowerCase();
                        if (tag === 'html' || tag === 'body') continue;
                        var cs = window.getComputedStyle(el);
                        var idCls = (el.id || '') + ' ' + (typeof el.className === 'string' ? el.className : '');
                        var textLen = (el.innerText || '').trim().length;
                        if (cs.position === 'fixed') {
                            var fRect = el.getBoundingClientRect();
                            var isModalOrCmp = bannerRe.test(idCls) ||
                                el.getAttribute('role') === 'dialog' ||
                                el.getAttribute('aria-modal') === 'true' ||
                                !el.querySelector('main, article, h1');
                            if (fRect.height < pageH * 0.85 || isModalOrCmp) {
                                // Hide floating fixed overlays/navbars and full-screen CMP/paywall/newsletter modals
                                el.style.setProperty('display', 'none', 'important');
                            } else {
                                el.style.setProperty('position', 'relative', 'important');
                            }
                        } else if (cs.position === 'sticky') {
                            var sRect = el.getBoundingClientRect();
                            if (bannerRe.test(idCls) && sRect.height < pageH * 0.85 && textLen < 600) {
                                el.style.setProperty('display', 'none', 'important');
                            } else {
                                // Un-stick without deleting tall sticky content sections or wrappers
                                el.style.setProperty('position', 'relative', 'important');
                                el.style.setProperty('top', 'auto', 'important');
                                el.style.setProperty('bottom', 'auto', 'important');
                            }
                        } else if (bannerRe.test(idCls) && textLen < 600 && !el.querySelector('main, article, h1')) {
                            var bRect = el.getBoundingClientRect();
                            if (bRect.height < pageH * 0.85 && (cs.position === 'absolute' || (cs.zIndex && parseInt(cs.zIndex, 10) > 100) || (!el.closest('article') && bRect.top < pageH * 0.7))) {
                                el.style.setProperty('display', 'none', 'important');
                            }
                        } else if (adSlotRe.test(idCls) && textLen < 50 && !el.querySelector('main, article, h1, p:not(:empty)')) {
                            var hasRealImg = false;
                            var adImgs = el.querySelectorAll('img');
                            for (var aii = 0; aii < adImgs.length; aii++) {
                                var air = adImgs[aii].getBoundingClientRect();
                                if (air.width >= 40 && air.height >= 40 && adImgs[aii].complete && adImgs[aii].naturalWidth >= 40) {
                                    hasRealImg = true;
                                    break;
                                }
                            }
                            if (!hasRealImg) {
                                el.style.setProperty('display', 'none', 'important');
                            }
                        } else if ((tag === 'div' || tag === 'section' || tag === 'aside') && textLen > 0 && textLen < 520 && !el.closest('main, article') && !el.querySelector('main, article, h1')) {
                            var pRect = el.getBoundingClientRect();
                            var pTxt = el.innerText || '';
                            if (pRect.height > 24 && pRect.height < pageH * 0.85 && pRect.top >= -10 && pRect.top < 320 && el.querySelector('button, [role="button"], a') && (appPromptBtnRe.test(pTxt) || (appTextRe.test(pTxt) && /\b(install|laden)\b/i.test(pTxt)))) {
                                el.style.setProperty('display', 'none', 'important');
                            }
                        }
                        if ((tag === 'header' || tag === 'nav') && (cs.position === 'static' || cs.position === 'relative') && el.style.display !== 'none' && cs.display !== 'none') {
                            el.style.setProperty('position', cs.position, 'important');
                        }

                        if (el.style.display !== 'none' && cs.display !== 'none' && cs.visibility !== 'hidden' &&
                            tag !== 'img' && tag !== 'svg' && tag !== 'picture' && tag !== 'canvas' && tag !== 'video') {
                            if (el.dataset.xtchHasBgUrl === '1') {
                                if (!isInverted) {
                                    var bgUrlBoxR = el.getBoundingClientRect();
                                    var bgUrlFullPage = bgUrlBoxR.width >= pageW * 0.95 && bgUrlBoxR.height >= pageH * 1.5;
                                    if (hasContainerOrigLightText(el, bgUrlFullPage)) {
                                        el.classList.add('__xtch_dark_bg');
                                        el.classList.remove('__xtch_light_bg');
                                    }
                                }
                                continue;
                            }

                            var gradLuma = parseGradientLuma(cs.backgroundImage);
                            var bgParsed = parseRgbaColor(cs.backgroundColor);
                            var effBgLuma = null;
                            var effIsGradient = false;
                            if (gradLuma !== null) {
                                effBgLuma = gradLuma;
                                effIsGradient = true;
                            } else if (bgParsed && bgParsed[3] >= 0.15) {
                                if (bgParsed[3] >= 0.92) {
                                    effBgLuma = rgbLuma(bgParsed[0], bgParsed[1], bgParsed[2]);
                                } else {
                                    var parentRgb = findNearestOpaqueRgb(el);
                                    var a = bgParsed[3];
                                    effBgLuma = rgbLuma(
                                        bgParsed[0] * a + parentRgb[0] * (1 - a),
                                        bgParsed[1] * a + parentRgb[1] * (1 - a),
                                        bgParsed[2] * a + parentRgb[2] * (1 - a)
                                    );
                                }
                            }

                            if (effBgLuma !== null) {
                                var boxR = el.getBoundingClientRect();
                                if (textLen === 0 && (boxR.width <= 4 || boxR.height <= 4)) continue;
                                var isBoxTag = (tag === 'pre' || tag === 'code' || tag === 'kbd' || tag === 'blockquote' ||
                                    tag === 'th' || tag === 'mark' || tag === 'aside' || tag === 'details' || tag === 'fieldset');
                                var isFullPageWrapper = boxR.width >= pageW * 0.95 && boxR.height >= pageH * 1.5;
                                var inShadedAncestor = !!(el.parentElement && el.parentElement.closest && el.parentElement.closest('.__xtch_shaded_box'));
                                var hasDarkBorder = (function() {
                                    var bwTop = parseFloat(cs.borderTopWidth) || 0;
                                    var bwBot = parseFloat(cs.borderBottomWidth) || 0;
                                    var bwLeft = parseFloat(cs.borderLeftWidth) || 0;
                                    var bwRight = parseFloat(cs.borderRightWidth) || 0;
                                    if (bwTop < 1 || bwBot < 1 || bwLeft < 1 || bwRight < 1) return false;
                                    var bc = parseRgbaColor(cs.borderTopColor);
                                    return bc && bc[3] >= 0.4 && rgbLuma(bc[0], bc[1], bc[2]) < 200;
                                })();
                                var isCompactBadgeOrButton = (
                                    tag === 'button' || tag === 'a' || tag === 'span' || tag === 'label' || tag === 'mark' ||
                                    (el.getAttribute && el.getAttribute('role') === 'button')
                                ) && boxR.width >= 12 && boxR.height >= 12 && boxR.height <= 64 && boxR.width <= pageW * 0.80 &&
                                    textLen > 0 && textLen <= 80 &&
                                    !el.querySelector('p, h1, h2, h3, h4, h5, h6, article, section, ul, ol, table, blockquote, pre');

                                var inDarkAncestor = !!(el.parentElement && el.parentElement.closest && el.parentElement.closest('.__xtch_dark_bg'));
                                var origLightText = hasContainerOrigLightText(el, isFullPageWrapper);

                                if (!isInverted) {
                                    var hasLightText = origLightText || el.classList.contains('__xtch_dark_bg');
                                    var wantsBlackBg =
                                        ((!isFullPageWrapper || !lightenDarkEnabled) && effBgLuma < 110 && hasLightText) ||
                                        (isCompactBadgeOrButton && ((effBgLuma < 85) || (effBgLuma < 135 && hasLightText)));
                                    if (wantsBlackBg) {
                                        // Black/very-dark containers with original light text and compact dark buttons/badges render as pure black with white text
                                        el.style.setProperty('background-color', '#000000', 'important');
                                        if (effIsGradient) el.style.setProperty('background-image', 'none', 'important');
                                        el.classList.add('__xtch_dark_bg');
                                        el.classList.remove('__xtch_light_bg');
                                        el.classList.remove('__xtch_shaded_box');
                                    } else if (inShadedAncestor && effBgLuma > 236 && !hasDarkBorder) {
                                        // Strip accidental white/near-white inner boxes behind text inside a shaded container
                                        el.classList.remove('__xtch_dark_bg');
                                        el.classList.remove('__xtch_shaded_box');
                                        if (inDarkAncestor) el.classList.add('__xtch_light_bg');
                                        el.style.setProperty('background-color', 'transparent', 'important');
                                        if (effIsGradient) el.style.setProperty('background-image', 'none', 'important');
                                    } else if (effBgLuma < 180) {
                                        // Dark/medium containers -> promote to uniform 3rd E-Ink gray (#aaaaaa) with black text
                                        el.classList.remove('__xtch_dark_bg');
                                        if (inDarkAncestor) el.classList.add('__xtch_light_bg');
                                        var safeBg = isFullPageWrapper ? '#ffffff' : '#aaaaaa';
                                        el.style.setProperty('background-color', safeBg, 'important');
                                        if (effIsGradient) el.style.setProperty('background-image', 'none', 'important');
                                        if (!isFullPageWrapper) el.classList.add('__xtch_shaded_box');
                                    } else if (effBgLuma <= 243) {
                                        el.classList.remove('__xtch_dark_bg');
                                        if (inDarkAncestor) el.classList.add('__xtch_light_bg');
                                        if ((isBoxTag || !isFullPageWrapper) && boxR.width >= 16 && boxR.height >= 12 && (isBoxTag || effBgLuma <= 236)) {
                                            el.style.setProperty('background-color', '#aaaaaa', 'important');
                                            if (effIsGradient) el.style.setProperty('background-image', 'none', 'important');
                                            el.classList.add('__xtch_shaded_box');
                                        } else if (inShadedAncestor && !hasDarkBorder) {
                                            el.style.setProperty('background-color', 'transparent', 'important');
                                            if (effIsGradient) el.style.setProperty('background-image', 'none', 'important');
                                        } else if (effIsGradient) {
                                            el.style.setProperty('background-image', 'none', 'important');
                                        }
                                    } else {
                                        el.classList.remove('__xtch_dark_bg');
                                        if (inDarkAncestor) el.classList.add('__xtch_light_bg');
                                        if (effIsGradient) {
                                            el.style.setProperty('background-image', 'none', 'important');
                                        }
                                    }
                                } else {
                                    // Page is inverted via filter: invert(1); final rendered luma is (255 - effBgLuma)
                                    var renderedLuma = 255 - effBgLuma;
                                    var wantsInvertedBlackBg =
                                        (!isFullPageWrapper && renderedLuma < 110 && !origLightText) ||
                                        (isCompactBadgeOrButton && renderedLuma < 85 && !origLightText);
                                    if (wantsInvertedBlackBg) {
                                        // Originally bright container or compact light button with dark text -> pre-invert white (#ffffff) renders as #000000 with #ffffff text
                                        el.style.setProperty('background-color', '#ffffff', 'important');
                                        if (effIsGradient) el.style.setProperty('background-image', 'none', 'important');
                                        el.classList.add('__xtch_dark_bg');
                                        el.classList.remove('__xtch_light_bg');
                                        el.classList.remove('__xtch_shaded_box');
                                    } else if (inShadedAncestor && renderedLuma > 236 && !hasDarkBorder) {
                                        // Strip white-rendering inner boxes behind text inside a shaded dark-mode container
                                        el.classList.remove('__xtch_dark_bg');
                                        el.classList.remove('__xtch_shaded_box');
                                        el.classList.add('__xtch_light_bg');
                                        el.style.setProperty('background-color', 'transparent', 'important');
                                        if (effIsGradient) el.style.setProperty('background-image', 'none', 'important');
                                    } else if (renderedLuma < 180 && !isFullPageWrapper) {
                                        // Too dark for black text after invert -> #555555 pre-invert renders as uniform #aaaaaa (3rd gray)
                                        el.style.setProperty('background-color', '#555555', 'important');
                                        if (effIsGradient) el.style.setProperty('background-image', 'none', 'important');
                                        el.classList.remove('__xtch_dark_bg');
                                        el.classList.add('__xtch_light_bg');
                                        el.classList.add('__xtch_shaded_box');
                                    } else {
                                        el.classList.remove('__xtch_dark_bg');
                                        if (inDarkAncestor) el.classList.add('__xtch_light_bg');
                                        if (effIsGradient) {
                                            el.style.setProperty('background-image', 'none', 'important');
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // 0) Un-stack full-viewport hero containers with position:absolute headlines overlaid over media
                    try {
                        var heroUnstackCands = document.querySelectorAll('div, section, header, figure');
                        for (var hui = 0; hui < heroUnstackCands.length; hui++) {
                            var huEl = heroUnstackCands[hui];
                            var huTag = (huEl.tagName || '').toLowerCase();
                            if (huTag === 'body' || huTag === 'html' || huTag === 'main' || huTag === 'article') continue;
                            if (huEl.dataset && huEl.dataset.xtchAnnotatedGraphic === '1') continue;
                            var huCs = window.getComputedStyle(huEl);
                            if ((huCs.position !== 'relative' && huCs.position !== 'sticky') ||
                                huCs.display === 'none' || huCs.visibility === 'hidden') continue;
                            var huRect = huEl.getBoundingClientRect();
                            var huCssH = parseFloat(huCs.height) || 0;
                            var huMinH = parseFloat(huCs.minHeight) || 0;
                            if (huRect.width < pageW * 0.70 ||
                                (huRect.height < pageH * 0.70 && huCssH < pageH * 0.70 && huMinH < pageH * 0.70)) {
                                continue;
                            }
                            var huHasLargeMedia = false;
                            var huMediaList = huEl.querySelectorAll('img, video, canvas, picture');
                            for (var hmi = 0; hmi < huMediaList.length; hmi++) {
                                var hmr = huMediaList[hmi].getBoundingClientRect();
                                if (hmr.width >= pageW * 0.55 && hmr.height >= 100) {
                                    huHasLargeMedia = true;
                                    break;
                                }
                            }
                            if (!huHasLargeMedia) continue;

                            var huOverlays = [];
                            var huSmallAbsCount = 0;
                            var huHasRealHeadline = false;
                            var huAbsNodes = huEl.querySelectorAll('div, header, h1, h2, h3, p');
                            for (var hai = 0; hai < huAbsNodes.length; hai++) {
                                var haEl = huAbsNodes[hai];
                                if (haEl.closest && haEl.closest('article') && !huEl.closest('article')) continue;
                                var haCs = window.getComputedStyle(haEl);
                                if (haCs.position !== 'absolute') continue;
                                var haTxt = (haEl.innerText || '').trim();
                                if (!haTxt) continue;
                                var haTag = (haEl.tagName || '').toLowerCase();
                                var haFs = parseFloat(haCs.fontSize) || 14;
                                var hasHdrChild = !!haEl.querySelector('h1, h2, h3');
                                if (hasHdrChild || haTag === 'h1' || haTag === 'h2' || haTag === 'h3') {
                                    huHasRealHeadline = true;
                                    huOverlays.push(haEl);
                                } else if (haTxt.length >= 12 && haFs >= 20) {
                                    huOverlays.push(haEl);
                                } else {
                                    huSmallAbsCount++;
                                }
                            }
                            if (huOverlays.length === 0) continue;
                            if (huSmallAbsCount >= 3 && !huHasRealHeadline) continue;

                            huEl.dataset.xtchHeroUnstacked = '1';
                            huEl.style.setProperty('height', 'auto', 'important');
                            huEl.style.setProperty('min-height', '0px', 'important');
                            huEl.style.setProperty('max-height', 'none', 'important');
                            huEl.style.setProperty('overflow', 'visible', 'important');

                            var huParentDark = huEl.classList && huEl.classList.contains('__xtch_dark_bg');
                            for (var hoIdx = 0; hoIdx < huOverlays.length; hoIdx++) {
                                var hoNode = huOverlays[hoIdx];
                                hoNode.style.setProperty('position', 'relative', 'important');
                                hoNode.style.setProperty('top', 'auto', 'important');
                                hoNode.style.setProperty('left', 'auto', 'important');
                                hoNode.style.setProperty('right', 'auto', 'important');
                                hoNode.style.setProperty('bottom', 'auto', 'important');
                                hoNode.style.setProperty('transform', 'none', 'important');
                                hoNode.style.setProperty('width', 'auto', 'important');
                                hoNode.style.setProperty('max-width', '100%', 'important');
                                hoNode.style.setProperty('margin', '14px auto 12px auto', 'important');
                                if (!huParentDark) {
                                    hoNode.classList.remove('__xtch_dark_bg');
                                    var hoDarkKids = hoNode.querySelectorAll('.__xtch_dark_bg');
                                    for (var hdk = 0; hdk < hoDarkKids.length; hdk++) {
                                        hoDarkKids[hdk].classList.remove('__xtch_dark_bg');
                                    }
                                }
                            }

                            var huWrapNodes = huEl.querySelectorAll('div, figure');
                            for (var hwi = 0; hwi < huWrapNodes.length; hwi++) {
                                var hwEl = huWrapNodes[hwi];
                                if (hwEl.querySelector('p + p, article')) continue;
                                var hwCs = window.getComputedStyle(hwEl);
                                var hwH = parseFloat(hwCs.height) || 0;
                                var hwMinH = parseFloat(hwCs.minHeight) || 0;
                                if (hwH >= pageH * 0.65 || hwMinH >= pageH * 0.65 || (hwCs.aspectRatio && hwCs.aspectRatio !== 'auto')) {
                                    hwEl.style.setProperty('height', 'auto', 'important');
                                    hwEl.style.setProperty('min-height', '0px', 'important');
                                    hwEl.style.setProperty('aspect-ratio', 'auto', 'important');
                                }
                            }

                            var huMediaFix = huEl.querySelectorAll('img, canvas, video');
                            for (var hmfi = 0; hmfi < huMediaFix.length; hmfi++) {
                                var hmfEl = huMediaFix[hmfi];
                                var hmfCs = window.getComputedStyle(hmfEl);
                                var hmfR = hmfEl.getBoundingClientRect();
                                if (hmfR.width >= pageW * 0.45 && (hmfCs.position === 'absolute' || hmfR.height >= pageH * 0.65)) {
                                    hmfEl.style.setProperty('position', 'relative', 'important');
                                    hmfEl.style.setProperty('top', 'auto', 'important');
                                    hmfEl.style.setProperty('left', 'auto', 'important');
                                    hmfEl.style.setProperty('width', '100%', 'important');
                                    hmfEl.style.setProperty('height', 'auto', 'important');
                                    hmfEl.style.setProperty('max-width', '100%', 'important');
                                    hmfEl.style.setProperty('display', 'block', 'important');
                                    hmfEl.style.setProperty('margin', '0 auto', 'important');
                                }
                            }

                            var huScrims = huEl.querySelectorAll('div');
                            for (var hsi = 0; hsi < huScrims.length; hsi++) {
                                var hsEl = huScrims[hsi];
                                var hsCs = window.getComputedStyle(hsEl);
                                if (hsCs.position === 'absolute' && (hsEl.innerText || '').trim().length === 0 &&
                                    !hsEl.querySelector('img, svg, canvas, video') &&
                                    hsEl.getBoundingClientRect().height >= 80) {
                                    hsEl.style.setProperty('display', 'none', 'important');
                                }
                            }
                        }
                    } catch (eHeroUnstack) {}

                    // 1) Gentle proportional max-height cap for tall media so images and text share pages cleanly
                    var maxMediaDisplayH = Math.max(240, Math.floor(pageH * 0.62));
                    var mediaCapEls = document.querySelectorAll('img, video, canvas, svg');
                    for (var mci = 0; mci < mediaCapEls.length; mci++) {
                        var melCap = mediaCapEls[mci];
                        if (isInsideAnnotatedGraphic(melCap)) continue;
                        var mTagCap = (melCap.tagName || '').toLowerCase();
                        var mcsCap = window.getComputedStyle(melCap);
                        if (mcsCap.display === 'none' || mcsCap.visibility === 'hidden') continue;
                        var mrCap = melCap.getBoundingClientRect();
                        if (mTagCap === 'svg' && mrCap.width < pageW * 0.45) continue;
                        if (mrCap.height <= maxMediaDisplayH || mrCap.width < pageW * 0.30) continue;
                        if ((mrCap.height / Math.max(1, mrCap.width)) >= 2.2 && mrCap.height > pageH * 1.15) continue;
                        if (mcsCap.position === 'absolute') {
                            var ancCap = melCap.parentElement;
                            var ratioBox = null;
                            for (var stepCap = 0; stepCap < 3 && ancCap && ancCap !== document.body; stepCap++) {
                                var acsCap = window.getComputedStyle(ancCap);
                                if (acsCap.position !== 'static') {
                                    var arCap = ancCap.getBoundingClientRect();
                                    var aTxtLen = (ancCap.innerText || '').trim().length;
                                    if (aTxtLen <= 40 && !ancCap.querySelector('p, h1, h2, h3, article') &&
                                        arCap.height >= mrCap.height * 0.85 && arCap.height <= mrCap.height * 1.35) {
                                        ratioBox = ancCap;
                                        break;
                                    }
                                }
                                ancCap = ancCap.parentElement;
                            }
                            if (ratioBox) {
                                ratioBox.style.setProperty('max-height', maxMediaDisplayH + 'px', 'important');
                                ratioBox.style.setProperty('height', maxMediaDisplayH + 'px', 'important');
                                ratioBox.style.setProperty('min-height', '0px', 'important');
                                ratioBox.style.setProperty('padding-top', '0px', 'important');
                                ratioBox.style.setProperty('padding-bottom', '0px', 'important');
                                ratioBox.style.setProperty('aspect-ratio', 'auto', 'important');
                                melCap.style.setProperty('width', '100%', 'important');
                                melCap.style.setProperty('height', '100%', 'important');
                                melCap.style.setProperty('display', 'block', 'important');
                            melCap.style.setProperty('max-height', maxMediaDisplayH + 'px', 'important');
                                melCap.style.setProperty('object-fit', 'contain', 'important');
                            }
                        } else if (mcsCap.position !== 'fixed') {
                            melCap.style.setProperty('display', 'block', 'important');
                            melCap.style.setProperty('max-height', maxMediaDisplayH + 'px', 'important');
                            melCap.style.setProperty('height', 'auto', 'important');
                            melCap.style.setProperty('width', 'auto', 'important');
                            melCap.style.setProperty('max-width', '100%', 'important');
                            melCap.style.setProperty('object-fit', 'contain', 'important');
                            melCap.style.setProperty('margin-left', 'auto', 'important');
                            melCap.style.setProperty('margin-right', 'auto', 'important');
                            var directW = melCap.parentElement;
                            if (directW && (directW.tagName || '').toLowerCase() === 'picture' && directW.parentElement) {
                                directW = directW.parentElement;
                            }
                            if (directW && directW !== document.body && directW !== document.documentElement) {
                                var wcsCap = window.getComputedStyle(directW);
                                var hasRigidH = (parseFloat(wcsCap.height) || 0) > maxMediaDisplayH + 8 ||
                                    (parseFloat(wcsCap.minHeight) || 0) > maxMediaDisplayH + 8 ||
                                    (wcsCap.aspectRatio && wcsCap.aspectRatio !== 'auto');
                                if (hasRigidH && !directW.querySelector('p + p, h1, h2, h3, article')) {
                                    directW.style.setProperty('height', 'auto', 'important');
                                    directW.style.setProperty('min-height', '0px', 'important');
                                    directW.style.setProperty('aspect-ratio', 'auto', 'important');
                                }
                            }
                        }
                    }

                    // 2) Collapse empty ad/placeholder boxes, relax oversized 100vh min-height spacers & stale desktop aspect heights
                    var aspectWrappers = document.querySelectorAll('div[style*="height"]');
                    for (var awi = 0; awi < aspectWrappers.length; awi++) {
                        var awEl = aspectWrappers[awi];
                        if (!awEl.style || !awEl.style.height || !/px$/i.test(awEl.style.height.trim())) continue;
                        var awPadChild = awEl.querySelector('[style*="padding-bottom"]');
                        if (awPadChild && (awEl.innerText || '').trim().length <= 120) {
                            var awPadCs = window.getComputedStyle(awPadChild);
                            if ((parseFloat(awPadCs.height) || 0) <= 2 && (parseFloat(awPadCs.paddingBottom) || 0) > 40) {
                                awEl.style.setProperty('height', 'auto', 'important');
                                awEl.style.setProperty('min-height', '0px', 'important');
                                var awParent = awEl.parentElement;
                                if (awParent && awParent.style && /px$/i.test((awParent.style.height || '').trim())) {
                                    awParent.style.setProperty('height', 'auto', 'important');
                                }
                                if (awParent && awParent.parentElement && awParent.parentElement.style && /px$/i.test((awParent.parentElement.style.height || '').trim())) {
                                    awParent.parentElement.style.setProperty('height', 'auto', 'important');
                                }
                            }
                        }
                    }

                    var emptySlotEls = document.querySelectorAll('div, section, aside, ins');
                    for (var esi = 0; esi < emptySlotEls.length; esi++) {
                        var esEl = emptySlotEls[esi];
                        if (esEl.style && esEl.style.display === 'none') continue;
                        var esCs = window.getComputedStyle(esEl);
                        if (esCs.display === 'none' || esCs.visibility === 'hidden') continue;
                        var esR = esEl.getBoundingClientRect();
                        if (esR.height < 80 || esR.width < 60) continue;
                        if (esEl.dataset.xtchHasBgUrl === '1' || esEl.querySelector('[data-xtch-has-bg-url="1"]')) continue;
                        var hasRealMedia = !!esEl.querySelector('canvas, video, table, hr, input');
                        if (!hasRealMedia) {
                            var esImgs = esEl.querySelectorAll('img');
                            for (var eii = 0; eii < esImgs.length; eii++) {
                                var eImg = esImgs[eii];
                                var eImgR = eImg.getBoundingClientRect();
                                if (eImgR.width >= 32 && eImgR.height >= 32 && eImg.complete && eImg.naturalWidth >= 32) {
                                    hasRealMedia = true;
                                    break;
                                }
                            }
                        }
                        if (!hasRealMedia) {
                            var esSvgs = esEl.querySelectorAll('svg');
                            for (var esvi = 0; esvi < esSvgs.length; esvi++) {
                                var esvR = esSvgs[esvi].getBoundingClientRect();
                                if (esvR.width >= 40 && esvR.height >= 40) {
                                    hasRealMedia = true;
                                    break;
                                }
                            }
                        }
                        if (hasRealMedia) continue;
                        var esTxt = (esEl.innerText || '').replace(/\s+/g, ' ').trim();
                        if (esTxt.length === 0 || (esTxt.length <= 50 && /^(?:advertisement|skip advertisement|supported by|anzeige|werbung|sponsored|ad|promo|publicit[eé])(?:\s+(?:advertisement|skip advertisement|supported by|anzeige|werbung|sponsored))*$/i.test(esTxt))) {
                            esEl.style.setProperty('display', 'none', 'important');
                            esEl.style.setProperty('height', '0', 'important');
                            esEl.style.setProperty('min-height', '0', 'important');
                            esEl.style.setProperty('margin', '0', 'important');
                            esEl.style.setProperty('padding', '0', 'important');
                        }
                    }

                    var minHRelaxEls = document.querySelectorAll('header, section, div, main, article');
                    for (var mri = 0; mri < minHRelaxEls.length; mri++) {
                        var mrEl = minHRelaxEls[mri];
                        var mrCs = window.getComputedStyle(mrEl);
                        if (mrEl.dataset.xtchHasBgUrl === '1' || mrEl.querySelector('[data-xtch-has-bg-url="1"]')) continue;
                        if ((parseFloat(mrCs.minHeight) || 0) >= pageH * 0.65) {
                            mrEl.style.setProperty('min-height', '0px', 'important');
                        }
                        var mrTag = (mrEl.tagName || '').toLowerCase();
                        if (mrTag !== 'main' && mrTag !== 'article' && mrEl.dataset.xtchAnnotatedGraphic !== '1') {
                            var mrR = mrEl.getBoundingClientRect();
                            if (mrR.height >= pageH * 0.85 && (parseFloat(mrCs.height) || 0) >= pageH * 0.85) {
                                var maxChildBot = mrR.top;
                                var mrKids = mrEl.children;
                                for (var mki = 0; mki < mrKids.length; mki++) {
                                    var mkCs = window.getComputedStyle(mrKids[mki]);
                                    if (mkCs.display === 'none' || mkCs.visibility === 'hidden') continue;
                                    var mkR = mrKids[mki].getBoundingClientRect();
                                    if (mkR.height > 2 && mkR.bottom > maxChildBot) {
                                        maxChildBot = mkR.bottom;
                                    }
                                }
                                if (maxChildBot < mrR.top + mrR.height * 0.72) {
                                    mrEl.style.setProperty('height', 'auto', 'important');
                                    mrEl.style.setProperty('min-height', '0px', 'important');
                                }
                            }
                        }
                    }

                    // 3) Cap extreme vertical padding/margins on block elements (excluding intrinsic-ratio wrappers)

                    var spaceCapEls = document.querySelectorAll('section, article, header, main, div, figure, blockquote, aside, h1, h2, h3, h4, h5, h6, p');
                    for (var sci = 0; sci < spaceCapEls.length; sci++) {
                        var scEl = spaceCapEls[sci];
                        if (scEl.dataset.xtchHasBgUrl === '1') continue;
                        var scCs = window.getComputedStyle(scEl);
                        if (scCs.display === 'none' || scCs.visibility === 'hidden') continue;
                        var scR = scEl.getBoundingClientRect();
                        var padBotVal = parseFloat(scCs.paddingBottom) || 0;
                        if (scR.width > 0 && padBotVal > scR.width * 0.45) continue;
                        var hasAbsChild = false;
                        for (var chIdx = 0; chIdx < scEl.children.length; chIdx++) {
                            if (window.getComputedStyle(scEl.children[chIdx]).position === 'absolute') {
                                hasAbsChild = true;
                                break;
                            }
                        }
                        if (hasAbsChild) continue;
                        if ((parseFloat(scCs.paddingTop) || 0) > 48) {
                            scEl.style.setProperty('padding-top', '36px', 'important');
                        }
                        if (padBotVal > 48) {
                            scEl.style.setProperty('padding-bottom', '36px', 'important');
                        }
                        if ((parseFloat(scCs.marginTop) || 0) > 44) {
                            scEl.style.setProperty('margin-top', '32px', 'important');
                        }
                        if ((parseFloat(scCs.marginBottom) || 0) > 44) {
                            scEl.style.setProperty('margin-bottom', '32px', 'important');
                        }
                    }
                } catch (err) {}
            })();
        """.trimIndent()
    }

    internal fun buildPrepareAndMeasureJs(fallbackCssW: Int, fallbackCssH: Int): String {
        return """
            (function() {
                try {
                    var rawViewportW = window.innerWidth || 0;
                    var rawViewportH = window.innerHeight || 0;
                    var pageW = Math.floor(document.documentElement.clientWidth || rawViewportW || $fallbackCssW);
                    if (pageW < 100) pageW = $fallbackCssW;
                    var pageH = (rawViewportH >= 150 && rawViewportH <= ($fallbackCssH * 1.5)) ? Math.floor(rawViewportH) : $fallbackCssH;
                    var dpr = Number(window.devicePixelRatio || 1);
                    var vvScale = Number((window.visualViewport && window.visualViewport.scale) || 1);
                    if (document.body) { void document.body.offsetHeight; }

                    // Unlock scroll-locked root/body (CMP/modal classes & inline locks) and inner full-viewport scroll wrappers
                    try {
                        var lockClsRe = /(?:^|\s)(sp-message-open|swg-disable-scroll|fides-no-scroll|no-?scroll|scroll-?lock[\w-]*|modal-open|overflow-hidden|is-locked)(?=\s|$)/gi;
                        var rootNodes = [document.documentElement, document.body];
                        for (var rni = 0; rni < rootNodes.length; rni++) {
                            var rn = rootNodes[rni];
                            if (!rn) continue;
                            if (typeof rn.className === 'string' && lockClsRe.test(rn.className)) {
                                rn.className = rn.className.replace(lockClsRe, ' ').replace(/\s+/g, ' ').trim();
                            }
                            rn.style.setProperty('position', 'static', 'important');
                            rn.style.setProperty('top', 'auto', 'important');
                            rn.style.setProperty('left', 'auto', 'important');
                            rn.style.setProperty('overflow-x', 'clip', 'important');
                            rn.style.setProperty('overflow-y', rni === 0 ? 'auto' : 'visible', 'important');
                            rn.style.setProperty('height', 'auto', 'important');
                            rn.style.setProperty('max-height', 'none', 'important');
                        }
                        var mainAnchor = document.querySelector('main, article, h1');
                        var ancScroll = mainAnchor ? mainAnchor.parentElement : null;
                        while (ancScroll && ancScroll !== document.body && ancScroll !== document.documentElement) {
                            var asc = window.getComputedStyle(ancScroll);
                            if ((asc.overflowY === 'auto' || asc.overflowY === 'scroll' || asc.overflowY === 'hidden') &&
                                ancScroll.scrollHeight > ancScroll.clientHeight + 80 &&
                                ancScroll.getBoundingClientRect().height <= pageH * 1.15) {
                                ancScroll.style.setProperty('height', 'auto', 'important');
                                ancScroll.style.setProperty('max-height', 'none', 'important');
                                ancScroll.style.setProperty('overflow-y', 'visible', 'important');
                            }
                            ancScroll = ancScroll.parentElement;
                        }
                    } catch (eScrollUnlock) {}

                    // Hide collapsed interactive dropdowns/menus/dialogs (e.g. aria-expanded="false" controlled popovers)
                    try {
                        var triggers = document.querySelectorAll('[aria-expanded="false"][aria-controls]');
                        for (var tri = 0; tri < triggers.length; tri++) {
                            var ctrlIds = (triggers[tri].getAttribute('aria-controls') || '').trim().split(/\s+/);
                            for (var cii = 0; cii < ctrlIds.length; cii++) {
                                if (!ctrlIds[cii]) continue;
                                var targetMenu = document.getElementById(ctrlIds[cii]);
                                if (targetMenu) {
                                    var tmCs = window.getComputedStyle(targetMenu);
                                    var tmRole = (targetMenu.getAttribute('role') || '').toLowerCase();
                                    if (tmCs.position === 'absolute' || tmCs.position === 'fixed' ||
                                        tmRole === 'menu' || tmRole === 'listbox' || tmRole === 'dialog') {
                                        targetMenu.style.setProperty('display', 'none', 'important');
                                    }
                                }
                            }
                        }
                        var hiddenOverlays = document.querySelectorAll('[role="menu"], [role="dialog"][aria-hidden="true"], [aria-hidden="true"]');
                        for (var hoi = 0; hoi < hiddenOverlays.length; hoi++) {
                            var hoEl = hiddenOverlays[hoi];
                            if (hoEl.tagName === 'BODY' || hoEl.tagName === 'HTML') continue;
                            var hoCs = window.getComputedStyle(hoEl);
                            var hoRole = (hoEl.getAttribute('role') || '').toLowerCase();
                            var hoOp = parseFloat(hoCs.opacity || '1');
                            if (hoRole === 'menu' && (hoCs.position === 'absolute' || hoCs.position === 'fixed')) {
                                hoEl.style.setProperty('display', 'none', 'important');
                            } else if (hoEl.getAttribute('aria-hidden') === 'true' &&
                                (hoCs.position === 'absolute' || hoCs.position === 'fixed') &&
                                ((!isNaN(hoOp) && hoOp <= 0.05) || hoCs.visibility === 'hidden')) {
                                hoEl.style.setProperty('display', 'none', 'important');
                            }
                        }
                        var readableEls = document.querySelectorAll('p, li, dt, dd, blockquote, figcaption, h1, h2, h3, h4, h5, h6, span, a');
                        for (var rbi = 0; rbi < readableEls.length; rbi++) {
                            var rbEl = readableEls[rbi];
                            if (isInsideAnnotatedGraphic(rbEl)) continue;
                            var rbCs = window.getComputedStyle(rbEl);
                            var rbOp = parseFloat(rbCs.opacity || '1');
                            if (!isNaN(rbOp) && rbOp >= 0.35 && rbOp < 0.95) {
                                rbEl.style.setProperty('opacity', '1', 'important');
                            }
                        }
                    } catch (eOv) {}

                    var leadImg = '';
                    try {
                        var resolveAbs = function(rawUrl) {
                            if (!rawUrl) return '';
                            try {
                                var resolved = new URL(rawUrl.trim(), window.location.href).href;
                                return (resolved.indexOf('https://') === 0 || resolved.indexOf('http://') === 0) ? resolved : '';
                            } catch (eUrl) {
                                return '';
                            }
                        };
                        var isVideoUrl = function(u) {
                            return /\.(?:mp4|webm|m3u8|mov)(?:$|[?#])/i.test(u || '');
                        };
                        var ogMeta = document.querySelector('meta[property="og:image:secure_url"], meta[property="og:image"], meta[name="twitter:image"], meta[property="twitter:image"]');
                        if (ogMeta && ogMeta.content) {
                            var candOg = resolveAbs(ogMeta.content);
                            if (candOg && !isVideoUrl(candOg)) {
                                leadImg = candOg;
                            }
                        }
                        if (!leadImg) {
                            var bestArea = 0;
                            var docImgs = document.querySelectorAll('article figure img, main figure img, header img, article img, main img, figure img, img');
                            for (var im = 0; im < docImgs.length; im++) {
                                var ir = docImgs[im].getBoundingClientRect();
                                var src = resolveAbs(docImgs[im].currentSrc || docImgs[im].getAttribute('src') || docImgs[im].src || '');
                                if (src && !isVideoUrl(src) && ir.width >= 200 && ir.height >= 120) {
                                    var area = ir.width * ir.height;
                                    if (area > bestArea) {
                                        bestArea = area;
                                        leadImg = src;
                                    }
                                }
                            }
                        }
                        if (!leadImg) {
                            var vidPoster = document.querySelector('article video[poster], main video[poster], figure video[poster], video[poster]');
                            if (vidPoster) {
                                leadImg = resolveAbs(vidPoster.getAttribute('poster') || '');
                            }
                        }
                        if (!leadImg && window.__xtchHeroStillUrl) {
                            leadImg = resolveAbs(window.__xtchHeroStillUrl);
                        }
                    } catch (eImg) {}

                    var rawPubDate = '';
                    try {
                        var dateSelectors = [
                            'meta[property="article:published_time"]',
                            'meta[name="article:published_time"]',
                            'meta[property="og:published_time"]',
                            'meta[name="publication_date"]',
                            'meta[name="date"]',
                            'meta[name="pubdate"]',
                            'meta[name="sailthru.date"]',
                            'meta[name="parsely-pub-date"]',
                            'meta[name="DC.date.issued"]'
                        ];
                        for (var ds = 0; ds < dateSelectors.length && !rawPubDate; ds++) {
                            var dm = document.querySelector(dateSelectors[ds]);
                            if (dm && dm.content && dm.content.trim()) {
                                rawPubDate = dm.content.trim();
                            }
                        }
                        if (!rawPubDate) {
                            var tEl = document.querySelector('time[datetime]');
                            if (tEl && tEl.getAttribute('datetime')) {
                                rawPubDate = tEl.getAttribute('datetime').trim();
                            }
                        }
                        if (!rawPubDate) {
                            var tPlain = document.querySelector('time');
                            if (tPlain && tPlain.textContent && tPlain.textContent.trim()) {
                                rawPubDate = tPlain.textContent.trim();
                            }
                        }
                        if (!rawPubDate) {
                            var ldScripts = document.querySelectorAll('script[type="application/ld+json"]');
                            for (var li = 0; li < ldScripts.length && !rawPubDate; li++) {
                                var ldText = ldScripts[li].textContent || '';
                                var mPub = ldText.match(/"datePublished"\s*:\s*"([^"]+)"/) || ldText.match(/"dateCreated"\s*:\s*"([^"]+)"/);
                                if (mPub && mPub[1]) {
                                    rawPubDate = mPub[1].trim();
                                }
                            }
                        }
                    } catch (eDate) {}

                    var existingSpacer = document.getElementById('__xtch_bottom_spacer');
                    if (existingSpacer && existingSpacer.parentNode) existingSpacer.parentNode.removeChild(existingSpacer);

                    var rawDocH = Math.max(
                        document.documentElement.scrollHeight || 0,
                        document.body ? document.body.scrollHeight : 0,
                        pageH
                    );
                    var sy = window.scrollY || window.pageYOffset || 0;
                    var boxes = [];
                    var firstContentTop = 999999;
                    var maxAtomicH = Math.floor(pageH * 0.90);
                    var maxMediaAtomicH = Math.max(40, pageH - 8);

                    function parseRgba(str) {
                        if (!str || str === 'transparent') return null;
                        var m = str.match(/rgba?\(\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)(?:\s*,\s*([\d.]+))?\s*\)/);
                        if (!m) return null;
                        var a = (m[4] !== undefined) ? parseFloat(m[4]) : 1.0;
                        if (isNaN(a)) a = 1.0;
                        return [parseInt(m[1], 10), parseInt(m[2], 10), parseInt(m[3], 10), a];
                    }

                    function getVisibleClipRect(el, rect, elCs) {
                        if (!el || !rect) return null;
                        var top = rect.top;
                        var bottom = rect.bottom;
                        var left = rect.left;
                        var right = rect.right;
                        if (right <= 0 || left >= pageW || (bottom - top) < 2 || (right - left) < 2) return null;
                        var cur = el;
                        while (cur && cur !== document.documentElement) {
                            var ccs = (cur === el && elCs) ? elCs : window.getComputedStyle(cur);
                            if (ccs.display === 'none' || ccs.visibility === 'hidden' || ccs.contentVisibility === 'hidden') return null;
                            if (ccs.clip === 'rect(0px, 0px, 0px, 0px)' ||
                                (ccs.clipPath && (ccs.clipPath.indexOf('inset(50%') === 0 || ccs.clipPath.indexOf('inset(100%') === 0))) {
                                return null;
                            }
                            var op = parseFloat(ccs.opacity || '1');
                            if (!isNaN(op) && op <= 0.05) return null;
                            if (cur.hasAttribute && (cur.hasAttribute('inert') || cur.hasAttribute('hidden'))) {
                                return null;
                            }
                            if (cur !== el && cur !== document.body && ccs.display !== 'contents') {
                                var ov = ccs.overflow || '';
                                var ovY = ccs.overflowY || '';
                                var ovX = ccs.overflowX || '';
                                var clipY = (ovY === 'hidden' || ovY === 'clip' || ov === 'hidden' || ov === 'clip');
                                var clipX = (ovX === 'hidden' || ovX === 'clip' || ov === 'hidden' || ov === 'clip');
                                if (clipY || clipX) {
                                    var ar = cur.getBoundingClientRect();
                                    if (clipY && clipX && ar.width <= 2 && ar.height <= 2) return null;
                                    if (clipY) {
                                        if (ar.height < 2 || bottom <= ar.top + 1 || top >= ar.bottom - 1) return null;
                                        if (ar.top > top) top = ar.top;
                                        if (ar.bottom < bottom) bottom = ar.bottom;
                                    }
                                    if (clipX) {
                                        if (ar.width < 2 || right <= ar.left + 1 || left >= ar.right - 1) return null;
                                        if (ar.left > left) left = ar.left;
                                        if (ar.right < right) right = ar.right;
                                    }
                                    if (bottom - top < 2 || right - left < 2) return null;
                                }
                            }
                            cur = cur.parentElement;
                        }
                        return { top: top, bottom: bottom, left: left, right: right, width: right - left, height: bottom - top };
                    }

                    function isTopSiteChrome(el) {
                        var cur = el;
                        while (cur && cur !== document.body && cur !== document.documentElement) {
                            var tag = (cur.tagName || '').toLowerCase();
                            var role = (cur.getAttribute && cur.getAttribute('role')) || '';
                            if (tag === 'nav' || role === 'navigation' || role === 'banner') {
                                var rNav = cur.getBoundingClientRect();
                                if (rNav.height <= pageH * 0.45 && (rNav.top + sy) < 260) return true;
                            }
                            if (tag === 'header') {
                                var rHdr = cur.getBoundingClientRect();
                                var hdrH1 = cur.querySelector('h1');
                                var hasArticleH1 = hdrH1 && (hdrH1.innerText || '').trim().length >= 24 && !cur.querySelector('nav');
                                if (!hasArticleH1 && rHdr.height <= pageH * 0.45 && (rHdr.top + sy) < 260) return true;
                            }
                            cur = cur.parentElement;
                        }
                        return false;
                    }

                    var baseBg = (document.body ? parseRgba(window.getComputedStyle(document.body).backgroundColor) : null)
                        || parseRgba(window.getComputedStyle(document.documentElement).backgroundColor)
                        || [255, 255, 255, 1];
                    if (baseBg[3] < 0.1) baseBg = [255, 255, 255, 1];

                    // 1) Collect individual visible text line rects (kind = 0) so no line of text is ever sliced
                    function getTextClipBounds(el, elCs) {
                        if (!el) return null;
                        var top = -1e9;
                        var bottom = 1e9;
                        var left = -1e9;
                        var right = 1e9;
                        var cur = el;
                        while (cur && cur !== document.documentElement) {
                            var ccs = (cur === el && elCs) ? elCs : window.getComputedStyle(cur);
                            if (ccs.display === 'none' || ccs.visibility === 'hidden' || ccs.contentVisibility === 'hidden') return null;
                            var op = parseFloat(ccs.opacity || '1');
                            if (!isNaN(op) && op <= 0.05) return null;
                            if (cur.hasAttribute && (cur.hasAttribute('inert') || cur.hasAttribute('hidden'))) {
                                return null;
                            }
                            if (cur !== document.body && ccs.display !== 'contents') {
                                var ov = ccs.overflow || '';
                                var ovY = ccs.overflowY || '';
                                var ovX = ccs.overflowX || '';
                                var clipY = (ovY === 'hidden' || ovY === 'clip' || ovY === 'scroll' || ovY === 'auto' || ov === 'hidden' || ov === 'clip' || ov === 'scroll' || ov === 'auto');
                                var clipX = (ovX === 'hidden' || ovX === 'clip' || ovX === 'scroll' || ovX === 'auto' || ov === 'hidden' || ov === 'clip' || ov === 'scroll' || ov === 'auto');
                                if (clipY || clipX) {
                                    var ar = cur.getBoundingClientRect();
                                    if (clipY && clipX && ar.width <= 2 && ar.height <= 2) return null;
                                    if (clipY) {
                                        if (ar.height < 2) return null;
                                        if (ar.top > top) top = ar.top;
                                        if (ar.bottom < bottom) bottom = ar.bottom;
                                        if (bottom - top < 2) return null;
                                    }
                                    if (clipX) {
                                        if (ar.width < 2) return null;
                                        if (ar.left > left) left = ar.left;
                                        if (ar.right < right) right = ar.right;
                                        if (right - left < 2) return null;
                                    }
                                }
                            }
                            cur = cur.parentElement || (cur.parentNode && cur.parentNode.nodeType === 11 ? cur.parentNode.host : null);
                        }
                        return { top: top, bottom: bottom, left: left, right: right };
                    }
                    function collectTextFromRoot(root, depth) {
                        if (!root || depth > 4) return;
                        var walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT, null, false);
                        var node;
                        var range = document.createRange();
                        while ((node = walker.nextNode())) {
                            if (!node.nodeValue || !node.nodeValue.trim()) continue;
                            var parent = node.parentElement;
                            if (!parent) continue;
                            var pcs = window.getComputedStyle(parent);
                            var clipBounds = getTextClipBounds(parent, pcs);
                            if (!clipBounds) continue;
                            var inTopChrome = isTopSiteChrome(parent);
                            var fontPx = parseFloat(pcs.fontSize) || 16;
                            var padTop = Math.min(3, Math.max(1, Math.ceil(fontPx * 0.06)));
                            var hasUnderline = !!(pcs.textDecorationLine && pcs.textDecorationLine.indexOf('underline') !== -1);
                            var borderBot = parseFloat(pcs.borderBottomWidth) || 0;
                            var padBot = Math.min(4, Math.max(1, Math.ceil(fontPx * 0.08)) + (hasUnderline ? 1 : 0) + (borderBot > 0 && borderBot <= 3 ? Math.ceil(borderBot) : 0));
                            range.selectNodeContents(node);
                            var rects = range.getClientRects();
                            for (var r = 0; r < rects.length; r++) {
                                var rect = rects[r];
                                if (rect.height < 2 || rect.width < 1) continue;
                                var clipLeft = Math.max(0, clipBounds.left);
                                var clipRight = Math.min(pageW, clipBounds.right);
                                if (Math.min(rect.right, clipRight) - Math.max(rect.left, clipLeft) < 1) continue;
                                var ctTop = Math.max(rect.top - padTop, clipBounds.top);
                                var ctBot = Math.min(rect.bottom + padBot, clipBounds.bottom);
                                if (ctBot - ctTop < 2) continue;
                                var t = Math.max(0, Math.floor(ctTop + sy));
                                var b = Math.min(rawDocH, Math.ceil(ctBot + sy));
                                if (t >= rawDocH) continue;
                                var rawTop = Math.max(0, Math.floor(Math.max(rect.top, clipBounds.top) + sy));
                                if (!inTopChrome && rawTop >= 0 && rawTop < firstContentTop) firstContentTop = rawTop;
                                if (b > t && (b - t) <= Math.floor(pageH * 0.45)) {
                                    boxes.push([t, b, 0]);
                                }
                            }
                        }
                        var shadowHosts = root.querySelectorAll ? root.querySelectorAll('*') : [];
                        for (var si = 0; si < shadowHosts.length; si++) {
                            if (shadowHosts[si].shadowRoot) {
                                collectTextFromRoot(shadowHosts[si].shadowRoot, depth + 1);
                            }
                        }
                    }
                    if (document.body) {
                        collectTextFromRoot(document.body, 0);
                    }

                    // 2) Collect media, tables, code/quotes & styled visual boxes (kind = 1 hard media, kind = 2 soft containers)
                    var mediaSel = 'img, picture, svg, canvas, video, figure, tr, hr';
                    var media = document.querySelectorAll(mediaSel);
                    for (var k = 0; k < media.length; k++) {
                        var mel = media[k];
                        var mTag = (mel.tagName || '').toLowerCase();
                        var mcs = window.getComputedStyle(mel);
                        var mr = getVisibleClipRect(mel, mel.getBoundingClientRect(), mcs);
                        if (!mr) continue;
                        var mt = Math.max(0, Math.floor(mr.top + sy));
                        var mb = Math.min(rawDocH, Math.ceil(mr.bottom + sy));
                        if (mt >= rawDocH || mb <= mt) continue;
                        if (!isTopSiteChrome(mel) && mr.width >= 24 && mr.height >= 24 && mt >= 0 && mt < firstContentTop) {
                            firstContentTop = mt;
                        }
                        var mH = mb - mt;
                        var mLimitH = /^(img|picture|svg|canvas|video|figure)$/i.test(mTag) ? maxMediaAtomicH : maxAtomicH;
                        if (mH <= mLimitH) {
                            var mediaKind = 1;
                            if (mTag === 'figure' && (mel.querySelector('pre, blockquote, table, p + p, ul, ol') ||
                                (mel.innerText || '').trim().length > 160 || mH > Math.floor(pageH * 0.78))) {
                                mediaKind = 2;
                            } else if (mTag === 'tr' && mH > Math.floor(pageH * 0.35)) {
                                mediaKind = 2;
                            }
                            boxes.push([mt, mb, mediaKind]);
                            // If a standalone image sits inside a tight wrapper with caption/credit, keep both intact
                            if (mTag === 'img' && mel.parentElement) {
                                var wrap = mel.parentElement;
                                var wTag = (wrap.tagName || '').toLowerCase();
                                if (wTag !== 'body' && wTag !== 'html' && wTag !== 'main' && wTag !== 'article') {
                                    var wcs = window.getComputedStyle(wrap);
                                    var wr = getVisibleClipRect(wrap, wrap.getBoundingClientRect(), wcs);
                                    if (wr && (wrap.innerText || '').trim().length <= 240 && !wrap.querySelector('p + p, div + div')) {
                                        var wt = Math.max(0, Math.floor(wr.top + sy));
                                        var wb = Math.min(rawDocH, Math.ceil(wr.bottom + sy));
                                        var wH = wb - wt;
                                        if (wb > wt) {
                                            if (wH <= mH + 72 && wH <= Math.floor(pageH * 0.68)) {
                                                boxes.push([wt, wb, 1]);
                                            } else if (wH <= Math.floor(pageH * 0.78)) {
                                                boxes.push([wt, wb, 2]);
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // 2a) Soft keepBlocks for structured containers (quotes, code blocks, tables, asides)
                    var maxSoftBoxKeepH = Math.floor(pageH * 0.42);
                    var maxMultiBlockH = Math.floor(pageH * 0.32);
                    var softMedia = document.querySelectorAll('pre, blockquote, table, aside, details, fieldset, form');
                    for (var skIdx = 0; skIdx < softMedia.length; skIdx++) {
                        var smel = softMedia[skIdx];
                        var smcs = window.getComputedStyle(smel);
                        var smr = getVisibleClipRect(smel, smel.getBoundingClientRect(), smcs);
                        if (!smr) continue;
                        var smt = Math.max(0, Math.floor(smr.top + sy));
                        var smb = Math.min(rawDocH, Math.ceil(smr.bottom + sy));
                        var smH = smb - smt;
                        if (smt >= rawDocH || smH <= 0 || smH > maxSoftBoxKeepH) continue;
                        var smTag = (smel.tagName || '').toLowerCase();
                        if (smTag === 'table' && smel.querySelectorAll('tr').length >= 2 && smH > Math.floor(pageH * 0.35)) continue;
                        if (smel.querySelectorAll('p, li, h1, h2, h3, h4, h5, h6, figure, blockquote').length >= 2 && smH > maxMultiBlockH) continue;
                        boxes.push([smt, smb, 2]);
                    }

                    // 2b) Keep CSS background-image photo containers and annotated graphics intact across page breaks
                    var bgPhotoEls = document.querySelectorAll('[data-xtch-has-bg-url="1"]');
                    for (var bpi = 0; bpi < bgPhotoEls.length; bpi++) {
                        var bpel = bgPhotoEls[bpi];
                        var bpcs = window.getComputedStyle(bpel);
                        var bpr = getVisibleClipRect(bpel, bpel.getBoundingClientRect(), bpcs);
                        if (!bpr || bpr.width < 24 || bpr.height < 24) continue;
                        var bpt = Math.max(0, Math.floor(bpr.top + sy));
                        var bpb = Math.min(rawDocH, Math.ceil(bpr.bottom + sy));
                        var bpH = bpb - bpt;
                        if (bpb > bpt) {
                            if ((bpel.innerText || '').trim().length <= 80 && !bpel.querySelector('p, ul, ol') && bpH <= Math.floor(pageH * 0.75)) {
                                boxes.push([bpt, bpb, 1]);
                            } else if (bpH <= maxSoftBoxKeepH) {
                                boxes.push([bpt, bpb, 2]);
                            }
                        }
                    }

                    var annGraphics = document.querySelectorAll('[data-xtch-annotated-graphic="1"]');
                    for (var agi = 0; agi < annGraphics.length; agi++) {
                        var agEl = annGraphics[agi];
                        var agCs = window.getComputedStyle(agEl);
                        var agR = getVisibleClipRect(agEl, agEl.getBoundingClientRect(), agCs);
                        if (!agR || agR.width < 80 || agR.height < 60) continue;
                        var agt = Math.max(0, Math.floor(agR.top + sy));
                        var agb = Math.min(rawDocH, Math.ceil(agR.bottom + sy));
                        if (agb > agt && (agb - agt) <= maxMediaAtomicH) {
                            boxes.push([agt, agb, 1]);
                        }
                    }

                    // 3) Detect CSS-framed boxes, cards, callouts & shaded containers universally across websites (soft keepBlocks)
                    var maxBoxKeepH = maxSoftBoxKeepH;
                    var boxCandidates = document.querySelectorAll('div, section, article, ul, ol, dl, li, a, p');
                    for (var cIdx = 0; cIdx < boxCandidates.length; cIdx++) {
                        var cel = boxCandidates[cIdx];
                        var rawCr = cel.getBoundingClientRect();
                        if (rawCr.width < Math.min(120, pageW * 0.35) || rawCr.height < 28 || rawCr.height > maxBoxKeepH) continue;
                        var cTag = (cel.tagName || '').toLowerCase();
                        if (cTag === 'p' && rawCr.height > Math.floor(pageH * 0.28)) continue;
                        var ccs = window.getComputedStyle(cel);
                        if (ccs.display === 'inline') continue;
                        var cr = getVisibleClipRect(cel, rawCr, ccs);
                        if (!cr || cr.width < Math.min(120, pageW * 0.35) || cr.height < 28 || cr.height > maxBoxKeepH) continue;
                        if (cel.querySelectorAll('p, li, h1, h2, h3, h4, h5, h6, figure, blockquote').length >= 2 && cr.height > maxMultiBlockH) continue;

                        var bg = parseRgba(ccs.backgroundColor);
                        var hasDistinctBg = bg && bg[3] >= 0.15 &&
                            (Math.abs(bg[0] - baseBg[0]) + Math.abs(bg[1] - baseBg[1]) + Math.abs(bg[2] - baseBg[2])) >= 18;

                        var bt = parseRgba(ccs.borderTopColor);
                        var bb = parseRgba(ccs.borderBottomColor);
                        var bl = parseRgba(ccs.borderLeftColor);
                        var br = parseRgba(ccs.borderRightColor);
                        var hasTopBorder = (parseFloat(ccs.borderTopWidth) || 0) >= 0.8 && bt && bt[3] >= 0.12;
                        var hasBottomBorder = (parseFloat(ccs.borderBottomWidth) || 0) >= 0.8 && bb && bb[3] >= 0.12;
                        var hasLeftBorder = (parseFloat(ccs.borderLeftWidth) || 0) >= 1.5 && bl && bl[3] >= 0.12;
                        var hasRightBorder = (parseFloat(ccs.borderRightWidth) || 0) >= 0.8 && br && br[3] >= 0.12;
                        var hasBoxBorder = (hasTopBorder && hasBottomBorder) || (hasLeftBorder && cr.height <= maxBoxKeepH) ||
                            (hasTopBorder && hasLeftBorder && hasRightBorder);

                        var hasShadow = ccs.boxShadow && ccs.boxShadow !== 'none' && ((parseFloat(ccs.paddingTop) || 0) + (parseFloat(ccs.paddingBottom) || 0) >= 8);

                        if (hasDistinctBg || hasBoxBorder || hasShadow) {
                            var ct = Math.max(0, Math.floor(cr.top + sy));
                            var cb = Math.min(rawDocH, Math.ceil(cr.bottom + sy));
                            if (cb > ct) {
                                boxes.push([ct, cb, 2]);
                            }
                        }
                    }

                    // 4) Keep standalone headings cohesive with their immediate following visible content
                    var bodyFs = document.body ? (parseFloat(window.getComputedStyle(document.body).fontSize) || 16) : 16;
                    function isVisualHeading(el, cs, r) {
                        var tag = (el.tagName || '').toLowerCase();
                        if (/^h[1-6]$/.test(tag) || el.getAttribute('role') === 'heading') return true;
                        if (cs.display === 'inline') return false;
                        if (r.height < 12 || r.height > 84 || r.width < 40) return false;
                        if (el.closest('h1, h2, h3, h4, h5, h6, [role="heading"], a, li, figcaption, td, th, button')) return false;
                        var txt = (el.innerText || '').replace(/\s+/g, ' ').trim();
                        if (txt.length < 2 || txt.length > 68) return false;
                        if (/[.,;!?]$/.test(txt)) return false;
                        var fw = parseInt(cs.fontWeight, 10) || 400;
                        var fs = parseFloat(cs.fontSize) || bodyFs;
                        var isBold = fw >= 600 || cs.fontWeight === 'bold' || cs.fontWeight === 'bolder';
                        var isLarger = fs >= bodyFs * 1.12 || fs >= 17;
                        if (tag === 'dt' || tag === 'summary') return true;
                        if (!isBold && !isLarger) return false;
                        if (el.children && el.children.length > 2) return false;
                        return true;
                    }
                    function findNextVisibleBlock(hel, hr, htText) {
                        var probe = hel;
                        for (var up = 0; up < 3 && probe && probe !== document.body; up++) {
                            var nxt = probe.nextElementSibling;
                            for (var sk = 0; sk < 5 && nxt; sk++) {
                                var ncs = window.getComputedStyle(nxt);
                                var nr = getVisibleClipRect(nxt, nxt.getBoundingClientRect(), ncs);
                                if (nr && nr.top >= hr.bottom - 4) {
                                    return { el: nxt, rect: nr };
                                }
                                nxt = nxt.nextElementSibling;
                            }
                            var par = probe.parentElement;
                            if (!par || par === document.body) break;
                            var pr = par.getBoundingClientRect();
                            var pTxt = (par.innerText || '').replace(/\s+/g, ' ').trim();
                            if (pTxt === htText || Math.abs(pr.bottom - hr.bottom) <= 16) {
                                probe = par;
                            } else {
                                break;
                            }
                        }
                        return null;
                    }

                    var headingCands = document.querySelectorAll('h1, h2, h3, h4, h5, h6, [role="heading"], p, div, span, dt, summary');
                    for (var hIdx = 0; hIdx < headingCands.length; hIdx++) {
                        var hel = headingCands[hIdx];
                        var hcs = window.getComputedStyle(hel);
                        var rawHr = hel.getBoundingClientRect();
                        if (rawHr.height < 12 || rawHr.height > Math.floor(pageH * 0.40)) continue;
                        var hr = getVisibleClipRect(hel, rawHr, hcs);
                        if (!hr) continue;
                        if (!isVisualHeading(hel, hcs, hr)) continue;
                        var ht = Math.max(0, Math.floor(hr.top + sy));
                        var hb = Math.min(rawDocH, Math.ceil(hr.bottom + sy));
                        if (hb > ht && (hb - ht) <= Math.floor(pageH * 0.40)) {
                            boxes.push([ht, hb, 3]);
                            var cardParent = hel.closest('a, li, figure, figcaption');
                            if (!cardParent) {
                                var hText = (hel.innerText || '').replace(/\s+/g, ' ').trim();
                                var nextVis = findNextVisibleBlock(hel, hr, hText);
                                if (nextVis) {
                                    var nr = nextVis.rect;
                                    var gap = nr.top - hr.bottom;
                                    if (gap >= -4 && gap <= 56) {
                                        var nt = Math.max(0, Math.floor(nr.top + sy));
                                        var nb = Math.min(rawDocH, Math.ceil(nr.bottom + sy));
                                        var leadEnd = Math.min(nb, nt + 44);
                                        if (leadEnd > ht && (leadEnd - ht) <= Math.floor(pageH * 0.35)) {
                                            boxes.push([ht, leadEnd, 3]);
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // 4b) Widow & orphan protection for multi-line paragraphs (keep first 2 and last 2 lines together)
                    var maxPairKeepH = Math.floor(pageH * 0.18);
                    var paraEls = document.querySelectorAll('p, li, dd');
                    var paraRange = document.createRange();
                    for (var piPara = 0; piPara < paraEls.length; piPara++) {
                        var pelPara = paraEls[piPara];
                        if (pelPara.querySelector('p, ul, ol, div, table, figure, img, pre, blockquote')) continue;
                        var pcsPara = window.getComputedStyle(pelPara);
                        var prPara = getVisibleClipRect(pelPara, pelPara.getBoundingClientRect(), pcsPara);
                        if (!prPara || prPara.height < 28 || prPara.height > pageH * 3) continue;
                        paraRange.selectNodeContents(pelPara);
                        var pRects = paraRange.getClientRects();
                        var rawParaLines = [];
                        for (var riPara = 0; riPara < pRects.length; riPara++) {
                            var lrPara = pRects[riPara];
                            if (lrPara.height < 8 || lrPara.width < 12) continue;
                            if (lrPara.right <= 0 || lrPara.left >= pageW) continue;
                            var ltPara = Math.max(0, Math.floor(lrPara.top + sy));
                            var lbPara = Math.min(rawDocH, Math.ceil(lrPara.bottom + sy));
                            if (lbPara > ltPara && lbPara - ltPara <= Math.floor(pageH * 0.20)) {
                                rawParaLines.push([ltPara, lbPara]);
                            }
                        }
                        if (rawParaLines.length < 2) continue;
                        rawParaLines.sort(function(a, b) { return a[0] - b[0] || a[1] - b[1]; });
                        var mergedLines = [rawParaLines[0]];
                        for (var mlIdx = 1; mlIdx < rawParaLines.length; mlIdx++) {
                            var prevL = mergedLines[mergedLines.length - 1];
                            var curL = rawParaLines[mlIdx];
                            var prevH = Math.max(1, prevL[1] - prevL[0]);
                            if (curL[0] < prevL[1] && curL[0] <= prevL[0] + Math.floor(prevH * 0.45)) {
                                prevL[0] = Math.min(prevL[0], curL[0]);
                                prevL[1] = Math.max(prevL[1], curL[1]);
                            } else {
                                mergedLines.push(curL);
                            }
                        }
                        if (mergedLines.length >= 2) {
                            var orphanTop = mergedLines[0][0];
                            var orphanBot = mergedLines[1][1];
                            if (orphanBot > orphanTop && (orphanBot - orphanTop) <= maxPairKeepH) {
                                boxes.push([orphanTop, orphanBot, 4]);
                            }
                        }
                        if (mergedLines.length >= 3) {
                            var widowTop = mergedLines[mergedLines.length - 2][0];
                            var widowBot = mergedLines[mergedLines.length - 1][1];
                            if (widowBot > widowTop && (widowBot - widowTop) <= maxPairKeepH) {
                                boxes.push([widowTop, widowBot, 4]);
                            }
                        }
                    }

                    var totalH = Math.max(rawDocH, pageH);

                    // 5) Collect visible background bands/containers so continuing multi-page/page-wide backgrounds bleed cleanly to margins
                    var bgLayers = [];
                    var rootBgEls = [];
                    if (document.documentElement) rootBgEls.push(document.documentElement);
                    if (document.body) rootBgEls.push(document.body);
                    for (var ri = 0; ri < rootBgEls.length; ri++) {
                        var rel = rootBgEls[ri];
                        var rcs = window.getComputedStyle(rel);
                        var rbg = parseRgba(rcs.backgroundColor);
                        var hasRootBgImg = rcs.backgroundImage && rcs.backgroundImage !== 'none' && rcs.backgroundImage.indexOf('url(') === -1;
                        if ((rbg && rbg[3] >= 0.05) || hasRootBgImg) {
                            bgLayers.push([0, totalH, 0, pageW, 1]);
                        }
                    }
                    var bgCands = document.querySelectorAll('main, article, section, footer, header, nav, aside, blockquote, pre, div');
                    for (var bi = 0; bi < bgCands.length && bgLayers.length < 180; bi++) {
                        var bel = bgCands[bi];
                        var bcs = window.getComputedStyle(bel);
                        if (bcs.display === 'none' || bcs.visibility === 'hidden') continue;
                        var br = getVisibleClipRect(bel, bel.getBoundingClientRect(), bcs);
                        if (!br || br.width < pageW * 0.25 || br.height < 40) continue;
                        var bbg = parseRgba(bcs.backgroundColor);
                        var hasBgImg = bcs.backgroundImage && bcs.backgroundImage !== 'none' && bcs.backgroundImage.indexOf('url(') === -1;
                        if ((!bbg || bbg[3] < 0.05) && !hasBgImg) continue;
                        var bl = Math.max(0, Math.floor(br.left));
                        var bri = Math.min(pageW, Math.ceil(br.right));
                        var btTop = Math.max(0, Math.floor(br.top + sy));
                        var btBot = Math.min(rawDocH, Math.ceil(br.bottom + sy));
                        if (bri > bl && btBot > btTop) {
                            var isDocRoot = (btBot - btTop) >= Math.floor(rawDocH * 0.85) && bl <= 4 && bri >= pageW - 4;
                            bgLayers.push([btTop, btBot, bl, bri, isDocRoot ? 1 : 0]);
                        }
                    }

                    var mediaRects = [];
                    var photoEls = document.querySelectorAll('img, picture, video, canvas');
                    for (var pi = 0; pi < photoEls.length && mediaRects.length < 200; pi++) {
                        var pel = photoEls[pi];
                        var pcs = window.getComputedStyle(pel);
                        var pr = getVisibleClipRect(pel, pel.getBoundingClientRect(), pcs);
                        if (!pr || pr.width < 12 || pr.height < 12) continue;
                        var pt = Math.max(0, Math.floor(pr.top + sy));
                        var pb = Math.min(rawDocH, Math.ceil(pr.bottom + sy));
                        var pl = Math.max(0, Math.floor(pr.left));
                        var pRight = Math.min(pageW, Math.ceil(pr.right));
                        if (pb > pt && pRight > pl) {
                            mediaRects.push([pt, pb, pl, pRight]);
                        }
                    }

                    if (document.body) {
                        var spacer = document.createElement('div');
                        spacer.id = '__xtch_bottom_spacer';
                        spacer.style.cssText = 'height:' + Math.ceil(pageH * 1.25) + 'px;width:1px;pointer-events:none;';
                        document.body.appendChild(spacer);
                    }

                    var rawAuthor = '';
                    try {
                        var authSelectors = [
                            'meta[name="author"]',
                            'meta[property="article:author"]',
                            'meta[name="parsely-author"]',
                            'meta[name="byl"]',
                            'meta[name="twitter:creator"]'
                        ];
                        for (var asIdx = 0; asIdx < authSelectors.length && !rawAuthor; asIdx++) {
                            var am = document.querySelector(authSelectors[asIdx]);
                            if (am && am.content && am.content.trim()) {
                                rawAuthor = am.content.trim();
                            }
                        }
                        if (!rawAuthor) {
                            var authEl = document.querySelector('[rel="author"], .author-name, [itemprop="author"] [itemprop="name"], [itemprop="author"]');
                            if (authEl && authEl.textContent && authEl.textContent.trim().length <= 80) {
                                rawAuthor = authEl.textContent.trim();
                            }
                        }
                        if (!rawAuthor) {
                            var ldAuthScripts = document.querySelectorAll('script[type="application/ld+json"]');
                            for (var lai = 0; lai < ldAuthScripts.length && !rawAuthor; lai++) {
                                var ldAuthText = ldAuthScripts[lai].textContent || '';
                                var mAuth = ldAuthText.match(/"author"\s*:\s*(?:\[\s*)?\{\s*[^}]*"name"\s*:\s*"([^"]+)"/);
                                if (mAuth && mAuth[1]) {
                                    rawAuthor = mAuth[1].trim();
                                }
                            }
                        }
                        rawAuthor = rawAuthor.replace(/^(?:by|von)\s+/i, '').trim();
                        if (/^https?:\/\//i.test(rawAuthor) || rawAuthor.length > 80) rawAuthor = '';
                    } catch (eAuth) {}

                    var rawText = (document.body && document.body.innerText) ? document.body.innerText.replace(/\s+/g, ' ').trim() : '';
                    return JSON.stringify({
                        title: document.title || '',
                        author: rawAuthor || '',
                        excerpt: rawText.slice(0, 300),
                        leadImage: leadImg || '',
                        leadImageDataUrl: (window.__xtchHeroStillDataUrl && window.__xtchHeroStillDataUrl.length <= 350000) ? window.__xtchHeroStillDataUrl : '',
                        publishedDate: rawPubDate || '',
                        pageCssW: pageW,
                        pageCssH: pageH,
                        dpr: dpr,
                        vvScale: vvScale,
                        viewportCssW: rawViewportW || pageW,
                        viewportCssH: rawViewportH || pageH,
                        firstContentTop: firstContentTop < 999999 ? firstContentTop : 0,
                        totalHeight: totalH,
                        boxes: boxes,
                        bgLayers: bgLayers,
                        mediaRects: mediaRects
                    });
                } catch (err) {
                    return JSON.stringify({ title: '', excerpt: '', leadImage: '', publishedDate: '', boxes: [], bgLayers: [], mediaRects: [] });
                }
            })();
        """.trimIndent()
    }

    internal data class PageLayoutPlan(
        val effectiveTotalH: Int,
        val initialStartY: Int,
        val contentBottom: Int,
        val validBoxes: List<LayoutBox>,
        val atomicKeepBlocks: List<LayoutBox>,
        val hardMediaBlocks: List<LayoutBox>,
        val softKeepBlocks: List<LayoutBox>,
        val headingKeepBlocks: List<LayoutBox>,
        val widowOrphanBlocks: List<LayoutBox>,
        val mergedTextBoxes: List<LayoutBox>,
        val atomicBoxes: List<LayoutBox>
    )

    internal data class CutCandidate(
        val y: Int,
        val gapSize: Int,
        val minorOverlap: Boolean,
        val isForced: Boolean,
        val cutPenalty: Double
    )

    internal fun preparePageLayoutPlan(
        totalHeight: Int,
        pageHeight: Int,
        firstContentTop: Int,
        rawBoxes: List<LayoutBox>
    ): PageLayoutPlan {
        val maxAtomicH = (pageHeight - 8).coerceAtLeast(40)
        val validBoxes = rawBoxes
            .filter { it.bottom > it.top && it.top < totalHeight }
            .sortedWith(compareBy<LayoutBox> { it.top }.thenBy { it.bottom })

        val contentBottom = validBoxes.maxOfOrNull { it.bottom } ?: 0
        val effectiveTotalH = if (contentBottom > 0) {
            minOf(totalHeight, contentBottom + 20).coerceAtLeast(minOf(pageHeight, totalHeight))
        } else {
            totalHeight
        }

        val trimLimit = (pageHeight * 0.85f).toInt()
        val initialStartY = if (firstContentTop in 17 until trimLimit && firstContentTop < effectiveTotalH - 24) {
            (firstContentTop - 2).coerceAtLeast(0)
        } else {
            0
        }

        val atomicKeepBlocks = validBoxes.filter { it.isKeepBlock && (it.bottom - it.top) <= maxAtomicH }
        val hardMediaBlocks = atomicKeepBlocks.filter { it.kind == BoxKind.HARD_MEDIA }
        val softKeepBlocks = atomicKeepBlocks.filter { it.kind == BoxKind.SOFT_CONTAINER }
        val headingKeepBlocks = atomicKeepBlocks.filter { it.kind == BoxKind.HEADING_KEEP }
        val widowOrphanBlocks = atomicKeepBlocks.filter { it.kind == BoxKind.WIDOW_ORPHAN }
        val mergedTextBoxes = mergeSameLineTextBoxes(
            validBoxes.filter { !it.isKeepBlock && (it.bottom - it.top) <= maxAtomicH }
        )
        val atomicBoxes = (atomicKeepBlocks + mergedTextBoxes)
            .sortedWith(compareBy<LayoutBox> { it.top }.thenBy { it.bottom })

        return PageLayoutPlan(
            effectiveTotalH = effectiveTotalH,
            initialStartY = initialStartY,
            contentBottom = contentBottom,
            validBoxes = validBoxes,
            atomicKeepBlocks = atomicKeepBlocks,
            hardMediaBlocks = hardMediaBlocks,
            softKeepBlocks = softKeepBlocks,
            headingKeepBlocks = headingKeepBlocks,
            widowOrphanBlocks = widowOrphanBlocks,
            mergedTextBoxes = mergedTextBoxes,
            atomicBoxes = atomicBoxes
        )
    }

    internal fun buildCandidateCuts(
        plan: PageLayoutPlan,
        startY: Int,
        pageHeight: Int
    ): List<CutCandidate> {
        val bottomSafetyMargin = 6
        val cutPadding = 4
        val maxPageSpan = (pageHeight - bottomSafetyMargin).coerceAtLeast(24)
        val endY = plan.effectiveTotalH
        if (endY <= startY) {
            return listOf(CutCandidate(startY, 0, minorOverlap = false, isForced = false, cutPenalty = 0.0))
        }

        val nonContainerAtoms = (plan.mergedTextBoxes + plan.hardMediaBlocks)
            .sortedWith(compareBy<LayoutBox> { it.top }.thenBy { it.bottom })

        fun slicesHardMedia(y: Int): Boolean =
            plan.hardMediaBlocks.any { it.top <= y - 1 && it.bottom >= y + 1 }

        fun slicesTextDeeply(y: Int, allowMinorOverlap: Boolean): Boolean =
            plan.mergedTextBoxes.any {
                it.top <= y - 1 && it.bottom >= y + 1 &&
                    (!allowMinorOverlap || minOf(y - it.top, it.bottom - y) > 3)
            }

        val rawMap = HashMap<Int, CutCandidate>()
        fun offerCandidate(y: Int, gapSize: Int, minorOverlap: Boolean) {
            if (y <= startY || y >= endY) return
            if (slicesHardMedia(y) || slicesTextDeeply(y, minorOverlap)) return
            val existing = rawMap[y]
            if (existing == null ||
                (existing.minorOverlap && !minorOverlap) ||
                (existing.minorOverlap == minorOverlap && gapSize > existing.gapSize)
            ) {
                rawMap[y] = CutCandidate(
                    y = y,
                    gapSize = gapSize.coerceAtLeast(0),
                    minorOverlap = minorOverlap,
                    isForced = false,
                    cutPenalty = 0.0
                )
            }
        }

        var prevStrictMax = startY
        for (b in nonContainerAtoms) {
            if (b.top > startY && b.top < endY) {
                val insideHardMedia = plan.hardMediaBlocks.any { it.top < b.top && it.bottom > b.top }
                val insideText = plan.mergedTextBoxes.any { it !== b && it.top < b.top - 6 && it.bottom > b.top + 6 }
                if (!insideHardMedia && !insideText) {
                    var prevStrict = prevStrictMax
                    for (prev in nonContainerAtoms) {
                        if (prev.top >= b.top) break
                        if (prev.bottom <= b.top && prev.bottom > prevStrict) {
                            prevStrict = prev.bottom
                        }
                    }
                    var prevOverlap: Int? = null
                    for (tb in plan.mergedTextBoxes) {
                        if (tb.top >= b.top) break
                        if (tb.bottom > b.top && tb.bottom <= b.top + 6) {
                            if (prevOverlap == null || tb.bottom > prevOverlap) {
                                prevOverlap = tb.bottom
                            }
                        }
                    }
                    if (prevOverlap != null) {
                        val cutY = ((prevOverlap + b.top) / 2).coerceIn(startY, b.top)
                        offerCandidate(cutY, gapSize = 0, minorOverlap = true)
                    } else if (prevStrict < b.top) {
                        val gapSize = b.top - prevStrict
                        val gapMid = (prevStrict + b.top) / 2
                        val cutY = maxOf(
                            prevStrict,
                            b.top - minOf(cutPadding, (b.top - gapMid).coerceAtLeast(1))
                        )
                        offerCandidate(cutY, gapSize = gapSize, minorOverlap = false)
                    } else {
                        offerCandidate(b.top, gapSize = 0, minorOverlap = false)
                    }
                }
            }
            if (b.bottom <= startY && b.bottom > prevStrictMax) {
                prevStrictMax = b.bottom
            }
        }

        for (hm in plan.hardMediaBlocks) {
            if (hm.bottom in (startY + 1) until endY) {
                val nextAtom = nonContainerAtoms.firstOrNull { it.top >= hm.bottom }
                if (nextAtom != null && nextAtom.top > hm.bottom) {
                    val gapSize = nextAtom.top - hm.bottom
                    val cutY = minOf(hm.bottom + cutPadding, (hm.bottom + nextAtom.top) / 2)
                    offerCandidate(cutY, gapSize = gapSize, minorOverlap = false)
                } else if (nextAtom == null) {
                    val cutY = minOf(endY, hm.bottom + cutPadding)
                    offerCandidate(cutY, gapSize = (endY - hm.bottom).coerceAtLeast(0), minorOverlap = false)
                } else {
                    offerCandidate(hm.bottom, gapSize = 0, minorOverlap = false)
                }
            }
        }

        for (sc in plan.softKeepBlocks) {
            if (sc.top in (startY + 1) until endY) {
                val prevStrict = nonContainerAtoms
                    .filter { it.bottom <= sc.top }
                    .maxOfOrNull { it.bottom }
                    ?.coerceAtLeast(startY) ?: startY
                if (prevStrict < sc.top) {
                    val gapSize = sc.top - prevStrict
                    val gapMid = (prevStrict + sc.top) / 2
                    val cutY = maxOf(
                        prevStrict,
                        sc.top - minOf(cutPadding, (sc.top - gapMid).coerceAtLeast(1))
                    )
                    offerCandidate(cutY, gapSize = gapSize, minorOverlap = false)
                } else {
                    offerCandidate(sc.top, gapSize = 0, minorOverlap = false)
                }
            }
            if (sc.bottom in (startY + 1) until endY) {
                val nextAtom = nonContainerAtoms.firstOrNull { it.top >= sc.bottom }
                if (nextAtom != null && nextAtom.top > sc.bottom) {
                    val gapSize = nextAtom.top - sc.bottom
                    val cutY = minOf(sc.bottom + cutPadding, (sc.bottom + nextAtom.top) / 2)
                    offerCandidate(cutY, gapSize = gapSize, minorOverlap = false)
                } else {
                    offerCandidate(sc.bottom, gapSize = 0, minorOverlap = false)
                }
            }
        }

        val sorted = rawMap.values.sortedBy { it.y }.toMutableList()
        sorted.add(0, CutCandidate(startY, 0, minorOverlap = false, isForced = false, cutPenalty = 0.0))
        sorted.add(CutCandidate(endY, 0, minorOverlap = false, isForced = false, cutPenalty = 0.0))

        // Bridge any gap > maxPageSpan with forced splits so DP always has a valid path
        val bridged = ArrayList<CutCandidate>(sorted.size + 8)
        for (i in 0 until sorted.size - 1) {
            val cur = sorted[i]
            val nxt = sorted[i + 1]
            bridged.add(cur)
            var fy = cur.y + maxPageSpan
            while (fy < nxt.y) {
                bridged.add(CutCandidate(fy, 0, minorOverlap = false, isForced = true, cutPenalty = 0.0))
                fy += maxPageSpan
            }
        }
        bridged.add(sorted.last())

        val softLowThresh = pageHeight * 0.25f
        val softMedThresh = pageHeight * 0.42f
        return bridged.mapIndexed { idx, c ->
            if (idx == 0 || idx == bridged.lastIndex) {
                c
            } else {
                val y = c.y
                var penalty = 0.0
                val straddlesHard = slicesHardMedia(y)
                val straddlesText = slicesTextDeeply(y, c.minorOverlap)
                val straddlesHeading = plan.headingKeepBlocks.any { it.top <= y - 1 && it.bottom >= y + 1 }
                val straddlesWidowOrphan = plan.widowOrphanBlocks.any { it.top <= y - 1 && it.bottom >= y + 1 }
                var maxSoftPenalty = 0.0
                for (sc in plan.softKeepBlocks) {
                    if (sc.top <= y - 1 && sc.bottom >= y + 1) {
                        val sh = (sc.bottom - sc.top).toFloat()
                        val sp = when {
                            sh <= softLowThresh -> 75.0
                            sh <= softMedThresh -> 45.0
                            else -> 10.0
                        }
                        if (sp > maxSoftPenalty) maxSoftPenalty = sp
                    }
                }
                if (straddlesHard) penalty += 10_000.0
                if (straddlesText) penalty += 12_000.0
                if (straddlesHeading) penalty += 180.0
                if (straddlesWidowOrphan) penalty += 48.0
                penalty += maxSoftPenalty
                if (c.minorOverlap) penalty += 18.0
                if (!straddlesHard && !straddlesText && !straddlesHeading && !straddlesWidowOrphan &&
                    maxSoftPenalty == 0.0 && !c.minorOverlap && !c.isForced
                ) {
                    if (c.gapSize >= 20) penalty -= 1.5
                    else if (c.gapSize >= 10) penalty -= 0.8
                }
                c.copy(cutPenalty = penalty)
            }
        }
    }

    internal fun computeOptimalPageCuts(
        plan: PageLayoutPlan,
        pageHeight: Int,
        startY: Int = plan.initialStartY,
        maxPages: Int = MAX_PAGES
    ): List<Pair<Int, Int>> {
        if (pageHeight <= 0 || plan.effectiveTotalH <= 0) {
            return listOf(0 to pageHeight.coerceAtLeast(100))
        }
        val endY = plan.effectiveTotalH
        if (startY >= endY) {
            return listOf(startY to minOf(endY + pageHeight, startY + pageHeight))
        }
        if (endY - startY <= pageHeight || (plan.contentBottom > 0 && plan.contentBottom - startY <= pageHeight)) {
            return listOf(startY to minOf(endY, startY + pageHeight))
        }

        val bottomSafetyMargin = 6
        val maxPageSpan = (pageHeight - bottomSafetyMargin).coerceAtLeast(24)
        val pageBaseCost = 100.0
        val effectiveContentEnd = if (plan.contentBottom > startY) minOf(endY, plan.contentBottom) else endY

        val cands = buildCandidateCuts(plan, startY, pageHeight)
        val n = cands.size
        if (n <= 1) {
            return listOf(startY to minOf(endY, startY + pageHeight))
        }

        val dp = DoubleArray(n) { Double.POSITIVE_INFINITY }
        val prev = IntArray(n) { -1 }
        dp[0] = 0.0

        var bestTerminalIdx = -1
        var bestTerminalCost = Double.POSITIVE_INFINITY

        for (i in 0 until n - 1) {
            val baseCost = dp[i]
            if (baseCost.isInfinite()) continue
            val y = cands[i].y

            if (i > 0) {
                val remAfterY = endY - y
                val canStopHere = y >= effectiveContentEnd ||
                    (remAfterY < 24 && !plan.validBoxes.any { it.bottom > y + 2 && it.top < endY })
                if (canStopHere && baseCost < bestTerminalCost) {
                    bestTerminalCost = baseCost
                    bestTerminalIdx = i
                }
            }

            // Direct finish to the last page
            val rem = endY - y
            if (rem <= pageHeight) {
                val hasVisibleTail = plan.validBoxes.any { it.bottom > y + 2 && it.top < endY }
                val allowTail = (i == 0) || rem >= 24 || (hasVisibleTail && rem >= 6)
                if (allowTail) {
                    val span = minOf(endY, y + pageHeight) - y
                    val fill = (span.toDouble() / maxPageSpan.toDouble()).coerceIn(0.0, 1.0)
                    val lastPagePenalty = if (fill < 0.25) {
                        val t = (0.25 - fill) / 0.25
                        12.0 * t * t
                    } else {
                        0.0
                    }
                    val finishCost = baseCost + maxOf(1.0, pageBaseCost + lastPagePenalty)
                    if (finishCost < dp[n - 1]) {
                        dp[n - 1] = finishCost
                        prev[n - 1] = i
                    }
                }
            }

            // Regular transitions to interior candidates within one page
            var lastJ = i
            while (lastJ + 1 < n - 1 && cands[lastJ + 1].y - y <= maxPageSpan) {
                lastJ++
            }
            if (lastJ > i) {
                val firstJ = i + 1
                val count = lastJ - firstJ + 1
                val minPreferredSpan = (maxPageSpan * 0.35).toInt()
                val startScanJ = if (count > 60) {
                    val filteredStart = (firstJ..lastJ).firstOrNull { cands[it].y - y >= minPreferredSpan } ?: firstJ
                    maxOf(filteredStart, lastJ - 59)
                } else {
                    firstJ
                }
                for (j in startScanJ..lastJ) {
                    val span = cands[j].y - y
                    if (span < 4 && j < lastJ) continue
                    val fill = (span.toDouble() / maxPageSpan.toDouble()).coerceIn(0.0, 1.0)
                    val deficit = (0.94 - fill).coerceAtLeast(0.0)
                    val underfillCost = 260.0 * deficit * deficit + 2400.0 * deficit * deficit * deficit
                    val edgeCost = maxOf(1.0, pageBaseCost + underfillCost + cands[j].cutPenalty)
                    val newCost = baseCost + edgeCost
                    if (newCost < dp[j]) {
                        dp[j] = newCost
                        prev[j] = i
                    }
                }
            }
        }

        val endNode = if (bestTerminalIdx != -1 && bestTerminalCost <= dp[n - 1]) {
            bestTerminalIdx
        } else {
            n - 1
        }

        if (dp[endNode].isInfinite()) {
            // Defensive fallback if no DP path reached endNode
            val fallbackPages = mutableListOf<Pair<Int, Int>>()
            var fy = startY
            while (fy < endY && fallbackPages.size < maxPages) {
                if (endY - fy <= pageHeight) {
                    fallbackPages.add(fy to minOf(endY, fy + pageHeight))
                    break
                }
                val nextY = computeNextPageCut(
                    y = fy,
                    pageHeight = pageHeight,
                    atomicKeepBlocks = plan.atomicKeepBlocks,
                    mergedTextBoxes = plan.mergedTextBoxes,
                    atomicBoxes = plan.atomicBoxes
                )
                fallbackPages.add(fy to nextY)
                fy = nextY
            }
            return fallbackPages.ifEmpty { listOf(startY to minOf(endY, startY + pageHeight)) }
        }

        val indices = ArrayList<Int>()
        var cur = endNode
        while (cur != -1) {
            indices.add(cur)
            cur = prev[cur]
        }
        indices.reverse()

        val pages = ArrayList<Pair<Int, Int>>(indices.size)
        for (idx in 0 until indices.size - 1) {
            if (pages.size >= maxPages) break
            val a = cands[indices[idx]].y
            val b = cands[indices[idx + 1]].y
            if (idx == indices.size - 2) {
                pages.add(a to minOf(endY, a + pageHeight, maxOf(b, a + 1)))
            } else {
                pages.add(a to b)
            }
        }
        return pages.ifEmpty { listOf(startY to minOf(endY, startY + pageHeight)) }
    }

    internal fun computeNextPageCut(
        y: Int,
        pageHeight: Int,
        atomicKeepBlocks: List<LayoutBox>,
        mergedTextBoxes: List<LayoutBox>,
        atomicBoxes: List<LayoutBox>
    ): Int {
        val bottomSafetyMargin = 6
        val cutPadding = 4
        val minKeepAdvance = (pageHeight * 0.05f).toInt().coerceAtLeast(20)
        val minSoftKeepAdvance = (pageHeight * 0.55f).toInt().coerceAtLeast(minKeepAdvance)

        val idealEnd = y + pageHeight - bottomSafetyMargin
        var safeCut = idealEnd

        fun dodgeKeepBlocks(): Boolean {
            var movedAny = false
            for (pass in 0 until 16) {
                var moved = false
                for (box in atomicKeepBlocks) {
                    if (box.top <= safeCut - 1 && box.bottom >= safeCut + 1) {
                        val prevTouchBottom = atomicBoxes
                            .filter { it.bottom <= box.top }
                            .maxOfOrNull { it.bottom }
                            ?.coerceAtLeast(y) ?: y
                        val gapMid = (prevTouchBottom + box.top) / 2
                        val candidate = maxOf(
                            prevTouchBottom,
                            box.top - minOf(cutPadding, (box.top - gapMid).coerceAtLeast(1))
                        ).coerceAtMost(box.top)
                        val meetsAdvance = if (box.isSoftKeepBlock) {
                            candidate >= y + minSoftKeepAdvance
                        } else {
                            candidate >= y + minKeepAdvance || (candidate > y + 4 && box.bottom - box.top <= pageHeight - bottomSafetyMargin - 4)
                        }
                        if (meetsAdvance && candidate < safeCut) {
                            safeCut = candidate
                            moved = true
                            movedAny = true
                        }
                    }
                }
                if (!moved) break
            }
            return movedAny
        }

        dodgeKeepBlocks()
        for (pass in 0 until 16) {
            var stopNow = false
            val earliest = mergedTextBoxes
                .filter { it.top <= safeCut - 1 && it.bottom >= safeCut }
                .minByOrNull { it.top } ?: break

            val prevStrict = atomicBoxes
                .filter { it.bottom <= earliest.top && it.top < earliest.top }
                .maxOfOrNull { it.bottom } ?: y
            val prevOverlap = mergedTextBoxes
                .filter { it.top < earliest.top && it.bottom > earliest.top && it.bottom <= earliest.top + 6 }
                .maxOfOrNull { it.bottom }
            val candidate = when {
                prevOverlap != null -> ((prevOverlap + earliest.top) / 2).coerceIn(y, earliest.top)
                prevStrict < earliest.top -> {
                    val gapMid = (prevStrict + earliest.top) / 2
                    maxOf(prevStrict, earliest.top - minOf(cutPadding, (earliest.top - gapMid).coerceAtLeast(1)))
                }
                else -> earliest.top
            }
            val fitsTextSafety = candidate >= y + minKeepAdvance ||
                (candidate > y + 4 && (earliest.bottom - earliest.top) <= pageHeight - bottomSafetyMargin - 4)
            if (fitsTextSafety && candidate < safeCut) {
                safeCut = candidate
                val dodgedFurther = dodgeKeepBlocks()
                if (prevOverlap != null && !dodgedFurther) {
                    val deeplyStraddled = mergedTextBoxes.any {
                        it !== earliest && it.top <= safeCut - 4 && it.bottom >= safeCut + 4
                    }
                    if (!deeplyStraddled) {
                        stopNow = true
                    }
                }
            } else {
                break
            }
            if (stopNow) break
        }

        val nextY = if (safeCut > y) safeCut else (y + pageHeight)
        return if (nextY <= y) (y + pageHeight) else nextY
    }

    /**
     * Computes universal, non-cutting page break intervals `(startCssY, endCssY)` from DOM bounding boxes.
     * Ensures styled cards/boxes, images, tables, figures, headings, and text lines fit cleanly on a page
     * instead of falling back to an arbitrary slice through an element.
     */
    internal fun computeSmartPageCuts(
        totalHeight: Int,
        pageHeight: Int,
        firstContentTop: Int,
        rawBoxes: List<LayoutBox>,
        maxPages: Int = MAX_PAGES
    ): List<Pair<Int, Int>> {
        if (pageHeight <= 0 || totalHeight <= 0) return listOf(0 to pageHeight.coerceAtLeast(100))

        val plan = preparePageLayoutPlan(
            totalHeight = totalHeight,
            pageHeight = pageHeight,
            firstContentTop = firstContentTop,
            rawBoxes = rawBoxes
        )
        return computeOptimalPageCuts(
            plan = plan,
            pageHeight = pageHeight,
            startY = plan.initialStartY,
            maxPages = maxPages
        )
    }

    /**
     * Verifies a planned bottom cut row against the actual rendered pixels in a narrow strip
     * around [plannedRelY]. If the boundary between `y - 1` and `y` cuts through active glyph
     * strokes, shifts slightly downward (within [maxSearchDown] to keep trailing descenders)
     * or upward (within [maxSearchUp]) to the center of the nearest clean inter-line gap.
     */
    internal fun findCleanCutRowInStrip(
        stripPixels: IntArray,
        width: Int,
        stripHeight: Int,
        plannedRelY: Int,
        maxSearchUp: Int,
        maxSearchDown: Int
    ): Int {
        if (width < 4 || stripHeight < 4 || stripPixels.size < width * stripHeight) {
            return plannedRelY.coerceIn(1, (stripHeight - 1).coerceAtLeast(1))
        }
        val targetY = plannedRelY.coerceIn(1, stripHeight - 1)
        val luma = IntArray(width * stripHeight)
        for (r in 0 until stripHeight) {
            val rowOff = r * width
            for (x in 0 until width) {
                val c = stripPixels[rowOff + x]
                val cr = (c shr 16) and 0xFF
                val cg = (c shr 8) and 0xFF
                val cb = c and 0xFF
                luma[rowOff + x] = (77 * cr + 150 * cg + 29 * cb) shr 8
            }
        }

        val isStatic = BooleanArray(width)
        for (x in 0 until width) {
            var minL = 255
            var maxL = 0
            for (r in 0 until stripHeight) {
                val v = luma[r * width + x]
                if (v < minL) minL = v
                if (v > maxL) maxL = v
            }
            isStatic[x] = (maxL - minL) <= 18
        }

        val lineInk = IntArray(stripHeight)
        for (r in 0 until stripHeight) {
            val rowOff = r * width
            var ink = 0
            var x = 1
            while (x < width) {
                if (!isStatic[x - 1] && !isStatic[x]) {
                    if (kotlin.math.abs(luma[rowOff + x] - luma[rowOff + x - 1]) >= 28) {
                        ink++
                    }
                    x++
                } else if (isStatic[x - 1] && !isStatic[x]) {
                    var runEnd = x
                    while (runEnd + 1 < width && !isStatic[runEnd + 1]) {
                        runEnd++
                    }
                    for (rx in (x + 1)..runEnd) {
                        if (kotlin.math.abs(luma[rowOff + rx] - luma[rowOff + rx - 1]) >= 28) {
                            ink++
                        }
                    }
                    if (runEnd + 1 < width && isStatic[runEnd + 1]) {
                        val bgLeft = luma[rowOff + x - 1]
                        val bgRight = luma[rowOff + runEnd + 1]
                        if (kotlin.math.abs(bgLeft - bgRight) <= 18 &&
                            kotlin.math.abs(luma[rowOff + x] - bgLeft) >= 28
                        ) {
                            ink++
                        }
                    }
                    x = runEnd + 1
                } else {
                    x++
                }
            }
            lineInk[r] = ink
        }

        fun boundaryScore(y: Int): Int = lineInk[y - 1] + lineInk[y]
        val plannedScore = boundaryScore(targetY)
        if (plannedScore == 0) return targetY

        val minY = maxOf(1, targetY - maxSearchUp.coerceAtLeast(0))
        val maxY = minOf(stripHeight - 1, targetY + maxSearchDown.coerceAtLeast(0))

        // 1) Small downward search to preserve trailing descenders / underlines without kicking the whole line
        for (y in (targetY + 1)..maxY) {
            if (boundaryScore(y) == 0) {
                var bandEnd = y
                while (bandEnd + 1 <= maxY && boundaryScore(bandEnd + 1) == 0) {
                    bandEnd++
                }
                return (y + bandEnd) / 2
            }
        }

        // 2) Upward search to the center of the nearest clean inter-line gap
        for (y in (targetY - 1) downTo minY) {
            if (boundaryScore(y) == 0) {
                var bandStart = y
                while (bandStart - 1 >= minY && boundaryScore(bandStart - 1) == 0) {
                    bandStart--
                }
                return (bandStart + y) / 2
            }
        }

        // 3) Fallback low-ink search (e.g. inside a card that started mid-strip with 2 vertical border edges)
        var bestScore = Int.MAX_VALUE
        for (y in minY..maxY) {
            val s = boundaryScore(y)
            if (s < bestScore) bestScore = s
        }
        if (bestScore < plannedScore && bestScore <= 4 && bestScore * 3 <= plannedScore) {
            val maxDist = maxOf(targetY - minY, maxY - targetY)
            for (d in 1..maxDist) {
                val upY = targetY - d
                if (upY >= minY && boundaryScore(upY) <= bestScore) {
                    var bandStart = upY
                    while (bandStart - 1 >= minY && boundaryScore(bandStart - 1) <= bestScore) {
                        bandStart--
                    }
                    return (bandStart + upY) / 2
                }
                val downY = targetY + d
                if (downY <= maxY && boundaryScore(downY) <= bestScore) {
                    var bandEnd = downY
                    while (bandEnd + 1 <= maxY && boundaryScore(bandEnd + 1) <= bestScore) {
                        bandEnd++
                    }
                    return (downY + bandEnd) / 2
                }
            }
        }

        return targetY
    }

    private fun refineCutRowOnBitmap(
        bitmap: Bitmap,
        srcTopPx: Int,
        plannedBotPx: Int,
        cssToViewScale: Float
    ): Int {
        val maxSearchUp = minOf((44f * cssToViewScale).roundToInt(), ((plannedBotPx - srcTopPx) * 0.35f).toInt())
            .coerceAtLeast(0)
        val maxSearchDown = minOf((6f * cssToViewScale).roundToInt(), bitmap.height - plannedBotPx)
            .coerceAtLeast(0)
        if (maxSearchUp == 0 && maxSearchDown == 0) return plannedBotPx
        val stripTop = (plannedBotPx - maxSearchUp - 2).coerceAtLeast(srcTopPx)
        val stripBottom = (plannedBotPx + maxSearchDown + 2).coerceAtMost(bitmap.height)
        val stripH = stripBottom - stripTop
        if (stripH < 4) return plannedBotPx
        val stripPixels = IntArray(bitmap.width * stripH)
        bitmap.getPixels(stripPixels, 0, bitmap.width, 0, stripTop, bitmap.width, stripH)
        val refinedRelY = findCleanCutRowInStrip(
            stripPixels = stripPixels,
            width = bitmap.width,
            stripHeight = stripH,
            plannedRelY = plannedBotPx - stripTop,
            maxSearchUp = maxSearchUp,
            maxSearchDown = maxSearchDown
        )
        val minBot = (srcTopPx + 16).coerceAtMost(bitmap.height)
        return (stripTop + refinedRelY).coerceIn(minBot, bitmap.height)
    }

    /**
     * Merges inline text client-rects belonging to the same visual line (e.g. `<a>`, `<strong>`,
     * `<sup>`, `<sub>`, or mixed font sizes) so pagination never splits through inline elements
     * on the same line.
     */
    internal fun mergeSameLineTextBoxes(sortedTextBoxes: List<LayoutBox>): List<LayoutBox> {
        if (sortedTextBoxes.size <= 1) return sortedTextBoxes
        val merged = mutableListOf<LayoutBox>()
        var current = sortedTextBoxes.first()
        for (i in 1 until sortedTextBoxes.size) {
            val next = sortedTextBoxes[i]
            val curHeight = (current.bottom - current.top).coerceAtLeast(1)
            val nextHeight = (next.bottom - next.top).coerceAtLeast(1)
            val overlap = minOf(current.bottom, next.bottom) - maxOf(current.top, next.top)
            val minH = minOf(curHeight, nextHeight)
            val isSameVisualLine = next.top < current.bottom &&
                (next.top <= current.top + (curHeight * 0.45f).toInt() || overlap > (minH * 0.50f).toInt())
            if (isSameVisualLine) {
                current = LayoutBox(
                    top = minOf(current.top, next.top),
                    bottom = maxOf(current.bottom, next.bottom),
                    isKeepBlock = false
                )
            } else {
                merged.add(current)
                current = next
            }
        }
        merged.add(current)
        return merged
    }

    /**
     * Returns DOM background bands (in outermost-to-innermost paint order) whose background
     * continues across [cutY] (or spans the page root/multi-page container cleanly).
     */
    internal fun matchingBgBandsForEdge(
        cutY: Int,
        isTopEdge: Boolean,
        pageHeight: Int,
        bgLayers: List<BgLayer>
    ): List<BgLayer> {
        if (bgLayers.isEmpty()) return emptyList()
        val multiPageMinH = (pageHeight * 1.15f).toInt().coerceAtLeast(100)
        val matched = bgLayers.filter { layer ->
            if (layer.right <= layer.left || layer.bottom <= layer.top) return@filter false
            if (layer.isRoot) {
                layer.top <= cutY + 4 && layer.bottom >= cutY - 2
            } else if (isTopEdge) {
                (layer.top < cutY - 1 && layer.bottom > cutY + 1) ||
                    ((layer.bottom - layer.top) >= multiPageMinH && layer.top <= cutY + 4 && layer.bottom > cutY + 40)
            } else {
                layer.top < cutY - 1 && layer.bottom > cutY + 1
            }
        }
        if (matched.isEmpty()) return emptyList()
        // Collapse consecutive layers with identical horizontal span so only outermost->innermost distinct bands remain
        val result = mutableListOf<BgLayer>()
        for (layer in matched) {
            val prev = result.lastOrNull()
            if (prev != null && prev.left == layer.left && prev.right == layer.right) {
                result[result.lastIndex] = layer
            } else {
                result.add(layer)
            }
        }
        return result
    }

    private fun paintContinuingMarginBackgrounds(
        pageCanvas: Canvas,
        viewBitmap: Bitmap,
        bands: List<BgLayer>,
        srcRowY: Int,
        marginTopPx: Int,
        marginBottomPx: Int,
        actualCssW: Int,
        viewW: Int,
        targetW: Int
    ) {
        if (bands.isEmpty() || marginBottomPx <= marginTopPx || actualCssW <= 0) return
        val yRow = srcRowY.coerceIn(0, viewBitmap.height - 1)
        val fillPaint = Paint().apply { style = Paint.Style.FILL }

        for (idx in bands.indices) {
            val layer = bands[idx]
            val lPx = ((layer.left.toFloat() / actualCssW) * targetW).roundToInt().coerceIn(0, targetW)
            val rPx = ((layer.right.toFloat() / actualCssW) * targetW).roundToInt().coerceIn(0, targetW)
            if (rPx - lPx < 8) continue

            val lView = ((layer.left.toFloat() / actualCssW) * viewW).roundToInt().coerceIn(0, viewW)
            val rView = ((layer.right.toFloat() / actualCssW) * viewW).roundToInt().coerceIn(0, viewW)

            // If narrower child bands follow later in paint order, prefer sampling uncovered outer gutters
            val narrowChildren = bands.subList(idx + 1, bands.size)
                .filter { it.left > layer.left + 4 || it.right < layer.right - 4 }
            var sampledColor: Int? = null
            if (narrowChildren.isNotEmpty()) {
                val innerMinLeft = narrowChildren.minOf { ((it.left.toFloat() / actualCssW) * viewW).roundToInt() }.coerceIn(lView, rView)
                val innerMaxRight = narrowChildren.maxOf { ((it.right.toFloat() / actualCssW) * viewW).roundToInt() }.coerceIn(lView, rView)
                if (innerMinLeft - lView >= 8) {
                    sampledColor = sampleUniformEdgeColor(viewBitmap, yRow, lView, innerMinLeft)
                }
                if (sampledColor == null && rView - innerMaxRight >= 8) {
                    sampledColor = sampleUniformEdgeColor(viewBitmap, yRow, innerMaxRight, rView)
                }
            }
            if (sampledColor == null) {
                sampledColor = sampleUniformEdgeColor(viewBitmap, yRow, lView, rView)
            }
            if (sampledColor != null) {
                fillPaint.color = sampledColor
                pageCanvas.drawRect(
                    lPx.toFloat(),
                    marginTopPx.toFloat(),
                    rPx.toFloat(),
                    marginBottomPx.toFloat(),
                    fillPaint
                )
            }
        }
    }

    /**
     * Samples up to 15 horizontally spaced pixels at [rowY] inside [leftViewPx, rightViewPx).
     * Returns the average RGB color of the dominant cluster if >= 66% of samples agree
     * (rejecting photos/gradients/illustrations so only true solid/shaded backgrounds bleed).
     */
    private fun sampleUniformEdgeColor(
        bitmap: Bitmap,
        rowY: Int,
        leftViewPx: Int,
        rightViewPx: Int
    ): Int? {
        if (bitmap.width <= 0 || bitmap.height <= 0) return null
        val y = rowY.coerceIn(0, bitmap.height - 1)
        val xStart = (leftViewPx + 2).coerceIn(0, bitmap.width - 1)
        val xEnd = (rightViewPx - 2).coerceIn(0, bitmap.width - 1)
        val span = xEnd - xStart
        if (span < 6) return null

        val spanWidth = span + 1
        val rowBuf = IntArray(spanWidth)
        bitmap.getPixels(rowBuf, 0, spanWidth, xStart, y, spanWidth, 1)

        val sampleCount = 15
        val buckets = HashMap<Int, MutableList<Int>>()
        for (i in 0 until sampleCount) {
            val relX = (span * i) / (sampleCount - 1)
            val px = rowBuf[relX.coerceIn(0, span)]
            if (Color.alpha(px) < 200) continue
            val r = Color.red(px)
            val g = Color.green(px)
            val b = Color.blue(px)
            val key = ((r shr 3) shl 10) or ((g shr 3) shl 5) or (b shr 3)
            buckets.getOrPut(key) { mutableListOf() }.add(px)
        }
        val best = buckets.values.maxByOrNull { it.size } ?: return null
        if (best.size < 10) return null
        var sumR = 0L
        var sumG = 0L
        var sumB = 0L
        for (px in best) {
            sumR += Color.red(px)
            sumG += Color.green(px)
            sumB += Color.blue(px)
        }
        return Color.rgb(
            (sumR / best.size).toInt().coerceIn(0, 255),
            (sumG / best.size).toInt().coerceIn(0, 255),
            (sumB / best.size).toInt().coerceIn(0, 255)
        )
    }

    /**
     * Exact separable area/box downsampling for supersampled WebView captures,
     * preserving thin font strokes and crisp edges much better than single-pass bilinear scaling.
     */
    internal fun downsampleAreaArgb(
        srcPixels: IntArray,
        srcWidth: Int,
        srcHeight: Int,
        dstWidth: Int,
        dstHeight: Int,
        scratchHoriz: IntArray? = null,
        scratchOut: IntArray? = null
    ): IntArray {
        require(srcWidth > 0 && srcHeight > 0 && dstWidth > 0 && dstHeight > 0) {
            "Invalid dimensions for area downsampling: ${srcWidth}x$srcHeight -> ${dstWidth}x$dstHeight"
        }
        val dstCount = dstWidth * dstHeight
        val out = if (scratchOut != null && scratchOut.size >= dstCount) {
            scratchOut
        } else {
            IntArray(dstCount)
        }
        if (srcWidth == dstWidth && srcHeight == dstHeight) {
            System.arraycopy(srcPixels, 0, out, 0, dstCount)
            return out
        }

        val horizCount = dstWidth * srcHeight
        val horiz = if (scratchHoriz != null && scratchHoriz.size >= horizCount) {
            scratchHoriz
        } else {
            IntArray(horizCount)
        }

        val xStart = IntArray(dstWidth)
        val xEnd = IntArray(dstWidth)
        val xLeftW = DoubleArray(dstWidth)
        val xRightW = DoubleArray(dstWidth)
        val xInvSpan = DoubleArray(dstWidth)
        for (dx in 0 until dstWidth) {
            val fx0 = dx.toDouble() * srcWidth / dstWidth
            val fx1 = (dx + 1).toDouble() * srcWidth / dstWidth
            val sx0 = kotlin.math.floor(fx0).toInt().coerceIn(0, srcWidth - 1)
            val sx1 = (kotlin.math.ceil(fx1).toInt() - 1).coerceIn(sx0, srcWidth - 1)
            xStart[dx] = sx0
            xEnd[dx] = sx1
            if (sx0 == sx1) {
                xLeftW[dx] = fx1 - fx0
                xRightW[dx] = 0.0
            } else {
                xLeftW[dx] = (sx0 + 1) - fx0
                xRightW[dx] = fx1 - sx1
            }
            xInvSpan[dx] = 1.0 / (fx1 - fx0)
        }

        for (sy in 0 until srcHeight) {
            val srcRow = sy * srcWidth
            val dstRow = sy * dstWidth
            for (dx in 0 until dstWidth) {
                val sx0 = xStart[dx]
                val sx1 = xEnd[dx]
                var sumR = 0.0
                var sumG = 0.0
                var sumB = 0.0
                for (sx in sx0..sx1) {
                    val w = when {
                        sx == sx0 -> xLeftW[dx]
                        sx == sx1 -> xRightW[dx]
                        else -> 1.0
                    }
                    val px = srcPixels[srcRow + sx]
                    sumR += ((px shr 16) and 0xFF) * w
                    sumG += ((px shr 8) and 0xFF) * w
                    sumB += (px and 0xFF) * w
                }
                val inv = xInvSpan[dx]
                val r = (sumR * inv + 0.5).toInt().coerceIn(0, 255)
                val g = (sumG * inv + 0.5).toInt().coerceIn(0, 255)
                val b = (sumB * inv + 0.5).toInt().coerceIn(0, 255)
                horiz[dstRow + dx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }

        val yStart = IntArray(dstHeight)
        val yEnd = IntArray(dstHeight)
        val yTopW = DoubleArray(dstHeight)
        val yBotW = DoubleArray(dstHeight)
        val yInvSpan = DoubleArray(dstHeight)
        for (dy in 0 until dstHeight) {
            val fy0 = dy.toDouble() * srcHeight / dstHeight
            val fy1 = (dy + 1).toDouble() * srcHeight / dstHeight
            val sy0 = kotlin.math.floor(fy0).toInt().coerceIn(0, srcHeight - 1)
            val sy1 = (kotlin.math.ceil(fy1).toInt() - 1).coerceIn(sy0, srcHeight - 1)
            yStart[dy] = sy0
            yEnd[dy] = sy1
            if (sy0 == sy1) {
                yTopW[dy] = fy1 - fy0
                yBotW[dy] = 0.0
            } else {
                yTopW[dy] = (sy0 + 1) - fy0
                yBotW[dy] = fy1 - sy1
            }
            yInvSpan[dy] = 1.0 / (fy1 - fy0)
        }

        for (dy in 0 until dstHeight) {
            val sy0 = yStart[dy]
            val sy1 = yEnd[dy]
            val topW = yTopW[dy]
            val botW = yBotW[dy]
            val inv = yInvSpan[dy]
            val outRow = dy * dstWidth
            for (dx in 0 until dstWidth) {
                var sumR = 0.0
                var sumG = 0.0
                var sumB = 0.0
                for (sy in sy0..sy1) {
                    val w = when {
                        sy == sy0 -> topW
                        sy == sy1 -> botW
                        else -> 1.0
                    }
                    val px = horiz[sy * dstWidth + dx]
                    sumR += ((px shr 16) and 0xFF) * w
                    sumG += ((px shr 8) and 0xFF) * w
                    sumB += (px and 0xFF) * w
                }
                val r = (sumR * inv + 0.5).toInt().coerceIn(0, 255)
                val g = (sumG * inv + 0.5).toInt().coerceIn(0, 255)
                val b = (sumB * inv + 0.5).toInt().coerceIn(0, 255)
                out[outRow + dx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return out
    }

    internal fun computeProgressBarWidthPx(trackWidthPx: Int, pageIndex: Int, totalPages: Int): Int {
        if (trackWidthPx <= 0 || totalPages <= 0) return 0
        if (totalPages == 1) return trackWidthPx
        val clampedIndex = pageIndex.coerceIn(0, totalPages - 1)
        val fraction = (clampedIndex + 1).toFloat() / totalPages.toFloat()
        return (trackWidthPx * fraction).roundToInt().coerceIn(2, trackWidthPx)
    }

    internal fun drawFooterStrip(
        canvas: Canvas,
        pageIndex: Int,
        totalPages: Int,
        width: Int,
        height: Int,
        bgColor: Int,
        style: XtchFooterStyle
    ) {
        canvas.drawColor(bgColor)
        if (style == XtchFooterStyle.OFF || width <= 0 || height <= 0 || totalPages <= 0) return

        val isDarkBg = (bgColor == Color.BLACK)
        val fgColor = if (isDarkBg) Color.WHITE else Color.BLACK
        val trackColor = if (isDarkBg) Color.rgb(95, 95, 95) else Color.rgb(185, 185, 185)
        val padX = (width * 0.045f).roundToInt().coerceIn(16, 36)
        val barH = (height * 0.24f).roundToInt().coerceIn(4, 6)
        val barTop = ((height - barH) / 2f).roundToInt()
        val barBottom = (barTop + barH).coerceAtMost(height)

        val barPaint = Paint().apply {
            isAntiAlias = false
            this.style = Paint.Style.FILL
        }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = fgColor
            typeface = FOOTER_BOLD_TYPEFACE
            textSize = (height * 0.56f).coerceIn(15f, 22f)
        }
        val label = "${pageIndex + 1} / $totalPages"

        when (style) {
            XtchFooterStyle.OFF -> return
            XtchFooterStyle.PROGRESS_BAR -> {
                val trackRight = (width - padX).coerceAtLeast(padX + 8)
                val trackWidth = trackRight - padX
                val fillW = computeProgressBarWidthPx(trackWidth, pageIndex, totalPages)
                barPaint.color = trackColor
                canvas.drawRect(padX.toFloat(), barTop.toFloat(), trackRight.toFloat(), barBottom.toFloat(), barPaint)
                barPaint.color = fgColor
                canvas.drawRect(padX.toFloat(), barTop.toFloat(), (padX + fillW).toFloat(), barBottom.toFloat(), barPaint)
            }
            XtchFooterStyle.PAGE_NUMBERS -> {
                textPaint.textAlign = Paint.Align.CENTER
                val fm = textPaint.fontMetrics
                val baselineY = height / 2f - (fm.ascent + fm.descent) / 2f
                canvas.drawText(label, width / 2f, baselineY, textPaint)
            }
            XtchFooterStyle.BOTH -> {
                textPaint.textAlign = Paint.Align.RIGHT
                val fm = textPaint.fontMetrics
                val baselineY = height / 2f - (fm.ascent + fm.descent) / 2f
                val textW = textPaint.measureText(label).roundToInt()
                val textRight = width - padX
                val trackRight = (textRight - textW - 12).coerceAtLeast(padX + 16)
                val trackWidth = trackRight - padX
                val fillW = computeProgressBarWidthPx(trackWidth, pageIndex, totalPages)
                barPaint.color = trackColor
                canvas.drawRect(padX.toFloat(), barTop.toFloat(), trackRight.toFloat(), barBottom.toFloat(), barPaint)
                barPaint.color = fgColor
                canvas.drawRect(padX.toFloat(), barTop.toFloat(), (padX + fillW).toFloat(), barBottom.toFloat(), barPaint)
                canvas.drawText(label, textRight.toFloat(), baselineY, textPaint)
            }
        }
    }

    private fun stampFooterOnXthStreamFile(
        pageStreamFile: File,
        pageOffsets: List<Long>,
        pageSizes: List<Int>,
        pageFooterBgColors: List<Int>,
        targetW: Int,
        targetH: Int,
        bottomMarginTargetPx: Int,
        footerStyle: XtchFooterStyle
    ) {
        if (footerStyle == XtchFooterStyle.OFF || pageSizes.size <= 1 || bottomMarginTargetPx < 16 || targetW <= 0 || targetH <= bottomMarginTargetPx) return
        val footerStripH = (bottomMarginTargetPx - 2).coerceIn(14, targetH)
        val stripTopY = targetH - footerStripH
        val totalPages = pageSizes.size
        val footerBitmap = createBitmap(targetW, footerStripH)
        val stripPixels = IntArray(targetW * footerStripH)
        try {
            val canvas = Canvas(footerBitmap)
            val maxPageSize = pageSizes.maxOrNull() ?: return
            if (maxPageSize <= 0) return
            val blob = ByteArray(maxPageSize)
            val stripScratch = XtcBuilder.XthScratchBuffers(targetW * footerStripH)
            RandomAccessFile(pageStreamFile, "rw").use { raf ->
                for (i in pageSizes.indices) {
                    val pageSize = pageSizes[i]
                    val pageOffset = pageOffsets[i]
                    raf.seek(pageOffset)
                    raf.readFully(blob, 0, pageSize)

                    val bgColor = pageFooterBgColors.getOrElse(i) { Color.WHITE }
                    drawFooterStrip(
                        canvas = canvas,
                        pageIndex = i,
                        totalPages = totalPages,
                        width = targetW,
                        height = footerStripH,
                        bgColor = bgColor,
                        style = footerStyle
                    )
                    footerBitmap.getPixels(stripPixels, 0, targetW, 0, 0, targetW, footerStripH)
                    val stripLevels = XtcBuilder.pixelsToLevels(
                        pixels = stripPixels,
                        width = targetW,
                        height = footerStripH,
                        scratch = stripScratch
                    )
                    XtcBuilder.overlayStripLevelsOnXthPage(
                        xthBlob = blob,
                        width = targetW,
                        height = targetH,
                        stripTopY = stripTopY,
                        stripHeight = footerStripH,
                        stripLevels = stripLevels
                    )
                    raf.seek(pageOffset)
                    raf.write(blob, 0, pageSize)
                }
            }
        } finally {
            footerBitmap.recycle()
        }
    }
}
