package com.crosssend.app.sync

import android.content.Context
import com.crosssend.app.R
import com.crosssend.app.data.local.DocumentDao
import com.crosssend.app.data.local.DocumentEntity
import com.crosssend.app.data.model.DocumentType
import com.crosssend.app.data.model.SyncResult
import com.crosssend.app.data.model.SyncStatus
import com.crosssend.app.network.CrossPointWifiManager
import com.crosssend.app.network.WebDavClient
import com.crosssend.app.network.WifiConnectionState
import com.crosssend.app.util.DocumentPreviewReader
import com.crosssend.app.util.SafeLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

class SyncManager(
    private val context: Context,
    private val documentDao: DocumentDao,
    private val webDavClient: WebDavClient,
    private val wifiManager: CrossPointWifiManager? = null,
    private val deleteLocalAfterSync: () -> Boolean = { false },
    private val targetDirsProvider: () -> List<String> = {
        listOf("/crosssend", "/crosssend/articles", "/crosssend/books", "/crosssend/texts", "/sleep")
    },
    private val onDeviceReachable: (suspend () -> Unit)? = null,
    private val onFetchRemoteArticle: (suspend (SyncManifestEntry) -> Boolean)? = null
) {
    private val tag = "SyncManager"
    private val syncMutex = Mutex()

    private val _isSyncing = MutableStateFlow(false)
    val isSyncing: StateFlow<Boolean> = _isSyncing.asStateFlow()

    private val _syncStatusText = MutableStateFlow("")
    val syncStatusText: StateFlow<String> = _syncStatusText.asStateFlow()

    private val _lastSyncTimestamp = MutableStateFlow(0L)
    val lastSyncTimestamp: StateFlow<Long> = _lastSyncTimestamp.asStateFlow()

    private val _uploadProgressByDocId = MutableStateFlow<Map<Long, Float>>(emptyMap())
    val uploadProgressByDocId: StateFlow<Map<Long, Float>> = _uploadProgressByDocId.asStateFlow()

    private val ensuredDirsSession = java.util.concurrent.ConcurrentHashMap<String, MutableSet<String>>()

    private suspend fun ensureRemotePathHierarchy(rawPath: String, baseUrl: String) {
        val clean = WebDavClient.sanitizeRemotePath(rawPath).trimEnd('/')
        if (clean.isBlank() || clean == "/") return
        val sessionSet = ensuredDirsSession.getOrPut(baseUrl) {
            java.util.Collections.synchronizedSet(HashSet())
        }
        if (clean in sessionSet) return
        // WebDavClient.ensureDirectoryExists creates all intermediate segments in a single call.
        if (webDavClient.ensureDirectoryExists(clean)) {
            val segments = clean.split('/').filter { it.isNotBlank() }
            var current = ""
            for (segment in segments) {
                current = "$current/$segment"
                sessionSet.add(current)
            }
        }
    }

    /**
     * Executes a full 2-way sync with the CrossPoint Reader, serializing concurrent callers via [syncMutex].
     */
    suspend fun performSync(): SyncResult = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            _isSyncing.value = true
            _syncStatusText.value = context.getString(R.string.sync_status_checking_connection)

            var totalUploadedCount = 0
            var totalDeletedCount = 0
            var failedUploadCount = 0
            var terminalError: SyncResult.Error? = null

            try {
                if (!webDavClient.isReachable()) {
                    _syncStatusText.value = context.getString(R.string.sync_status_unreachable)
                    terminalError = SyncResult.Error(context.getString(R.string.sync_error_webdav_unreachable))
                } else {
                    try {
                        onDeviceReachable?.invoke()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {}

                    val currentBaseUrl = webDavClient.getBaseUrl()
                    val pendingUploadsPreCheck = documentDao.getPendingUploads()

                    // 1. Ensure dedicated folder structure exists only when uploads are pending
                    if (pendingUploadsPreCheck.isNotEmpty()) {
                        _syncStatusText.value = context.getString(R.string.sync_status_creating_dirs)
                        for (dir in targetDirsProvider().distinct()) {
                            ensureRemotePathHierarchy(dir, currentBaseUrl)
                        }
                    }

                    // 2. Handle Pending Deletions (Deletions initiated in the App)
                    _syncStatusText.value = context.getString(R.string.sync_status_deleting_files)
                    val pendingDeletes = documentDao.getPendingDeletes()
                    var deletedCount = 0
                    for (doc in pendingDeletes) {
                        SafeLogger.d(tag, "Deleting remote file: ${SafeLogger.redactPath(doc.remotePath)}")
                        val remoteDeleted = webDavClient.deleteFile(doc.remotePath)
                        if (doc.type == DocumentType.ARTICLE) {
                            val remoteDir = doc.remotePath.substringBeforeLast('/', "")
                            val readSubPath = if (remoteDir == "/" || remoteDir.isEmpty()) "/read/${doc.fileName}" else "${remoteDir.trimEnd('/')}/read/${doc.fileName}"
                            try {
                                webDavClient.deleteFile(readSubPath)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {}
                        }

                        if (remoteDeleted) {
                            val localFile = File(doc.localPath)
                            val excerpt = if (doc.type != DocumentType.SLEEP) {
                                doc.excerpt ?: try {
                                    DocumentPreviewReader.readPreviewText(doc).take(300)
                                } catch (_: Exception) {
                                    null
                                }
                            } else null

                            // Remove local cached file
                            if (localFile.exists()) {
                                localFile.delete()
                            }

                            // Archive non-sleep documents in 90-day archive or delete sleep screens
                            if (doc.type != DocumentType.SLEEP) {
                                documentDao.markArchived(doc.id, System.currentTimeMillis(), excerpt)
                            } else {
                                documentDao.delete(doc)
                            }
                            deletedCount++
                        }
                    }

                    // 3. Handle Pending Uploads (New articles, books, texts)
                    _syncStatusText.value = context.getString(R.string.sync_status_uploading_files)

                    // Ensure any ACSM files are routed to "/" (root) for Protected Content plugin
                    val allAcsm = documentDao.getAcsmDocumentsNeedingRootPath()
                    for (acsm in allAcsm) {
                        documentDao.update(acsm.copy(remotePath = "/${acsm.fileName}", syncStatus = SyncStatus.PENDING_UPLOAD))
                    }

                    val pendingUploads = documentDao.getPendingUploads()
                    var uploadedCount = 0
                    for (doc in pendingUploads) {
                        if (doc.localPath.isBlank()) {
                            continue
                        }
                        val localFile = File(doc.localPath)
                        if (!localFile.exists()) {
                            if (doc.syncStatus == SyncStatus.FAILED && !doc.sourceUrl.isNullOrBlank()) {
                                SafeLogger.w(tag, "Local file not found for failed document; keeping URL for retry")
                                continue
                            }
                            SafeLogger.w(tag, "Local file not found for upload: ${SafeLogger.redactPath(doc.localPath)}. Removing orphaned document record.")
                            documentDao.delete(doc)
                            continue
                        }

                        val targetPath = if (doc.fileName.endsWith(".acsm", true)) "/${doc.fileName}" else doc.remotePath
                        val targetParent = targetPath.substringBeforeLast('/', "")
                        if (targetParent.isNotBlank()) {
                            ensureRemotePathHierarchy(targetParent, currentBaseUrl)
                        }
                        _syncStatusText.value = context.getString(R.string.sync_status_sending_file, doc.fileName)
                        _uploadProgressByDocId.update { it + (doc.id to 0f) }
                        var lastReportedProgress = 0f
                        val progressLock = Any()
                        val success = webDavClient.uploadFile(localFile, targetPath) { progress ->
                            val clamped = progress.coerceIn(0f, 1f)
                            val shouldEmit = synchronized(progressLock) {
                                when {
                                    // Reset progress tracking if upload fell back to another transport (e.g. WS -> HTTP/WebDAV)
                                    clamped < lastReportedProgress - 0.05f -> {
                                        lastReportedProgress = clamped
                                        true
                                    }
                                    clamped - lastReportedProgress >= 0.02f || (clamped >= 0.99f && clamped > lastReportedProgress) -> {
                                        lastReportedProgress = clamped
                                        true
                                    }
                                    else -> false
                                }
                            }
                            if (shouldEmit) {
                                _uploadProgressByDocId.update { it + (doc.id to clamped) }
                            }
                        }
                        _uploadProgressByDocId.update { it - doc.id }
                        if (success) {
                            val obsoleteRemotePath = doc.pendingDeleteRemotePath
                            if (!obsoleteRemotePath.isNullOrBlank() && obsoleteRemotePath != targetPath) {
                                try {
                                    webDavClient.deleteFile(obsoleteRemotePath)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {}
                            }
                            if (deleteLocalAfterSync() && localFile.exists()) {
                                val cachedExcerpt = doc.excerpt?.takeIf { it.isNotBlank() } ?: try {
                                    if (doc.type != DocumentType.SLEEP) {
                                        DocumentPreviewReader.readPreviewText(doc).take(300).takeIf { it.isNotBlank() }
                                    } else null
                                } catch (_: Exception) {
                                    null
                                }
                                if (cachedExcerpt != null && doc.excerpt.isNullOrBlank()) {
                                    documentDao.updateExcerptIfBlank(doc.id, cachedExcerpt)
                                }
                                localFile.delete()
                            }
                            val updatedRows = documentDao.markSyncedIfPendingUpload(
                                id = doc.id,
                                remotePath = targetPath
                            )
                            if (updatedRows > 0) {
                                uploadedCount++
                            } else {
                                // Document was deleted or modified concurrently during upload; remove orphan on reader if deleted
                                val latest = documentDao.getById(doc.id)
                                if (latest == null || latest.syncStatus == SyncStatus.PENDING_DELETE || latest.syncStatus == SyncStatus.ARCHIVED) {
                                    try {
                                        webDavClient.deleteFile(targetPath)
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (_: Exception) {}
                                }
                            }
                        } else {
                            failedUploadCount++
                            documentDao.updateSyncStatus(doc.id, SyncStatus.FAILED, context.getString(R.string.sync_error_upload_failed))
                        }
                    }

                    // 4. Reconcile Read Folder (Detect read articles moved to /read on CrossPoint)
                    _syncStatusText.value = context.getString(R.string.sync_status_checking_read)
                    val readCleanedCount = reconcileReadArticles()
                    deletedCount += readCleanedCount

                    // 5. Reconcile Hidden Sync Manifest (/crosssend/.crosssend-sync.json)
                    _syncStatusText.value = context.getString(R.string.sync_status_syncing_manifest)
                    val (manifestUploaded, manifestDeleted) = reconcileSyncManifest()
                    uploadedCount += manifestUploaded
                    deletedCount += manifestDeleted

                    totalUploadedCount += uploadedCount
                    totalDeletedCount += deletedCount
                }

                when {
                    terminalError != null -> terminalError
                    failedUploadCount > 0 -> {
                        val errMsg = context.getString(R.string.sync_error_upload_failed)
                        _syncStatusText.value = errMsg
                        SyncResult.Error(errMsg)
                    }
                    else -> {
                        _lastSyncTimestamp.value = System.currentTimeMillis()
                        _syncStatusText.value = context.getString(R.string.sync_status_completed)
                        SyncResult.Success(totalUploadedCount, totalDeletedCount)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SafeLogger.e(tag, "Sync failed with exception", e)
                val msg = SafeLogger.sanitizeMessage(e.message).ifBlank { context.getString(R.string.sync_error_unknown) }
                _syncStatusText.value = context.getString(R.string.proc_error_prefix, msg)
                SyncResult.Error(msg)
            } finally {
                _uploadProgressByDocId.update { emptyMap() }
                _isSyncing.value = false
            }
        }
    }
    /**
     * Checks read folders on CrossPoint (e.g. /read, /Read, /crosssend/read, /crosssend/articles/read).
     * If an article created by CrossSend is found in a read folder, it is deleted from both
     * the CrossPoint reader SD card and the local app library.
     */
    private suspend fun reconcileReadArticles(): Int {
        // CrossPoint SD cards use case-insensitive FAT32; check /read once to avoid duplicate scans
        val readFolders = listOf(
            "/read",
            "/crosssend/read",
            "/crosssend/articles/read"
        )
        var cleanedCount = 0
        var docsByLowerFileName: Map<String, DocumentEntity>? = null

        for (folder in readFolders) {
            val remoteItems = webDavClient.listDirectory(folder)
            if (remoteItems.isEmpty()) continue

            for (item in remoteItems) {
                if (item.isDirectory) continue

                val docsMap = docsByLowerFileName ?: documentDao.getAllDocuments()
                    .groupBy { it.fileName.lowercase(Locale.ROOT) }
                    .mapValues { (_, list) -> list.first() }
                    .also { docsByLowerFileName = it }

                // Check if this file belongs to an article from CrossSend
                val doc = docsMap[item.name.lowercase(Locale.ROOT)]

                if (doc != null) {
                    SafeLogger.d(tag, "Read article detected on CrossPoint in $folder. Cleaning up remotely and archiving locally.")

                    val excerpt = if (!doc.excerpt.isNullOrBlank()) {
                        doc.excerpt
                    } else {
                        try {
                            DocumentPreviewReader.readPreviewText(doc).take(300)
                        } catch (_: Exception) {
                            null
                        }
                    }

                    // 1. Delete remote file from the read folder on CrossPoint
                    val remoteDeleted = webDavClient.deleteFile("${folder.trimEnd('/')}/${item.name}")
                    if (remoteDeleted) {
                        // 2. Delete local file from phone library, freeing 100% of the file space
                        val localFile = File(doc.localPath)
                        if (localFile.exists()) {
                            localFile.delete()
                        }

                        // 3. Instead of permanently deleting, preserve item in 90-day archive
                        documentDao.markArchived(doc.id, System.currentTimeMillis(), excerpt)
                        cleanedCount++
                    } else {
                        SafeLogger.w(tag, "Failed to delete remote read article in ${SafeLogger.redactPath(folder)}; skipping local archive.")
                    }
                }
            }
        }
        return cleanedCount
    }

    /**
     * Synchronizes the hidden manifest (/crosssend/.crosssend-sync.json) with CrossPoint
     * so multiple CrossSend devices/clients can share article metadata, fetch missing URLs
     * locally, and propagate deletions/archiving via tombstones.
     */
    private suspend fun reconcileSyncManifest(): Pair<Int, Int> {
        var manifestUploaded = 0
        var manifestDeleted = 0
        try {
            val rawJson = webDavClient.readTextFile(SyncManifestCodec.REMOTE_MANIFEST_PATH)
            val remoteManifest = rawJson?.let { SyncManifestCodec.parse(it) }

            val initialDocs = documentDao.getAllDocuments()
            var localDocsDirty = false
            if (remoteManifest != null && remoteManifest.entries.isNotEmpty()) {
                val localDocs = initialDocs
                val bySourceUrl = HashMap<String, DocumentEntity>(localDocs.size)
                val byRemotePath = HashMap<String, DocumentEntity>(localDocs.size)
                val byLowerFileName = HashMap<String, DocumentEntity>(localDocs.size)
                for (doc in localDocs) {
                    doc.sourceUrl?.let { bySourceUrl.putIfAbsent(it, doc) }
                    if (doc.remotePath.isNotBlank()) byRemotePath.putIfAbsent(doc.remotePath, doc)
                    if (doc.fileName.isNotBlank()) byLowerFileName.putIfAbsent(doc.fileName.lowercase(Locale.ROOT), doc)
                }
                var existingRemoteArticleNames: Set<String>? = null
                val resolvedWifiManager = wifiManager
                    ?: (context.applicationContext as? com.crosssend.app.CrossSendApp)?.wifiManager
                val isHotspotOffline = resolvedWifiManager != null && run {
                    val connState = resolvedWifiManager.connectionState.value
                    val onHotspot = connState is WifiConnectionState.ConnectedToCrossPointAp ||
                        (connState is WifiConnectionState.ConnectedOnLocalNetwork && connState.ip.contains("192.168.4.")) ||
                        webDavClient.getBaseUrl().contains("192.168.4.1")
                    onHotspot && resolvedWifiManager.getInternetNetwork() == null
                }

                var manifestAutoFetchedCount = 0
                val maxAutoFetchPerSync = 15
                for (entry in remoteManifest.entries) {
                    val localDoc = entry.sourceUrl?.let { bySourceUrl[it] }
                        ?: entry.remotePath.takeIf { it.isNotBlank() }?.let { byRemotePath[it] }
                        ?: entry.fileName.takeIf { it.isNotBlank() }?.let { byLowerFileName[it.lowercase(Locale.ROOT)] }

                    when (entry.status) {
                        SyncManifestStatus.ARCHIVED -> {
                            if (localDoc != null &&
                                localDoc.syncStatus != SyncStatus.ARCHIVED &&
                                localDoc.syncStatus != SyncStatus.PENDING_DELETE &&
                                localDoc.syncStatus != SyncStatus.PENDING_UPLOAD &&
                                localDoc.syncStatus != SyncStatus.PROCESSING &&
                                entry.updatedAt >= localDoc.createdAt
                            ) {
                                val localFile = File(localDoc.localPath)
                                if (localFile.exists()) {
                                    localFile.delete()
                                }
                                documentDao.markArchived(
                                    id = localDoc.id,
                                    archivedAt = entry.updatedAt,
                                    excerpt = localDoc.excerpt ?: entry.excerpt
                                )
                                localDocsDirty = true
                                if (localDoc.remotePath.isNotBlank()) {
                                    try {
                                        webDavClient.deleteFile(localDoc.remotePath)
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (_: Exception) {}
                                }
                                manifestDeleted++
                            }
                        }

                        SyncManifestStatus.ACTIVE -> {
                            val remoteUrl = entry.sourceUrl
                            val allowManifestAutoFetch = try {
                                com.crosssend.app.CrossSendApp.instance.settingsRepository.settings.value.autoFetchManifestArticles
                            } catch (_: Exception) {
                                false
                            }
                            if (allowManifestAutoFetch &&
                                manifestAutoFetchedCount < maxAutoFetchPerSync &&
                                localDoc == null &&
                                remoteUrl != null &&
                                com.crosssend.app.converter.EInkImageOptimizer.isSafeHttpsExternalUrl(remoteUrl) &&
                                onFetchRemoteArticle != null
                            ) {
                                if (isHotspotOffline) {
                                    SafeLogger.d(tag, "Skipping remote fetch for ${SafeLogger.redactUrl(remoteUrl)} during offline hotspot sync")
                                    continue
                                }
                                manifestAutoFetchedCount++
                                val fetched = try {
                                    onFetchRemoteArticle.invoke(entry)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    SafeLogger.w(tag, "Failed to fetch remote manifest article ${SafeLogger.redactUrl(remoteUrl)}", e)
                                    false
                                }
                                if (fetched) {
                                    val createdDoc = documentDao.findBySourceUrl(remoteUrl)
                                    if (createdDoc != null) {
                                        localDocsDirty = true
                                        val remoteNames = existingRemoteArticleNames
                                            ?: webDavClient.listDirectory("/crosssend/articles")
                                                .filter { !it.isDirectory }
                                                .map { it.name }
                                                .toSet()
                                                .also { existingRemoteArticleNames = it }
                                        val alreadyOnReader = (entry.fileName.isNotBlank() &&
                                            remoteNames.any { it.equals(entry.fileName, ignoreCase = true) }) ||
                                            remoteNames.any { it.equals(createdDoc.fileName, ignoreCase = true) }

                                        if (alreadyOnReader) {
                                            val candidateRemote = entry.remotePath.takeIf { it.isNotBlank() && it != "/" }
                                            val resolvedRemotePath = candidateRemote ?: createdDoc.remotePath
                                            documentDao.update(
                                                createdDoc.copy(
                                                    remotePath = resolvedRemotePath,
                                                    syncStatus = SyncStatus.SYNCED,
                                                    syncError = null
                                                )
                                            )
                                        } else {
                                            val localFile = File(createdDoc.localPath)
                                            if (localFile.exists() && webDavClient.uploadFile(localFile, createdDoc.remotePath)) {
                                                documentDao.markSynced(createdDoc.id)
                                                manifestUploaded++
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            val refreshedLocalEntries = (if (localDocsDirty) documentDao.getAllDocuments() else initialDocs)
                .mapNotNull { SyncManifestCodec.fromDocumentEntity(it) }
            val remoteEntries = remoteManifest?.entries.orEmpty()
            val mergedEntries = SyncManifestCodec.mergeEntries(refreshedLocalEntries, remoteEntries)

            if (mergedEntries != remoteEntries && (mergedEntries.isNotEmpty() || remoteManifest != null)) {
                val nextManifest = SyncManifest(
                    version = SyncManifest.CURRENT_VERSION,
                    updatedAt = System.currentTimeMillis(),
                    entries = mergedEntries
                )
                webDavClient.writeTextFile(
                    SyncManifestCodec.REMOTE_MANIFEST_PATH,
                    SyncManifestCodec.toJson(nextManifest)
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SafeLogger.w(tag, "Manifest reconciliation failed", e)
        }
        return manifestUploaded to manifestDeleted
    }
}
