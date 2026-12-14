package com.crosssend.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.crosssend.app.converter.DocumentProcessor
import com.crosssend.app.converter.EInkImageOptimizer
import com.crosssend.app.data.model.RenderMode
import com.crosssend.app.data.settings.AppThemeMode
import com.crosssend.app.ui.components.ArticleWebViewDialog
import com.crosssend.app.ui.screens.AppSettingsScreen
import com.crosssend.app.ui.screens.ArchiveScreen
import com.crosssend.app.ui.screens.CrossPointDeviceSettingsScreen
import com.crosssend.app.ui.screens.FeedsScreen
import com.crosssend.app.ui.screens.MainScreen
import com.crosssend.app.ui.theme.CrossSendTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val permissionLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants.values.any { it }) {
            (application as? CrossSendApp)?.wifiManager?.verifyConnectionOnResume()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            handleIntent(intent)
        }

        val permPrefs = getSharedPreferences("crosspoint_prefs", MODE_PRIVATE)
        if (!permPrefs.getBoolean("initial_permissions_prompted", false)) {
            val missingPermissions = buildList {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                ) {
                    add(Manifest.permission.POST_NOTIFICATIONS)
                }
                if (Build.VERSION.SDK_INT >= 37 &&
                    checkSelfPermission(PERMISSION_ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED
                ) {
                    add(PERMISSION_ACCESS_LOCAL_NETWORK)
                }
            }
            permPrefs.edit().putBoolean("initial_permissions_prompted", true).apply()
            if (missingPermissions.isNotEmpty()) {
                permissionLauncher.launch(missingPermissions.toTypedArray())
            }
        }

        val app = application as CrossSendApp

        setContent {
            val appSettings by app.settingsRepository.settings.collectAsStateWithLifecycle()
            val darkTheme = when (appSettings.themeMode) {
                AppThemeMode.SYSTEM -> isSystemInDarkTheme()
                AppThemeMode.LIGHT -> false
                AppThemeMode.DARK -> true
            }
            DisposableEffect(darkTheme) {
                enableEdgeToEdge(
                    statusBarStyle = SystemBarStyle.auto(
                        android.graphics.Color.TRANSPARENT,
                        android.graphics.Color.TRANSPARENT
                    ) { darkTheme },
                    navigationBarStyle = SystemBarStyle.auto(
                        android.graphics.Color.argb(0xe6, 0xFF, 0xFF, 0xFF),
                        android.graphics.Color.argb(0x80, 0x1b, 0x1b, 0x1b)
                    ) { darkTheme }
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    window.isNavigationBarContrastEnforced = false
                }
                onDispose {}
            }
            CrossSendTheme(darkTheme = darkTheme) {
                val resources = LocalResources.current
                Surface(modifier = Modifier.fillMaxSize()) {
                    val pendingDiscoveredReader by app.wifiManager.pendingDiscoveredReader.collectAsStateWithLifecycle()
                    val pendingWebReq by app.pendingWebViewRequest.collectAsStateWithLifecycle()

                    CrossSendNavHost()

                    pendingDiscoveredReader?.let { candidate ->
                        androidx.compose.material3.AlertDialog(
                            onDismissRequest = { app.wifiManager.dismissDiscoveredReader() },
                            title = {
                                androidx.compose.material3.Text(
                                    androidx.compose.ui.res.stringResource(R.string.conn_trust_reader_title)
                                )
                            },
                            text = {
                                val details = buildList {
                                    add(candidate.displayName)
                                    add(candidate.baseUrl.removePrefix("http://").removePrefix("https://"))
                                    candidate.firmwareVersion?.takeIf { it.isNotBlank() }?.let {
                                        add(resources.getString(R.string.device_trust_firmware, it))
                                    }
                                    candidate.hardwareMac?.takeIf { it.isNotBlank() }?.let {
                                        add(resources.getString(R.string.device_trust_mac, it))
                                    }
                                }.joinToString("\n")
                                androidx.compose.material3.Text(
                                    androidx.compose.ui.res.stringResource(R.string.conn_trust_reader_body, details)
                                )
                            },
                            confirmButton = {
                                androidx.compose.material3.Button(
                                    onClick = { app.wifiManager.trustAndConnectDiscoveredReader(candidate, app.webDavClient) },
                                    shapes = androidx.compose.material3.ButtonDefaults.shapes()
                                ) {
                                    androidx.compose.material3.Text(
                                        androidx.compose.ui.res.stringResource(R.string.conn_trust_reader_confirm)
                                    )
                                }
                            },
                            dismissButton = {
                                androidx.compose.material3.TextButton(
                                    onClick = { app.wifiManager.dismissDiscoveredReader() },
                                    shapes = androidx.compose.material3.ButtonDefaults.shapes()
                                ) {
                                    androidx.compose.material3.Text(
                                        androidx.compose.ui.res.stringResource(R.string.conn_trust_reader_dismiss)
                                    )
                                }
                            }
                        )
                    }

                    pendingWebReq?.let { req ->
                        ArticleWebViewDialog(
                            initialUrl = req.url,
                            initialTitle = req.title,
                            isOriginalLayoutSession = req.rerenderOriginalLayoutDocId != null,
                            onDismiss = {
                                app.pendingWebViewRequest.value = null
                            },
                            onImportArticle = { html, finalUrl ->
                                app.pendingWebViewRequest.value = null
                                val isXtchRerender = req.rerenderOriginalLayoutDocId != null
                                val toastText = resources.getString(
                                    if (isXtchRerender) R.string.proc_progress_rendering_layout
                                    else R.string.webview_processing_toast
                                )
                                android.widget.Toast.makeText(this@MainActivity, toastText, android.widget.Toast.LENGTH_SHORT).show()
                                app.applicationScope.launch {
                                    val normalizedFinalUrl = normalizeHttpToHttps(finalUrl)
                                    val targetDocId = req.rerenderOriginalLayoutDocId
                                    if (targetDocId != null) {
                                        app.rerenderingDocId.value = targetDocId
                                        try {
                                            val existing = app.database.documentDao().getById(targetDocId)
                                            val fallbackUrl = normalizeHttpToHttps(existing?.sourceUrl ?: req.url)
                                            val targetUrl = if (EInkImageOptimizer.isSafeHttpsExternalUrl(normalizedFinalUrl)) {
                                                normalizedFinalUrl
                                            } else {
                                                fallbackUrl
                                            }
                                            if (EInkImageOptimizer.isSafeHttpsExternalUrl(targetUrl)) {
                                                app.documentProcessor.processWebUrlOriginalLayout(
                                                    url = targetUrl,
                                                    fallbackTitle = existing?.title ?: req.title,
                                                    author = existing?.author,
                                                    existingDoc = existing
                                                )
                                            }
                                        } finally {
                                            if (app.rerenderingDocId.value == targetDocId) {
                                                app.rerenderingDocId.value = null
                                            }
                                        }
                                    } else if (req.existingDocId != null) {
                                        val existing = app.database.documentDao().getById(req.existingDocId)
                                        val fallbackUrl = normalizeHttpToHttps(existing?.sourceUrl ?: req.url)
                                        val targetUrl = if (EInkImageOptimizer.isSafeHttpsExternalUrl(normalizedFinalUrl)) {
                                            normalizedFinalUrl
                                        } else {
                                            fallbackUrl
                                        }
                                        val wantsOriginal = existing?.renderMode == RenderMode.ORIGINAL_LAYOUT ||
                                            (EInkImageOptimizer.isSafeHttpsExternalUrl(targetUrl) &&
                                                app.documentProcessor.resolveRenderModeForUrl(targetUrl) == RenderMode.ORIGINAL_LAYOUT)
                                        if (wantsOriginal && EInkImageOptimizer.isSafeHttpsExternalUrl(targetUrl)) {
                                            app.documentProcessor.processWebUrlOriginalLayout(
                                                url = targetUrl,
                                                fallbackTitle = existing?.title ?: req.title,
                                                author = existing?.author,
                                                existingDoc = existing
                                            )
                                        } else {
                                            app.documentProcessor.processHtmlContent(
                                                html = html,
                                                baseUrl = targetUrl,
                                                subject = existing?.title ?: req.title,
                                                existingDoc = existing
                                            )
                                        }
                                    } else if (EInkImageOptimizer.isSafeHttpsExternalUrl(normalizedFinalUrl) &&
                                        app.documentProcessor.resolveRenderModeForUrl(normalizedFinalUrl) == RenderMode.ORIGINAL_LAYOUT
                                    ) {
                                        app.documentProcessor.processWebUrlOriginalLayout(
                                            url = normalizedFinalUrl,
                                            fallbackTitle = req.title
                                        )
                                    } else {
                                        app.documentProcessor.processHtmlContent(html, baseUrl = normalizedFinalUrl, subject = req.title)
                                    }
                                }
                            }
                        )
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        (application as? CrossSendApp)?.wifiManager?.verifyConnectionOnResume()
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: android.content.Intent?) {
        val token = intent?.getStringExtra(EXTRA_INTERNAL_TOKEN)
        val rawWebUrl = intent?.getStringExtra(EXTRA_WEBVIEW_URL)?.trim()
        if (token == CrossSendApp.INTERNAL_NOTIFICATION_TOKEN && !rawWebUrl.isNullOrBlank()) {
            val normalizedWebUrl = normalizeHttpToHttps(rawWebUrl)
            if (EInkImageOptimizer.isSafeHttpsExternalUrl(normalizedWebUrl)) {
                val docId = intent.getLongExtra(EXTRA_DOC_ID, -1L).takeIf { it > 0L }
                val isOriginalLayout = intent.getBooleanExtra(EXTRA_IS_ORIGINAL_LAYOUT, false)
                (application as? CrossSendApp)?.pendingWebViewRequest?.value = WebArticleLoginRequest(
                    url = normalizedWebUrl,
                    title = intent.getStringExtra(EXTRA_WEBVIEW_TITLE),
                    rerenderOriginalLayoutDocId = if (isOriginalLayout) docId else null,
                    existingDocId = docId
                )
            }
        }
    }

    private fun normalizeHttpToHttps(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        val stripTracking = (application as? CrossSendApp)?.settingsRepository?.settings?.value?.stripTrackingParams ?: true
        return if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            DocumentProcessor.normalizeExternalHttpsUrl(trimmed, stripTracking = stripTracking)
        } else {
            trimmed
        }
    }

    companion object {
        private const val PERMISSION_ACCESS_LOCAL_NETWORK = Manifest.permission.ACCESS_LOCAL_NETWORK
        const val EXTRA_INTERNAL_TOKEN = "extra_internal_token"
        const val EXTRA_WEBVIEW_URL = "com.crosssend.app.EXTRA_WEBVIEW_URL"
        const val EXTRA_WEBVIEW_TITLE = "com.crosssend.app.EXTRA_WEBVIEW_TITLE"
        const val EXTRA_DOC_ID = "com.crosssend.app.EXTRA_DOC_ID"
        const val EXTRA_IS_ORIGINAL_LAYOUT = "com.crosssend.app.EXTRA_IS_ORIGINAL_LAYOUT"
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun CrossSendNavHost(
    modifier: Modifier = Modifier
) {
    val navController = rememberNavController()
    val spatialOffsetSpec = MaterialTheme.motionScheme.defaultSpatialSpec<androidx.compose.ui.unit.IntOffset>()
    val spatialFloatSpec = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    val effectsSpec = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()

    NavHost(
        navController = navController,
        startDestination = "main",
        modifier = modifier,
        enterTransition = {
            slideInHorizontally(
                initialOffsetX = { (it * 0.18f).toInt() },
                animationSpec = spatialOffsetSpec
            ) + fadeIn(effectsSpec)
        },
        exitTransition = {
            scaleOut(
                targetScale = 0.96f,
                animationSpec = spatialFloatSpec
            ) + fadeOut(effectsSpec)
        },
        popEnterTransition = {
            scaleIn(
                initialScale = 0.96f,
                animationSpec = spatialFloatSpec
            ) + fadeIn(effectsSpec)
        },
        popExitTransition = {
            slideOutHorizontally(
                targetOffsetX = { it },
                animationSpec = spatialOffsetSpec
            ) + fadeOut(effectsSpec)
        }
    ) {
        composable("main") {
            MainScreen(
                onNavigateToFeeds = {
                    navController.navigate("feeds") { launchSingleTop = true }
                },
                onNavigateToDevice = {
                    navController.navigate("device") { launchSingleTop = true }
                },
                onNavigateToSettings = {
                    navController.navigate("app_settings") { launchSingleTop = true }
                },
                onNavigateToArchive = {
                    navController.navigate("archive") { launchSingleTop = true }
                }
            )
        }
        composable("archive") {
            ArchiveScreen(
                onNavigateBack = { navController.navigateUp() }
            )
        }
        composable("feeds") {
            FeedsScreen(
                onBack = { navController.navigateUp() }
            )
        }
        composable("device") {
            CrossPointDeviceSettingsScreen(
                onNavigateBack = { navController.navigateUp() }
            )
        }
        composable("app_settings") {
            AppSettingsScreen(
                onNavigateBack = { navController.navigateUp() }
            )
        }
    }
}
