package com.crosssend.app.ui.screens

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.WifiFind
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.DarkMode
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.FolderCopy
import androidx.compose.material.icons.outlined.LightMode
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ExposedDropdownMenu
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberSliderState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.crosssend.app.CrossSendApp
import com.crosssend.app.R
import com.crosssend.app.converter.EInkImageOptimizer
import com.crosssend.app.converter.WebPageXtchRenderer
import com.crosssend.app.data.model.DocumentType
import com.crosssend.app.data.model.RenderMode
import com.crosssend.app.data.settings.AppSettings
import com.crosssend.app.data.settings.AppThemeMode
import com.crosssend.app.data.settings.ConversionPreset
import com.crosssend.app.data.settings.ShareFlowMode
import com.crosssend.app.network.LocalDeviceHostValidator
import com.crosssend.app.network.WifiConnectionState
import com.crosssend.app.ui.viewmodel.AppSettingsViewModel
import com.crosssend.app.util.DebugDumpManager
import com.crosssend.app.util.formatFileSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.NumberFormat
import kotlin.math.abs
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun AppSettingsScreen(
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: AppSettingsViewModel = viewModel()
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val locale = LocalLocale.current.platformLocale
    val haptics = LocalHapticFeedback.current
    val app = CrossSendApp.instance
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val domainPreferences by viewModel.domainPreferences.collectAsStateWithLifecycle()
    val cacheSizeBytes by viewModel.cacheSizeBytes.collectAsStateWithLifecycle()
    val allowThirdPartyCookies by viewModel.allowThirdPartyCookies.collectAsStateWithLifecycle()
    val connectionState by app.wifiManager.connectionState.collectAsStateWithLifecycle()

    val isRerenderingDocs by viewModel.isRerenderingDocs.collectAsStateWithLifecycle()
    LaunchedEffect(viewModel, resources) {
        viewModel.rerenderResultCount.collect { updated ->
            snackbarHostState.showSnackbar(
                resources.getQuantityString(R.plurals.settings_rerender_done, updated, updated)
            )
        }
    }

    val crosspointPrefs = remember { context.getSharedPreferences("crosspoint_prefs", Context.MODE_PRIVATE) }
    var selectedDeviceModel by remember {
        mutableStateOf(crosspointPrefs.getString("device_model", "X4") ?: "X4")
    }
    var deviceMenuExpanded by remember { mutableStateOf(false) }

    var fineTuningExpanded by rememberSaveable { mutableStateOf(settings.preset == ConversionPreset.CUSTOM) }
    LaunchedEffect(settings.preset) {
        if (settings.preset == ConversionPreset.CUSTOM) {
            fineTuningExpanded = true
        }
    }
    var advancedExpanded by rememberSaveable { mutableStateOf(false) }

    var webZoomPercent by remember { mutableIntStateOf(WebPageXtchRenderer.getWebZoomPercent(context)) }
    var webColorScheme by remember { mutableStateOf(WebPageXtchRenderer.getWebColorScheme(context)) }
    var lightenDarkPages by remember { mutableStateOf(WebPageXtchRenderer.isLightenDarkPagesEnabled(context)) }
    var footerStyle by remember { mutableStateOf(WebPageXtchRenderer.getFooterStyle(context)) }

    var articlesFolderInput by rememberSaveable { mutableStateOf(settings.articlesFolder) }
    var booksFolderInput by rememberSaveable { mutableStateOf(settings.booksFolder) }
    var textsFolderInput by rememberSaveable { mutableStateOf(settings.textsFolder) }
    var lastSyncedArticlesFolder by rememberSaveable { mutableStateOf(settings.articlesFolder) }
    var lastSyncedBooksFolder by rememberSaveable { mutableStateOf(settings.booksFolder) }
    var lastSyncedTextsFolder by rememberSaveable { mutableStateOf(settings.textsFolder) }
    LaunchedEffect(settings.articlesFolder, settings.booksFolder, settings.textsFolder) {
        if (settings.articlesFolder != lastSyncedArticlesFolder) {
            articlesFolderInput = settings.articlesFolder
            lastSyncedArticlesFolder = settings.articlesFolder
        }
        if (settings.booksFolder != lastSyncedBooksFolder) {
            booksFolderInput = settings.booksFolder
            lastSyncedBooksFolder = settings.booksFolder
        }
        if (settings.textsFolder != lastSyncedTextsFolder) {
            textsFolderInput = settings.textsFolder
            lastSyncedTextsFolder = settings.textsFolder
        }
    }

    var ssidInput by rememberSaveable { mutableStateOf(app.wifiManager.getApSsid()) }
    var urlInput by rememberSaveable { mutableStateOf(app.wifiManager.getLanBaseUrl()) }
    var isUrlError by rememberSaveable { mutableStateOf(false) }
    var isScanningLan by remember { mutableStateOf(false) }
    var showLanNotFoundHelp by remember { mutableStateOf(false) }
    var debugDumpsEnabled by remember { mutableStateOf(DebugDumpManager.isDebugDumpEnabled(context)) }

    val currentProfile = remember(selectedDeviceModel) {
        EInkImageOptimizer.Companion.CrossPointHardwareProfile.fromModelString(selectedDeviceModel)
    }
    val maxAllowedImageDim = currentProfile.screenWidth.coerceIn(AppSettings.MIN_IMAGE_DIM, AppSettings.MAX_IMAGE_DIM)

    // Material 3 Expressive slider states synchronized with repository updates
    val fontScaleSliderState = rememberSliderState(
        value = settings.epubFontScale,
        steps = 9,
        trackRange = AppSettings.MIN_FONT_SCALE..AppSettings.MAX_FONT_SCALE
    )
    LaunchedEffect(settings.epubFontScale) {
        if (abs(fontScaleSliderState.value - settings.epubFontScale) > 0.01f) {
            fontScaleSliderState.value = settings.epubFontScale
        }
    }

    val lineHeightSliderState = rememberSliderState(
        value = settings.epubLineHeight,
        steps = 10,
        trackRange = AppSettings.MIN_LINE_HEIGHT..AppSettings.MAX_LINE_HEIGHT
    )
    LaunchedEffect(settings.epubLineHeight) {
        if (abs(lineHeightSliderState.value - settings.epubLineHeight) > 0.01f) {
            lineHeightSliderState.value = settings.epubLineHeight
        }
    }

    val marginEmSliderState = rememberSliderState(
        value = settings.epubMarginEm,
        steps = 14,
        trackRange = AppSettings.MIN_MARGIN_EM..AppSettings.MAX_MARGIN_EM
    )
    LaunchedEffect(settings.epubMarginEm) {
        if (abs(marginEmSliderState.value - settings.epubMarginEm) > 0.01f) {
            marginEmSliderState.value = settings.epubMarginEm
        }
    }

    val imageMaxDimSliderState = key(maxAllowedImageDim) {
        val stepCount = (((maxAllowedImageDim - AppSettings.MIN_IMAGE_DIM) / 10) - 1).coerceAtLeast(0)
        rememberSliderState(
            value = settings.imageMaxDim.coerceIn(AppSettings.MIN_IMAGE_DIM, maxAllowedImageDim).toFloat(),
            steps = stepCount,
            trackRange = AppSettings.MIN_IMAGE_DIM.toFloat()..maxAllowedImageDim.toFloat()
        )
    }
    LaunchedEffect(settings.imageMaxDim, maxAllowedImageDim) {
        val clamped = settings.imageMaxDim.coerceIn(AppSettings.MIN_IMAGE_DIM, maxAllowedImageDim).toFloat()
        if (abs(imageMaxDimSliderState.value - clamped) > 1f) {
            imageMaxDimSliderState.value = clamped
        }
    }

    val jpegQualitySliderState = rememberSliderState(
        value = settings.imageJpegQuality.toFloat(),
        steps = 0,
        trackRange = AppSettings.MIN_JPEG_QUALITY.toFloat()..AppSettings.MAX_JPEG_QUALITY.toFloat()
    )
    LaunchedEffect(settings.imageJpegQuality) {
        if (abs(jpegQualitySliderState.value - settings.imageJpegQuality.toFloat()) > 0.5f) {
            jpegQualitySliderState.value = settings.imageJpegQuality.toFloat()
        }
    }

    val appVersionName = remember(context) {
        try {
            val packageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            packageInfo.versionName ?: "—"
        } catch (_: Exception) {
            "—"
        }
    }

    fun validateAndPersistConnection(): Boolean {
        val normalized = LocalDeviceHostValidator.normalizeLocalDeviceUrl(urlInput)
        if (normalized == null) {
            isUrlError = true
            scope.launch {
                snackbarHostState.showSnackbar(resources.getString(R.string.error_invalid_local_device_url))
            }
            return false
        }
        val lanUpdated = app.wifiManager.setLanBaseUrl(normalized)
        val webDavUpdated = app.webDavClient.updateBaseUrl(normalized)
        if (!lanUpdated || !webDavUpdated) {
            isUrlError = true
            scope.launch {
                snackbarHostState.showSnackbar(resources.getString(R.string.error_invalid_local_device_url))
            }
            return false
        }
        isUrlError = false
        urlInput = normalized
        app.wifiManager.setApSsid(ssidInput.trim())
        return true
    }

    Scaffold(
        modifier = modifier,
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            TopAppBar(
                windowInsets = TopAppBarDefaults.windowInsets.union(
                    androidx.compose.foundation.layout.WindowInsets.displayCutout.only(
                        androidx.compose.foundation.layout.WindowInsetsSides.Horizontal
                    )
                ),
                title = {
                    Column {
                        Text(
                            text = stringResource(R.string.settings_screen_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = stringResource(R.string.settings_screen_subtitle),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                },
                navigationIcon = {
                    IconButton(
                        onClick = onNavigateBack,
                        shapes = IconButtonDefaults.shapes()
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.dev_action_back)
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        }
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            var notificationsGranted by remember {
                mutableStateOf(
                    Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                        context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
                )
            }
            androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
                notificationsGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                    context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
                onPauseOrDispose {}
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !notificationsGranted) {
                androidx.compose.material3.Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.settings_notifications_denied_title),
                            style = MaterialTheme.typography.titleSmallEmphasized,
                            color = MaterialTheme.colorScheme.onTertiaryContainer
                        )
                        Text(
                            text = stringResource(R.string.settings_notifications_denied_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onTertiaryContainer
                        )
                        androidx.compose.material3.FilledTonalButton(
                            onClick = {
                                val intent = android.content.Intent(
                                    android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    android.net.Uri.fromParts("package", context.packageName, null)
                                )
                                context.startActivity(intent)
                            },
                            shapes = ButtonDefaults.shapes()
                        ) {
                            Text(stringResource(R.string.settings_notifications_open_settings))
                        }
                    }
                }
            }

            // Section 1: Reading Presets, Live E-Ink Preview & Fine-Tuning
            SettingsSectionCard(
                title = stringResource(R.string.settings_section_presets),
                icon = Icons.Outlined.Tune
            ) {
                val presetPairs = listOf(
                    ConversionPreset.READING_FOCUS to ConversionPreset.MAGAZINE,
                    ConversionPreset.ORIGINAL_LAYOUT to ConversionPreset.CUSTOM
                )
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    presetPairs.forEach { (left, right) ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            PresetChoiceCard(
                                preset = left,
                                selected = settings.preset == left,
                                onClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    viewModel.applyPreset(left)
                                },
                                modifier = Modifier.weight(1f)
                            )
                            PresetChoiceCard(
                                preset = right,
                                selected = settings.preset == right,
                                onClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    viewModel.applyPreset(right)
                                },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))
                Text(
                    text = stringResource(R.string.settings_preview_title),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.height(8.dp))
                EInkLivePreviewCard(
                    renderMode = settings.defaultRenderMode,
                    epubFontScaleProvider = { fontScaleSliderState.value },
                    epubLineHeightProvider = { lineHeightSliderState.value },
                    epubMarginEmProvider = { marginEmSliderState.value },
                    xtchZoomPercent = webZoomPercent,
                    xtchDarkScheme = webColorScheme == WebPageXtchRenderer.WebColorScheme.DARK,
                    xtchLightenDarkPages = lightenDarkPages,
                    xtchFooterStyle = footerStyle,
                    clampedImageDimProvider = { imageMaxDimSliderState.value.roundToInt().coerceAtMost(maxAllowedImageDim) },
                    jpegQualityProvider = { jpegQualitySliderState.value.roundToInt() },
                    aspectRatio = currentProfile.screenWidth.toFloat() / currentProfile.screenHeight.toFloat()
                )

                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 12.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                )

                val fineTuningStateDesc = stringResource(
                    if (fineTuningExpanded) R.string.a11y_expanded else R.string.a11y_collapsed
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 48.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .semantics { stateDescription = fineTuningStateDesc }
                        .clickable(role = Role.Button) { fineTuningExpanded = !fineTuningExpanded }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = stringResource(R.string.settings_fine_tuning_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Icon(
                        imageVector = if (fineTuningExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                AnimatedVisibility(visible = fineTuningExpanded) {
                    Column(modifier = Modifier.padding(top = 8.dp)) {
                        Text(
                            text = stringResource(R.string.settings_default_format_label),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        val formatModes = listOf(RenderMode.READER, RenderMode.ORIGINAL_LAYOUT)
                        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                            formatModes.forEachIndexed { idx, mode ->
                                val selected = settings.defaultRenderMode == mode
                                SegmentedButton(
                                    selected = selected,
                                    onClick = { viewModel.setDefaultRenderMode(mode) },
                                    shape = SegmentedButtonDefaults.itemShape(index = idx, count = formatModes.size)
                                ) {
                                    Text(
                                        text = stringResource(
                                            if (mode == RenderMode.ORIGINAL_LAYOUT) {
                                                R.string.preview_mode_original
                                            } else {
                                                R.string.preview_mode_reader
                                            }
                                        ),
                                        style = MaterialTheme.typography.labelMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }

                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 12.dp),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                        )

                        Text(
                            text = stringResource(R.string.settings_epub_typography_label),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.height(6.dp))

                        IsolatedSettingsSlider(
                            sliderState = fontScaleSliderState,
                            labelProvider = { value ->
                                resources.getString(R.string.settings_epub_font_scale, (value * 100f).roundToInt())
                            },
                            onValueChangeFinished = { value ->
                                val snapped = ((value * 20f).roundToInt() / 20f)
                                    .coerceIn(AppSettings.MIN_FONT_SCALE, AppSettings.MAX_FONT_SCALE)
                                fontScaleSliderState.value = snapped
                                viewModel.setEpubFontScale(snapped)
                            }
                        )

                        IsolatedSettingsSlider(
                            sliderState = lineHeightSliderState,
                            labelProvider = { value ->
                                resources.getString(R.string.settings_epub_line_height, value)
                            },
                            onValueChangeFinished = { value ->
                                val snapped = ((value * 20f).roundToInt() / 20f)
                                    .coerceIn(AppSettings.MIN_LINE_HEIGHT, AppSettings.MAX_LINE_HEIGHT)
                                lineHeightSliderState.value = snapped
                                viewModel.setEpubLineHeight(snapped)
                            }
                        )

                        IsolatedSettingsSlider(
                            sliderState = marginEmSliderState,
                            labelProvider = { value ->
                                resources.getString(R.string.settings_epub_margin, value)
                            },
                            onValueChangeFinished = { value ->
                                val snapped = ((value * 10f).roundToInt() / 10f)
                                    .coerceIn(AppSettings.MIN_MARGIN_EM, AppSettings.MAX_MARGIN_EM)
                                marginEmSliderState.value = snapped
                                viewModel.setEpubMarginEm(snapped)
                            }
                        )

                        Text(
                            text = stringResource(R.string.settings_epub_typography_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 12.dp),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                        )

                        Text(
                            text = stringResource(R.string.settings_image_optimization_label),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium
                        )
                        Spacer(modifier = Modifier.height(6.dp))

                        IsolatedSettingsSlider(
                            sliderState = imageMaxDimSliderState,
                            labelProvider = { value ->
                                resources.getString(
                                    R.string.settings_slider_image_res,
                                    value.roundToInt().coerceAtMost(maxAllowedImageDim)
                                )
                            },
                            onValueChangeFinished = { value ->
                                val snapped = (((value - AppSettings.MIN_IMAGE_DIM) / 10f)
                                    .roundToInt() * 10 + AppSettings.MIN_IMAGE_DIM)
                                    .coerceIn(AppSettings.MIN_IMAGE_DIM, maxAllowedImageDim)
                                imageMaxDimSliderState.value = snapped.toFloat()
                                viewModel.setImageMaxDim(snapped)
                            }
                        )

                        IsolatedSettingsSlider(
                            sliderState = jpegQualitySliderState,
                            labelProvider = { value ->
                                resources.getString(R.string.settings_slider_jpeg_quality, value.roundToInt())
                            },
                            onValueChangeFinished = { value ->
                                val snapped = value.roundToInt()
                                    .coerceIn(AppSettings.MIN_JPEG_QUALITY, AppSettings.MAX_JPEG_QUALITY)
                                jpegQualitySliderState.value = snapped.toFloat()
                                viewModel.setImageJpegQuality(snapped)
                            }
                        )

                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 10.dp),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                        )

                        Text(
                            text = stringResource(R.string.settings_section_original_layout),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.height(10.dp))

                        Text(
                            text = stringResource(R.string.settings_xtch_zoom_label, webZoomPercent),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        val zoomOptions = listOf(90, 100, 110, 120)
                        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                            zoomOptions.forEachIndexed { idx, zoomVal ->
                                SegmentedButton(
                                    selected = webZoomPercent == zoomVal,
                                    onClick = {
                                        webZoomPercent = zoomVal
                                        WebPageXtchRenderer.setWebZoomPercent(context, zoomVal)
                                    },
                                    shape = SegmentedButtonDefaults.itemShape(index = idx, count = zoomOptions.size)
                                ) {
                                    Text("${zoomVal}%", style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(14.dp))
                        Text(
                            text = stringResource(R.string.settings_xtch_color_scheme),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = stringResource(R.string.settings_xtch_color_scheme_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        val schemeOptions = WebPageXtchRenderer.WebColorScheme.entries
                        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                            schemeOptions.forEachIndexed { idx, scheme ->
                                val isDark = scheme == WebPageXtchRenderer.WebColorScheme.DARK
                                SegmentedButton(
                                    selected = webColorScheme == scheme,
                                    onClick = {
                                        webColorScheme = scheme
                                        WebPageXtchRenderer.setWebColorScheme(context, scheme)
                                    },
                                    shape = SegmentedButtonDefaults.itemShape(index = idx, count = schemeOptions.size),
                                    icon = {
                                        SegmentedButtonDefaults.Icon(active = webColorScheme == scheme) {
                                            Icon(
                                                imageVector = if (isDark) Icons.Outlined.DarkMode else Icons.Outlined.LightMode,
                                                contentDescription = null,
                                                modifier = Modifier.size(SegmentedButtonDefaults.IconSize)
                                            )
                                        }
                                    }
                                ) {
                                    Text(
                                        text = stringResource(
                                            if (isDark) R.string.settings_xtch_color_scheme_dark
                                            else R.string.settings_xtch_color_scheme_light
                                        ),
                                        style = MaterialTheme.typography.labelMedium
                                    )
                                }
                            }
                        }

                        AnimatedVisibility(visible = webColorScheme == WebPageXtchRenderer.WebColorScheme.LIGHT) {
                            Column {
                                Spacer(modifier = Modifier.height(14.dp))
                                SettingsSwitchRow(
                                    title = stringResource(R.string.settings_xtch_lighten_dark),
                                    description = stringResource(R.string.settings_xtch_lighten_dark_desc),
                                    checked = lightenDarkPages,
                                    onCheckedChange = { enabled ->
                                        lightenDarkPages = enabled
                                        WebPageXtchRenderer.setLightenDarkPagesEnabled(context, enabled)
                                    }
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(14.dp))
                        Text(
                            text = stringResource(R.string.settings_xtch_footer_label),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = stringResource(R.string.settings_xtch_footer_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        val footerStyles = WebPageXtchRenderer.XtchFooterStyle.entries
                        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                            footerStyles.forEachIndexed { idx, style ->
                                SegmentedButton(
                                    selected = footerStyle == style,
                                    onClick = {
                                        footerStyle = style
                                        WebPageXtchRenderer.setFooterStyle(context, style)
                                    },
                                    shape = SegmentedButtonDefaults.itemShape(
                                        index = idx,
                                        count = footerStyles.size
                                    )
                                ) {
                                    Text(
                                        text = stringResource(
                                            when (style) {
                                                WebPageXtchRenderer.XtchFooterStyle.OFF -> R.string.settings_xtch_footer_off
                                                WebPageXtchRenderer.XtchFooterStyle.PROGRESS_BAR -> R.string.settings_xtch_footer_bar
                                                WebPageXtchRenderer.XtchFooterStyle.PAGE_NUMBERS -> R.string.settings_xtch_footer_number
                                                WebPageXtchRenderer.XtchFooterStyle.BOTH -> R.string.settings_xtch_footer_both
                                            }
                                        ),
                                        style = MaterialTheme.typography.labelMedium,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Section 2: Share Flow, Target Folders & Domain Rules
            SettingsSectionCard(
                title = stringResource(R.string.settings_section_workflow_storage),
                icon = Icons.Outlined.FolderCopy
            ) {
                Text(
                    text = stringResource(R.string.settings_share_flow_label),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium
                )
                Spacer(modifier = Modifier.height(8.dp))
                val shareModes = ShareFlowMode.entries
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    shareModes.forEachIndexed { idx, mode ->
                        SegmentedButton(
                            selected = settings.shareFlowMode == mode,
                            onClick = { viewModel.setShareFlowMode(mode) },
                            shape = SegmentedButtonDefaults.itemShape(index = idx, count = shareModes.size)
                        ) {
                            Text(
                                text = stringResource(
                                    when (mode) {
                                        ShareFlowMode.SMART_SHEET -> R.string.settings_share_flow_smart_sheet
                                        ShareFlowMode.AUTO_SEND_COUNTDOWN -> R.string.settings_share_flow_countdown
                                        ShareFlowMode.INSTANT_BACKGROUND -> R.string.settings_share_flow_instant
                                    }
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = stringResource(
                        when (settings.shareFlowMode) {
                            ShareFlowMode.SMART_SHEET -> R.string.settings_share_flow_desc_smart
                            ShareFlowMode.AUTO_SEND_COUNTDOWN -> R.string.settings_share_flow_desc_countdown
                            ShareFlowMode.INSTANT_BACKGROUND -> R.string.settings_share_flow_desc_instant
                        }
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 14.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                )

                val hasUnsavedFolders = articlesFolderInput != settings.articlesFolder ||
                    booksFolderInput != settings.booksFolder ||
                    textsFolderInput != settings.textsFolder

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = stringResource(R.string.settings_folders_label),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium
                    )
                    AnimatedVisibility(visible = hasUnsavedFolders) {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = MaterialTheme.colorScheme.tertiaryContainer
                        ) {
                            Text(
                                text = stringResource(R.string.settings_folders_unsaved_badge),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = articlesFolderInput,
                    onValueChange = { articlesFolderInput = it },
                    label = { Text(stringResource(R.string.settings_folder_articles)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = booksFolderInput,
                    onValueChange = { booksFolderInput = it },
                    label = { Text(stringResource(R.string.settings_folder_books)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = textsFolderInput,
                    onValueChange = { textsFolderInput = it },
                    label = { Text(stringResource(R.string.settings_folder_texts)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(10.dp))
                FilledTonalButton(
                    onClick = {
                        viewModel.setFolder(DocumentType.ARTICLE, articlesFolderInput)
                        viewModel.setFolder(DocumentType.BOOK, booksFolderInput)
                        viewModel.setFolder(DocumentType.TEXT, textsFolderInput)
                        scope.launch {
                            snackbarHostState.showSnackbar(resources.getString(R.string.settings_folders_saved))
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 48.dp),
                    shapes = ButtonDefaults.shapes()
                ) {
                    Text(stringResource(R.string.dev_btn_save))
                }

                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 14.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                )

                Text(
                    text = stringResource(R.string.settings_section_domains),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.height(8.dp))
                if (domainPreferences.isEmpty()) {
                    Text(
                        text = stringResource(R.string.settings_domains_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    domainPreferences.forEachIndexed { index, pref ->
                        if (index > 0) {
                            HorizontalDivider(
                                modifier = Modifier.padding(vertical = 8.dp),
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = pref.host,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            FilterChip(
                                selected = pref.renderMode == RenderMode.ORIGINAL_LAYOUT,
                                onClick = { viewModel.toggleDomainRule(pref) },
                                label = {
                                    Text(
                                        text = stringResource(
                                            if (pref.renderMode == RenderMode.ORIGINAL_LAYOUT) {
                                                R.string.preview_mode_original
                                            } else {
                                                R.string.preview_mode_reader
                                            }
                                        ),
                                        style = MaterialTheme.typography.labelSmall,
                                        maxLines = 1
                                    )
                                }
                            )
                            IconButton(
                                onClick = { viewModel.deleteDomainRule(pref.host) },
                                shapes = IconButtonDefaults.shapes()
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Delete,
                                    contentDescription = stringResource(R.string.settings_domain_reset),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                    Text(
                        text = stringResource(R.string.settings_domain_toggle_mode),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 6.dp)
                    )
                }
            }

            // Section 3: CrossPoint Wi-Fi / LAN Connection
            SettingsSectionCard(
                title = stringResource(R.string.settings_section_connection),
                icon = Icons.Outlined.Wifi
            ) {
                Text(
                    text = stringResource(R.string.conn_dialog_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(12.dp))

                OutlinedTextField(
                    value = ssidInput,
                    onValueChange = { ssidInput = it },
                    label = { Text(stringResource(R.string.conn_ssid_label)) },
                    placeholder = { Text(stringResource(R.string.conn_ssid_placeholder)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                ) {
                    FilterChip(
                        selected = ssidInput.equals("Cross", ignoreCase = true),
                        onClick = { ssidInput = "Cross" },
                        label = { Text(stringResource(R.string.conn_chip_cross_universal)) }
                    )
                    FilterChip(
                        selected = ssidInput.equals("CrossPlay", ignoreCase = true),
                        onClick = { ssidInput = "CrossPlay" },
                        label = { Text(stringResource(R.string.conn_chip_crossplay)) }
                    )
                    FilterChip(
                        selected = ssidInput.equals("CrossPoint", ignoreCase = true),
                        onClick = { ssidInput = "CrossPoint" },
                        label = { Text(stringResource(R.string.conn_chip_crosspoint)) }
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))
                OutlinedTextField(
                    value = urlInput,
                    onValueChange = {
                        urlInput = it
                        isUrlError = false
                        showLanNotFoundHelp = false
                    },
                    label = { Text(stringResource(R.string.conn_url_label)) },
                    placeholder = { Text(stringResource(R.string.conn_url_placeholder)) },
                    isError = isUrlError,
                    supportingText = if (isUrlError) {
                        { Text(stringResource(R.string.error_invalid_local_device_url)) }
                    } else {
                        null
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                ) {
                    FilterChip(
                        selected = false,
                        onClick = {
                            if (!isScanningLan) {
                                scope.launch {
                                    isScanningLan = true
                                    showLanNotFoundHelp = false
                                    val found = app.wifiManager.autoDetectCrossPoint(preferredUrl = urlInput)
                                    isScanningLan = false
                                    if (found != null) {
                                        urlInput = found
                                        isUrlError = false
                                    } else {
                                        showLanNotFoundHelp = true
                                        snackbarHostState.showSnackbar(
                                            resources.getString(R.string.settings_lan_scan_not_found)
                                        )
                                    }
                                }
                            }
                        },
                        label = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (isScanningLan) {
                                    CircularWavyProgressIndicator(modifier = Modifier.size(14.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(stringResource(R.string.conn_scanning_lan))
                                } else {
                                    Icon(Icons.Default.WifiFind, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(stringResource(R.string.conn_scan_lan))
                                }
                            }
                        }
                    )
                    FilterChip(
                        selected = urlInput == "http://crosspoint.local",
                        onClick = {
                            urlInput = "http://crosspoint.local"
                            isUrlError = false
                            showLanNotFoundHelp = false
                        },
                        label = { Text("crosspoint.local") }
                    )
                    FilterChip(
                        selected = urlInput == "http://192.168.4.1",
                        onClick = {
                            urlInput = "http://192.168.4.1"
                            isUrlError = false
                            showLanNotFoundHelp = false
                        },
                        label = { Text(stringResource(R.string.conn_chip_ap_ip)) }
                    )
                }

                AnimatedVisibility(visible = connectionState is WifiConnectionState.Error) {
                    val errorState = connectionState as? WifiConnectionState.Error
                    if (errorState != null) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.errorContainer,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 12.dp)
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = errorState.message,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onErrorContainer
                                )
                                Text(
                                    text = stringResource(R.string.dev_error_troubleshooting_steps),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer
                                )
                            }
                        }
                    }
                }

                AnimatedVisibility(visible = showLanNotFoundHelp && connectionState !is WifiConnectionState.Error) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 12.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.dev_error_troubleshooting_steps),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(12.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))
                val isBusy = connectionState is WifiConnectionState.ConnectingToAp ||
                    connectionState is WifiConnectionState.SearchingOnLan
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    FilledTonalButton(
                        onClick = {
                            if (validateAndPersistConnection()) {
                                scope.launch {
                                    snackbarHostState.showSnackbar(resources.getString(R.string.dev_settings_saved))
                                }
                            }
                        },
                        modifier = Modifier
                            .weight(1f)
                            .defaultMinSize(minHeight = 48.dp),
                        shapes = ButtonDefaults.shapes(),
                        contentPadding = PaddingValues(vertical = 12.dp)
                    ) {
                        Text(stringResource(R.string.dev_btn_save))
                    }
                    Button(
                        enabled = !isBusy,
                        onClick = {
                            if (validateAndPersistConnection()) {
                                showLanNotFoundHelp = false
                                scope.launch {
                                    app.wifiManager.connectOrDiscover(app.webDavClient)
                                }
                            }
                        },
                        modifier = Modifier
                            .weight(1f)
                            .defaultMinSize(minHeight = 48.dp),
                        shapes = ButtonDefaults.shapes(),
                        contentPadding = PaddingValues(vertical = 12.dp)
                    ) {
                        if (isBusy) {
                            LoadingIndicator(
                                modifier = Modifier.size(16.dp),
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                        } else {
                            Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                        }
                        Text(stringResource(R.string.conn_button_connect))
                    }
                }
            }

            // Section 4: Appearance & Privacy
            SettingsSectionCard(
                title = stringResource(R.string.settings_theme_label),
                icon = Icons.Outlined.Palette
            ) {
                val themes = AppThemeMode.entries
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    themes.forEachIndexed { idx, mode ->
                        SegmentedButton(
                            selected = settings.themeMode == mode,
                            onClick = { viewModel.setThemeMode(mode) },
                            shape = SegmentedButtonDefaults.itemShape(index = idx, count = themes.size)
                        ) {
                            Text(
                                text = stringResource(
                                    when (mode) {
                                        AppThemeMode.SYSTEM -> R.string.settings_theme_system
                                        AppThemeMode.LIGHT -> R.string.settings_theme_light
                                        AppThemeMode.DARK -> R.string.settings_theme_dark
                                    }
                                ),
                                style = MaterialTheme.typography.labelMedium
                            )
                        }
                    }
                }

                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 14.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                )

                SettingsSwitchRow(
                    title = stringResource(R.string.settings_show_card_delete_title),
                    description = stringResource(R.string.settings_show_card_delete_desc),
                    checked = settings.showCardDeleteButton,
                    onCheckedChange = { viewModel.setShowCardDeleteButton(it) }
                )

                Spacer(modifier = Modifier.height(12.dp))
                SettingsSwitchRow(
                    title = stringResource(R.string.settings_strip_tracking_title),
                    description = stringResource(R.string.settings_strip_tracking_desc),
                    checked = settings.stripTrackingParams,
                    onCheckedChange = { viewModel.setStripTrackingParams(it) }
                )

                Spacer(modifier = Modifier.height(12.dp))
                SettingsSwitchRow(
                    title = stringResource(R.string.settings_auto_delete_sync_title),
                    description = stringResource(R.string.settings_auto_delete_sync_desc),
                    checked = settings.autoDeleteLocalAfterSync,
                    onCheckedChange = { viewModel.setAutoDeleteLocalAfterSync(it) }
                )

                Spacer(modifier = Modifier.height(12.dp))
                SettingsSwitchRow(
                    title = stringResource(R.string.settings_third_party_cookies_title),
                    description = stringResource(R.string.settings_third_party_cookies_desc),
                    checked = allowThirdPartyCookies,
                    onCheckedChange = { viewModel.setAllowThirdPartyCookies(it) }
                )

                Spacer(modifier = Modifier.height(12.dp))
                SettingsSwitchRow(
                    title = stringResource(R.string.settings_allow_vpn_bypass_title),
                    description = stringResource(R.string.settings_allow_vpn_bypass_desc),
                    checked = settings.allowVpnBypassInApMode,
                    onCheckedChange = { viewModel.setAllowVpnBypassInApMode(it) }
                )

                Spacer(modifier = Modifier.height(12.dp))
                SettingsSwitchRow(
                    title = stringResource(R.string.settings_auto_fetch_manifest_title),
                    description = stringResource(R.string.settings_auto_fetch_manifest_desc),
                    checked = settings.autoFetchManifestArticles,
                    onCheckedChange = { viewModel.setAutoFetchManifestArticles(it) }
                )

                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 14.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                )

                Text(
                    text = stringResource(R.string.settings_clear_cookies),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = stringResource(R.string.settings_clear_cookies_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(10.dp))
                FilledTonalButton(
                    onClick = {
                        viewModel.clearWebsiteSessions {
                            scope.launch {
                                snackbarHostState.showSnackbar(
                                    resources.getString(R.string.settings_cookies_cleared)
                                )
                            }
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 48.dp),
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = PaddingValues(vertical = 12.dp)
                ) {
                    Text(stringResource(R.string.settings_clear_cookies))
                }
            }

            // Section 5: Advanced (Collapsible)
            Card(
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    val advancedStateDesc = stringResource(
                        if (advancedExpanded) R.string.a11y_expanded else R.string.a11y_collapsed
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 48.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .semantics { stateDescription = advancedStateDesc }
                            .clickable(role = Role.Button) { advancedExpanded = !advancedExpanded },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Outlined.Build,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.settings_section_advanced),
                                style = MaterialTheme.typography.titleSmallEmphasized,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.semantics { heading() }
                            )
                        }
                        Icon(
                            imageVector = if (advancedExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    AnimatedVisibility(visible = advancedExpanded) {
                        Column(modifier = Modifier.padding(top = 12.dp)) {
                            Text(
                                text = stringResource(R.string.settings_section_device),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = stringResource(R.string.settings_device_dropdown_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(modifier = Modifier.height(10.dp))

                            ExposedDropdownMenuBox(
                                expanded = deviceMenuExpanded,
                                onExpandedChange = { deviceMenuExpanded = !deviceMenuExpanded },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                OutlinedTextField(
                                    value = "${currentProfile.displayName} (${currentProfile.screenWidth}×${currentProfile.screenHeight})",
                                    onValueChange = {},
                                    readOnly = true,
                                    singleLine = true,
                                    label = { Text(stringResource(R.string.settings_device_dropdown_label)) },
                                    trailingIcon = {
                                        ExposedDropdownMenuDefaults.TrailingIcon(expanded = deviceMenuExpanded)
                                    },
                                    colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors(),
                                    modifier = Modifier
                                        .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                                        .fillMaxWidth()
                                )

                                ExposedDropdownMenu(
                                    expanded = deviceMenuExpanded,
                                    onDismissRequest = { deviceMenuExpanded = false }
                                ) {
                                    EInkImageOptimizer.Companion.CrossPointHardwareProfile.entries.forEach { profile ->
                                        val selected = profile == currentProfile
                                        DropdownMenuItem(
                                            text = {
                                                Column {
                                                    Text(
                                                        text = profile.displayName,
                                                        style = MaterialTheme.typography.bodyMedium,
                                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                                                    )
                                                    val formattedInches = NumberFormat.getNumberInstance(locale).apply {
                                                        maximumFractionDigits = 2
                                                        minimumFractionDigits = 1
                                                    }.format(profile.diagonalInches)
                                                    Text(
                                                        text = "${profile.screenWidth}×${profile.screenHeight} px · ${formattedInches}″",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                                    )
                                                }
                                            },
                                            trailingIcon = if (selected) {
                                                {
                                                    Icon(
                                                        imageVector = Icons.Default.Check,
                                                        contentDescription = null,
                                                        tint = MaterialTheme.colorScheme.primary
                                                    )
                                                }
                                            } else null,
                                            onClick = {
                                                val prevDimensions = currentProfile.screenWidth to currentProfile.screenHeight
                                                val newDimensions = profile.screenWidth to profile.screenHeight
                                                selectedDeviceModel = profile.id
                                                EInkImageOptimizer.saveSelectedHardwareProfile(context, profile)
                                                deviceMenuExpanded = false
                                                scope.launch {
                                                    snackbarHostState.showSnackbar(
                                                        resources.getString(R.string.device_hardware_profile_saved, profile.displayName)
                                                    )
                                                }

                                                if (prevDimensions != newDimensions) {
                                                    viewModel.rerenderOriginalLayoutDocumentsForDeviceChange()
                                                }
                                            },
                                            contentPadding = ExposedDropdownMenuDefaults.ItemContentPadding
                                        )
                                    }
                                }
                            }

                            AnimatedVisibility(visible = isRerenderingDocs) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    LoadingIndicator(modifier = Modifier.size(18.dp))
                                    Text(
                                        text = stringResource(
                                            R.string.settings_rerendering_banner,
                                            currentProfile.screenWidth,
                                            currentProfile.screenHeight
                                        ),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }

                            HorizontalDivider(
                                modifier = Modifier.padding(vertical = 14.dp),
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                            )

                            val cacheFormatted = formatFileSize(cacheSizeBytes, locale)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = stringResource(R.string.settings_cache_usage_label, cacheFormatted),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(end = 12.dp)
                                )
                                OutlinedButton(
                                    enabled = cacheSizeBytes > 0L,
                                    onClick = {
                                        viewModel.clearAppCache { freed ->
                                            scope.launch {
                                                val freedLabel = formatFileSize(freed, locale)
                                                snackbarHostState.showSnackbar(
                                                    resources.getString(R.string.settings_cache_cleared_toast, freedLabel)
                                                )
                                            }
                                        }
                                    },
                                    shapes = ButtonDefaults.shapes()
                                ) {
                                    Text(stringResource(R.string.settings_clear_cache_btn))
                                }
                            }

                            HorizontalDivider(
                                modifier = Modifier.padding(vertical = 14.dp),
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                            )

                            SettingsSwitchRow(
                                title = stringResource(R.string.settings_debug_dumps_title),
                                description = stringResource(R.string.settings_debug_dumps_desc),
                                checked = debugDumpsEnabled,
                                onCheckedChange = { enabled ->
                                    debugDumpsEnabled = enabled
                                    DebugDumpManager.setDebugDumpEnabled(context, enabled)
                                }
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = stringResource(R.string.settings_debug_dumps_privacy_note),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )

                            Spacer(modifier = Modifier.height(10.dp))
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        withContext(Dispatchers.IO) {
                                            DebugDumpManager.clearAllDumps(context)
                                        }
                                        viewModel.refreshCacheSize()
                                        snackbarHostState.showSnackbar(resources.getString(R.string.settings_debug_dumps_cleared))
                                    }
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .defaultMinSize(minHeight = 48.dp),
                                shapes = ButtonDefaults.shapes(),
                                contentPadding = PaddingValues(vertical = 12.dp)
                            ) {
                                Text(stringResource(R.string.settings_clear_debug_dumps))
                            }

                            HorizontalDivider(
                                modifier = Modifier.padding(vertical = 14.dp),
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = stringResource(R.string.settings_app_version_label),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    text = appVersionName,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}

@Composable
private fun PresetChoiceCard(
    preset: ConversionPreset,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val (titleRes, descRes) = when (preset) {
        ConversionPreset.READING_FOCUS -> R.string.settings_preset_reading_focus to R.string.settings_preset_reading_focus_desc
        ConversionPreset.MAGAZINE -> R.string.settings_preset_magazine to R.string.settings_preset_magazine_desc
        ConversionPreset.ORIGINAL_LAYOUT -> R.string.settings_preset_original to R.string.settings_preset_original_desc
        ConversionPreset.CUSTOM -> R.string.settings_preset_custom to R.string.settings_preset_custom_desc
    }
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
        ),
        modifier = modifier
            .defaultMinSize(minHeight = 76.dp)
            .semantics { this.selected = selected }
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = stringResource(titleRes),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = stringResource(descRes),
                style = MaterialTheme.typography.labelSmall,
                color = if (selected) {
                    MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f)
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun EInkLivePreviewCard(
    renderMode: RenderMode,
    epubFontScaleProvider: () -> Float,
    epubLineHeightProvider: () -> Float,
    epubMarginEmProvider: () -> Float,
    xtchZoomPercent: Int,
    xtchDarkScheme: Boolean,
    xtchLightenDarkPages: Boolean,
    xtchFooterStyle: WebPageXtchRenderer.XtchFooterStyle,
    clampedImageDimProvider: () -> Int,
    jpegQualityProvider: () -> Int,
    modifier: Modifier = Modifier,
    aspectRatio: Float = 480f / 800f
) {
    val epubFontScale = epubFontScaleProvider()
    val epubLineHeight = epubLineHeightProvider()
    val epubMarginEm = epubMarginEmProvider()
    val clampedImageDim = clampedImageDimProvider()
    val jpegQuality = jpegQualityProvider()
    val locale = LocalLocale.current.platformLocale
    val isDarkEInk = renderMode == RenderMode.ORIGINAL_LAYOUT && xtchDarkScheme && !xtchLightenDarkPages
    val paperBg = if (isDarkEInk) Color(0xFF1C1C1E) else Color(0xFFF4F2EC)
    val paperInk = if (isDarkEInk) Color(0xFFE5E5EA) else Color(0xFF1C1C1E)
    val paperMuted = if (isDarkEInk) Color(0xFFAEAEB2) else Color(0xFF5A5852)

    val scale = if (renderMode == RenderMode.ORIGINAL_LAYOUT) {
        (xtchZoomPercent / 100f).coerceIn(0.85f, 1.3f)
    } else {
        epubFontScale.coerceIn(AppSettings.MIN_FONT_SCALE, AppSettings.MAX_FONT_SCALE)
    }
    val horizontalMargin = if (renderMode == RenderMode.READER) {
        (12f + epubMarginEm * 12f).dp
    } else {
        12.dp
    }
    val effectiveLineHeight = if (renderMode == RenderMode.READER) {
        epubLineHeight
    } else {
        1.40f
    }
    val formatLabel = if (renderMode == RenderMode.ORIGINAL_LAYOUT) "XTCH" else "EPUB"
    val lineHeightFormatted = remember(locale, effectiveLineHeight) {
        NumberFormat.getNumberInstance(locale).apply {
            maximumFractionDigits = 2
            minimumFractionDigits = 1
        }.format(effectiveLineHeight)
    }
    val previewA11yDesc = stringResource(
        R.string.settings_a11y_live_preview,
        (scale * 16f).roundToInt(),
        lineHeightFormatted
    )

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clearAndSetSemantics { contentDescription = previewA11yDesc },
        contentAlignment = Alignment.Center
    ) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = paperBg,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier
                .widthIn(max = 220.dp)
                .fillMaxWidth()
                .aspectRatio(aspectRatio.coerceIn(0.45f, 1.0f))
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = horizontalMargin, vertical = 14.dp),
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.settings_preview_sample_heading),
                        color = paperInk,
                        fontSize = (13.5f * scale).sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )

                    // Subtle E-Ink dithered image placeholder
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .clip(RoundedCornerShape(6.dp))
                    ) {
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            drawRect(color = paperInk.copy(alpha = 0.08f))
                            val step = 6.dp.toPx()
                            val dotSize = 1.5.dp.toPx()
                            var y = step / 2f
                            var row = 0
                            while (y < size.height) {
                                var x = if (row % 2 == 0) step / 2f else step
                                while (x < size.width) {
                                    drawRect(
                                        color = paperInk.copy(alpha = 0.22f),
                                        topLeft = Offset(x, y),
                                        size = Size(dotSize, dotSize)
                                    )
                                    x += step
                                }
                                y += step
                                row++
                            }
                        }
                    }

                    Text(
                        text = stringResource(R.string.settings_preview_sample_body),
                        color = paperInk,
                        fontSize = (10f * scale).sp,
                        lineHeight = (10f * scale * effectiveLineHeight).sp,
                        maxLines = 5,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = stringResource(
                            R.string.settings_preview_sample_meta,
                            formatLabel,
                            clampedImageDim,
                            jpegQuality
                        ),
                        color = paperMuted,
                        fontSize = 9.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (renderMode == RenderMode.ORIGINAL_LAYOUT &&
                        xtchFooterStyle != WebPageXtchRenderer.XtchFooterStyle.OFF
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            if (xtchFooterStyle == WebPageXtchRenderer.XtchFooterStyle.PROGRESS_BAR ||
                                xtchFooterStyle == WebPageXtchRenderer.XtchFooterStyle.BOTH
                            ) {
                                Canvas(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(3.dp)
                                ) {
                                    drawRect(color = paperInk.copy(alpha = 0.25f))
                                    drawRect(
                                        color = paperInk,
                                        size = Size(size.width * 0.375f, size.height)
                                    )
                                }
                            }
                            if (xtchFooterStyle == WebPageXtchRenderer.XtchFooterStyle.PAGE_NUMBERS ||
                                xtchFooterStyle == WebPageXtchRenderer.XtchFooterStyle.BOTH
                            ) {
                                Text(
                                    text = stringResource(R.string.settings_sample_page_counter),
                                    color = paperInk,
                                    fontSize = 9.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = if (xtchFooterStyle == WebPageXtchRenderer.XtchFooterStyle.PAGE_NUMBERS) {
                                        Modifier.fillMaxWidth()
                                    } else {
                                        Modifier
                                    },
                                    textAlign = if (xtchFooterStyle == WebPageXtchRenderer.XtchFooterStyle.PAGE_NUMBERS) {
                                        androidx.compose.ui.text.style.TextAlign.Center
                                    } else {
                                        androidx.compose.ui.text.style.TextAlign.End
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsSectionCard(
    title: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    Card(
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmallEmphasized,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.semantics { heading() }
                )
            }
            Spacer(modifier = Modifier.height(10.dp))
            content()
        }
    }
}

@Composable
private fun IsolatedSettingsSlider(
    sliderState: SliderState,
    labelProvider: (Float) -> String,
    onValueChangeFinished: (Float) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier.fillMaxWidth()) {
        SettingsSliderHeader(label = labelProvider(sliderState.value))
        Slider(
            state = sliderState,
            onValueChange = { sliderState.value = it },
            onValueChangeFinished = { onValueChangeFinished(sliderState.value) }
        )
    }
}

@Composable
private fun SettingsSliderHeader(
    label: String,
    modifier: Modifier = Modifier
) {
    Text(
        text = label,
        style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
        fontWeight = FontWeight.Medium,
        modifier = modifier.padding(top = 4.dp)
    )
}

@Composable
private fun SettingsSwitchRow(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .clip(RoundedCornerShape(12.dp))
            .toggleable(
                value = checked,
                role = Role.Switch,
                onValueChange = onCheckedChange
            )
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = null
        )
    }
}
