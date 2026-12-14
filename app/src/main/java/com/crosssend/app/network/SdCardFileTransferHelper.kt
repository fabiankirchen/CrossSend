package com.crosssend.app.network

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.crosssend.app.CrossSendApp
import com.crosssend.app.converter.DocumentProcessor
import com.crosssend.app.util.SafeLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

internal const val MAX_SD_UPLOAD_BYTES = 150L * 1024 * 1024
private const val TAG = "SdCardFileTransferHelper"

internal sealed interface SdDownloadOutcome {
    data class Saved(val fileName: String) : SdDownloadOutcome
    data object SaveFailed : SdDownloadOutcome
    data class DownloadFailed(val fileName: String) : SdDownloadOutcome
    data class Error(val message: String) : SdDownloadOutcome
}

internal fun parentSdCardPath(currentPath: String): String {
    val parent = currentPath.trimEnd('/').substringBeforeLast('/', "")
    return if (parent.isBlank()) "/" else parent
}

internal fun isSafeSdCardPath(path: String): Boolean {
    if (path.isBlank() || path.contains('\u0000')) return false
    val normalized = path.replace('\\', '/')
    if (!normalized.startsWith("/")) return false
    val segments = normalized.split('/')
    if (segments.any { it == ".." }) return false
    return true
}

internal fun ensureInsideDirectory(dir: File, file: File): File {
    val dirCanonical = dir.canonicalFile
    val fileCanonical = file.canonicalFile
    if (!fileCanonical.path.startsWith(dirCanonical.path + File.separator)) {
        throw SecurityException("Invalid file path: $file outside of $dir")
    }
    return file
}

internal suspend fun uploadUriToSdCard(
    context: Context,
    app: CrossSendApp,
    uri: Uri,
    currentDirectory: String
): Result<Pair<String, Boolean>> {
    if (!DocumentProcessor.isSafeSharedUri(context, uri)) {
        return Result.failure(SecurityException("Unsafe shared URI"))
    }
    if (!isSafeSdCardPath(currentDirectory)) {
        return Result.failure(SecurityException("Invalid target directory"))
    }
    return try {
        withContext(Dispatchers.IO) {
            var uploadFileName = "upload_${System.currentTimeMillis()}"
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIdx != -1) {
                        uploadFileName = cursor.getString(nameIdx)
                    }
                }
            }
            uploadFileName = uploadFileName.substringAfterLast('/').substringAfterLast('\\').replace("..", "_")
            val safeFileName = File(uploadFileName).name.ifBlank { "upload_${System.currentTimeMillis()}.bin" }
            val uploadExt = safeFileName.substringAfterLast('.', "bin").takeIf { it.isNotBlank() } ?: "bin"

            val tempFile = ensureInsideDirectory(
                context.cacheDir,
                File.createTempFile("sd_upload_", ".$uploadExt", context.cacheDir)
            )
            val success = try {
                val inputStream = context.contentResolver.openInputStream(uri)
                    ?: throw IOException("Cannot open selected file")
                inputStream.use { input ->
                    tempFile.outputStream().use { output ->
                        val buffer = ByteArray(16 * 1024)
                        var totalRead = 0L
                        var read: Int
                        while (input.read(buffer).also { read = it } != -1) {
                            totalRead += read
                            if (totalRead > MAX_SD_UPLOAD_BYTES) {
                                throw IOException("File exceeds 150 MB upload limit")
                            }
                            output.write(buffer, 0, read)
                        }
                    }
                }

                val remoteTarget = "${currentDirectory.trimEnd('/')}/$safeFileName"
                app.webDavClient.uploadFile(tempFile, remoteTarget)
            } finally {
                tempFile.delete()
            }
            Result.success(safeFileName to success)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }
}

internal suspend fun downloadItemFromSdCard(
    context: Context,
    app: CrossSendApp,
    item: RemoteDavItem
): SdDownloadOutcome {
    if (!isSafeSdCardPath(item.path)) {
        return SdDownloadOutcome.Error("Invalid SD card path")
    }
    val safeName = File(item.name).name.ifBlank { "download.bin" }
    val downloadExt = safeName.substringAfterLast('.', "bin").takeIf { it.isNotBlank() } ?: "bin"
    return try {
        withContext(Dispatchers.IO) {
            val tempFile = ensureInsideDirectory(
                context.cacheDir,
                File.createTempFile("sd_transfer_", ".$downloadExt", context.cacheDir)
            )
            try {
                val success = app.webDavClient.downloadFile(item.path, tempFile)
                if (success && tempFile.exists()) {
                    val saved = saveToPublicDownloads(context, safeName, tempFile)
                    if (saved) SdDownloadOutcome.Saved(safeName) else SdDownloadOutcome.SaveFailed
                } else {
                    SdDownloadOutcome.DownloadFailed(safeName)
                }
            } finally {
                tempFile.delete()
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        SdDownloadOutcome.Error(e.message.orEmpty())
    }
}

internal suspend fun deleteItemFromSdCard(
    app: CrossSendApp,
    item: RemoteDavItem
): Boolean {
    if (!isSafeSdCardPath(item.path)) return false
    return withContext(Dispatchers.IO) {
        app.webDavClient.deleteFile(item.path)
    }
}

internal fun saveToPublicDownloads(context: Context, fileName: String, file: File): Boolean {
    return try {
        val safeName = File(fileName).name
            .replace(Regex("[^a-zA-Z0-9._-]"), "_")
            .ifBlank { "download.bin" }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
                put(
                    MediaStore.MediaColumns.MIME_TYPE,
                    when {
                        safeName.endsWith(".epub", true) -> "application/epub+zip"
                        safeName.endsWith(".pdf", true) -> "application/pdf"
                        safeName.endsWith(".bmp", true) -> "image/bmp"
                        safeName.endsWith(".png", true) -> "image/png"
                        safeName.endsWith(".jpg", true) || safeName.endsWith(".jpeg", true) -> "image/jpeg"
                        safeName.endsWith(".txt", true) -> "text/plain"
                        else -> "application/octet-stream"
                    }
                )
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/CrossPoint")
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return false
            try {
                val outputStream = resolver.openOutputStream(uri)
                if (outputStream == null) {
                    resolver.delete(uri, null, null)
                    return false
                }
                outputStream.use { output ->
                    file.inputStream().use { input -> input.copyTo(output) }
                }
                true
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
        } else {
            val baseDownloads = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
            val targetDir = File(baseDownloads, "CrossPoint").apply { mkdirs() }
            val dest = ensureInsideDirectory(targetDir, File(targetDir, safeName))
            file.copyTo(dest, overwrite = true)
            true
        }
    } catch (e: Exception) {
        SafeLogger.e(TAG, "Failed to save downloaded file to public Downloads", e)
        false
    }
}
