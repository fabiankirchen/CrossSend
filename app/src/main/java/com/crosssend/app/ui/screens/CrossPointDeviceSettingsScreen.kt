@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class,
    androidx.compose.material3.ExperimentalMaterial3Api::class
)

package com.crosssend.app.ui.screens

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Resources
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.webkit.WebView
import androidx.activity.BackEventCompat
import androidx.activity.compose.PredictiveBackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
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
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberSliderState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.crosssend.app.R
import com.crosssend.app.network.CrossPointFontsInfo
import com.crosssend.app.network.CrossPointSettingItem
import com.crosssend.app.network.CrossPointStatus
import com.crosssend.app.network.RemoteDavItem
import com.crosssend.app.network.WifiConnectionState
import com.crosssend.app.ui.viewmodel.DeviceViewModel
import com.crosssend.app.ui.viewmodel.resolve
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

data class SettingOption(
    val value: String,
    val label: String
)

/**
 * Top-level device management screen for CrossPoint readers, hosting the SD card explorer,
 * reader hardware settings, font upload, and local device Web UI.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun CrossPointDeviceSettingsScreen(
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: DeviceViewModel = viewModel()
) {
    val resources = LocalResources.current
    val snackbarHostState = remember { SnackbarHostState() }

    val connectionState by viewModel.connectionState.collectAsStateWithLifecycle()
    val isSyncing by viewModel.isSyncing.collectAsStateWithLifecycle()
    val isConnected by viewModel.isConnected.collectAsStateWithLifecycle()
    val currentBaseUrl by viewModel.currentBaseUrl.collectAsStateWithLifecycle()
    val apSsid by viewModel.apSsid.collectAsStateWithLifecycle()
    val lanBaseUrl by viewModel.lanBaseUrl.collectAsStateWithLifecycle()
    val status by viewModel.status.collectAsStateWithLifecycle()
    val fontsInfo by viewModel.fontsInfo.collectAsStateWithLifecycle()
    val settingsList by viewModel.settingsList.collectAsStateWithLifecycle()
    val isLoadingSettings by viewModel.isLoadingSettings.collectAsStateWithLifecycle()
    val settingsLoadError by viewModel.settingsLoadError.collectAsStateWithLifecycle()

    val deviceWebUiUrl by viewModel.deviceWebUiUrl.collectAsStateWithLifecycle()

    // SD Card Explorer State
    val currentDirectory by viewModel.currentDirectory.collectAsStateWithLifecycle()
    val remoteFiles by viewModel.remoteFiles.collectAsStateWithLifecycle()
    val isLoadingFiles by viewModel.isLoadingFiles.collectAsStateWithLifecycle()
    val fileLoadError by viewModel.fileLoadError.collectAsStateWithLifecycle()
    val isUploadingFile by viewModel.isUploadingFile.collectAsStateWithLifecycle()
    val isDownloadingFile by viewModel.isDownloadingFile.collectAsStateWithLifecycle()
    val downloadingFilePath by viewModel.downloadingFilePath.collectAsStateWithLifecycle()
    val isUploadingFont by viewModel.isUploadingFont.collectAsStateWithLifecycle()

    LaunchedEffect(viewModel) {
        viewModel.uiEvents.collect { message ->
            snackbarHostState.showSnackbar(message.resolve(resources))
        }
    }

    // true = Reader Settings & Plugins (default), false = SD Card Explorer
    var showSettings by rememberSaveable { mutableStateOf(true) }
    var activeDeviceWebView by remember { mutableStateOf<WebView?>(null) }

    var pendingFontUri by remember { mutableStateOf<Uri?>(null) }
    var pendingFontFileName by rememberSaveable { mutableStateOf("") }
    var pendingFontFamily by rememberSaveable { mutableStateOf("") }
    var itemToDelete by remember { mutableStateOf<RemoteDavItem?>(null) }
    var showAddressDialog by rememberSaveable { mutableStateOf(false) }
    var addressInputText by rememberSaveable { mutableStateOf(lanBaseUrl) }
    var ssidInputText by rememberSaveable { mutableStateOf(apSsid) }
    var addressInputError by rememberSaveable { mutableStateOf(false) }

    val sleepScreenPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            viewModel.uploadSleepScreen(uri)
        }
    }

    val uploadPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            viewModel.uploadFileToCurrentDir(uri)
        }
    }

    val fontPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            viewModel.resolveSafeFontFileName(uri) { safeFontName ->
                if (safeFontName != null) {
                    pendingFontUri = uri
                    pendingFontFileName = safeFontName
                    pendingFontFamily = safeFontName.substringBeforeLast('.')
                }
            }
        }
    }

    LaunchedEffect(isConnected, currentBaseUrl, showSettings) {
        if (isConnected) {
            if (showSettings) {
                viewModel.loadDeviceData()
            } else {
                viewModel.loadDirectory(currentDirectory)
            }
        }
    }

    var backProgress by remember { mutableFloatStateOf(0f) }

    // 1. Predictive Back for Device Web-UI
    PredictiveBackHandler(enabled = deviceWebUiUrl != null) { progress: Flow<BackEventCompat> ->
        try {
            progress.collect { event ->
                if (activeDeviceWebView?.canGoBack() != true) {
                    backProgress = event.progress
                }
            }
            if (activeDeviceWebView?.canGoBack() == true) {
                activeDeviceWebView?.goBack()
            } else {
                viewModel.closeDeviceWebUi()
            }
        } catch (_: CancellationException) {
            backProgress = 0f
        } finally {
            backProgress = 0f
        }
    }

    // 2. Predictive Back inside subfolders of SD-Card Explorer
    PredictiveBackHandler(
        enabled = deviceWebUiUrl == null && !showAddressDialog && !showSettings && currentDirectory != "/" && currentDirectory.isNotBlank()
    ) { progress: Flow<BackEventCompat> ->
        try {
            progress.collect { event -> backProgress = event.progress }
            viewModel.navigateUpDirectory()
        } catch (_: CancellationException) {
            backProgress = 0f
        } finally {
            backProgress = 0f
        }
    }

    // 3. Predictive Back on SD-Card Explorer root returns to Reader tab
    PredictiveBackHandler(
        enabled = deviceWebUiUrl == null && !showAddressDialog && !showSettings && (currentDirectory == "/" || currentDirectory.isBlank())
    ) { progress: Flow<BackEventCompat> ->
        try {
            progress.collect { event -> backProgress = event.progress }
            showSettings = true
        } catch (_: CancellationException) {
            backProgress = 0f
        } finally {
            backProgress = 0f
        }
    }

    val isSubpageActive = deviceWebUiUrl != null
    val effectsFloatSpec = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    val spatialOffsetSpec = MaterialTheme.motionScheme.defaultSpatialSpec<IntOffset>()

    Scaffold(
        modifier = modifier,
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            Column {
                TopAppBar(
                    windowInsets = TopAppBarDefaults.windowInsets.union(
                        androidx.compose.foundation.layout.WindowInsets.displayCutout.only(
                            androidx.compose.foundation.layout.WindowInsetsSides.Horizontal
                        )
                    ),
                    title = {
                        val activeWebUi = deviceWebUiUrl
                        val title = when {
                            activeWebUi != null -> stringResource(R.string.dev_title_web_ui)
                            showSettings -> stringResource(R.string.dev_title_device_settings)
                            else -> stringResource(R.string.dev_title_sd_card)
                        }
                        val subtitle = when {
                            activeWebUi != null -> activeWebUi.removePrefix("http://")
                            showSettings -> if (isConnected) currentBaseUrl.removePrefix("http://") else stringResource(R.string.status_disconnected)
                            else -> if (currentDirectory.isBlank() || currentDirectory == "/") "/" else currentDirectory
                        }
                        AnimatedContent(
                            targetState = title to subtitle,
                            transitionSpec = {
                                (fadeIn(animationSpec = effectsFloatSpec) +
                                    slideInVertically(animationSpec = spatialOffsetSpec) { it / 3 })
                                    .togetherWith(
                                        fadeOut(animationSpec = effectsFloatSpec) +
                                            slideOutVertically(animationSpec = spatialOffsetSpec) { -it / 3 }
                                    )
                            },
                            label = "TopAppBarTitle"
                        ) { (currentTitle, currentSubtitle) ->
                            Column {
                                Text(
                                    text = currentTitle,
                                    fontWeight = FontWeight.Bold,
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = currentSubtitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    },
                    navigationIcon = {
                        IconButton(
                            onClick = {
                                when {
                                    deviceWebUiUrl != null -> {
                                        if (activeDeviceWebView?.canGoBack() == true) {
                                            activeDeviceWebView?.goBack()
                                        } else {
                                            viewModel.closeDeviceWebUi()
                                        }
                                    }
                                    !showSettings && currentDirectory != "/" && currentDirectory.isNotBlank() -> {
                                        viewModel.navigateUpDirectory()
                                    }
                                    !showSettings -> showSettings = true
                                    else -> onNavigateBack()
                                }
                            },
                            modifier = Modifier.minimumInteractiveComponentSize()
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = stringResource(R.string.dev_action_back)
                            )
                        }
                    },
                    actions = {
                        when {
                            deviceWebUiUrl != null -> {
                                IconButton(
                                    onClick = { activeDeviceWebView?.reload() },
                                    modifier = Modifier.minimumInteractiveComponentSize()
                                ) {
                                    Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.dev_action_refresh))
                                }
                            }
                            showSettings -> {
                                IconButton(
                                    onClick = { viewModel.loadDeviceData() },
                                    modifier = Modifier.minimumInteractiveComponentSize()
                                ) {
                                    Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.dev_action_refresh))
                                }
                            }
                            else -> {
                                IconButton(
                                    onClick = { viewModel.loadDirectory(currentDirectory) },
                                    modifier = Modifier.minimumInteractiveComponentSize()
                                ) {
                                    Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.dev_action_refresh))
                                }
                            }
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surface
                    )
                )

                if (isConnected && !isSubpageActive) {
                    PrimaryTabRow(
                        selectedTabIndex = if (showSettings) 0 else 1,
                        containerColor = MaterialTheme.colorScheme.surface
                    ) {
                        Tab(
                            selected = showSettings,
                            onClick = {
                                if (!showSettings) {
                                    showSettings = true
                                }
                            },
                            text = { Text(stringResource(R.string.dev_tab_settings), fontWeight = FontWeight.SemiBold) }
                        )
                        Tab(
                            selected = !showSettings,
                            onClick = {
                                if (showSettings) {
                                    showSettings = false
                                }
                            },
                            text = { Text(stringResource(R.string.dev_tab_files), fontWeight = FontWeight.SemiBold) }
                        )
                    }
                }

                AnimatedVisibility(visible = isSyncing) {
                    LinearWavyProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
        },
        floatingActionButton = {
            if (!showSettings && !isSubpageActive && isConnected) {
                ExtendedFloatingActionButton(
                    onClick = { if (!isUploadingFile) uploadPickerLauncher.launch("*/*") },
                    icon = {
                        if (isUploadingFile) {
                            CircularWavyProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        } else {
                            Icon(Icons.Default.UploadFile, contentDescription = null)
                        }
                    },
                    text = {
                        Text(
                            if (isUploadingFile) stringResource(R.string.dev_uploading) else stringResource(R.string.dev_upload_file),
                            fontWeight = FontWeight.SemiBold
                        )
                    },
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    shape = RoundedCornerShape(16.dp)
                )
            }
        }
    ) { paddingValues ->
        val activeDestinationKey = when {
            deviceWebUiUrl != null -> "WEB_UI"
            showSettings -> "SETTINGS"
            else -> "FILES"
        }

        AnimatedContent(
            targetState = activeDestinationKey,
            transitionSpec = {
                (fadeIn(effectsFloatSpec) + slideInHorizontally(spatialOffsetSpec) { it / 10 })
                    .togetherWith(
                        fadeOut(effectsFloatSpec) + slideOutHorizontally(spatialOffsetSpec) { -it / 10 }
                    )
            },
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .graphicsLayer {
                    val scale = 1f - (backProgress * 0.03f)
                    scaleX = scale
                    scaleY = scale
                },
            label = "DeviceDestinationTransition"
        ) { destination ->
            when (destination) {
                "FILES" -> {
                    FileExplorerTab(
                        currentPath = currentDirectory,
                        items = remoteFiles,
                        isLoading = isLoadingFiles,
                        isDownloading = isDownloadingFile,
                        downloadingFilePath = downloadingFilePath,
                        isConnected = isConnected,
                        connectionState = connectionState,
                        onNavigateTo = { path -> viewModel.loadDirectory(path) },
                        onDownloadRequested = { item -> viewModel.downloadRemoteItem(item) },
                        onDeleteRequested = { item -> itemToDelete = item },
                        onConnect = { viewModel.connectOrDiscover() },
                        onDirectHotspotConnect = { viewModel.connectToHotspot() },
                        onCancel = { viewModel.cancelConnectionAttempt() },
                        fileLoadError = fileLoadError,
                        onRetry = { viewModel.loadDirectory(currentDirectory) },
                        onChangeAddress = {
                            addressInputText = lanBaseUrl
                            ssidInputText = apSsid
                            addressInputError = false
                            showAddressDialog = true
                        },
                        onCreateDirectory = { newDir -> viewModel.createDirectory(newDir) }
                    )
                }

                "SETTINGS" -> {
                    NativeSettingsView(
                        isConnected = isConnected,
                        connectionState = connectionState,
                        currentBaseUrl = currentBaseUrl,
                        onSaveQuickAddress = { newUrl, onResult -> viewModel.updateQuickLanAddress(newUrl, onResult) },
                        status = status,
                        fontsInfo = fontsInfo,
                        settingsList = settingsList,
                        isLoading = isLoadingSettings,
                        settingsLoadError = settingsLoadError,
                        onRetrySettings = { viewModel.loadDeviceData() },
                        onNavigateToExplorer = { path ->
                            showSettings = false
                            viewModel.loadDirectory(path)
                        },
                        onUpdateSetting = { key, newValue, label -> viewModel.updateSetting(key, newValue, label) },
                        onConnect = { viewModel.connectOrDiscover() },
                        onDirectHotspotConnect = { viewModel.connectToHotspot() },
                        onCancel = { viewModel.cancelConnectionAttempt() },
                        onOpenDeviceWebUi = { viewModel.openDeviceWebUi() },
                        onOpenPluginsWebUi = { viewModel.openDeviceWebUi("/plugins") },
                        onChangeAddress = {
                            addressInputText = lanBaseUrl
                            ssidInputText = apSsid
                            addressInputError = false
                            showAddressDialog = true
                        },
                        isUploadingFont = isUploadingFont,
                        onUploadFont = { fontPickerLauncher.launch("*/*") },
                        onUploadSleepScreen = { sleepScreenPickerLauncher.launch("image/*") }
                    )
                }

                "WEB_UI" -> {
                    deviceWebUiUrl?.let { url ->
                        DeviceWebUiSubpage(
                            webUiUrl = url,
                            onWebViewCreated = { activeDeviceWebView = it }
                        )
                    }
                }
            }
        }
    }

    // Vector Font Family Name Dialog
    pendingFontUri?.let { fontUri ->
        AlertDialog(
            onDismissRequest = { pendingFontUri = null },
            modifier = Modifier.imePadding(),
            title = { Text(stringResource(R.string.dev_font_dialog_title), fontWeight = FontWeight.Bold) },
            text = {
                OutlinedTextField(
                    value = pendingFontFamily,
                    onValueChange = { pendingFontFamily = it },
                    label = { Text(stringResource(R.string.dev_font_family_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val fileName = pendingFontFileName
                        val family = pendingFontFamily.trim().ifBlank { fileName.substringBeforeLast('.') }
                        pendingFontUri = null
                        viewModel.uploadFont(fontUri, fileName, family)
                    },
                    shapes = ButtonDefaults.shapes()
                ) {
                    Text(stringResource(R.string.dev_btn_upload_font))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingFontUri = null },
                    shapes = ButtonDefaults.shapes()
                ) {
                    Text(stringResource(R.string.dev_btn_cancel))
                }
            }
        )
    }

    // Quick Address & Wi-Fi Change Dialog
    if (showAddressDialog) {
        AlertDialog(
            onDismissRequest = { showAddressDialog = false },
            modifier = Modifier.imePadding(),
            title = { Text(stringResource(R.string.dev_dialog_wifi_title), fontWeight = FontWeight.Bold) },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                ) {
                    Text(
                        text = stringResource(R.string.dev_dialog_wifi_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(12.dp))

                    OutlinedTextField(
                        value = ssidInputText,
                        onValueChange = { ssidInputText = it },
                        label = { Text(stringResource(R.string.dev_label_wifi_ssid)) },
                        placeholder = { Text(stringResource(R.string.dev_placeholder_wifi_ssid)) },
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
                            selected = ssidInputText == "Cross",
                            onClick = { ssidInputText = "Cross" },
                            label = { Text(stringResource(R.string.conn_chip_cross_universal)) }
                        )
                        FilterChip(
                            selected = ssidInputText == "CrossPlay",
                            onClick = { ssidInputText = "CrossPlay" },
                            label = { Text(stringResource(R.string.conn_chip_crossplay)) }
                        )
                        FilterChip(
                            selected = ssidInputText == "CrossPoint",
                            onClick = { ssidInputText = "CrossPoint" },
                            label = { Text(stringResource(R.string.conn_chip_crosspoint)) }
                        )
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    OutlinedTextField(
                        value = addressInputText,
                        onValueChange = {
                            addressInputText = it
                            addressInputError = false
                        },
                        label = { Text(stringResource(R.string.dev_label_device_address)) },
                        placeholder = { Text(stringResource(R.string.dev_placeholder_device_address)) },
                        isError = addressInputError,
                        supportingText = if (addressInputError) {
                            { Text(stringResource(R.string.device_error_invalid_address)) }
                        } else {
                            null
                        },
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
                            selected = addressInputText.contains("crossplay.local"),
                            onClick = {
                                addressInputText = "http://crossplay.local"
                                addressInputError = false
                            },
                            label = { Text("crossplay.local") }
                        )
                        FilterChip(
                            selected = addressInputText.contains("crosspoint.local"),
                            onClick = {
                                addressInputText = "http://crosspoint.local"
                                addressInputError = false
                            },
                            label = { Text("crosspoint.local") }
                        )
                        FilterChip(
                            selected = addressInputText.contains("192.168.4.1"),
                            onClick = {
                                addressInputText = "http://192.168.4.1"
                                addressInputError = false
                            },
                            label = { Text(stringResource(R.string.conn_chip_ap_ip)) }
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.updateConnectionConfig(ssidInputText, addressInputText) { valid ->
                            if (valid) {
                                addressInputError = false
                                showAddressDialog = false
                                if (showSettings) {
                                    viewModel.loadDeviceData()
                                } else {
                                    viewModel.loadDirectory(currentDirectory)
                                }
                            } else {
                                addressInputError = true
                            }
                        }
                    },
                    shapes = ButtonDefaults.shapes()
                ) {
                    Text(stringResource(R.string.dev_btn_save))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showAddressDialog = false },
                    shapes = ButtonDefaults.shapes()
                ) {
                    Text(stringResource(R.string.dev_btn_cancel))
                }
            }
        )
    }

    // Delete Confirmation Dialog for File Explorer
    itemToDelete?.let { item ->
        AlertDialog(
            onDismissRequest = { itemToDelete = null },
            title = { Text(stringResource(R.string.dev_delete_dialog_title)) },
            text = { Text(stringResource(R.string.dev_delete_dialog_msg, item.name)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.deleteRemoteItem(item)
                        itemToDelete = null
                    }
                ) {
                    Text(stringResource(R.string.dev_action_delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { itemToDelete = null }) {
                    Text(stringResource(R.string.dev_btn_cancel))
                }
            }
        )
    }
}

@Composable
internal fun CrossPointConnectionCard(
    connectionState: WifiConnectionState,
    onConnect: () -> Unit,
    onDirectHotspotConnect: () -> Unit,
    onChangeAddress: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val isConnecting = connectionState is WifiConnectionState.ConnectingToAp ||
        connectionState is WifiConnectionState.SearchingOnLan
    val errorState = connectionState as? WifiConnectionState.Error
    var localNetworkGranted by remember {
        mutableStateOf(
            Build.VERSION.SDK_INT < 37 ||
                context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED
        )
    }
    androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
        val currentGranted = Build.VERSION.SDK_INT < 37 ||
            context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED
        val becameGranted = !localNetworkGranted && currentGranted
        localNetworkGranted = currentGranted
        if (becameGranted) {
            onConnect()
        }
        onPauseOrDispose {}
    }
    val localNetworkPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        localNetworkGranted = granted
        if (granted) {
            onConnect()
        }
    }

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Surface(
                shape = CircleShape,
                color = if (errorState != null) {
                    MaterialTheme.colorScheme.errorContainer
                } else {
                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f)
                },
                modifier = Modifier.size(56.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = if (errorState != null) Icons.Default.Error else Icons.Default.Wifi,
                        contentDescription = null,
                        modifier = Modifier.size(28.dp),
                        tint = if (errorState != null) {
                            MaterialTheme.colorScheme.onErrorContainer
                        } else {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        }
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            Text(
                text = if (errorState != null) {
                    stringResource(R.string.dev_connection_failed)
                } else {
                    stringResource(R.string.dev_not_connected_title)
                },
                style = MaterialTheme.typography.titleMediumEmphasized,
                color = MaterialTheme.colorScheme.onSurface
            )

            Spacer(modifier = Modifier.height(6.dp))

            if (Build.VERSION.SDK_INT >= 37 && !localNetworkGranted) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 10.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite }
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.dev_local_network_permission_title),
                            style = MaterialTheme.typography.labelLargeEmphasized,
                            color = MaterialTheme.colorScheme.onTertiaryContainer
                        )
                        Text(
                            text = stringResource(R.string.dev_local_network_permission_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onTertiaryContainer
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            FilledTonalButton(
                                onClick = {
                                    localNetworkPermissionLauncher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
                                },
                                shapes = ButtonDefaults.shapes()
                            ) {
                                Text(stringResource(R.string.dev_local_network_permission_btn))
                            }
                            TextButton(
                                onClick = {
                                    val intent = Intent(
                                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                        Uri.fromParts("package", context.packageName, null)
                                    )
                                    context.startActivity(intent)
                                }
                            ) {
                                Text(stringResource(R.string.dev_local_network_open_settings_btn))
                            }
                        }
                    }
                }
            }

            if (errorState != null) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { liveRegion = LiveRegionMode.Polite }
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        Icon(
                            imageVector = Icons.Default.Error,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier
                                .padding(top = 2.dp)
                                .size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = errorState.message.ifBlank { stringResource(R.string.wifi_error_connection) },
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                            Text(
                                text = stringResource(R.string.dev_error_troubleshooting_steps),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.85f)
                            )
                        }
                    }
                }
            } else {
                Text(
                    text = stringResource(R.string.dev_not_connected_desc),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
            }

            Spacer(modifier = Modifier.height(20.dp))

            if (isConnecting) {
                val statusText = if (connectionState is WifiConnectionState.SearchingOnLan) {
                    stringResource(R.string.dev_status_searching_lan)
                } else {
                    stringResource(R.string.dev_status_connecting_hotspot)
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f),
                            shape = RoundedCornerShape(12.dp)
                        )
                        .padding(14.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    LoadingIndicator(
                        modifier = Modifier.size(20.dp),
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))

                OutlinedButton(
                    onClick = onCancel,
                    modifier = Modifier.fillMaxWidth(),
                    shapes = ButtonDefaults.shapes()
                ) {
                    Icon(Icons.Default.Close, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.dev_btn_cancel))
                }
            } else {
                Button(
                    onClick = onConnect,
                    modifier = Modifier.fillMaxWidth(),
                    shapes = ButtonDefaults.shapes()
                ) {
                    Icon(Icons.Default.Wifi, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.dev_btn_auto_connect))
                }

                Spacer(modifier = Modifier.height(8.dp))

                OutlinedButton(
                    onClick = onDirectHotspotConnect,
                    modifier = Modifier.fillMaxWidth(),
                    shapes = ButtonDefaults.shapes()
                ) {
                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.dev_btn_direct_hotspot))
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            TextButton(
                onClick = onChangeAddress,
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Default.Tune, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(stringResource(R.string.dev_btn_customize_connection))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NativeSettingsView(
    isConnected: Boolean,
    connectionState: WifiConnectionState,
    currentBaseUrl: String,
    onSaveQuickAddress: (String, (Boolean) -> Unit) -> Unit,
    status: CrossPointStatus?,
    fontsInfo: CrossPointFontsInfo?,
    settingsList: List<CrossPointSettingItem>,
    isLoading: Boolean,
    settingsLoadError: String?,
    onRetrySettings: () -> Unit,
    onNavigateToExplorer: (String) -> Unit,
    onUpdateSetting: (String, Any, String?) -> Unit,
    onConnect: () -> Unit,
    onDirectHotspotConnect: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenDeviceWebUi: () -> Unit = {},
    onOpenPluginsWebUi: () -> Unit = {},
    onChangeAddress: () -> Unit = {},
    isUploadingFont: Boolean = false,
    onUploadFont: () -> Unit = {},
    onUploadSleepScreen: () -> Unit = {}
) {
    val resources = LocalResources.current

    var settingToPick by remember { mutableStateOf<Pair<CrossPointSettingItem, List<SettingOption>>?>(null) }
    var settingToEdit by remember { mutableStateOf<CrossPointSettingItem?>(null) }
    var editValueText by rememberSaveable { mutableStateOf("") }
    var showPasswordText by rememberSaveable { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        if (!isConnected) {
            CrossPointConnectionCard(
                connectionState = connectionState,
                onConnect = onConnect,
                onDirectHotspotConnect = onDirectHotspotConnect,
                onChangeAddress = onChangeAddress,
                onCancel = onCancel
            )
        } else {
            DeviceStatusAndAddressCard(
                currentBaseUrl = currentBaseUrl,
                status = status,
                onSaveQuickAddress = onSaveQuickAddress,
                onOpenDeviceWebUi = onOpenDeviceWebUi
            )
        }

        // Categorized Settings Cards (keep existing settings visible during refreshes)
        if (isLoading && settingsList.isEmpty()) {
            Box(modifier = Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                LoadingIndicator(modifier = Modifier.size(36.dp))
            }
        } else if (settingsLoadError != null && settingsList.isEmpty()) {
            Card(
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(
                        imageVector = Icons.Default.Error,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.size(28.dp)
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.dev_settings_load_error),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    FilledTonalButton(
                        onClick = onRetrySettings,
                        shapes = ButtonDefaults.shapes(),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.onErrorContainer,
                            contentColor = MaterialTheme.colorScheme.errorContainer
                        )
                    ) {
                        Text(stringResource(R.string.dev_btn_retry))
                    }
                }
            }
        } else if (settingsList.isNotEmpty()) {
            val categorized = remember(settingsList, resources) {
                categorizeSettings(settingsList, resources)
            }

            categorized.forEach { (categoryTitle, items) ->
                Card(
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = categoryTitle,
                            style = MaterialTheme.typography.titleSmallEmphasized,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.semantics { heading() }
                        )
                        Spacer(modifier = Modifier.height(8.dp))

                        items.forEachIndexed { index, setting ->
                            SettingItemRow(
                                setting = setting,
                                resources = resources,
                                onUpdateSetting = { key, newVal ->
                                    onUpdateSetting(key, newVal, localizeSettingName(setting.name, resources))
                                },
                                onRequestPick = { s, opts -> settingToPick = s to opts },
                                onRequestEdit = { s ->
                                    settingToEdit = s
                                    editValueText = if (s.value.toString() == "null") "" else s.value.toString()
                                    showPasswordText = false
                                }
                            )
                            if (index < items.size - 1) {
                                HorizontalDivider(
                                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.2f),
                                    modifier = Modifier.padding(vertical = 4.dp)
                                )
                            }
                        }
                    }
                }
            }
        }

        // Sleep Screen BMP Card (per A3)
        if (isConnected) {
            Card(
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.Image,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.dev_sleepscreen_section_title),
                            style = MaterialTheme.typography.titleSmallEmphasized,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.semantics { heading() }
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = stringResource(R.string.dev_sleepscreen_section_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    FilledTonalButton(
                        onClick = onUploadSleepScreen,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.Image, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.dev_sleepscreen_btn_choose))
                    }
                }
            }
        }

        // SD-Plugins Card (via CrossPoint /plugins Web-UI)
        Card(
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Default.Extension,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.dev_plugins_section_title),
                        style = MaterialTheme.typography.titleSmallEmphasized,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.semantics { heading() }
                    )
                }

                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = stringResource(R.string.dev_plugins_webui_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(12.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FilledTonalButton(
                        onClick = onOpenPluginsWebUi,
                        enabled = isConnected,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.dev_btn_open_plugins_webui),
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    OutlinedButton(
                        onClick = { onNavigateToExplorer("/plugins") },
                        enabled = isConnected,
                        shapes = ButtonDefaults.shapes()
                    ) {
                        Text(stringResource(R.string.dev_btn_files), style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }

        // Fonts Card (CrossPoint v2.0+: .cpfont on all devices, TTF/OTF/TTC when vectorFonts == true)
        if (isConnected && (fontsInfo?.supported == true || status?.vectorFonts == true)) {
            Card(
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Default.UploadFile,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.dev_fonts_section_title),
                                style = MaterialTheme.typography.titleSmallEmphasized,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.semantics { heading() }
                            )
                        }
                        Surface(
                            shape = MaterialTheme.shapes.extraSmall,
                            color = MaterialTheme.colorScheme.primaryContainer
                        ) {
                            Text(
                                text = "v2.0",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = stringResource(R.string.dev_fonts_section_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    val installedFamilies = fontsInfo?.families.orEmpty()
                    if (installedFamilies.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = stringResource(R.string.dev_fonts_installed_label),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            installedFamilies.forEach { family ->
                                SuggestionChip(
                                    onClick = {},
                                    enabled = false,
                                    label = {
                                        Text(
                                            text = family,
                                            style = MaterialTheme.typography.labelSmall,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                )
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    FilledTonalButton(
                        onClick = onUploadFont,
                        enabled = !isUploadingFont,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        if (isUploadingFont) {
                            CircularWavyProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                color = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.dev_btn_uploading_font))
                        } else {
                            Icon(Icons.Default.UploadFile, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.dev_btn_upload_font))
                        }
                    }
                }
            }
        }
    }

    // Single-Choice Option Picker Dialog
    settingToPick?.let { (setting, options) ->
        val currentStrVal = setting.value.toString().trim()

        AlertDialog(
            onDismissRequest = { settingToPick = null },
            title = { Text(localizeSettingName(setting.name, resources), fontWeight = FontWeight.Bold) },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                ) {
                    options.forEach { opt ->
                        val isSelected = opt.value.equals(currentStrVal, ignoreCase = true) ||
                            opt.label.equals(currentStrVal, ignoreCase = true)

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = 48.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .selectable(
                                    selected = isSelected,
                                    role = androidx.compose.ui.semantics.Role.RadioButton,
                                    onClick = {
                                        val outVal: Any = if (setting.value is Number) {
                                            opt.value.toIntOrNull() ?: opt.value
                                        } else {
                                            opt.value
                                        }
                                        onUpdateSetting(setting.key, outVal, localizeSettingName(setting.name, resources))
                                        settingToPick = null
                                    }
                                )
                                .padding(horizontal = 8.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = isSelected,
                                onClick = null
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Text(
                                text = opt.label,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { settingToPick = null }) {
                    Text(stringResource(R.string.dev_btn_cancel))
                }
            }
        )
    }

    // Text Input Dialog (Username, Password, URL, Device Name)
    settingToEdit?.let { setting ->
        val isPassword = isSensitiveSettingKey(setting.key)

        AlertDialog(
            onDismissRequest = { settingToEdit = null },
            modifier = Modifier.imePadding(),
            title = { Text(localizeSettingName(setting.name, resources), fontWeight = FontWeight.Bold) },
            text = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    OutlinedTextField(
                        value = editValueText,
                        onValueChange = { editValueText = it },
                        label = { Text(localizeSettingName(setting.name, resources)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        visualTransformation = if (isPassword && !showPasswordText) PasswordVisualTransformation() else VisualTransformation.None,
                        keyboardOptions = if (isPassword) KeyboardOptions(keyboardType = KeyboardType.Password) else KeyboardOptions.Default,
                        trailingIcon = if (isPassword) {
                            {
                                IconButton(
                                    onClick = { showPasswordText = !showPasswordText },
                                    shapes = IconButtonDefaults.shapes(),
                                    modifier = Modifier.minimumInteractiveComponentSize()
                                ) {
                                    Icon(
                                        imageVector = if (showPasswordText) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                        contentDescription = LocalResources.current.getString(
                                            if (showPasswordText) R.string.device_hide_password else R.string.device_show_password
                                        )
                                    )
                                }
                            }
                        } else {
                            null
                        }
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onUpdateSetting(setting.key, editValueText.trim(), localizeSettingName(setting.name, resources))
                        settingToEdit = null
                    },
                    shapes = ButtonDefaults.shapes()
                ) {
                    Text(stringResource(R.string.dev_btn_save))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { settingToEdit = null },
                    shapes = ButtonDefaults.shapes()
                ) {
                    Text(stringResource(R.string.dev_btn_cancel))
                }
            }
        )
    }
}

@Composable
private fun DeviceStatusAndAddressCard(
    currentBaseUrl: String,
    status: CrossPointStatus?,
    onSaveQuickAddress: (String, (Boolean) -> Unit) -> Unit,
    onOpenDeviceWebUi: () -> Unit,
    modifier: Modifier = Modifier
) {
    val resources = LocalResources.current
    var addressFieldText by rememberSaveable(currentBaseUrl) { mutableStateOf(currentBaseUrl) }
    var addressFieldError by rememberSaveable(currentBaseUrl) { mutableStateOf(false) }

    Card(
        modifier = modifier,
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.dev_status_connected),
                        fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.titleMedium
                    )
                }

                status?.batteryPercent?.let { bat ->
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant
                    ) {
                        Text(
                            text = stringResource(R.string.dev_status_battery, bat),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            OutlinedTextField(
                value = addressFieldText,
                onValueChange = {
                    addressFieldText = it
                    addressFieldError = false
                },
                label = { Text(stringResource(R.string.dev_label_device_address)) },
                isError = addressFieldError,
                supportingText = if (addressFieldError) {
                    { Text(stringResource(R.string.device_error_invalid_address)) }
                } else {
                    null
                },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(
                    onDone = {
                        onSaveQuickAddress(addressFieldText) { ok -> addressFieldError = !ok }
                    }
                ),
                trailingIcon = {
                    IconButton(
                        onClick = {
                            onSaveQuickAddress(addressFieldText) { ok -> addressFieldError = !ok }
                        },
                        shapes = IconButtonDefaults.shapes(),
                        modifier = Modifier.minimumInteractiveComponentSize()
                    ) {
                        Icon(
                            imageVector = Icons.Default.Check,
                            contentDescription = resources.getString(R.string.dev_btn_save)
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = currentBaseUrl == "http://crosspoint.local",
                    onClick = {
                        addressFieldText = "http://crosspoint.local"
                        onSaveQuickAddress("http://crosspoint.local") { ok -> addressFieldError = !ok }
                    },
                    label = { Text("crosspoint.local") }
                )
                FilterChip(
                    selected = currentBaseUrl == "http://192.168.4.1",
                    onClick = {
                        addressFieldText = "http://192.168.4.1"
                        onSaveQuickAddress("http://192.168.4.1") { ok -> addressFieldError = !ok }
                    },
                    label = { Text(stringResource(R.string.conn_chip_ap_ip)) }
                )
            }

            if (status != null) {
                Spacer(modifier = Modifier.height(10.dp))
                if (!status.deviceModel.isNullOrBlank()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(stringResource(R.string.dev_label_detected_model), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(status.deviceModel, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(stringResource(R.string.dev_label_wifi_mode), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(status.wifiMode, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                }
                if (status.firmwareVersion != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(stringResource(R.string.dev_label_firmware), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(status.firmwareVersion, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                    }
                }
                if (status.freeHeap > 0) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(stringResource(R.string.dev_label_free_memory), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(
                            com.crosssend.app.util.formatFileSize(status.freeHeap, LocalLocale.current.platformLocale),
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
            OutlinedButton(
                onClick = onOpenDeviceWebUi,
                shapes = ButtonDefaults.shapes(),
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = null)
                Spacer(modifier = Modifier.width(8.dp))
                Text(stringResource(R.string.dev_btn_open_web_ui))
            }
        }
    }
}

@Composable
private fun SettingItemRow(
    setting: CrossPointSettingItem,
    resources: Resources,
    onUpdateSetting: (String, Any) -> Unit,
    onRequestPick: (CrossPointSettingItem, List<SettingOption>) -> Unit,
    onRequestEdit: (CrossPointSettingItem) -> Unit,
    modifier: Modifier = Modifier
) {
    // 1. Boolean Switch
    if (isBooleanSetting(setting)) {
        val isChecked = parseBooleanValue(setting.value)
        val haptic = LocalHapticFeedback.current
        Row(
            modifier = modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 48.dp)
                .clip(RoundedCornerShape(8.dp))
                .toggleable(
                    value = isChecked,
                    role = Role.Switch,
                    onValueChange = { checked ->
                        haptic.performHapticFeedback(
                            if (checked) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff
                        )
                        val outVal: Any = when {
                            setting.options.size == 2 && setting.value is Number -> if (checked) 1 else 0
                            setting.value is Boolean -> checked
                            setting.value is Number || setting.value.toString() == "0" || setting.value.toString() == "1" -> if (checked) 1 else 0
                            else -> checked
                        }
                        onUpdateSetting(setting.key, outVal)
                    }
                )
                .padding(vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                Text(
                    text = localizeSettingName(setting.name, resources),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium
                )
            }
            Switch(
                checked = isChecked,
                onCheckedChange = null
            )
        }
        return
    }

    // 2. Option Picker
    val options = resolveSettingOptions(setting, resources)
    if (!options.isNullOrEmpty()) {
        val currentStr = setting.value.toString().trim()
        val matchingOpt = options.firstOrNull { it.value.equals(currentStr, ignoreCase = true) }
        val displayLabel = matchingOpt?.label ?: getSettingDisplayLabel(setting, resources)

        Row(
            modifier = modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 48.dp)
                .clip(RoundedCornerShape(8.dp))
                .clickable { onRequestPick(setting, options) }
                .padding(vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = localizeSettingName(setting.name, resources),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f).padding(end = 8.dp)
            )

            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f),
                modifier = Modifier.widthIn(max = 176.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = displayLabel,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Icon(
                        imageVector = Icons.Default.ArrowDropDown,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }
        return
    }

    // 3. Number Slider
    val isNumber = setting.type == "value" || setting.type == "int" ||
        ((setting.value is Number || setting.value.toString().toIntOrNull() != null) && !isBooleanSetting(setting) && setting.options.isEmpty())

    if (isNumber) {
        val rawNum = (setting.value as? Number)?.toFloat() ?: setting.value.toString().toFloatOrNull() ?: 0f
        val minVal = setting.min?.toFloat() ?: 0f
        val maxVal = setting.max?.toFloat() ?: rawNum.coerceAtLeast(100f)
        val safeMax = if (maxVal > minVal) maxVal else minVal + 1f
        val stepVal = setting.step?.toFloat() ?: 1f
        val isFractionalStep = stepVal > 0f && abs(stepVal - stepVal.roundToInt()) > 0.001f
        val steps = if (stepVal > 0f) (((safeMax - minVal) / stepVal).toInt() - 1).coerceAtLeast(0) else 0
        val coercedVal = rawNum.coerceIn(minVal, safeMax)
        val sliderState = key(setting.key, minVal, safeMax, steps) {
            rememberSliderState(
                value = coercedVal,
                steps = steps,
                trackRange = minVal..safeMax
            )
        }
        LaunchedEffect(coercedVal) {
            if (abs(sliderState.value - coercedVal) > 0.001f) {
                sliderState.value = coercedVal
            }
        }

        val unit = when {
            setting.key.contains("margin", true) -> stringResource(R.string.dev_unit_px)
            setting.key.contains("timeout", true) || setting.key.contains("sleep", true) -> stringResource(R.string.dev_unit_minutes)
            setting.key.contains("size", true) -> stringResource(R.string.dev_unit_pt)
            else -> ""
        }

        val locale = LocalLocale.current.platformLocale
        val formattedValue = if (isFractionalStep) {
            remember(locale, sliderState.value) {
                java.text.NumberFormat.getNumberInstance(locale).apply {
                    maximumFractionDigits = 2
                    minimumFractionDigits = 0
                }.format(sliderState.value)
            }
        } else {
            sliderState.value.roundToInt().toString()
        }

        Column(modifier = modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(localizeSettingName(setting.name, resources), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                Text(
                    text = "$formattedValue$unit",
                    style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            Slider(
                state = sliderState,
                onValueChange = { newVal ->
                    sliderState.value = newVal
                },
                onValueChangeFinished = {
                    val newVal = sliderState.value
                    val rounded = if (stepVal > 0f) {
                        (((newVal - minVal) / stepVal).roundToInt() * stepVal + minVal)
                    } else {
                        newVal
                    }
                    val outVal: Any = if (isFractionalStep) rounded.toDouble() else rounded.roundToInt()
                    onUpdateSetting(setting.key, outVal)
                }
            )
        }
        return
    }

    // 4. Text Setting
    val isPassword = isSensitiveSettingKey(setting.key)
    val valStr = setting.value.toString().trim()
    val notSetLabel = stringResource(R.string.dev_value_not_set)
    val displayVal = when {
        isPassword && valStr.isNotBlank() && valStr != "null" -> "••••••••"
        valStr.isBlank() || valStr == "null" -> notSetLabel
        else -> valStr
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .clip(RoundedCornerShape(8.dp))
            .clickable { onRequestEdit(setting) }
            .padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = localizeSettingName(setting.name, resources),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.weight(1f)
        )

        Row(
            modifier = Modifier.widthIn(max = 176.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = displayVal,
                style = MaterialTheme.typography.bodySmall,
                color = if (displayVal == notSetLabel) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )
            Spacer(modifier = Modifier.width(4.dp))
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

private fun isSensitiveSettingKey(key: String): Boolean {
    val lower = key.lowercase(Locale.ROOT)
    return lower.contains("password") ||
        lower.contains("passwd") ||
        lower.contains("passphrase") ||
        lower.contains("secret") ||
        lower.contains("token") ||
        lower.contains("apikey") ||
        lower.contains("api_key") ||
        lower == "pwd" ||
        lower.endsWith("_pwd") ||
        lower.endsWith("_pass")
}

private fun isBooleanSetting(setting: CrossPointSettingItem): Boolean {
    val type = setting.type.lowercase(Locale.ROOT)
    if (type == "toggle" || type == "bool" || type == "boolean" || type == "checkbox" || type == "switch") return true
    if (setting.value is Boolean) return true

    if (setting.options.size == 2) {
        val o0 = setting.options[0].lowercase(Locale.ROOT)
        val o1 = setting.options[1].lowercase(Locale.ROOT)
        if ((o0 == "off" && o1 == "on") || (o0 == "disabled" && o1 == "enabled") ||
            (o0 == "aus" && o1 == "ein") || (o0 == "aus" && o1 == "an")) {
            return true
        }
    }

    val strVal = setting.value.toString().trim().lowercase(Locale.ROOT)
    if (strVal == "true" || strVal == "false") return true

    val key = setting.key.lowercase(Locale.ROOT)
    val name = setting.name.lowercase(Locale.ROOT)

    if (setting.options.isEmpty() && (strVal == "0" || strVal == "1" || strVal == "" || strVal == "null")) {
        if (name.startsWith("show") || name.startsWith("use") || name.startsWith("clear") ||
            name.startsWith("move") || name.startsWith("enable") || name.startsWith("disable") ||
            name.contains("hidden") || name.contains("daylight") || name.contains("header") ||
            key.contains("invert") || key.contains("wifi_sleep") ||
            key.contains("clock_enable") || key.contains("daylight") || key.contains("header")
        ) {
            return true
        }
    }

    return false
}

private fun parseBooleanValue(value: Any): Boolean {
    return when (value) {
        is Boolean -> value
        is Number -> value.toInt() == 1
        else -> {
            val s = value.toString().trim().lowercase(Locale.ROOT)
            s == "true" || s == "1"
        }
    }
}

private fun resolveSettingOptions(setting: CrossPointSettingItem, resources: Resources): List<SettingOption>? {
    val key = setting.key.lowercase(Locale.ROOT)
    val name = setting.name.lowercase(Locale.ROOT)

    if (setting.options.isNotEmpty()) {
        return setting.options.mapIndexed { idx, opt ->
            val label = localizeOption(opt, resources)
            val optVal = if (setting.value is Number || setting.value.toString().toIntOrNull() != null) {
                idx.toString()
            } else {
                opt
            }
            SettingOption(optVal, label)
        }
    }

    if (key.contains("matching") || name.contains("document matching")) {
        return listOf(
            SettingOption("0", resources.getString(R.string.dev_opt_match_filename)),
            SettingOption("1", resources.getString(R.string.dev_opt_match_title)),
            SettingOption("2", resources.getString(R.string.dev_opt_match_path))
        )
    }
    if (key.contains("metadata") && (key.contains("send") || name.contains("send document metadata"))) {
        return listOf(
            SettingOption("0", resources.getString(R.string.dev_opt_meta_disabled)),
            SettingOption("1", resources.getString(R.string.dev_opt_meta_progress)),
            SettingOption("2", resources.getString(R.string.dev_opt_meta_complete))
        )
    }
    if (key.contains("sync") && (key.contains("behavior") || name.contains("sync behavior"))) {
        return listOf(
            SettingOption("0", resources.getString(R.string.dev_opt_sync_pull)),
            SettingOption("1", resources.getString(R.string.dev_opt_sync_push)),
            SettingOption("2", resources.getString(R.string.dev_opt_sync_two_way))
        )
    }

    if (key == "clock" || name == "clock" || key.contains("clock_format")) {
        return listOf(
            SettingOption("0", resources.getString(R.string.dev_opt_clock_off)),
            SettingOption("1", resources.getString(R.string.dev_opt_clock_12h)),
            SettingOption("2", resources.getString(R.string.dev_opt_clock_24h))
        )
    }

    if (key.contains("sleep") && (key.contains("time") || key.contains("timeout")) || name.contains("time to sleep")) {
        return listOf(
            SettingOption("5", resources.getString(R.string.dev_opt_sleep_5)),
            SettingOption("10", resources.getString(R.string.dev_opt_sleep_10)),
            SettingOption("15", resources.getString(R.string.dev_opt_sleep_15)),
            SettingOption("30", resources.getString(R.string.dev_opt_sleep_30)),
            SettingOption("0", resources.getString(R.string.dev_opt_sleep_never))
        )
    }

    if (key.contains("rotation") || key.contains("orientation")) {
        return listOf(
            SettingOption("0", resources.getString(R.string.dev_opt_rot_0)),
            SettingOption("1", resources.getString(R.string.dev_opt_rot_90)),
            SettingOption("2", resources.getString(R.string.dev_opt_rot_180)),
            SettingOption("3", resources.getString(R.string.dev_opt_rot_270))
        )
    }

    if (key.contains("timezone") || key.contains("tz") || key.contains("gmt") || name.contains("timezone") || name.contains("zeitzone")) {
        val tzLabels = resources.getStringArray(R.array.dev_tz_labels)
        return tzLabels.mapIndexed { index, label ->
            SettingOption((index - 12).toString(), label)
        }
    }

    return null
}

private fun getSettingDisplayLabel(setting: CrossPointSettingItem, resources: Resources): String {
    val strVal = setting.value.toString().trim()
    val key = setting.key.lowercase(Locale.ROOT)

    if (setting.options.isNotEmpty()) {
        val intIdx = strVal.toIntOrNull()
        if (intIdx != null && intIdx in setting.options.indices) {
            return localizeOption(setting.options[intIdx], resources)
        }
        val match = setting.options.firstOrNull { it.equals(strVal, ignoreCase = true) }
        if (match != null) {
            return localizeOption(match, resources)
        }
    }

    return when {
        key.contains("matching") -> when (strVal) {
            "0" -> resources.getString(R.string.dev_opt_match_filename_short)
            "1" -> resources.getString(R.string.dev_opt_match_title)
            "2" -> resources.getString(R.string.dev_opt_match_path_short)
            else -> strVal
        }
        key.contains("metadata") -> when (strVal) {
            "0" -> resources.getString(R.string.dev_opt_meta_disabled)
            "1" -> resources.getString(R.string.dev_opt_meta_progress_short)
            "2" -> resources.getString(R.string.dev_opt_meta_complete_short)
            else -> strVal
        }
        key.contains("sync") && key.contains("behavior") -> when (strVal) {
            "0" -> resources.getString(R.string.dev_opt_sync_pull)
            "1" -> resources.getString(R.string.dev_opt_sync_push)
            "2" -> resources.getString(R.string.dev_opt_sync_two_way_short)
            else -> strVal
        }
        key == "clock" || key.contains("clock_format") -> when (strVal) {
            "0" -> resources.getString(R.string.dev_opt_clock_off)
            "1" -> resources.getString(R.string.dev_opt_clock_12h_short)
            "2" -> resources.getString(R.string.dev_opt_clock_24h_short)
            else -> strVal
        }
        key.contains("sleep") && (key.contains("time") || key.contains("timeout")) -> when (strVal) {
            "0" -> resources.getString(R.string.dev_opt_sleep_never_short)
            else -> resources.getString(R.string.dev_opt_sleep_minutes_short, strVal)
        }
        else -> strVal.ifBlank { "-" }
    }
}

private fun localizeOption(rawOption: String, resources: Resources): String {
    val opt = rawOption.trim()
    val resId = when (opt.lowercase(Locale.ROOT)) {
        "classic" -> R.string.dev_opt_classic
        "lyra" -> R.string.dev_opt_lyra
        "lyra extended" -> R.string.dev_opt_lyra_extended
        "roundedraff" -> R.string.dev_opt_roundedraff
        "dark" -> R.string.dev_opt_dark
        "light" -> R.string.dev_opt_light
        "custom" -> R.string.dev_opt_custom
        "cover" -> R.string.dev_opt_cover
        "cover + custom" -> R.string.dev_opt_cover_custom
        "none" -> R.string.dev_opt_none
        "quick resume" -> R.string.dev_opt_quick_resume
        "transparent" -> R.string.dev_opt_transparent
        "fit" -> R.string.dev_opt_fit
        "crop" -> R.string.dev_opt_crop
        "contrast" -> R.string.dev_opt_contrast
        "inverted" -> R.string.dev_opt_inverted
        "never" -> R.string.dev_opt_sleep_never_short
        "in reader" -> R.string.dev_opt_in_reader
        "always" -> R.string.dev_opt_always
        "1 page" -> R.string.dev_opt_1_page
        "5 pages" -> R.string.dev_opt_5_pages
        "10 pages" -> R.string.dev_opt_10_pages
        "15 pages" -> R.string.dev_opt_15_pages
        "30 pages" -> R.string.dev_opt_30_pages
        "noto serif" -> R.string.dev_opt_noto_serif
        "noto sans" -> R.string.dev_opt_noto_sans
        "16 pt" -> R.string.dev_opt_16_pt
        "tight" -> R.string.dev_opt_tight
        "normal" -> R.string.dev_opt_normal
        "wide" -> R.string.dev_opt_wide
        "extra wide" -> R.string.dev_opt_extra_wide
        "justify" -> R.string.dev_opt_justify
        "left" -> R.string.dev_opt_left
        "center" -> R.string.dev_opt_center
        "right" -> R.string.dev_opt_right
        "book's style" -> R.string.dev_opt_books_style
        "portrait" -> R.string.dev_opt_rot_0
        "landscape cw" -> R.string.dev_opt_rot_90
        "portrait 180°" -> R.string.dev_opt_rot_180
        "landscape ccw" -> R.string.dev_opt_rot_270
        "display" -> R.string.dev_opt_display
        "placeholder" -> R.string.dev_opt_placeholder
        "suppress" -> R.string.dev_opt_suppress
        "list" -> R.string.dev_opt_list
        "toolbar" -> R.string.dev_opt_toolbar
        "prev/next" -> R.string.dev_opt_prev_next
        "next/prev" -> R.string.dev_opt_next_prev
        "disabled" -> R.string.dev_opt_meta_disabled
        "off" -> R.string.dev_opt_clock_off
        "on" -> R.string.dev_opt_on
        "tap" -> R.string.dev_opt_tap
        "swipe" -> R.string.dev_opt_swipe
        "inverted tap" -> R.string.dev_opt_inverted_tap
        "chapter skip" -> R.string.dev_opt_chapter_skip
        "orientation change" -> R.string.dev_opt_orientation_change
        "kosync" -> R.string.dev_opt_kosync
        "bookmark" -> R.string.dev_opt_bookmark
        "dictionary" -> R.string.dev_opt_dictionary
        "ignore" -> R.string.dev_opt_ignore
        "sleep" -> R.string.dev_opt_sleep
        "page turn" -> R.string.dev_opt_page_turn
        "refresh screen" -> R.string.dev_opt_refresh_screen
        "footnotes" -> R.string.dev_opt_footnotes
        "confirm" -> R.string.dev_opt_confirm
        "dithered", "black & white dithered", "b&w dithered" -> R.string.dev_opt_dithered
        else -> 0
    }
    return if (resId != 0) resources.getString(resId) else rawOption
}

private fun localizeSettingName(rawName: String, resources: Resources): String {
    val resId = when (rawName) {
        "Sleep Screen" -> R.string.dev_setting_sleep_screen
        "Sleep Screen Cover Mode" -> R.string.dev_setting_sleep_cover_mode
        "Sleep Screen Cover Filter" -> R.string.dev_setting_sleep_cover_filter
        "Quick Resume on Timeout" -> R.string.dev_setting_quick_resume
        "Hide Battery %" -> R.string.dev_setting_hide_battery
        "Refresh Frequency" -> R.string.dev_setting_refresh_freq
        "UI Theme" -> R.string.dev_setting_ui_theme
        "Night Mode" -> R.string.dev_setting_night_mode
        "Reader Font Family" -> R.string.dev_setting_font_family
        "Reader Font Size" -> R.string.dev_setting_font_size
        "Line Spacing" -> R.string.dev_setting_line_spacing
        "Screen Margin" -> R.string.dev_setting_screen_margin
        "Paragraph Alignment" -> R.string.dev_setting_paragraph_alignment
        "Embedded Style" -> R.string.dev_setting_embedded_style
        "Focus Reading" -> R.string.dev_setting_focus_reading
        "Hyphenation" -> R.string.dev_setting_hyphenation
        "Reading Orientation" -> R.string.dev_setting_reading_orientation
        "Extra Paragraph Spacing" -> R.string.dev_setting_extra_paragraph_spacing
        "Text Anti-Aliasing" -> R.string.dev_setting_text_aa
        "Images" -> R.string.dev_setting_images
        "Reader Menu Style" -> R.string.dev_setting_menu_style
        "Side Button Layout (Reader)" -> R.string.dev_setting_side_buttons
        "Touch Reader Controls" -> R.string.dev_setting_touch_controls
        "Long-Press Button Behavior" -> R.string.dev_setting_long_press
        "Long-Press Menu" -> R.string.dev_setting_long_press_menu
        "Short Power Button Click" -> R.string.dev_setting_short_power
        "Tilt Page Turn" -> R.string.dev_setting_tilt_turn
        "Quick-Return from Footnotes" -> R.string.dev_setting_quick_return_footnotes
        "Time to Sleep" -> R.string.dev_setting_time_to_sleep
        "Show Hidden Files" -> R.string.dev_setting_show_hidden
        "Use Book Metadata" -> R.string.dev_setting_use_metadata
        "Clear Read Books from Recent List" -> R.string.dev_setting_clear_recent
        "Move Finished Books to Read Folder" -> R.string.dev_setting_move_finished
        "Download Folder" -> R.string.dev_setting_download_folder
        "Send Document Metadata" -> R.string.dev_setting_send_metadata
        "Document Matching" -> R.string.dev_setting_doc_matching
        "Sync Behavior" -> R.string.dev_setting_sync_behavior
        "Clock" -> R.string.dev_setting_clock
        "Clock Format" -> R.string.dev_setting_clock_format
        "Time Zone" -> R.string.dev_setting_time_zone
        "Daylight Saving" -> R.string.dev_setting_daylight_saving
        "Show in Header" -> R.string.dev_setting_show_header
        "Battery" -> R.string.dev_setting_battery
        "KOReader Username" -> R.string.dev_setting_ko_user
        "KOReader Password" -> R.string.dev_setting_ko_pass
        "Sync Server URL" -> R.string.dev_setting_ko_url
        "Bluetooth Page Turner" -> R.string.dev_setting_bt_turner
        "Kerning" -> R.string.dev_setting_kerning
        "Dictionary" -> R.string.dev_setting_dictionary
        "Highlights & Clippings" -> R.string.dev_setting_highlights
        "Sync Clippings" -> R.string.dev_setting_sync_clippings
        "Sync Bookmarks" -> R.string.dev_setting_sync_bookmarks
        "UI Font" -> R.string.dev_setting_ui_font
        "Save Vocabulary Lookups" -> R.string.dev_setting_save_vocabulary
        "Paragraph Indentation" -> R.string.dev_setting_paragraph_indentation
        else -> 0
    }
    return if (resId != 0) resources.getString(resId) else rawName
}

private fun categorizeSettings(
    list: List<CrossPointSettingItem>,
    resources: Resources
): Map<String, List<CrossPointSettingItem>> {
    val cloudItems = mutableListOf<CrossPointSettingItem>()
    val readerItems = mutableListOf<CrossPointSettingItem>()
    val displayItems = mutableListOf<CrossPointSettingItem>()
    val controlItems = mutableListOf<CrossPointSettingItem>()
    val systemItems = mutableListOf<CrossPointSettingItem>()
    val otherItems = mutableListOf<CrossPointSettingItem>()

    for (item in list) {
        val cat = item.category.trim().lowercase(Locale.ROOT)
        val k = item.key.lowercase(Locale.ROOT)
        val n = item.name.lowercase(Locale.ROOT)

        val isUiFont = k == "uifont" || k == "ui_font" || n == "ui font"
        when {
            cat == "cloud" || k.contains("koreader") || k.contains("sync") || n.contains("koreader") || n.contains("matching") -> {
                cloudItems.add(item)
            }
            cat == "display" || isUiFont || k.contains("theme") || k.contains("screen") || k.contains("refresh") || k.contains("invert") -> {
                displayItems.add(item)
            }
            cat == "reader" || k.contains("font") || k.contains("spacing") || k.contains("margin") || k.contains("alignment") || k.contains("reading") || k.contains("hyphenation") ||
                k.contains("kerning") || k.contains("dictionary") || k.contains("stardict") || k.contains("vocab") || k.contains("indent") ||
                k.contains("clipping") || k.contains("highlight") || k.contains("bookmark") || k.contains("footnote") || k.contains("ruby") -> {
                readerItems.add(item)
            }
            cat == "controls" || k.contains("button") || k.contains("touch") || k.contains("tilt") || k.contains("press") ||
                k.contains("bluetooth") || k.contains("bt_") || k.contains("turner") || k.contains("remote") || k.contains("gesture") -> {
                controlItems.add(item)
            }
            cat == "system" || k.contains("sleep") || k.contains("timeout") || k.contains("battery") || k.contains("clock") || k.contains("timezone") || k.contains("hidden") || k.contains("recent") || k.contains("readfolder") || k.contains("finished") -> {
                systemItems.add(item)
            }
            else -> otherItems.add(item)
        }
    }

    val map = linkedMapOf<String, List<CrossPointSettingItem>>()
    if (cloudItems.isNotEmpty()) map[resources.getString(R.string.dev_settings_cat_cloud)] = cloudItems
    if (readerItems.isNotEmpty()) map[resources.getString(R.string.dev_settings_cat_reader)] = readerItems
    if (displayItems.isNotEmpty()) map[resources.getString(R.string.dev_settings_cat_display)] = displayItems
    if (controlItems.isNotEmpty()) map[resources.getString(R.string.dev_settings_cat_controls)] = controlItems
    if (systemItems.isNotEmpty()) map[resources.getString(R.string.dev_settings_cat_system)] = systemItems
    if (otherItems.isNotEmpty()) map[resources.getString(R.string.dev_settings_cat_other)] = otherItems

    return if (map.isNotEmpty()) map else list.groupBy { it.category }
}
