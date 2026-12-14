package com.crosssend.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SafeLoggerTest {

    @Test
    fun `redactUrl strips credentials path query and fragment while preserving scheme host and non-default port`() {
        val raw = "https://alice:s3cr3t@news.example.com:8443/2026/11/private-article-slug?token=xyz123&uid=42#comments"
        assertEquals("https://news.example.com:8443/...", SafeLogger.redactUrl(raw))
    }

    @Test
    fun `redactUrl omits default ports and formats root-only URLs without ellipsis`() {
        assertEquals("https://example.com/", SafeLogger.redactUrl("https://example.com:443"))
        assertEquals("https://example.com/", SafeLogger.redactUrl("https://example.com/?token=secret#frag"))
        assertEquals("http://192.168.4.1/", SafeLogger.redactUrl("http://192.168.4.1:80/"))
        assertEquals("http://192.168.4.1:8080/...", SafeLogger.redactUrl("http://192.168.4.1:8080/api/status?k=v"))
    }

    @Test
    fun `redactUrl handles content file mailto data null blank and invalid inputs`() {
        assertEquals("<empty>", SafeLogger.redactUrl(null))
        assertEquals("<empty>", SafeLogger.redactUrl("   "))

        assertEquals(
            "content://com.android.providers.downloads.documents/...",
            SafeLogger.redactUrl("content://com.android.providers.downloads.documents/document/raw%3A123?token=abc")
        )
        assertEquals(
            "content://com.example.provider/...",
            SafeLogger.redactUrl("content://user:pass@com.example.provider/items/1")
        )
        assertEquals("content:<redacted>", SafeLogger.redactUrl("content:///document/1"))

        assertEquals("file:<redacted>", SafeLogger.redactUrl("file:///data/user/0/com.crosssend.app/files/book.epub"))
        assertEquals("mailto:<redacted>", SafeLogger.redactUrl("MAILTO:reader@example.com?subject=hi"))
        assertEquals("data:<redacted>", SafeLogger.redactUrl("data:text/html,<script>alert(1)</script>"))

        assertEquals("<invalid-url>", SafeLogger.redactUrl("not a url"))
        assertEquals("<invalid-url>", SafeLogger.redactUrl("ftp://example.com/archive.zip"))
        assertEquals("<invalid-url>", SafeLogger.redactUrl("https://"))
    }

    @Test
    fun `redactPath strips directory hierarchy query strings raw filenames and embedded URLs`() {
        assertEquals("<empty>", SafeLogger.redactPath(null))
        assertEquals("<empty>", SafeLogger.redactPath("  "))
        assertEquals("<root>", SafeLogger.redactPath("/"))

        assertEquals(
            ".../<redacted>.epub",
            SafeLogger.redactPath("/data/user/0/com.crosssend.app/files/books/reader_doc.epub?token=secret#part")
        )
        assertEquals(
            ".../<redacted>.pdf",
            SafeLogger.redactPath("""C:\Users\reader\Documents\secret.pdf""")
        )
        assertEquals(
            "<redacted-path>",
            SafeLogger.redactPath("/data/user/0/com.crosssend.app/cache/")
        )
        assertEquals(
            "<redacted-path>",
            SafeLogger.redactPath("/tmp/.hidden")
        )
        assertEquals(
            "<redacted-path>",
            SafeLogger.redactPath("/tmp/file.toolongextension")
        )
        assertEquals(
            "https://example.com/...",
            SafeLogger.redactPath("https://example.com/private/doc.epub?sig=123")
        )
        assertEquals(
            "<redacted-path>",
            SafeLogger.redactPath("/tmp/cache/https://example.com/secret")
        )

        val longName = "a".repeat(80) + ".epub"
        val redactedLong = SafeLogger.redactPath("/storage/emulated/0/Download/$longName")
        assertEquals(".../<redacted>.epub", redactedLong)
    }

    @Test
    fun `sanitizeMessage redacts multiple URLs private paths content file ws wss sdcard and emails`() {
        val raw = "Sync failed for https://user:pw@sub.example.com/article/slug?auth=1 " +
            "and http://192.168.4.1:8080/upload?x=y while reading " +
            "/data/user/0/com.crosssend.app/files/books/secret.epub and " +
            "/storage/emulated/0/Download/note.txt or /sdcard/Books/title.epub or " +
            "/Users/alice/test.txt or /home/bob/doc " +
            "uri=content://com.android.providers.downloads/document/42 " +
            "local=file:///data/local/tmp/secret.txt " +
            "sock=ws://192.168.4.1:81/upload?tok=1 wss://relay.example.com/stream " +
            "user=reader@example.com"

        val sanitized = SafeLogger.sanitizeMessage(raw, redactHostsInUrls = false)
        assertFalse(sanitized.contains("user:pw"))
        assertFalse(sanitized.contains("article/slug"))
        assertFalse(sanitized.contains("auth=1"))
        assertFalse(sanitized.contains("x=y"))
        assertFalse(sanitized.contains("/data/user/0"))
        assertFalse(sanitized.contains("/storage/emulated/0"))
        assertFalse(sanitized.contains("/sdcard/"))
        assertFalse(sanitized.contains("/Users/alice"))
        assertFalse(sanitized.contains("/home/bob"))
        assertFalse(sanitized.contains("document/42"))
        assertFalse(sanitized.contains("secret.txt"))
        assertFalse(sanitized.contains("tok=1"))
        assertFalse(sanitized.contains("/stream"))
        assertFalse(sanitized.contains("reader@example.com"))

        assertTrue(sanitized.contains("https://sub.example.com/..."))
        assertTrue(sanitized.contains("http://192.168.4.1:8080/..."))
        assertTrue(sanitized.contains("content://com.android.providers.downloads/..."))
        assertTrue(sanitized.contains("file:<redacted>"))
        assertTrue(sanitized.contains("ws://192.168.4.1:81/..."))
        assertTrue(sanitized.contains("wss://relay.example.com/..."))
        assertTrue(sanitized.contains("<local-path>"))
        assertTrue(sanitized.contains("<redacted-email>"))

        assertEquals("", SafeLogger.sanitizeMessage(null))
        assertEquals("", SafeLogger.sanitizeMessage("   "))

        val overlong = "x".repeat(600)
        val truncated = SafeLogger.sanitizeMessage(overlong)
        assertEquals(500, truncated.length)
        assertTrue(truncated.endsWith("..."))
    }

    @Test
    fun `formatLogMessage sanitizes throwable message without exposing raw URLs or paths`() {
        val exception = IllegalStateException(
            "HTTP 500 from https://tok:sec@api.example.com/v1/user?id=99 reading /data/user/0/com.crosssend.app/cache/item"
        )
        val formatted = SafeLogger.formatLogMessage(
            "Upload error for https://example.com/a/b?k=1",
            exception,
            redactHostsInUrls = false
        )

        assertTrue(formatted.contains("Upload error for https://example.com/..."))
        assertTrue(formatted.contains("IllegalStateException: HTTP 500 from https://api.example.com/... reading <local-path>"))
        assertFalse(formatted.contains("tok:sec"))
        assertFalse(formatted.contains("id=99"))
        assertFalse(formatted.contains("/data/user/0"))
    }

    @Test
    fun `sanitizeMessage redacts standalone IPv4 IPv6 MAC and release-mode URL hosts`() {
        val raw = "Peer 192.168.1.42 mac AA:BB:CC:DD:EE:FF ipv6 2001:db8:85a3::8a2e:370:7334 failed https://private.news.com/article"
        val releaseSanitized = SafeLogger.sanitizeMessage(raw, redactHostsInUrls = true)
        assertFalse(releaseSanitized.contains("192.168.1.42"))
        assertFalse(releaseSanitized.contains("AA:BB:CC:DD:EE:FF"))
        assertFalse(releaseSanitized.contains("2001:db8"))
        assertFalse(releaseSanitized.contains("private.news.com"))
        assertTrue(releaseSanitized.contains("<redacted-ip>"))
        assertTrue(releaseSanitized.contains("<redacted-mac>"))
        assertTrue(releaseSanitized.contains("https://<redacted-host>/..."))

        val prevDebug = SafeLogger.isDebugBuild
        try {
            SafeLogger.isDebugBuild = false
            assertEquals("<redacted-host>", SafeLogger.redactHost("private.news.com"))
            SafeLogger.isDebugBuild = true
            assertEquals("private.news.com", SafeLogger.redactHost("private.news.com"))
        } finally {
            SafeLogger.isDebugBuild = prevDebug
        }
    }

    @Test
    fun `d w and e succeed silently under plain JVM unit tests`() {
        val error = RuntimeException("Failed https://secret.example.com/path?token=123 at /Users/dev/file.txt")
        SafeLogger.d("SafeLoggerTest", "Debug https://example.com/a?b=c")
        SafeLogger.w("SafeLoggerTest", "Warn /data/user/0/com.crosssend.app/files/a.epub")
        SafeLogger.w("SafeLoggerTest", "Warn with throwable", error)
        SafeLogger.e("SafeLoggerTest", "Error /storage/emulated/0/Download/b.pdf", error)
    }

    @Test
    fun `formatLogMessage omits throwable message in release mode to prevent hostname leaks`() {
        val err = java.net.UnknownHostException("Unable to resolve host \"internal.corp.local\"")
        val releaseOut = SafeLogger.formatLogMessage("Network error", err, redactHostsInUrls = true)
        assertEquals("Network error (UnknownHostException)", releaseOut)
        assertFalse(releaseOut.contains("internal.corp.local"))
    }
}
