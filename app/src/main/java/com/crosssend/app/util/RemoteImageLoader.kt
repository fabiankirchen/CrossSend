package com.crosssend.app.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import com.crosssend.app.converter.DocumentProcessor
import com.crosssend.app.converter.EInkImageOptimizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

object RemoteImageLoader {
    private const val TAG = "RemoteImageLoader"
    private const val MAX_DISK_CACHE_FILES = 200
    private const val MAX_DISK_CACHE_BYTES = 30L * 1024L * 1024L
    private const val PRUNE_INTERVAL_MS = 60_000L
    private const val NEGATIVE_TTL_MS = 5 * 60 * 1000L
    private const val TOUCH_THROTTLE_MS = 60 * 60 * 1000L
    private const val HEX_CHARS = "0123456789abcdef"

    private val inFlightRequests = ConcurrentHashMap<String, Deferred<Bitmap?>>()
    private val negativeCache = ConcurrentHashMap<String, Long>()

    private val memoryCache by lazy {
        val maxKb = minOf((Runtime.getRuntime().maxMemory() / 1024L / 8L).toInt(), 16 * 1024)
            .coerceAtLeast(4 * 1024)
        object : LruCache<String, Bitmap>(maxKb) {
            override fun sizeOf(key: String, value: Bitmap): Int {
                return (value.allocationByteCount / 1024).coerceAtLeast(1)
            }
        }
    }

    fun clearMemoryCache() {
        memoryCache.evictAll()
        negativeCache.clear()
    }
    private val pruneLock = Any()
    @Volatile
    private var lastPruneTimeMs: Long = 0L

    internal fun cacheFileNameForUrl(imageUrl: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(imageUrl.toByteArray(Charsets.UTF_8))
        val hex = buildString(32) {
            for (i in 0 until 16) {
                val b = digest[i].toInt() and 0xFF
                append(HEX_CHARS[b ushr 4])
                append(HEX_CHARS[b and 0x0F])
            }
        }
        return "thumb_$hex.jpg"
    }

    internal fun pruneDiskCacheIfNeeded(
        cacheDir: File,
        nowMs: Long = System.currentTimeMillis(),
        force: Boolean = false
    ) {
        if (!force && nowMs - lastPruneTimeMs < PRUNE_INTERVAL_MS) return
        synchronized(pruneLock) {
            if (!force && nowMs - lastPruneTimeMs < PRUNE_INTERVAL_MS) return
            lastPruneTimeMs = nowMs
            val files = cacheDir.listFiles()?.filter { it.isFile } ?: return
            var fileCount = files.size
            var totalBytes = files.sumOf { it.length() }
            if (fileCount <= MAX_DISK_CACHE_FILES && totalBytes <= MAX_DISK_CACHE_BYTES) {
                return
            }
            for (file in files.sortedBy { it.lastModified() }) {
                if (fileCount <= MAX_DISK_CACHE_FILES && totalBytes <= MAX_DISK_CACHE_BYTES) {
                    break
                }
                val fileLength = file.length()
                if (file.delete()) {
                    fileCount--
                    totalBytes = (totalBytes - fileLength).coerceAtLeast(0L)
                }
            }
        }
    }

    suspend fun loadThumbnail(context: Context, imageUrl: String): Bitmap? = withContext(Dispatchers.IO) {
        if (imageUrl.isBlank()) return@withContext null

        val upgradedUrl = imageUrl.trim().let {
            if (it.startsWith("http://", ignoreCase = true)) "https://" + it.substring(7) else it
        }
        val safeUrl = UrlSanitizer.stripTrackingParams(upgradedUrl)

        // 1. SSRF + HTTPS check
        if (!EInkImageOptimizer.isSafeHttpsExternalUrl(safeUrl)) {
            SafeLogger.w(TAG, "Blocked unsafe remote image URL: ${SafeLogger.redactUrl(safeUrl)}")
            return@withContext null
        }

        // 2. Memory cache & negative cache check
        memoryCache.get(safeUrl)?.let { return@withContext it }
        val negAt = negativeCache[safeUrl]
        if (negAt != null && System.currentTimeMillis() - negAt < NEGATIVE_TTL_MS) {
            return@withContext null
        }

        // 3. Coalesce concurrent requests for the same URL on an independent supervisor scope
        val existingDeferred = inFlightRequests[safeUrl]
        if (existingDeferred != null) {
            return@withContext existingDeferred.await()
        }

        val deferred = CompletableDeferred<Bitmap?>()
        val prev = inFlightRequests.putIfAbsent(safeUrl, deferred)
        if (prev != null) {
            return@withContext prev.await()
        }

        val job = loaderScope.launch {
            try {
                val loaded = loadThumbnailInternal(context, safeUrl)
                if (loaded == null) {
                    if (negativeCache.size > 500) negativeCache.clear()
                    negativeCache[safeUrl] = System.currentTimeMillis()
                } else {
                    negativeCache.remove(safeUrl)
                }
                deferred.complete(loaded)
            } catch (e: CancellationException) {
                deferred.cancel(e)
            } catch (_: Exception) {
                deferred.complete(null)
            } finally {
                inFlightRequests.remove(safeUrl, deferred)
            }
        }
        if (job.isCancelled) {
            inFlightRequests.remove(safeUrl, deferred)
        }
        return@withContext deferred.await()
    }

    private val loaderScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + Dispatchers.IO
    )

    private fun loadThumbnailInternal(context: Context, safeUrl: String): Bitmap? {
        // Disk cache check
        val cacheDir = File(context.cacheDir, "rss_thumbs").apply { mkdirs() }
        val diskFile = File(cacheDir, cacheFileNameForUrl(safeUrl))

        if (diskFile.exists() && diskFile.length() > 0) {
            try {
                val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(diskFile.absolutePath, boundsOpts)
                val rawW = boundsOpts.outWidth
                val rawH = boundsOpts.outHeight
                if (rawW > 0 && rawH > 0) {
                    var inSampleSize = 1
                    val maxDim = maxOf(rawW, rawH)
                    while (maxDim / (inSampleSize * 2) >= 450) {
                        inSampleSize *= 2
                    }
                    val decodeOpts = BitmapFactory.Options().apply {
                        this.inSampleSize = inSampleSize
                        inPreferredConfig = Bitmap.Config.RGB_565
                    }
                    val cachedBmp = BitmapFactory.decodeFile(diskFile.absolutePath, decodeOpts)
                    if (cachedBmp != null) {
                        val nowMs = System.currentTimeMillis()
                        if (nowMs - diskFile.lastModified() > TOUCH_THROTTLE_MS) {
                            diskFile.setLastModified(nowMs)
                        }
                        memoryCache.put(safeUrl, cachedBmp)
                        return cachedBmp
                    }
                }
            } catch (oom: OutOfMemoryError) {
                SafeLogger.w(TAG, "OOM decoding cached thumbnail for ${SafeLogger.redactUrl(safeUrl)}")
                memoryCache.evictAll()
                return null
            } catch (e: Exception) {
                SafeLogger.w(TAG, "Error decoding cached thumbnail for ${SafeLogger.redactUrl(safeUrl)}", e)
            }
        }

        // 4. Download from network
        var dlFile: File? = null
        return try {
            val client = EInkImageOptimizer.getSafeInternetClient(connectTimeoutSeconds = 8, readTimeoutSeconds = 10)
            val request = Request.Builder()
                .url(safeUrl)
                .header("User-Agent", com.crosssend.app.converter.WebPageXtchRenderer.MOBILE_USER_AGENT_PUBLIC)
                .build()

            val tempFile = File.createTempFile("thumb_dl_", ".tmp", cacheDir)
            dlFile = tempFile
            val copiedBytes = client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return null
                }

                val responseBody = response.body ?: return null
                try {
                    FileOutputStream(tempFile).use { out ->
                        responseBody.byteStream().use { input ->
                            DocumentProcessor.copyBounded(input, out, 15L * 1024 * 1024)
                        }
                    }
                } catch (e: Exception) {
                    SafeLogger.w(TAG, "Thumbnail exceeds limit or failed reading for ${SafeLogger.redactUrl(safeUrl)}", e)
                    return null
                }
            }

            if (copiedBytes <= 0L) return null

            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(tempFile.absolutePath, boundsOpts)
            val rawW = boundsOpts.outWidth
            val rawH = boundsOpts.outHeight
            if (!com.crosssend.app.converter.EInkImageOptimizer.isAllowedImageDimensions(rawW, rawH)) return null

            val inSampleSize = com.crosssend.app.converter.EInkImageOptimizer.computeBoundedSampleSize(rawW, rawH, 450, 450)

            val decodeOpts = BitmapFactory.Options().apply {
                this.inSampleSize = inSampleSize
                inPreferredConfig = Bitmap.Config.RGB_565
            }

            val bitmap = BitmapFactory.decodeFile(tempFile.absolutePath, decodeOpts)
                ?: return null

            // Save to disk cache atomically and prune old thumbnails
            val tmpFile = File(cacheDir, "${diskFile.name}.tmp")
            try {
                FileOutputStream(tmpFile).use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)
                }
                if (!tmpFile.renameTo(diskFile)) {
                    tmpFile.delete()
                }
                pruneDiskCacheIfNeeded(cacheDir)
            } catch (e: Exception) {
                tmpFile.delete()
                SafeLogger.w(TAG, "Failed to save thumbnail to disk cache", e)
            }

            // Save to memory cache
            memoryCache.put(safeUrl, bitmap)
            bitmap
        } catch (e: CancellationException) {
            throw e
        } catch (oom: OutOfMemoryError) {
            SafeLogger.w(TAG, "OOM decoding thumbnail from network for ${SafeLogger.redactUrl(safeUrl)}")
            memoryCache.evictAll()
            null
        } catch (e: Exception) {
            SafeLogger.d(TAG, "Failed to load thumbnail for ${SafeLogger.redactUrl(safeUrl)}: ${SafeLogger.sanitizeMessage(e.message)}")
            null
        } finally {
            try { dlFile?.delete() } catch (_: Exception) {}
        }
    }
}
