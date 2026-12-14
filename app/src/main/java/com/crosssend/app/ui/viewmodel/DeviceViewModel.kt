package com.crosssend.app.ui.viewmodel

import android.app.Application
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.crosssend.app.CrossSendApp
import com.crosssend.app.R
import com.crosssend.app.converter.DocumentProcessor
import com.crosssend.app.converter.EInkImageOptimizer
import com.crosssend.app.data.model.SyncStatus
import com.crosssend.app.network.CrossPointDeviceClient
import com.crosssend.app.network.CrossPointFontsInfo
import com.crosssend.app.network.CrossPointSettingItem
import com.crosssend.app.network.CrossPointStatus
import com.crosssend.app.network.LocalDeviceHostValidator
import com.crosssend.app.network.RemoteDavItem
import com.crosssend.app.network.WebDavClient
import com.crosssend.app.network.WifiConnectionState
import com.crosssend.app.network.SdDownloadOutcome
import com.crosssend.app.network.deleteItemFromSdCard
import com.crosssend.app.network.downloadItemFromSdCard
import com.crosssend.app.network.ensureInsideDirectory
import com.crosssend.app.network.isSafeSdCardPath
import com.crosssend.app.network.parentSdCardPath
import com.crosssend.app.network.uploadUriToSdCard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.Locale

/**
 * ViewModel for the CrossPoint device management screen: connection state, device status,
 * reader hardware settings, SD card file explorer, font upload, and device Web-UI.
 */
class DeviceViewModel(
    application: Application,
    private val savedStateHandle: SavedStateHandle = SavedStateHandle()
) : AndroidViewModel(application) {

    private val app: CrossSendApp
        get() = getApplication()

    val connectionState: StateFlow<WifiConnectionState> = app.wifiManager.connectionState
    val isSyncing: StateFlow<Boolean> = app.syncManager.isSyncing

    val isConnected: StateFlow<Boolean> = connectionState
        .map { state ->
            state is WifiConnectionState.ConnectedToCrossPointAp ||
                state is WifiConnectionState.ConnectedOnLocalNetwork
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), app.wifiManager.isConnected())

    private val _currentBaseUrl = MutableStateFlow(app.webDavClient.getBaseUrl())
    val currentBaseUrl: StateFlow<String> = _currentBaseUrl.asStateFlow()

    private val _apSsid = MutableStateFlow(app.wifiManager.getApSsid())
    val apSsid: StateFlow<String> = _apSsid.asStateFlow()

    private val _lanBaseUrl = MutableStateFlow(app.wifiManager.getLanBaseUrl())
    val lanBaseUrl: StateFlow<String> = _lanBaseUrl.asStateFlow()

    private val _status = MutableStateFlow<CrossPointStatus?>(null)
    val status: StateFlow<CrossPointStatus?> = _status.asStateFlow()

    private val _fontsInfo = MutableStateFlow<CrossPointFontsInfo?>(null)
    val fontsInfo: StateFlow<CrossPointFontsInfo?> = _fontsInfo.asStateFlow()

    private val _settingsList = MutableStateFlow<List<CrossPointSettingItem>>(emptyList())
    val settingsList: StateFlow<List<CrossPointSettingItem>> = _settingsList.asStateFlow()

    private val _isLoadingSettings = MutableStateFlow(false)
    val isLoadingSettings: StateFlow<Boolean> = _isLoadingSettings.asStateFlow()

    private val _settingsLoadError = MutableStateFlow<String?>(null)
    val settingsLoadError: StateFlow<String?> = _settingsLoadError.asStateFlow()

    private var loadDeviceJob: Job? = null
    private var loadDirectoryJob: Job? = null

    private val _deviceWebUiUrl = MutableStateFlow<String?>(savedStateHandle.get<String>("device_web_ui_url"))
    val deviceWebUiUrl: StateFlow<String?> = _deviceWebUiUrl.asStateFlow()

    // SD Card Explorer
    private val _currentDirectory = MutableStateFlow(savedStateHandle.get<String>("device_sd_dir") ?: "/")
    val currentDirectory: StateFlow<String> = _currentDirectory.asStateFlow()

    private val _remoteFiles = MutableStateFlow<List<RemoteDavItem>>(emptyList())
    val remoteFiles: StateFlow<List<RemoteDavItem>> = _remoteFiles.asStateFlow()

    private val _isLoadingFiles = MutableStateFlow(false)
    val isLoadingFiles: StateFlow<Boolean> = _isLoadingFiles.asStateFlow()

    private val _fileLoadError = MutableStateFlow<String?>(null)
    val fileLoadError: StateFlow<String?> = _fileLoadError.asStateFlow()

    private val _isUploadingFile = MutableStateFlow(false)
    val isUploadingFile: StateFlow<Boolean> = _isUploadingFile.asStateFlow()

    private val _isDownloadingFile = MutableStateFlow(false)
    val isDownloadingFile: StateFlow<Boolean> = _isDownloadingFile.asStateFlow()

    private val _downloadingFilePath = MutableStateFlow<String?>(null)
    val downloadingFilePath: StateFlow<String?> = _downloadingFilePath.asStateFlow()

    private val _isUploadingFont = MutableStateFlow(false)
    val isUploadingFont: StateFlow<Boolean> = _isUploadingFont.asStateFlow()

    private val _uiEvents = kotlinx.coroutines.channels.Channel<UiMessage>(kotlinx.coroutines.channels.Channel.BUFFERED)
    val uiEvents: kotlinx.coroutines.flow.Flow<UiMessage> = _uiEvents.receiveAsFlow()

    init {
        viewModelScope.launch {
            connectionState.collect { state ->
                if (state is WifiConnectionState.ConnectedToCrossPointAp ||
                    state is WifiConnectionState.ConnectedOnLocalNetwork
                ) {
                    _currentBaseUrl.value = app.webDavClient.getBaseUrl()
                }
            }
        }
    }

    fun updateQuickLanAddress(rawUrl: String, onResult: (Boolean) -> Unit = {}) {
        val fastNormalized = LocalDeviceHostValidator.normalizeLocalDeviceUrlFast(rawUrl)
        if (fastNormalized != null) {
            app.wifiManager.setLanBaseUrl(fastNormalized, markTrusted = true)
            app.webDavClient.updateBaseUrl(fastNormalized)
            _currentBaseUrl.value = fastNormalized
            _lanBaseUrl.value = fastNormalized
            _uiEvents.trySend(UiMessage.Resource(R.string.device_quick_address_saved, listOf(fastNormalized)))
            onResult(true)
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val normalized = LocalDeviceHostValidator.normalizeLocalDeviceUrl(rawUrl)
            if (normalized == null) {
                _uiEvents.send(UiMessage.Resource(R.string.device_error_invalid_address))
                withContext(Dispatchers.Main) { onResult(false) }
            } else {
                app.wifiManager.setLanBaseUrl(normalized, markTrusted = true)
                app.webDavClient.updateBaseUrl(normalized)
                _currentBaseUrl.value = normalized
                _lanBaseUrl.value = normalized
                _uiEvents.send(UiMessage.Resource(R.string.device_quick_address_saved, listOf(normalized)))
                withContext(Dispatchers.Main) { onResult(true) }
            }
        }
    }

    fun updateConnectionConfig(ssid: String, rawUrl: String, onResult: (Boolean) -> Unit = {}) {
        val cleanSsid = ssid.trim().ifBlank { "Cross" }
        app.wifiManager.setApSsid(cleanSsid)
        _apSsid.value = cleanSsid
        updateQuickLanAddress(rawUrl, onResult)
    }

    fun connectOrDiscover() {
        viewModelScope.launch {
            app.wifiManager.connectOrDiscover(app.webDavClient)
            _currentBaseUrl.value = app.webDavClient.getBaseUrl()
        }
    }

    fun connectToHotspot() {
        app.wifiManager.connectToCrossPointAp()
    }

    fun cancelConnectionAttempt() {
        app.wifiManager.cancelConnectionAttempt()
    }

    fun loadDeviceData() {
        if (!app.wifiManager.isConnected()) return
        val baseUrl = _currentBaseUrl.value
        loadDeviceJob?.cancel()
        loadDeviceJob = viewModelScope.launch {
            _isLoadingSettings.value = true
            _settingsLoadError.value = null
            try {
                val statusRes = app.deviceClient.fetchStatus(baseUrl)
                if (statusRes.isSuccess) {
                    val st = statusRes.getOrNull()
                    _status.value = st
                    persistDetectedModelIfSpecific(st)
                }
                val fonts = app.deviceClient.fetchFonts(baseUrl)
                if (fonts != null) {
                    _fontsInfo.value = fonts
                }
                val settingsRes = app.deviceClient.fetchSettings(baseUrl)
                if (settingsRes.isSuccess) {
                    val items = settingsRes.getOrDefault(emptyList())
                    _settingsList.value = items
                    _settingsLoadError.value = null
                    withContext(Dispatchers.IO) {
                        com.crosssend.app.data.settings.CrossPointReaderSettingsCache.save(
                            app,
                            com.crosssend.app.data.settings.CrossPointReaderSettingsCache.parseFromDeviceSettings(items)
                        )
                    }
                } else {
                    _settingsLoadError.value = settingsRes.exceptionOrNull()?.message
                        ?: app.resources.getString(R.string.dev_settings_load_error)
                }
            } finally {
                _isLoadingSettings.value = false
            }
        }
    }

    fun updateSetting(key: String, newValue: Any, localizedLabel: String? = null) {
        val previousItem = _settingsList.value.firstOrNull { it.key == key }
        val settingLabel = localizedLabel?.takeIf { it.isNotBlank() }
            ?: previousItem?.name?.takeIf { it.isNotBlank() }
            ?: key
        _settingsList.value = _settingsList.value.map { item ->
            if (item.key == key) item.copy(value = newValue) else item
        }
        val baseUrl = _currentBaseUrl.value
        viewModelScope.launch {
            val res = app.deviceClient.updateSetting(baseUrl, key, newValue)
            if (res.isSuccess) {
                withContext(Dispatchers.IO) {
                    com.crosssend.app.data.settings.CrossPointReaderSettingsCache.save(
                        app,
                        com.crosssend.app.data.settings.CrossPointReaderSettingsCache.parseFromDeviceSettings(_settingsList.value)
                    )
                }
                _uiEvents.send(UiMessage.Resource(R.string.dev_setting_saved, listOf(settingLabel)))
            } else {
                if (previousItem != null) {
                    _settingsList.value = _settingsList.value.map { item ->
                        if (item.key == key) previousItem else item
                    }
                }
                _uiEvents.send(
                    UiMessage.Resource(
                        R.string.dev_setting_save_error,
                        listOf(res.exceptionOrNull()?.message.orEmpty())
                    )
                )
            }
        }
    }

    fun loadDirectory(path: String = _currentDirectory.value) {
        if (!app.wifiManager.isConnected() || !isSafeSdCardPath(path)) return
        _currentDirectory.value = path
        savedStateHandle["device_sd_dir"] = path
        loadDirectoryJob?.cancel()
        loadDirectoryJob = viewModelScope.launch {
            _isLoadingFiles.value = true
            _fileLoadError.value = null
            val result = withContext(Dispatchers.IO) {
                app.webDavClient.listDirectoryResult(path)
            }
            if (result.isSuccess) {
                _remoteFiles.value = result.getOrDefault(emptyList())
                    .sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase(Locale.ROOT) }))
                _fileLoadError.value = null
            } else {
                _fileLoadError.value = result.exceptionOrNull()?.message
                    ?: app.resources.getString(R.string.wifi_error_connection)
            }
            _isLoadingFiles.value = false
        }
    }

    fun navigateUpDirectory() {
        val current = _currentDirectory.value
        if (current != "/" && current.isNotBlank()) {
            loadDirectory(parentSdCardPath(current))
        }
    }

    fun createDirectory(path: String) {
        if (!app.wifiManager.isConnected() || !isSafeSdCardPath(path)) return
        viewModelScope.launch {
            val success = withContext(Dispatchers.IO) {
                app.webDavClient.ensureDirectoryExists(path)
            }
            if (success) {
                val folderName = path.trimEnd('/').substringAfterLast('/').ifBlank { path }
                _uiEvents.send(UiMessage.Resource(R.string.dev_sd_folder_created, listOf(folderName)))
                loadDirectory(_currentDirectory.value)
            } else {
                _uiEvents.send(UiMessage.Resource(R.string.dev_sd_folder_create_failed))
            }
        }
    }

    fun uploadFileToCurrentDir(uri: Uri) {
        val targetDir = _currentDirectory.value
        app.applicationScope.launch(Dispatchers.IO) {
            _isUploadingFile.value = true
            try {
                val result = uploadUriToSdCard(app, app, uri, targetDir)
                result.onSuccess { (safeFileName, success) ->
                    if (success) {
                        _uiEvents.send(UiMessage.Resource(R.string.dev_file_upload_success, listOf(safeFileName)))
                        loadDirectory(targetDir)
                    } else {
                        _uiEvents.send(UiMessage.Resource(R.string.dev_file_upload_failed, listOf(safeFileName)))
                    }
                }.onFailure { e ->
                    if (e !is SecurityException) {
                        _uiEvents.send(
                            UiMessage.Resource(
                                R.string.dev_file_upload_error,
                                listOf(e.message.orEmpty())
                            )
                        )
                    }
                }
            } finally {
                _isUploadingFile.value = false
            }
        }
    }

    fun downloadRemoteItem(item: RemoteDavItem) {
        app.applicationScope.launch(Dispatchers.IO) {
            _isDownloadingFile.value = true
            _downloadingFilePath.value = item.path
            val safeName = File(item.name).name.ifBlank { "download.bin" }
            _uiEvents.send(UiMessage.Resource(R.string.dev_file_downloading, listOf(safeName)))
            try {
                when (val outcome = downloadItemFromSdCard(app, app, item)) {
                    is SdDownloadOutcome.Saved -> {
                        _uiEvents.send(UiMessage.Resource(R.string.dev_file_download_saved, listOf(outcome.fileName)))
                    }
                    SdDownloadOutcome.SaveFailed -> {
                        _uiEvents.send(UiMessage.Resource(R.string.dev_file_download_save_failed))
                    }
                    is SdDownloadOutcome.DownloadFailed -> {
                        _uiEvents.send(UiMessage.Resource(R.string.dev_file_download_failed, listOf(outcome.fileName)))
                    }
                    is SdDownloadOutcome.Error -> {
                        _uiEvents.send(UiMessage.Resource(R.string.dev_file_download_error, listOf(outcome.message)))
                    }
                }
            } finally {
                _downloadingFilePath.value = null
                _isDownloadingFile.value = false
            }
        }
    }

    fun deleteRemoteItem(item: RemoteDavItem) {
        viewModelScope.launch {
            val success = deleteItemFromSdCard(app, item)
            if (success) {
                _uiEvents.send(UiMessage.Resource(R.string.dev_item_deleted, listOf(item.name)))
                loadDirectory(_currentDirectory.value)
            } else {
                _uiEvents.send(UiMessage.Resource(R.string.dev_delete_failed))
            }
        }
    }

    fun uploadSleepScreen(uri: Uri) {
        _uiEvents.trySend(UiMessage.Resource(R.string.main_toast_preparing_sleepscreen))
        app.applicationScope.launch {
            try {
                val doc = app.documentProcessor.processSleepScreenUri(uri)
                if (doc != null) {
                    if (doc.syncStatus == SyncStatus.SYNCED) {
                        _uiEvents.send(UiMessage.Resource(R.string.main_snackbar_sleepscreen_transferred))
                    } else {
                        _uiEvents.send(UiMessage.Resource(R.string.share_queued_for_later))
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                _uiEvents.send(
                    UiMessage.Resource(
                        R.string.main_snackbar_sleepscreen_error,
                        listOf(e.localizedMessage ?: "")
                    )
                )
            }
        }
    }

    fun resolveSafeFontFileName(uri: Uri, onResult: (String?) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val resolved = extractSafeFontFileNameInternal(uri)
            withContext(Dispatchers.Main) {
                onResult(resolved)
            }
        }
    }

    @Deprecated("Use resolveSafeFontFileName for off-main-thread resolution")
    fun extractSafeFontFileName(uri: Uri): String? = extractSafeFontFileNameInternal(uri)

    private fun extractSafeFontFileNameInternal(uri: Uri): String? {
        if (!DocumentProcessor.isSafeSharedUri(app, uri)) return null
        var fontFileName = "font_${System.currentTimeMillis()}.ttf"
        app.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIdx != -1) {
                    fontFileName = cursor.getString(nameIdx)
                }
            }
        }
        val safeFontName = File(
            fontFileName.substringAfterLast('/').substringAfterLast('\\').replace("..", "_")
        ).name
        val lower = safeFontName.lowercase(Locale.ROOT)
        val valid = lower.endsWith(".cpfont") ||
            lower.endsWith(".ttf") ||
            lower.endsWith(".otf") ||
            lower.endsWith(".ttc")
        if (!valid) {
            _uiEvents.trySend(UiMessage.Resource(R.string.dev_font_invalid_format))
            return null
        }
        return safeFontName
    }

    fun uploadFont(uri: Uri, fileName: String, familyName: String) {
        if (!DocumentProcessor.isSafeSharedUri(app, uri)) return
        val baseUrl = _currentBaseUrl.value
        app.applicationScope.launch(Dispatchers.IO) {
            _isUploadingFont.value = true
            try {
                val safeFontName = File(fileName).name.ifBlank { "font_${System.currentTimeMillis()}.ttf" }
                val fontExt = safeFontName.substringAfterLast('.', "ttf").takeIf { it.isNotBlank() } ?: "ttf"
                val tempFile = ensureInsideDirectory(app.cacheDir, File.createTempFile("font_", ".$fontExt", app.cacheDir))
                val res = try {
                    val inputStream = app.contentResolver.openInputStream(uri)
                        ?: throw IOException(app.resources.getString(R.string.dev_font_error_open))
                    inputStream.use { input ->
                        tempFile.outputStream().use { output ->
                            val buffer = ByteArray(16 * 1024)
                            var totalRead = 0L
                            var read: Int
                            while (input.read(buffer).also { read = it } != -1) {
                                totalRead += read
                                if (totalRead > MAX_FONT_UPLOAD_BYTES) {
                                    throw IOException(app.resources.getString(R.string.dev_font_error_too_large))
                                }
                                output.write(buffer, 0, read)
                            }
                        }
                    }
                    app.deviceClient.uploadFont(baseUrl, familyName, tempFile, safeFontName)
                } finally {
                    tempFile.delete()
                }
                if (res.isSuccess) {
                    _uiEvents.send(
                        UiMessage.Resource(
                            R.string.dev_font_upload_success,
                            listOf(familyName.ifBlank { safeFontName })
                        )
                    )
                    loadDeviceData()
                } else {
                    _uiEvents.send(
                        UiMessage.Resource(
                            R.string.dev_font_upload_failed,
                            listOf(res.exceptionOrNull()?.message.orEmpty())
                        )
                    )
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                _uiEvents.send(
                    UiMessage.Resource(
                        R.string.dev_font_upload_failed,
                        listOf(e.message.orEmpty())
                    )
                )
            } finally {
                _isUploadingFont.value = false
            }
        }
    }

    fun openDeviceWebUi(path: String = "") {
        val base = _currentBaseUrl.value.trimEnd('/')
        val cleanPath = path.trim()
        val url = if (cleanPath.isEmpty() || cleanPath == "/") {
            base
        } else {
            "$base/${cleanPath.trimStart('/')}"
        }
        _deviceWebUiUrl.value = url
        savedStateHandle["device_web_ui_url"] = url
    }

    fun closeDeviceWebUi() {
        _deviceWebUiUrl.value = null
        savedStateHandle["device_web_ui_url"] = null
    }

    private fun persistDetectedModelIfSpecific(status: CrossPointStatus?) {
        val model = status?.deviceModel ?: return
        if (!CrossPointDeviceClient.isSpecificDetectedModel(model)) return
        val profile = EInkImageOptimizer.Companion.CrossPointHardwareProfile.fromModelString(model)
        app.getSharedPreferences(CROSSPOINT_PREFS_NAME, Context.MODE_PRIVATE).edit {
            putString("device_model", profile.id)
        }
    }

    companion object {
        private const val CROSSPOINT_PREFS_NAME = "crosspoint_prefs"
        private const val MAX_FONT_UPLOAD_BYTES = 30L * 1024 * 1024
        private const val STOP_TIMEOUT_MS = 5_000L
    }
}
