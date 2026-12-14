package com.crosssend.app.ui.viewmodel

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import com.crosssend.app.CrossSendApp
import com.crosssend.app.R
import com.crosssend.app.WebArticleLoginRequest
import com.crosssend.app.converter.DocumentProcessor
import com.crosssend.app.converter.EInkImageOptimizer
import com.crosssend.app.data.local.DocumentEntity
import com.crosssend.app.data.model.DocumentType
import com.crosssend.app.data.model.RenderMode
import com.crosssend.app.data.model.SyncResult
import com.crosssend.app.data.model.SyncStatus
import com.crosssend.app.network.WifiConnectionState
import com.crosssend.app.util.DateUtils
import com.crosssend.app.util.DocumentPreviewReader
import com.crosssend.app.util.EpubCoverLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

enum class MainDocFilter {
    ALL,
    ARTICLES,
    BOOKS,
    UNSENT
}

enum class DocumentSortOrder {
    RECENTLY_ADDED,
    NEWEST,
    OLDEST,
    TITLE
}

/**
 * ViewModel for the main active document library stream, handling filtering, sorting,
 * selection mode, document creation/import, deletions, and reader synchronization.
 */
class MainViewModel(
    application: Application,
    private val savedStateHandle: SavedStateHandle = SavedStateHandle()
) : AndroidViewModel(application) {

    private val app: CrossSendApp
        get() = getApplication()

    private val prefs = application.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val documentDao = app.database.documentDao()

    val connectionState: StateFlow<WifiConnectionState> = app.wifiManager.connectionState
    val pendingDiscoveredReader: StateFlow<com.crosssend.app.network.DiscoveredReaderCandidate?> =
        app.wifiManager.pendingDiscoveredReader
    val isSyncing: StateFlow<Boolean> = app.syncManager.isSyncing
    val syncStatusText: StateFlow<String> = app.syncManager.syncStatusText
    val uploadProgressByDocId: StateFlow<Map<Long, Float>> = app.syncManager.uploadProgressByDocId

    val unsentCount: StateFlow<Int> = documentDao.getPendingUploadCountFlow()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), 0)

    val failedCount: StateFlow<Int> = documentDao.getFailedCountFlow()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), 0)

    private val _searchQuery = MutableStateFlow(savedStateHandle.get<String>("main_search_query") ?: "")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _selectedFilter = MutableStateFlow(
        savedStateHandle.get<String>("main_selected_filter")
            ?.let { raw -> runCatching { MainDocFilter.valueOf(raw) }.getOrNull() }
            ?: MainDocFilter.ALL
    )
    val selectedFilter: StateFlow<MainDocFilter> = _selectedFilter.asStateFlow()

    private val _sortOrder = MutableStateFlow(
        prefs.getString(KEY_MAIN_SORT_ORDER, null)
            ?.let { raw -> runCatching { DocumentSortOrder.valueOf(raw) }.getOrNull() }
            ?: DocumentSortOrder.NEWEST
    )
    val sortOrder: StateFlow<DocumentSortOrder> = _sortOrder.asStateFlow()

    private val _isGridView = MutableStateFlow(prefs.getBoolean(KEY_MAIN_IS_GRID_VIEW, true))
    val isGridView: StateFlow<Boolean> = _isGridView.asStateFlow()

    private val _isSelectionMode = MutableStateFlow(false)
    val isSelectionMode: StateFlow<Boolean> = _isSelectionMode.asStateFlow()

    private val _selectedIds = MutableStateFlow<Set<Long>>(emptySet())
    val selectedIds: StateFlow<Set<Long>> = _selectedIds.asStateFlow()

    private val _uiEvents = kotlinx.coroutines.channels.Channel<UiMessage>(kotlinx.coroutines.channels.Channel.BUFFERED)
    val uiEvents: kotlinx.coroutines.flow.Flow<UiMessage> = _uiEvents.receiveAsFlow()

    val documents: StateFlow<List<DocumentEntity>> = combine(
        documentDao.getAllVisibleDocuments(),
        _searchQuery,
        _selectedFilter,
        _sortOrder
    ) { docs, query, filter, sort ->
        val trimmedQuery = query.trim()
        val filtered = docs.filter { doc ->
            val matchesFilter = when (filter) {
                MainDocFilter.ALL -> true
                MainDocFilter.ARTICLES -> doc.type == DocumentType.ARTICLE
                MainDocFilter.BOOKS -> doc.type == DocumentType.BOOK
                MainDocFilter.UNSENT -> doc.syncStatus == SyncStatus.PENDING_UPLOAD ||
                    doc.syncStatus == SyncStatus.FAILED ||
                    doc.syncStatus == SyncStatus.PROCESSING
            }
            val matchesQuery = trimmedQuery.isBlank() ||
                doc.title.contains(trimmedQuery, ignoreCase = true) ||
                doc.fileName.contains(trimmedQuery, ignoreCase = true) ||
                (doc.sourceUrl?.contains(trimmedQuery, ignoreCase = true) == true)
            matchesFilter && matchesQuery
        }

        sortDocuments(filtered, sort)
    }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), emptyList())

    fun onSearchQueryChange(query: String) {
        _searchQuery.value = query
        savedStateHandle["main_search_query"] = query
    }

    fun onFilterChange(filter: MainDocFilter) {
        _selectedFilter.value = filter
        savedStateHandle["main_selected_filter"] = filter.name
    }

    fun onSortOrderChange(order: DocumentSortOrder) {
        _sortOrder.value = order
        prefs.edit { putString(KEY_MAIN_SORT_ORDER, order.name) }
    }

    fun resetFilters() {
        _selectedFilter.value = MainDocFilter.ALL
        _searchQuery.value = ""
        savedStateHandle["main_selected_filter"] = MainDocFilter.ALL.name
        savedStateHandle["main_search_query"] = ""
    }

    fun toggleGridView() {
        val next = !_isGridView.value
        _isGridView.value = next
        prefs.edit { putBoolean(KEY_MAIN_IS_GRID_VIEW, next) }
    }

    fun enterSelectionMode(docId: Long) {
        _isSelectionMode.value = true
        _selectedIds.value = setOf(docId)
    }

    fun toggleSelection(docId: Long) {
        val current = _selectedIds.value
        _selectedIds.value = if (current.contains(docId)) current - docId else current + docId
    }

    fun toggleSelectAll() {
        val allIds = documents.value.map { it.id }.toSet()
        _selectedIds.value = if (allIds.isNotEmpty() && _selectedIds.value.containsAll(allIds)) {
            emptySet()
        } else {
            allIds
        }
    }

    fun clearSelection() {
        _isSelectionMode.value = false
        _selectedIds.value = emptySet()
    }

    fun deleteDocument(doc: DocumentEntity) {
        viewModelScope.launch {
            val hasSyncedDelete = withContext(Dispatchers.IO) {
                deleteOrArchiveDocument(doc)
            }
            if (hasSyncedDelete && (app.wifiManager.isConnected() || app.webDavClient.isReachable())) {
                app.syncManager.performSync()
            }
        }
    }

    fun deleteSelected() {
        val idsToDelete = _selectedIds.value.toList()
        clearSelection()
        if (idsToDelete.isEmpty()) return

        viewModelScope.launch {
            val hasSyncedDeletes = withContext(Dispatchers.IO) {
                // Precompute missing excerpts outside the SQLite write transaction so ZIP/PDF I/O never holds DB locks
                val docsSnapshot = documentDao.getByIds(idsToDelete)
                val precomputedExcerpts = HashMap<Long, String>(docsSnapshot.size)
                for (doc in docsSnapshot) {
                    if (doc.excerpt == null && doc.localPath.isNotBlank() &&
                        (doc.syncStatus == SyncStatus.SYNCED || doc.syncStatus == SyncStatus.PENDING_UPLOAD ||
                            doc.syncStatus == SyncStatus.FAILED || doc.syncStatus == SyncStatus.PENDING_DELETE)
                    ) {
                        DocumentPreviewReader.readPreviewText(doc)?.take(300)?.let {
                            precomputedExcerpts[doc.id] = it
                        }
                    }
                }
                var syncedDeletes = false
                app.database.withTransaction {
                    val docs = documentDao.getByIds(idsToDelete)
                    for (doc in docs) {
                        val effectiveDoc = precomputedExcerpts[doc.id]?.let { doc.copy(excerpt = it) } ?: doc
                        if (effectiveDoc !== doc) {
                            documentDao.updateExcerptIfBlank(doc.id, effectiveDoc.excerpt!!)
                        }
                        if (deleteOrArchiveDocument(effectiveDoc)) {
                            syncedDeletes = true
                        }
                    }
                }
                syncedDeletes
            }
            if (hasSyncedDeletes && (app.wifiManager.isConnected() || app.webDavClient.isReachable())) {
                app.syncManager.performSync()
            }
        }
    }

    fun resendDocument(doc: DocumentEntity) {
        val url = doc.sourceUrl?.trim()?.takeIf { it.isNotBlank() } ?: return
        val normalizedUrl = DocumentProcessor.normalizeExternalHttpsUrl(
            url,
            stripTracking = app.settingsRepository.settings.value.stripTrackingParams
        )
        if (!EInkImageOptimizer.isSafeHttpsExternalUrl(normalizedUrl)) return

        app.applicationScope.launch {
            if (doc.renderMode == RenderMode.ORIGINAL_LAYOUT) {
                app.documentProcessor.processWebUrlOriginalLayout(
                    url = normalizedUrl,
                    fallbackTitle = doc.title,
                    author = doc.author,
                    existingDoc = doc
                )
            } else {
                app.documentProcessor.processWebUrl(normalizedUrl, doc.title, existingDoc = doc)
            }
        }
        _uiEvents.trySend(UiMessage.Resource(R.string.main_toast_resending_article))
    }

    fun addUrl(url: String, renderMode: RenderMode? = null) {
        val trimmed = url.trim()
        if (trimmed.isBlank()) return
        val normalized = DocumentProcessor.normalizeExternalHttpsUrl(
            trimmed,
            stripTracking = app.settingsRepository.settings.value.stripTrackingParams
        )
        app.applicationScope.launch {
            if (renderMode == RenderMode.ORIGINAL_LAYOUT) {
                app.documentProcessor.processWebUrlOriginalLayout(normalized)
            } else {
                app.documentProcessor.processWebUrl(normalized)
            }
        }
    }

    fun openUrlInBrowser(url: String) {
        val trimmed = url.trim()
        if (trimmed.isBlank()) return
        val normalized = DocumentProcessor.normalizeExternalHttpsUrl(
            trimmed,
            stripTracking = app.settingsRepository.settings.value.stripTrackingParams
        )
        app.pendingWebViewRequest.value = WebArticleLoginRequest(normalized)
    }

    fun addTextNote(title: String?, body: String) {
        if (body.isBlank()) return
        val cleanTitle = title?.trim()?.ifBlank { null }
        app.applicationScope.launch {
            app.documentProcessor.processEmailOrText(cleanTitle, body)
        }
    }

    fun importFile(uri: Uri, mimeType: String? = null) {
        val resolvedMime = mimeType?.takeIf { it.isNotBlank() }
            ?: app.contentResolver.getType(uri)
            ?: ""
        app.applicationScope.launch {
            app.documentProcessor.processFileUri(uri, resolvedMime)
        }
    }

    fun setSleepScreen(uri: Uri) {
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

    fun connectOrDiscover() {
        viewModelScope.launch {
            app.wifiManager.connectOrDiscover(app.webDavClient)
        }
    }

    fun cancelConnectionAttempt() {
        app.wifiManager.cancelConnectionAttempt()
    }

    fun triggerSync() {
        app.applicationScope.launch {
            when (val result = app.syncManager.performSync()) {
                is SyncResult.Success -> {
                    if (result.uploadedCount > 0 || result.deletedCount > 0) {
                        _uiEvents.send(UiMessage.Resource(R.string.sync_status_completed))
                    }
                }
                is SyncResult.Queued -> {
                    _uiEvents.send(UiMessage.Resource(R.string.main_sync_queued))
                }
                is SyncResult.Error -> {
                    val msg = result.message.trim()
                    if (msg.isNotEmpty()) {
                        _uiEvents.send(UiMessage.Text(msg))
                    } else {
                        _uiEvents.send(UiMessage.Resource(R.string.sync_error_unknown))
                    }
                }
            }
        }
    }

    fun trustDiscoveredReader(candidate: com.crosssend.app.network.DiscoveredReaderCandidate) {
        app.wifiManager.trustAndConnectDiscoveredReader(candidate, app.webDavClient)
    }

    fun dismissDiscoveredReader() {
        app.wifiManager.dismissDiscoveredReader()
    }

    fun retryDocument(doc: DocumentEntity) {
        app.applicationScope.launch(Dispatchers.IO) {
            val hasLocalFile = doc.localPath.isNotBlank() && File(doc.localPath).exists()
            if (!hasLocalFile && !doc.sourceUrl.isNullOrBlank()) {
                resendDocument(doc)
                return@launch
            }
            documentDao.updateSyncStatus(doc.id, SyncStatus.PENDING_UPLOAD, null)
            _uiEvents.send(UiMessage.Resource(R.string.main_retry_queued))
            if (app.wifiManager.isConnected() || app.webDavClient.isReachable()) {
                when (val result = app.syncManager.performSync()) {
                    is SyncResult.Error -> {
                        val msg = result.message.trim()
                        if (msg.isNotEmpty()) {
                            _uiEvents.send(UiMessage.Text(msg))
                        }
                    }
                    else -> Unit
                }
            }
        }
    }

    private suspend fun deleteOrArchiveDocument(doc: DocumentEntity): Boolean {
        return when (doc.syncStatus) {
            SyncStatus.PROCESSING -> {
                if (doc.localPath.isNotBlank()) {
                    File(doc.localPath).delete()
                }
                documentDao.delete(doc)
                EpubCoverLoader.deleteSidecarCoverForDocument(app, doc.fileName)
                false
            }
            SyncStatus.ARCHIVED -> {
                documentDao.delete(doc)
                EpubCoverLoader.deleteSidecarCoverForDocument(app, doc.fileName)
                false
            }
            SyncStatus.SYNCED -> {
                val excerpt = doc.excerpt ?: DocumentPreviewReader.readPreviewText(doc)?.take(300)
                if (excerpt != null && doc.excerpt == null) {
                    documentDao.update(doc.copy(excerpt = excerpt))
                }
                documentDao.markPendingDelete(doc.id)
                true
            }
            SyncStatus.PENDING_UPLOAD, SyncStatus.FAILED, SyncStatus.PENDING_DELETE -> {
                if (doc.localPath.isBlank()) {
                    documentDao.delete(doc)
                    false
                } else {
                    val excerpt = doc.excerpt ?: DocumentPreviewReader.readPreviewText(doc)?.take(300)
                    File(doc.localPath).delete()
                    documentDao.markArchived(doc.id, System.currentTimeMillis(), excerpt)
                    false
                }
            }
        }
    }

    companion object {
        private const val PREFS_NAME = "crosssend_prefs"
        private const val KEY_MAIN_IS_GRID_VIEW = "main_is_grid_view"
        private const val KEY_MAIN_SORT_ORDER = "main_sort_order"
        private const val STOP_TIMEOUT_MS = 5_000L

        internal fun effectiveTimestamp(doc: DocumentEntity): Long {
            return DateUtils.parseFilenameTimestamp(doc.fileName)?.time ?: doc.createdAt
        }

        internal fun sortDocuments(docs: List<DocumentEntity>, sort: DocumentSortOrder): List<DocumentEntity> {
            if (docs.size <= 1) return docs
            return when (sort) {
                DocumentSortOrder.RECENTLY_ADDED -> docs.sortedWith(
                    compareByDescending<DocumentEntity> { it.addedAt }.thenByDescending { it.id }
                )
                DocumentSortOrder.NEWEST -> docs
                    .map { it to effectiveTimestamp(it) }
                    .sortedWith(
                        compareByDescending<Pair<DocumentEntity, Long>> { it.second }
                            .thenByDescending { it.first.fileName }
                    )
                    .map { it.first }
                DocumentSortOrder.OLDEST -> docs
                    .map { it to effectiveTimestamp(it) }
                    .sortedWith(
                        compareBy<Pair<DocumentEntity, Long>> { it.second }
                            .thenBy { it.first.fileName }
                    )
                    .map { it.first }
                DocumentSortOrder.TITLE -> docs
                    .map { it to effectiveTimestamp(it) }
                    .sortedWith(
                        compareBy<Pair<DocumentEntity, Long>> { it.first.title.lowercase(Locale.ROOT) }
                            .thenByDescending { it.second }
                    )
                    .map { it.first }
            }
        }
    }
}
