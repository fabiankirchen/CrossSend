package com.crosssend.app

import android.app.Activity
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.os.Bundle
import androidx.core.content.edit
import java.lang.ref.WeakReference
import com.crosssend.app.converter.ArticleExtractor
import com.crosssend.app.converter.EInkImageOptimizer
import com.crosssend.app.converter.EpubBuilder
import com.crosssend.app.converter.PdfExtractor
import com.crosssend.app.data.local.AppDatabase
import com.crosssend.app.data.settings.AppSettingsRepository
import com.crosssend.app.network.CrossPointWifiManager
import com.crosssend.app.network.WebDavClient
import com.crosssend.app.sync.SyncManager
import com.crosssend.app.data.local.DocumentEntity
import com.crosssend.app.data.model.DocumentType
import com.crosssend.app.data.model.SyncStatus
import com.crosssend.app.util.EpubCoverLoader
import com.crosssend.app.util.RemoteImageLoader
import com.crosssend.app.util.SafeLogger
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

data class WebArticleLoginRequest(
    val url: String,
    val title: String? = null,
    val rerenderOriginalLayoutDocId: Long? = null,
    val existingDocId: Long? = null
)

class CrossSendApp : Application() {

    val pendingWebViewRequest = MutableStateFlow<WebArticleLoginRequest?>(null)
    val webArticleLoginRequest: MutableStateFlow<WebArticleLoginRequest?>
        get() = pendingWebViewRequest
    val rerenderingDocId = MutableStateFlow<Long?>(null)

    private val _pendingShareError = MutableStateFlow<String?>(null)
    val pendingShareError: StateFlow<String?> = _pendingShareError.asStateFlow()

    fun reportShareError(message: String) {
        val trimmed = message.trim()
        if (trimmed.isNotBlank()) {
            _pendingShareError.value = trimmed
        }
    }

    fun consumeShareError(message: String) {
        if (_pendingShareError.value == message) {
            _pendingShareError.value = null
        }
    }

    lateinit var database: AppDatabase
        private set

    lateinit var webDavClient: WebDavClient
        private set

    lateinit var wifiManager: CrossPointWifiManager
        private set

    lateinit var settingsRepository: AppSettingsRepository
        private set

    lateinit var syncManager: SyncManager
        private set

    lateinit var articleExtractor: ArticleExtractor
        private set

    lateinit var imageOptimizer: EInkImageOptimizer
        private set

    lateinit var epubBuilder: EpubBuilder
        private set

    lateinit var pdfExtractor: PdfExtractor
        private set

    lateinit var rssFeedParser: com.crosssend.app.network.RssFeedParser
        private set

    lateinit var deviceClient: com.crosssend.app.network.CrossPointDeviceClient
        private set

    lateinit var documentProcessor: com.crosssend.app.converter.DocumentProcessor
        private set

    private val applicationExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        SafeLogger.e("CrossSendApp", "Uncaught coroutine exception in applicationScope", throwable)
    }

    val applicationScope = CoroutineScope(Dispatchers.IO + SupervisorJob() + applicationExceptionHandler)
    val reconcileMutex = Mutex()

    val libraryDir: File
        get() = File(filesDir, "library").apply { mkdirs() }

    @Volatile
    var currentActivityRef: WeakReference<Activity>? = null
        private set

    private val startedActivityCount = AtomicInteger(0)

    val isAppInForeground: Boolean
        get() = startedActivityCount.get() > 0

    override fun onCreate() {
        super.onCreate()
        instance = this
        ensureInternalNotificationToken(this)

        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            private fun trackIfInteractive(activity: Activity) {
                if (activity !is com.crosssend.app.share.ShareHandlerActivity && !activity.isFinishing && !activity.isDestroyed) {
                    currentActivityRef = WeakReference(activity)
                }
            }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                trackIfInteractive(activity)
            }
            override fun onActivityStarted(activity: Activity) {
                trackIfInteractive(activity)
                val inForeground = startedActivityCount.incrementAndGet() > 0
                if (::wifiManager.isInitialized) {
                    wifiManager.setAppInForeground(inForeground)
                }
                if (inForeground && activity !is com.crosssend.app.share.ShareHandlerActivity) {
                    onFirstForegroundStartup()
                }
            }
            override fun onActivityResumed(activity: Activity) {
                trackIfInteractive(activity)
            }
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {
                val remaining = startedActivityCount.updateAndGet { count -> if (count > 0) count - 1 else 0 }
                if (::wifiManager.isInitialized) {
                    wifiManager.setAppInForeground(remaining > 0)
                }
            }
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {
                if (currentActivityRef?.get() === activity) {
                    currentActivityRef = null
                }
            }
        })

        database = AppDatabase.getDatabase(this)
        settingsRepository = AppSettingsRepository(this)
        wifiManager = CrossPointWifiManager(this)
        webDavClient = WebDavClient(this, wifiManager = wifiManager)
        syncManager = SyncManager(
            context = this,
            documentDao = database.documentDao(),
            webDavClient = webDavClient,
            wifiManager = wifiManager,
            deleteLocalAfterSync = { settingsRepository.settings.value.autoDeleteLocalAfterSync },
            targetDirsProvider = { settingsRepository.settings.value.allTargetDirectories() },
            onDeviceReachable = {
                val baseUrl = webDavClient.getBaseUrl()
                val prefs = getSharedPreferences("crosspoint_prefs", Context.MODE_PRIVATE)
                if (prefs.getString("device_model", null).isNullOrBlank()) {
                    deviceClient.fetchStatus(baseUrl)
                }
                val settingsRes = deviceClient.fetchSettings(baseUrl)
                settingsRes.getOrNull()?.let { items ->
                    com.crosssend.app.data.settings.CrossPointReaderSettingsCache.save(
                        this,
                        com.crosssend.app.data.settings.CrossPointReaderSettingsCache.parseFromDeviceSettings(items)
                    )
                }
            }
        ) { entry ->
            val url = entry.sourceUrl ?: return@SyncManager false
            if (!settingsRepository.settings.value.autoFetchManifestArticles ||
                !EInkImageOptimizer.isSafeHttpsExternalUrl(url)
            ) {
                return@SyncManager false
            }
            // Never launch cookie-bearing headless WebView for unauthenticated LAN manifest URLs
            documentProcessor.processWebUrl(
                url = url,
                fallbackTitle = entry.title,
                triggerSync = false,
                renderModeOverride = com.crosssend.app.data.model.RenderMode.READER,
                allowCookies = false
            )
        }
        articleExtractor = ArticleExtractor()
        imageOptimizer = EInkImageOptimizer(this)
        epubBuilder = EpubBuilder()
        pdfExtractor = PdfExtractor(this)
        rssFeedParser = com.crosssend.app.network.RssFeedParser()
        deviceClient = com.crosssend.app.network.CrossPointDeviceClient(wifiManager = wifiManager)
        documentProcessor = com.crosssend.app.converter.DocumentProcessor(this)

        wifiManager.onDeviceConnected = {
            applicationScope.launch {
                val dao = database.documentDao()
                if (dao.getPendingUploads().isNotEmpty() || dao.getPendingDeletes().isNotEmpty()) {
                    syncManager.performSync()
                }
            }
        }

        applicationScope.launch {
            val disabledIds = getSharedPreferences("crosssend_prefs", Context.MODE_PRIVATE)
                .getStringSet("feeds_disabled_auto_sync_ids", emptySet())
                .orEmpty()
                .mapNotNull { it.toLongOrNull() }
                .toSet()
            val feeds = try {
                database.feedDao().getAllFeedsList()
            } catch (_: Exception) {
                emptyList()
            }
            if (feeds.any { it.id !in disabledIds }) {
                com.crosssend.app.sync.RssSyncWorker.schedulePeriodicSync(this@CrossSendApp)
            } else {
                com.crosssend.app.sync.RssSyncWorker.cancelPeriodicSync(this@CrossSendApp)
            }

            val ninetyDaysAgo = System.currentTimeMillis() - 90L * 24 * 60 * 60 * 1000L
            val expiredFileNames = database.documentDao().getArchivedFileNamesOlderThan(ninetyDaysAgo)
            for (fileName in expiredFileNames) {
                val safeName = File(fileName).name
                if (safeName.isBlank()) continue
                EpubCoverLoader.deleteSidecarCoverForDocument(this@CrossSendApp, safeName)
                for (docType in DocumentType.entries) {
                    try {
                        val cachedFile = File(File(libraryDir, docType.subfolder), safeName)
                        if (cachedFile.exists()) {
                            cachedFile.delete()
                        }
                    } catch (_: Exception) {}
                }
            }
            database.documentDao().deleteArchivedOlderThan(ninetyDaysAgo)

            com.crosssend.app.util.DebugDumpManager.pruneOldDumps(this@CrossSendApp)
            documentProcessor.cleanupOrphanedCacheFiles()
            database.documentDao().failStaleProcessingDocuments(getString(R.string.proc_error_interrupted))
            reconcileLocalFilesWithDatabase()
        }
    }

    private val foregroundStartupTriggered = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun onFirstForegroundStartup() {
        if (!foregroundStartupTriggered.compareAndSet(false, true)) return

        applicationScope.launch {
            val detected = wifiManager.autoDetectCrossPoint(preferredUrl = webDavClient.getBaseUrl())
            if (detected != null) {
                wifiManager.applyDetectedConnection(detected, webDavClient)
            }
        }

        applicationScope.launch {
            val twoHoursAgo = System.currentTimeMillis() - 2L * 60 * 60 * 1000L
            try {
                val disabledIds = getSharedPreferences("crosssend_prefs", Context.MODE_PRIVATE)
                    .getStringSet("feeds_disabled_auto_sync_ids", emptySet())
                    .orEmpty()
                    .mapNotNull { it.toLongOrNull() }
                    .toSet()
                val feeds = database.feedDao().getAllFeedsList()
                if (feeds.any { it.id !in disabledIds && it.lastFetchedAt < twoHoursAgo }) {
                    com.crosssend.app.sync.RssSyncWorker.syncAllFeeds(this@CrossSendApp)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                SafeLogger.w("CrossSendApp", "Initial RSS sync notice", e)
            }
        }
    }

    suspend fun reconcileLocalFilesWithDatabase() = reconcileMutex.withLock {
        // 1. Purge accidental browser screenshot thumbnails from local storage
        val invalidFolders = listOf(File(libraryDir, "texts"), File(libraryDir, "articles"))
        for (folder in invalidFolders) {
            if (!folder.exists()) continue
            val junkFiles = folder.listFiles { file ->
                val name = file.name.lowercase()
                name.endsWith(".png") || name.endsWith(".jpg") || name.endsWith(".jpeg") ||
                name.endsWith(".webp") || TIMESTAMP_PREFIX_REGEX.matches(file.name)
            } ?: emptyArray()
            for (junk in junkFiles) {
                junk.delete()
            }
        }

        // 2. Purge accidental bogus DB records created from browser screenshot thumbnails
        val allExistingDocs = database.documentDao().getAllDocuments()
        val knownRemotePaths = HashSet<String>(allExistingDocs.size * 2)
        val bogusDocs = mutableListOf<DocumentEntity>()
        for (doc in allExistingDocs) {
            val isBogus = doc.type != DocumentType.SLEEP && (
                doc.fileName.matches(BOGUS_IMAGE_NAME_REGEX) ||
                    doc.title.matches(BOGUS_NUMERIC_TITLE_REGEX) ||
                    (doc.type == DocumentType.TEXT && (doc.fileName.endsWith(".png", true) || doc.fileName.endsWith(".jpg", true)))
                )
            if (isBogus) {
                bogusDocs.add(doc)
            } else if (doc.remotePath.isNotBlank()) {
                knownRemotePaths.add(doc.remotePath)
            }
        }
        for (bogus in bogusDocs) {
            if (bogus.localPath.isNotBlank()) {
                File(bogus.localPath).delete()
            }
            database.documentDao().delete(bogus)
            if (webDavClient.isReachable()) {
                webDavClient.deleteFile(bogus.remotePath)
            }
        }

        val types = listOf(
            DocumentType.ARTICLE to File(libraryDir, "articles"),
            DocumentType.BOOK to File(libraryDir, "books"),
            DocumentType.TEXT to File(libraryDir, "texts")
        )

        for ((type, folder) in types) {
            if (!folder.exists()) continue
            val files = folder.listFiles() ?: continue
            for (file in files) {
                if (file.isDirectory) continue
                val fileName = file.name
                if (fileName.startsWith(".") ||
                    fileName.endsWith(".tmp", ignoreCase = true) ||
                    fileName.endsWith(".part", ignoreCase = true)
                ) continue

                // Only import valid file types per folder
                val isValid = when (type) {
                    DocumentType.ARTICLE -> fileName.endsWith(".epub", true) || fileName.endsWith(".xtch", true) || fileName.endsWith(".xtc", true)
                    DocumentType.BOOK -> fileName.endsWith(".epub", true) || fileName.endsWith(".pdf", true)
                    DocumentType.TEXT -> fileName.endsWith(".txt", true) || fileName.endsWith(".md", true)
                    DocumentType.SLEEP -> fileName.endsWith(".png", true) || fileName.endsWith(".jpg", true) || fileName.endsWith(".bmp", true)
                }
                if (!isValid) continue

                val baseFolder = settingsRepository.settings.value.defaultFolderFor(type).trimEnd('/')
                val remotePath = WebDavClient.sanitizeRemotePath("$baseFolder/$fileName")
                if (remotePath !in knownRemotePaths) {
                    val baseName = fileName.substringBeforeLast('.')
                    val title = if (baseName.matches(FILENAME_DATE_PREFIX_REGEX)) {
                        baseName.substring(14).replace('_', ' ')
                    } else {
                        baseName.replace('_', ' ')
                    }
                    val inferredMode = if (fileName.endsWith(".xtch", true) || fileName.endsWith(".xtc", true)) {
                        com.crosssend.app.data.model.RenderMode.ORIGINAL_LAYOUT
                    } else {
                        com.crosssend.app.data.model.RenderMode.READER
                    }

                    val doc = DocumentEntity(
                        title = title,
                        author = null,
                        sourceUrl = null,
                        type = type,
                        localPath = file.absolutePath,
                        fileName = fileName,
                        remotePath = remotePath,
                        fileSizeBytes = file.length(),
                        createdAt = com.crosssend.app.util.DateUtils.parseFilenameTimestamp(fileName)?.time ?: file.lastModified(),
                        syncStatus = SyncStatus.PENDING_UPLOAD,
                        renderMode = inferredMode,
                        addedAt = file.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis()
                    )
                    database.documentDao().insert(doc)
                }
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        @Suppress("DEPRECATION")
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            EpubCoverLoader.clearMemoryCache()
            RemoteImageLoader.clearMemoryCache()
        }
    }

    companion object {
        private const val PREFS_NAME = "crosssend_prefs"
        private const val KEY_INTERNAL_NOTIFICATION_TOKEN = "internal_notification_token"
        private val BOGUS_IMAGE_NAME_REGEX = Regex("""^\d{15,}\.(png|jpg|webp)$""")
        private val BOGUS_NUMERIC_TITLE_REGEX = Regex("""^\d{15,}$""")
        private val FILENAME_DATE_PREFIX_REGEX = Regex("^\\d{8}_\\d{4}_.*")
        private val tokenLock = Any()

        lateinit var instance: CrossSendApp
            private set

        private val TIMESTAMP_PREFIX_REGEX = Regex("""^\d{15,}.*""")

        @Volatile
        private var cachedNotificationToken: String? = null

        val INTERNAL_NOTIFICATION_TOKEN: String
            get() {
                cachedNotificationToken?.let { return it }
                val app = if (::instance.isInitialized) instance else null
                return if (app != null) {
                    ensureInternalNotificationToken(app)
                } else {
                    synchronized(tokenLock) {
                        cachedNotificationToken ?: java.util.UUID.randomUUID().toString().also {
                            cachedNotificationToken = it
                        }
                    }
                }
            }

        private fun ensureInternalNotificationToken(context: Context): String {
            cachedNotificationToken?.let { return it }
            return synchronized(tokenLock) {
                cachedNotificationToken?.let { return@synchronized it }
                val prefs = context.getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                val existing = prefs.getString(KEY_INTERNAL_NOTIFICATION_TOKEN, null)
                val resolved = if (!existing.isNullOrBlank()) {
                    existing
                } else {
                    java.util.UUID.randomUUID().toString().also { generated ->
                        prefs.edit { putString(KEY_INTERNAL_NOTIFICATION_TOKEN, generated) }
                    }
                }
                cachedNotificationToken = resolved
                resolved
            }
        }
    }
}
