package com.crosssend.app.sync

import androidx.work.Data
import androidx.work.NetworkType
import androidx.work.OutOfQuotaPolicy
import com.crosssend.app.converter.DocumentProcessor
import com.crosssend.app.converter.PaywallOrLoginRequiredException
import com.crosssend.app.converter.ShareProcessOutcome
import com.crosssend.app.converter.StagedShareFile
import com.crosssend.app.share.ShareHandlerActivity
import kotlinx.coroutines.CancellationException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class ShareProcessingWorkerTest {

    @After
    fun tearDown() {
        ShareProcessingWorker.clearShareTrackingForTests()
    }

    @Test
    fun `isRetryableShareException classifies transient network vs permanent errors`() {
        assertTrue(DocumentProcessor.isRetryableShareException(UnknownHostException("offline")))
        assertTrue(DocumentProcessor.isRetryableShareException(SocketTimeoutException("timeout")))
        assertTrue(DocumentProcessor.isRetryableShareException(IOException("HTTP 503 from https://example.com")))
        assertTrue(DocumentProcessor.isRetryableShareException(IOException("Connection reset")))

        assertFalse(DocumentProcessor.isRetryableShareException(IOException("HTTP 404 from https://example.com")))
        assertFalse(DocumentProcessor.isRetryableShareException(IOException("Blocked unsafe external URL: https://127.0.0.1")))
        assertFalse(DocumentProcessor.isRetryableShareException(IOException("Response stream exceeds limit (10485760 bytes)")))
        assertFalse(DocumentProcessor.isRetryableShareException(IllegalArgumentException("Invalid URL")))
        assertFalse(DocumentProcessor.isRetryableShareException(SecurityException("Denied")))
        assertFalse(DocumentProcessor.isRetryableShareException(PaywallOrLoginRequiredException("https://example.com", "Title")))
        assertFalse(DocumentProcessor.isRetryableShareException(CancellationException("Cancelled")))
    }

    @Test
    fun `isDeduplicatableSourceUrl ignores null blank and local placeholder`() {
        assertFalse(DocumentProcessor.isDeduplicatableSourceUrl(null))
        assertFalse(DocumentProcessor.isDeduplicatableSourceUrl(""))
        assertFalse(DocumentProcessor.isDeduplicatableSourceUrl("   "))
        assertFalse(DocumentProcessor.isDeduplicatableSourceUrl("https://crosssend.local"))
        assertFalse(DocumentProcessor.isDeduplicatableSourceUrl("HTTPS://CROSSSEND.LOCAL"))
        assertTrue(DocumentProcessor.isDeduplicatableSourceUrl("https://example.com/article"))
    }

    @Test
    fun `shouldCleanupAfterOutcome preserves files only when retrying`() {
        assertTrue(ShareProcessingWorker.shouldCleanupAfterOutcome(ShareProcessOutcome.Success, willRetry = false))
        assertTrue(ShareProcessingWorker.shouldCleanupAfterOutcome(ShareProcessOutcome.PaywallOrLoginRequired, willRetry = false))
        assertTrue(ShareProcessingWorker.shouldCleanupAfterOutcome(ShareProcessOutcome.PermanentError("err"), willRetry = false))
        assertTrue(ShareProcessingWorker.shouldCleanupAfterOutcome(ShareProcessOutcome.RetryableError("err"), willRetry = false))
        assertFalse(ShareProcessingWorker.shouldCleanupAfterOutcome(ShareProcessOutcome.RetryableError("err"), willRetry = true))
    }

    @Test
    fun `isUrlOnlyShare detects pure URL shares without staged files`() {
        assertTrue(ShareProcessingWorker.isUrlOnlyShare(emptyList(), "https://example.com/news"))
        assertTrue(ShareProcessingWorker.isUrlOnlyShare(emptyList(), "Check this out: https://example.com/news"))
        assertFalse(ShareProcessingWorker.isUrlOnlyShare(emptyList(), "Plain note without link"))
        assertFalse(ShareProcessingWorker.isUrlOnlyShare(emptyList(), null))

        val staged = listOf(StagedShareFile(File("article.epub"), "article.epub", "application/epub+zip"))
        assertFalse(ShareProcessingWorker.isUrlOnlyShare(staged, "https://example.com/news"))
    }

    @Test
    fun `completed share registry tracks deduplication within TTL`() {
        val id = "share-123"
        assertFalse(ShareProcessingWorker.isShareCompleted(id, nowMs = 1_000L))
        ShareProcessingWorker.markShareCompleted(id, nowMs = 1_000L)
        assertTrue(ShareProcessingWorker.isShareCompleted(id, nowMs = 5_000L))
        assertFalse(ShareProcessingWorker.isShareCompleted(id, nowMs = 1_000L + 11L * 60L * 1000L))
    }

    @Test
    fun `extractSharedText prefers EXTRA_TEXT then EXTRA_HTML_TEXT then clipData text`() {
        assertEquals("https://a.example", ShareHandlerActivity.extractSharedText("https://a.example", "https://b.example", "https://c.example"))
        assertEquals("https://b.example", ShareHandlerActivity.extractSharedText("   ", "https://b.example", "https://c.example"))
        assertEquals("https://c.example", ShareHandlerActivity.extractSharedText(null, "", "https://c.example"))
        assertNull(ShareHandlerActivity.extractSharedText(null, "  ", "   "))
    }

    @Test
    fun `shouldIgnoreClipUriFallback ignores browser thumbnail only for text_plain URL shares`() {
        assertTrue(ShareHandlerActivity.shouldIgnoreClipUriFallback("text/plain", "https://example.com/article"))
        assertTrue(ShareHandlerActivity.shouldIgnoreClipUriFallback("TEXT/PLAIN", "Read this: https://example.com/a?b=1"))
        assertFalse(ShareHandlerActivity.shouldIgnoreClipUriFallback("text/plain", "Plain note without URL"))
        assertFalse(ShareHandlerActivity.shouldIgnoreClipUriFallback("image/png", "https://example.com/article"))
        assertFalse(ShareHandlerActivity.shouldIgnoreClipUriFallback("application/pdf", "https://example.com/file.pdf"))
    }

    @Test
    fun `buildWorkRequest configures non-expedited fallback and retry requests`() {
        val input = Data.Builder().putString("share_id", "s1").build()

        val fallbackReq = ShareProcessingWorker.buildWorkRequest(
            inputData = input,
            requireNetwork = false,
            initialDelaySeconds = 20L,
            expedited = false
        )
        assertEquals(NetworkType.NOT_REQUIRED, fallbackReq.workSpec.constraints.requiredNetworkType)
        assertEquals(20_000L, fallbackReq.workSpec.initialDelay)
        assertFalse(fallbackReq.workSpec.expedited)

        val retryReq = ShareProcessingWorker.buildWorkRequest(
            inputData = input,
            requireNetwork = ShareProcessingWorker.isUrlOnlyShare(emptyList(), "https://example.com/article"),
            initialDelaySeconds = 0L,
            expedited = false
        )
        assertEquals(NetworkType.CONNECTED, retryReq.workSpec.constraints.requiredNetworkType)
        assertEquals(0L, retryReq.workSpec.initialDelay)
        assertFalse(retryReq.workSpec.expedited)
    }

    @Test
    fun `buildWorkRequest attaches NetworkType CONNECTED only for URL-only shares and configures immediate expedited execution`() {
        val input = Data.Builder().putString("share_id", "s1").build()

        val urlOnlyReq = ShareProcessingWorker.buildWorkRequest(
            inputData = input,
            requireNetwork = ShareProcessingWorker.isUrlOnlyShare(emptyList(), "https://example.com/article"),
            initialDelaySeconds = 0L,
            expedited = true
        )
        assertEquals(NetworkType.CONNECTED, urlOnlyReq.workSpec.constraints.requiredNetworkType)
        assertEquals(0L, urlOnlyReq.workSpec.initialDelay)
        assertTrue(urlOnlyReq.workSpec.expedited)
        assertEquals(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST, urlOnlyReq.workSpec.outOfQuotaPolicy)

        val localFile = listOf(StagedShareFile(File("book.epub"), "book.epub", "application/epub+zip"))
        val localFileReq = ShareProcessingWorker.buildWorkRequest(
            inputData = input,
            requireNetwork = ShareProcessingWorker.isUrlOnlyShare(localFile, "https://example.com/article"),
            initialDelaySeconds = 0L,
            expedited = true
        )
        assertEquals(NetworkType.NOT_REQUIRED, localFileReq.workSpec.constraints.requiredNetworkType)
        assertEquals(0L, localFileReq.workSpec.initialDelay)
        assertTrue(localFileReq.workSpec.expedited)
    }
}
