package com.crosssend.app.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import com.crosssend.app.data.local.DocumentEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.zip.ZipFile

object EpubCoverLoader {
    private const val MAX_COVER_CACHE_FILES = 150
    private const val MAX_COVER_CACHE_BYTES = 20L * 1024L * 1024L

    private val memoryCache = object : LruCache<String, Bitmap>(
        minOf((Runtime.getRuntime().maxMemory() / 1024L / 8L).toInt(), 24 * 1024).coerceAtLeast(4 * 1024)
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int {
            return (value.allocationByteCount / 1024).coerceAtLeast(1)
        }
    }

    private val negativeCache = LruCache<String, Boolean>(256)

    fun clearMemoryCache() {
        memoryCache.evictAll()
        negativeCache.evictAll()
    }

    private fun isInsideAppStorage(file: File, context: Context): Boolean {
        return try {
            val canonical = file.canonicalPath
            val filesRoot = context.filesDir.canonicalPath
            val cacheRoot = context.cacheDir.canonicalPath
            canonical == filesRoot ||
                canonical.startsWith(filesRoot + File.separator) ||
                canonical == cacheRoot ||
                canonical.startsWith(cacheRoot + File.separator)
        } catch (_: Exception) {
            false
        }
    }

    internal fun safeCoverFileName(docFileName: String): String {
        return File(docFileName).name.ifBlank { "cover" }
    }

    private fun evictMemoryCacheForFile(docFileName: String) {
        val targetName = safeCoverFileName(docFileName)
        memoryCache.snapshot().keys
            .filter { key ->
                val sep = key.indexOf('_')
                sep > 0 && key.substring(0, sep).all { it.isDigit() } && key.substring(sep + 1) == targetName
            }
            .forEach { memoryCache.remove(it) }
        negativeCache.snapshot().keys
            .filter { key ->
                val sep = key.indexOf('_')
                sep > 0 && key.substring(0, sep).all { it.isDigit() } && key.substring(sep + 1) == targetName
            }
            .forEach { negativeCache.remove(it) }
    }

    private fun cleanupStaleDiskCacheFiles(cacheDir: File, documentId: Long, currentFileName: String) {
        val prefix = "cover_${documentId}_"
        cacheDir.listFiles { file ->
            val name = file.name
            name.startsWith(prefix) && name.endsWith(".jpg") && name != currentFileName
        }?.forEach { staleFile ->
            staleFile.delete()
        }
    }

    private fun pruneDiskCacheIfNeeded(cacheDir: File) {
        try {
            val files = cacheDir.listFiles { f -> f.isFile }?.sortedBy { it.lastModified() }?.toMutableList() ?: return
            var totalBytes = files.sumOf { it.length() }
            while (files.size > MAX_COVER_CACHE_FILES || totalBytes > MAX_COVER_CACHE_BYTES) {
                if (files.isEmpty()) break
                val oldest = files.removeAt(0)
                totalBytes -= oldest.length()
                oldest.delete()
            }
        } catch (_: Exception) {}
    }

    fun saveColorCoverForDocument(context: Context, docFileName: String, sourceColorFile: File?) {
        if (sourceColorFile == null || !sourceColorFile.exists()) return
        try {
            val safeName = safeCoverFileName(docFileName)
            val coversDir = File(context.filesDir, "library/covers").apply { mkdirs() }
            val destFile = File(coversDir, "$safeName.jpg")
            if (sourceColorFile.canonicalPath != destFile.canonicalPath) {
                sourceColorFile.copyTo(destFile, overwrite = true)
                sourceColorFile.delete()
            }
            evictMemoryCacheForFile(safeName)
        } catch (_: Exception) {}
    }

    fun deleteSidecarCoverForDocument(context: Context, docFileName: String) {
        try {
            val safeName = safeCoverFileName(docFileName)
            File(context.filesDir, "library/covers/$safeName.jpg").delete()
            evictMemoryCacheForFile(safeName)
        } catch (_: Exception) {}
    }

    /**
     * Preserves an existing EPUB document's high-quality editorial cover (either its existing
     * color sidecar or the embedded EPUB cover image) under [newDocFileName] before
     * mode conversion deletes the prior file.
     */
    fun preserveOrExtractCoverForNewFileName(
        context: Context,
        previousDoc: DocumentEntity?,
        newDocFileName: String
    ): Boolean {
        if (previousDoc == null) return false
        if (!previousDoc.fileName.endsWith(".epub", ignoreCase = true)) return false
        val safePrevName = safeCoverFileName(previousDoc.fileName)
        val safeNewName = safeCoverFileName(newDocFileName)
        val coversDir = File(context.filesDir, "library/covers").apply { mkdirs() }
        val destFile = File(coversDir, "$safeNewName.jpg")

        val existingSidecar = File(coversDir, "$safePrevName.jpg")
        if (existingSidecar.exists() && existingSidecar.canRead()) {
            return try {
                if (existingSidecar.canonicalPath != destFile.canonicalPath) {
                    existingSidecar.copyTo(destFile, overwrite = true)
                }
                evictMemoryCacheForFile(safeNewName)
                true
            } catch (_: Exception) {
                false
            }
        }

        val prevFile = File(previousDoc.localPath)
        if (isInsideAppStorage(prevFile, context) && prevFile.exists() && prevFile.canRead() && prevFile.name.endsWith(".epub", ignoreCase = true)) {
            val bmp = decodeSampledCoverFromEpub(prevFile, 600) ?: return false
            return try {
                try {
                    FileOutputStream(destFile).use { out ->
                        bmp.compress(Bitmap.CompressFormat.JPEG, 88, out)
                    }
                } finally {
                    bmp.recycle()
                }
                evictMemoryCacheForFile(safeNewName)
                true
            } catch (_: Exception) {
                false
            }
        }
        return false
    }

    /**
     * Returns an existing readable cover image file for [doc] (either its sidecar cover in
     * `library/covers` or a temporary JPEG extracted from its EPUB archive), or null if none exists.
     * Note: If a temporary file in `cacheDir` is returned, callers may clean it up after use.
     */
    fun getExistingCoverFileForDocument(context: Context, doc: DocumentEntity?): File? {
        if (doc == null) return null
        val safeName = safeCoverFileName(doc.fileName)
        val coversDir = File(context.filesDir, "library/covers")
        val existingSidecar = File(coversDir, "$safeName.jpg")
        if (existingSidecar.exists() && existingSidecar.canRead()) {
            return existingSidecar
        }
        val prevFile = File(doc.localPath)
        if (isInsideAppStorage(prevFile, context) && prevFile.exists() && prevFile.canRead() && prevFile.name.endsWith(".epub", ignoreCase = true)) {
            val bmp = decodeSampledCoverFromEpub(prevFile, 600) ?: return null
            return try {
                val tempOut = File.createTempFile("xtch_cover_src_", ".jpg", context.cacheDir)
                try {
                    FileOutputStream(tempOut).use { out ->
                        bmp.compress(Bitmap.CompressFormat.JPEG, 88, out)
                    }
                } finally {
                    bmp.recycle()
                }
                tempOut
            } catch (_: Exception) {
                null
            }
        }
        return null
    }

    private fun decodeSampledCoverFromEpub(epubFile: File, targetDim: Int): Bitmap? {
        return try {
            ZipFile(epubFile).use { zip ->
                val entries = zip.entries().asSequence().take(2000).toList()
                val coverEntry = entries.firstOrNull { entry ->
                    val name = entry.name.lowercase(Locale.ROOT)
                    (name.contains("cover") || name.endsWith("cover.jpg") || name.endsWith("cover.png")) &&
                        (name.endsWith(".jpg") || name.endsWith(".jpeg") || name.endsWith(".png") || name.endsWith(".webp"))
                } ?: entries.firstOrNull { entry ->
                    val name = entry.name.lowercase(Locale.ROOT)
                    name.contains("images/") &&
                        (name.endsWith(".jpg") || name.endsWith(".jpeg") || name.endsWith(".png") || name.endsWith(".webp"))
                } ?: return@use null

                if (coverEntry.size > 15L * 1024 * 1024) return@use null
                val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                zip.getInputStream(coverEntry).use { raw ->
                    com.crosssend.app.converter.EInkImageOptimizer.BoundedInputStream(raw, 15L * 1024 * 1024).use { bounded ->
                        BitmapFactory.decodeStream(bounded, null, boundsOpts)
                    }
                }
                if (!com.crosssend.app.converter.EInkImageOptimizer.isAllowedImageDimensions(boundsOpts.outWidth, boundsOpts.outHeight)) {
                    return@use null
                }

                val inSampleSize = com.crosssend.app.converter.EInkImageOptimizer.computeBoundedSampleSize(
                    boundsOpts.outWidth,
                    boundsOpts.outHeight,
                    targetDim,
                    targetDim
                )
                val decodeOpts = BitmapFactory.Options().apply {
                    this.inSampleSize = inSampleSize
                    inPreferredConfig = Bitmap.Config.RGB_565
                }
                zip.getInputStream(coverEntry).use { raw ->
                    com.crosssend.app.converter.EInkImageOptimizer.BoundedInputStream(raw, 15L * 1024 * 1024).use { bounded ->
                        BitmapFactory.decodeStream(bounded, null, decodeOpts)
                    }
                }
            }
        } catch (_: OutOfMemoryError) {
            memoryCache.evictAll()
            null
        } catch (_: Exception) {
            null
        }
    }

    suspend fun loadCover(context: Context, document: DocumentEntity): Bitmap? = withContext(Dispatchers.IO) {
        val safeName = safeCoverFileName(document.fileName)
        val cacheKey = "${document.id}_$safeName"
        memoryCache.get(cacheKey)?.let { return@withContext it }
        if (negativeCache.get(cacheKey) == true) return@withContext null

        // 1. First check if a full-color sidecar cover exists
        val sidecarCoverFile = File(context.filesDir, "library/covers/$safeName.jpg")
        if (sidecarCoverFile.exists() && sidecarCoverFile.canRead()) {
            try {
                val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(sidecarCoverFile.absolutePath, boundsOpts)
                val rawWidth = boundsOpts.outWidth
                val rawHeight = boundsOpts.outHeight
                if (com.crosssend.app.converter.EInkImageOptimizer.isAllowedImageDimensions(rawWidth, rawHeight)) {
                    val inSampleSize = com.crosssend.app.converter.EInkImageOptimizer.computeBoundedSampleSize(
                        rawWidth, rawHeight, 500, 500
                    )
                    val decodeOpts = BitmapFactory.Options().apply {
                        this.inSampleSize = inSampleSize
                        inPreferredConfig = Bitmap.Config.RGB_565
                    }
                    val bmp = BitmapFactory.decodeFile(sidecarCoverFile.absolutePath, decodeOpts)
                    if (bmp != null) {
                        memoryCache.put(cacheKey, bmp)
                        return@withContext bmp
                    }
                }
            } catch (_: OutOfMemoryError) {
                memoryCache.evictAll()
            } catch (_: Exception) {}
        }

        // 2. Otherwise fall back to extracting the cover from File(document.localPath) as before
        val path = document.localPath
        val epubFile = File(path)
        if (!isInsideAppStorage(epubFile, context) || !epubFile.exists() || !epubFile.canRead()) {
            negativeCache.put(cacheKey, true)
            return@withContext null
        }

        // Disk cache check
        val diskCacheKey = "cover_${document.id}_${epubFile.lastModified()}"
        val cacheDir = File(context.cacheDir, "covers").apply { mkdirs() }
        val diskCacheFile = File(cacheDir, "$diskCacheKey.jpg")

        if (diskCacheFile.exists()) {
            try {
                val cachedOpts = BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.RGB_565
                }
                val cachedBmp = BitmapFactory.decodeFile(diskCacheFile.absolutePath, cachedOpts)
                if (cachedBmp != null) {
                    memoryCache.put(cacheKey, cachedBmp)
                    return@withContext cachedBmp
                }
            } catch (_: OutOfMemoryError) {
                memoryCache.evictAll()
            } catch (_: Exception) {}
        }

        // XTCH / XTC files use their downloaded lead-image sidecar cover (or the clean M3 card fallback if none)
        if (epubFile.name.endsWith(".xtch", ignoreCase = true) || epubFile.name.endsWith(".xtc", ignoreCase = true)) {
            negativeCache.put(cacheKey, true)
            return@withContext null
        }

        // Extract from EPUB zip using two-pass streaming decode
        val bitmap = decodeSampledCoverFromEpub(epubFile, 400)
        if (bitmap != null) {
            cleanupStaleDiskCacheFiles(cacheDir, document.id, diskCacheFile.name)
            val tmpFile = File(cacheDir, "${diskCacheFile.name}.tmp")
            try {
                FileOutputStream(tmpFile).use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)
                }
                if (!tmpFile.renameTo(diskCacheFile)) {
                    tmpFile.delete()
                }
                pruneDiskCacheIfNeeded(cacheDir)
            } catch (_: Exception) {
                tmpFile.delete()
            }
            memoryCache.put(cacheKey, bitmap)
            return@withContext bitmap
        } else {
            negativeCache.put(cacheKey, true)
            return@withContext null
        }
    }
}
