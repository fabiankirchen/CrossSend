package com.crosssend.app.converter

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

class DocumentProcessorSecurityTest {

    private fun sanitizeFilename(name: String): String {
        return name.replace(Regex("[^a-zA-Z0-9äöüÄÖÜß_-]"), "_")
            .replace(Regex("_+"), "_")
            .trim('_')
            .ifBlank { "Dokument" }
            .take(50)
    }

    private fun sanitizeFileNameWithExtension(rawName: String, fallbackExt: String = ""): String {
        val cleanName = rawName.substringAfterLast('/').substringAfterLast('\\')
        val dotIndex = cleanName.lastIndexOf('.')
        val (baseName, ext) = if (dotIndex >= 0) {
            cleanName.substring(0, dotIndex) to cleanName.substring(dotIndex + 1)
        } else {
            cleanName to fallbackExt
        }
        val safeBase = sanitizeFilename(baseName)
        val safeExt = ext.replace(Regex("[^a-zA-Z0-9]"), "").take(10)
        return if (safeExt.isNotBlank()) "$safeBase.$safeExt" else safeBase
    }

    private fun ensureInsideDirectory(file: File, dir: File): File {
        val dirCanonical = dir.canonicalPath
        val fileCanonical = file.canonicalPath
        if (!fileCanonical.startsWith(dirCanonical + File.separator)) {
            throw SecurityException("Ungültiger Dateipfad")
        }
        return file
    }

    @Test
    fun `sanitizeFileNameWithExtension strips Unix and Windows path traversal`() {
        val unixTraversal = "../../databases/crosssend_db.epub"
        assertEquals("crosssend_db.epub", sanitizeFileNameWithExtension(unixTraversal))

        val winTraversal = "..\\..\\shared_prefs\\crosspoint_prefs.xml"
        assertEquals("crosspoint_prefs.xml", sanitizeFileNameWithExtension(winTraversal))

        val dotDotOnly = "../..//.epub"
        assertEquals("Dokument.epub", sanitizeFileNameWithExtension(dotDotOnly))
    }

    @Test(expected = SecurityException::class)
    fun `ensureInsideDirectory rejects file outside target directory`() {
        val tempRoot = Files.createTempDirectory("crosssend_test").toFile()
        try {
            val libraryDir = File(tempRoot, "library").apply { mkdirs() }
            val maliciousFile = File(libraryDir, "../databases/crosssend_db")
            ensureInsideDirectory(maliciousFile, libraryDir)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `ensureInsideDirectory accepts valid file inside target directory`() {
        val tempRoot = Files.createTempDirectory("crosssend_test").toFile()
        try {
            val libraryDir = File(tempRoot, "library").apply { mkdirs() }
            val safeFile = File(libraryDir, sanitizeFileNameWithExtension("../../The_Undertow.epub"))
            val verified = ensureInsideDirectory(safeFile, libraryDir)
            assertEquals("The_Undertow.epub", verified.name)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `browser screenshot hash detection matches 32-digit numeric preview filenames`() {
        val screenshotName = "17906035008253437531390400816114.png"
        val baseTitle = screenshotName.substringBeforeLast('.')
        val isScreenshotHash = baseTitle.matches(Regex("^\\d{16,}$"))
        assertTrue(isScreenshotHash)

        val validBookName = "1984_George_Orwell.epub"
        assertFalse(validBookName.substringBeforeLast('.').matches(Regex("^\\d{16,}$")))
    }

    @Test
    fun `isSafeExternalImageUrl blocks loopback private and link-local SSRF targets`() {
        assertFalse(EInkImageOptimizer.isSafeExternalImageUrl("http://127.0.0.1/admin"))
        assertFalse(EInkImageOptimizer.isSafeExternalImageUrl("http://localhost:8080/secret.png"))
        assertFalse(EInkImageOptimizer.isSafeExternalImageUrl("http://192.168.4.1/api/status"))
        assertFalse(EInkImageOptimizer.isSafeExternalImageUrl("http://10.0.0.1/internal.jpg"))
        assertFalse(EInkImageOptimizer.isSafeExternalImageUrl("http://169.254.169.254/latest/meta-data/"))
        assertFalse(EInkImageOptimizer.isSafeExternalImageUrl("file:///etc/passwd"))
        assertFalse(EInkImageOptimizer.isSafeExternalImageUrl("http://crosspoint.local/cover.jpg"))
        assertFalse(EInkImageOptimizer.isSafeExternalImageUrl("javascript:alert(1)"))
        assertFalse(EInkImageOptimizer.isSafeExternalImageUrl("about:blank"))
        assertTrue(EInkImageOptimizer.isSafeExternalImageUrl("https://example.com/article.html"))
        assertTrue(EInkImageOptimizer.isSafeExternalUrl("https://news.ycombinator.com/item?id=1"))
    }

    @Test
    fun `isSafeHttpsExternalUrl blocks cleartext http internal targets and allows external https`() {
        assertFalse(EInkImageOptimizer.isSafeHttpsExternalUrl("http://example.com/article.html"))
        assertFalse(EInkImageOptimizer.isSafeHttpsExternalUrl("HTTP://example.com/feed.xml"))
        assertFalse(EInkImageOptimizer.isSafeHttpsExternalUrl("https://127.0.0.1/admin"))
        assertFalse(EInkImageOptimizer.isSafeHttpsExternalUrl("https://localhost:8443/secret"))
        assertFalse(EInkImageOptimizer.isSafeHttpsExternalUrl("https://192.168.4.1/api/status"))
        assertFalse(EInkImageOptimizer.isSafeHttpsExternalUrl("https://10.0.0.1/internal"))
        assertFalse(EInkImageOptimizer.isSafeHttpsExternalUrl("https://169.254.169.254/latest/meta-data/"))
        assertFalse(EInkImageOptimizer.isSafeHttpsExternalUrl("https://crosspoint.local/cover.jpg"))
        assertFalse(EInkImageOptimizer.isSafeHttpsExternalUrl("file:///etc/passwd"))
        assertFalse(EInkImageOptimizer.isSafeHttpsExternalUrl("javascript:alert(1)"))
        assertTrue(EInkImageOptimizer.isSafeHttpsExternalUrl("https://example.com/article.html"))
        assertTrue(EInkImageOptimizer.isSafeHttpsExternalUrl("  https://news.ycombinator.com/rss  "))
    }

    @Test
    fun `isSafeExternalImageUrl allows fc and fd domains while blocking IPv6 ULA literals`() {
        assertTrue(EInkImageOptimizer.isSafeExternalImageUrl("https://fcd.example.com/article"))
        assertTrue(EInkImageOptimizer.isSafeExternalImageUrl("https://fdn.org/feed.xml"))
        assertTrue(EInkImageOptimizer.isSafeExternalImageUrl("https://fc.example.org/cover.jpg"))
        assertTrue(EInkImageOptimizer.isSafeExternalImageUrl("https://fd-news.example.net/image.png"))

        assertFalse(EInkImageOptimizer.isSafeExternalImageUrl("https://[fc00::1]/secret"))
        assertFalse(EInkImageOptimizer.isSafeExternalImageUrl("https://[fd12:3456:789a::1]/secret"))
        assertFalse(EInkImageOptimizer.isSafeExternalImageUrl("https://[FC00::1]/secret"))
        assertFalse(EInkImageOptimizer.isSafeExternalImageUrl("https://[FD00::1]/secret"))
    }

    @Test
    fun `readBoundedBytes reads exact and under-limit streams and rejects oversized streams`() {
        val payload = ByteArray(1024) { (it % 251).toByte() }

        val underLimit = DocumentProcessor.readBoundedBytes(ByteArrayInputStream(payload), 2048)
        assertArrayEquals(payload, underLimit)

        val exactLimit = DocumentProcessor.readBoundedBytes(ByteArrayInputStream(payload), 1024)
        assertArrayEquals(payload, exactLimit)

        val overLimit = DocumentProcessor.readBoundedBytes(ByteArrayInputStream(payload), 1023)
        assertNull(overLimit)

        val negativeLimit = DocumentProcessor.readBoundedBytes(ByteArrayInputStream(payload), -1)
        assertNull(negativeLimit)

        val emptyWithinZero = DocumentProcessor.readBoundedBytes(ByteArrayInputStream(ByteArray(0)), 0)
        assertArrayEquals(ByteArray(0), emptyWithinZero)
    }

    @Test
    fun `copyBounded copies up to limit and returns -1 when limit is exceeded`() {
        val payload = ByteArray(20000) { (it % 127).toByte() }

        val okOut = ByteArrayOutputStream()
        val copied = DocumentProcessor.copyBounded(ByteArrayInputStream(payload), okOut, 20000L)
        assertEquals(20000L, copied)
        assertArrayEquals(payload, okOut.toByteArray())

        val failOut = ByteArrayOutputStream()
        val rejected = DocumentProcessor.copyBounded(ByteArrayInputStream(payload), failOut, 19999L)
        assertEquals(-1L, rejected)
        assertTrue(failOut.size() < payload.size)

        val negativeOut = ByteArrayOutputStream()
        assertEquals(-1L, DocumentProcessor.copyBounded(ByteArrayInputStream(payload), negativeOut, -1L))
    }

    @Test
    fun `RemoteImageLoader uses deterministic SHA-256 filenames and prunes oldest files beyond limit`() {
        val urlA = "https://example.com/thumb/a.jpg"
        val urlB = "https://example.com/thumb/b.jpg"
        val nameA = com.crosssend.app.util.RemoteImageLoader.cacheFileNameForUrl(urlA)
        val nameB = com.crosssend.app.util.RemoteImageLoader.cacheFileNameForUrl(urlB)

        assertTrue(nameA.matches(Regex("^thumb_[0-9a-f]{32}\\.jpg$")))
        assertEquals(nameA, com.crosssend.app.util.RemoteImageLoader.cacheFileNameForUrl(urlA))
        assertFalse(nameA == nameB)

        val tempDir = Files.createTempDirectory("rss_thumbs_prune_test").toFile()
        try {
            val baseTime = 1_700_000_000_000L
            for (i in 0 until 210) {
                val f = File(tempDir, "thumb_$i.jpg")
                f.writeBytes(byteArrayOf(1, 2, 3))
                f.setLastModified(baseTime + i * 1000L)
            }
            com.crosssend.app.util.RemoteImageLoader.pruneDiskCacheIfNeeded(tempDir, nowMs = baseTime + 500_000L, force = true)
            val remaining = tempDir.listFiles()?.map { it.name }?.toSet().orEmpty()
            assertEquals(200, remaining.size)
            for (i in 0 until 10) {
                assertFalse("Oldest file thumb_$i.jpg should have been evicted", "thumb_$i.jpg" in remaining)
            }
            assertTrue("Newest file thumb_209.jpg should remain", "thumb_209.jpg" in remaining)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `EInkImageOptimizer getSafeInternetClient reuses cached fallback client`() {
        val defaultClient = EInkImageOptimizer.getSafeInternetClient()
        val sameDefault = EInkImageOptimizer.getSafeInternetClient(15, 15, true, null)
        assertTrue(defaultClient === sameDefault)

        val customA = EInkImageOptimizer.getSafeInternetClient(connectTimeoutSeconds = 8, readTimeoutSeconds = 10)
        val customB = EInkImageOptimizer.getSafeInternetClient(connectTimeoutSeconds = 8, readTimeoutSeconds = 10)
        assertTrue(customA === customB)
        assertEquals(8_000, customA.connectTimeoutMillis)
        assertEquals(10_000, customA.readTimeoutMillis)
    }

    @Test
    fun `isSafeSharedUri helpers reject proc sys dev data and userId-prefixed own fileprovider`() {
        val pkg = "com.crosssend.app"
        val privateDirs = listOf(
            "/data/user/0/$pkg",
            "/data/user/0/$pkg/files",
            "/data/user/0/$pkg/cache",
            "/storage/emulated/0/Android/data/$pkg"
        )
        val externalRoots = listOf("/storage/emulated", "/storage", "/sdcard")

        val procUri = java.net.URI.create("file:///proc/self/environ")
        assertFalse(DocumentProcessor.isSafeSharedFilePath(procUri.path, pkg, privateDirs, externalRoots))
        assertFalse(DocumentProcessor.isSafeSharedFilePath("/sys/kernel/debug", pkg, privateDirs, externalRoots))
        assertFalse(DocumentProcessor.isSafeSharedFilePath("/dev/urandom", pkg, privateDirs, externalRoots))
        assertFalse(DocumentProcessor.isSafeSharedFilePath("/data/local/tmp/x.epub", pkg, privateDirs, externalRoots))
        assertFalse(DocumentProcessor.isSafeSharedFilePath("/etc/passwd", pkg, privateDirs, externalRoots))
        assertFalse(DocumentProcessor.isSafeSharedFilePath("/storage/emulated/0/Android/data/$pkg/files/a.epub", pkg, privateDirs, externalRoots))
        assertTrue(DocumentProcessor.isSafeSharedFilePath("/storage/emulated/0/Download/book.epub", pkg, privateDirs, externalRoots))

        val userPrefixedOwnProvider = java.net.URI.create("content://0@com.crosssend.app.fileprovider/cache/secret.pdf")
        assertFalse(DocumentProcessor.isSafeSharedContentAuthority(userPrefixedOwnProvider.authority, pkg))
        assertFalse(DocumentProcessor.isSafeSharedContentAuthority("com.crosssend.app.fileprovider", pkg))
        assertFalse(DocumentProcessor.isSafeSharedContentAuthority("10@COM.CROSSSEND.APP.FILEPROVIDER", pkg))
        assertTrue(DocumentProcessor.isSafeSharedContentAuthority("0@com.android.providers.downloads.documents", pkg))
        assertTrue(DocumentProcessor.isSafeSharedContentAuthority("com.android.externalstorage.documents", pkg))
    }

    @Test
    fun `isSafeHttpsExternalUrl allows modern query characters while blocking obfuscated SSRF hosts`() {
        assertTrue(EInkImageOptimizer.isSafeHttpsExternalUrl("https://cdn.privacy-mgmt.com/wrapper/v2/messages?env=prod&body={\"accountId\":7842}"))
        assertTrue(EInkImageOptimizer.isSafeHttpsExternalUrl("https://fonts.googleapis.com/css2?family=Inter:wght@400;600|Lora"))
        assertTrue(EInkImageOptimizer.isSafeHttpsExternalUrl("https://api.example.com/graphql?variables=[1,2,3]"))

        assertFalse(EInkImageOptimizer.isSafeHttpsExternalUrl("https://0x7f000001/admin"))
        assertFalse(EInkImageOptimizer.isSafeHttpsExternalUrl("https://0177.0.0.1/admin"))
        assertFalse(EInkImageOptimizer.isSafeHttpsExternalUrl("https://2130706433/admin"))
        assertFalse(EInkImageOptimizer.isSafeHttpsExternalUrl("https://127.0.0.1/admin"))
        assertFalse(EInkImageOptimizer.isSafeHttpsExternalUrl("https://[fc00::1]/secret"))
        assertFalse(EInkImageOptimizer.isSafeHttpsExternalUrl("https://sub.localhost/admin"))
        assertFalse(EInkImageOptimizer.isSafeHttpsExternalUrl("https://192.0.0.1/admin"))
        assertFalse(EInkImageOptimizer.isSafeHttpsExternalUrl("https://198.18.0.1/admin"))
        assertFalse(EInkImageOptimizer.isSafeHttpsExternalUrl("https://240.0.0.1/admin"))
        assertFalse(EInkImageOptimizer.isSafeHttpsExternalUrl("https://[64:ff9b::1]/admin"))
        assertFalse(EInkImageOptimizer.isSafeHttpsExternalUrl("https://[::127.0.0.1]/admin"))
        assertFalse(DocumentProcessor.isSafeSharedContentAuthority("", "com.crosssend.app"))
        assertFalse(DocumentProcessor.isSafeSharedContentAuthority(null, "com.crosssend.app"))
    }

    @Test
    fun `EpubBuilder rewriteAndSanitizeBodyDom enforces strict tag and attribute allowlist`() {
        val builder = EpubBuilder()
        val dirtyHtml = """
            <p class="good bad!class" style="color:red" onclick="alert(1)">Hello <a href="https://example.com" target="_blank" download="x.apk">Link</a></p>
            <template><script>alert(2)</script></template>
            <svg><circle cx="1" cy="1" r="1"/></svg>
            <math><mi>x</mi></math>
            <textarea>secret</textarea>
            <div poster="https://evil.com/x.jpg" srcset="https://evil.com/y.jpg">Text</div>
        """.trimIndent()
        val out = builder.rewriteAndSanitizeBodyDom(dirtyHtml, emptyList())
        assertTrue(out.contains("class=\"good\""))
        assertFalse(out.contains("bad!class"))
        assertFalse(out.contains("style="))
        assertFalse(out.contains("onclick"))
        assertFalse(out.contains("target="))
        assertFalse(out.contains("download="))
        assertFalse(out.contains("<template"))
        assertFalse(out.contains("<svg"))
        assertFalse(out.contains("<math"))
        assertFalse(out.contains("<textarea"))
        assertFalse(out.contains("poster="))
        assertFalse(out.contains("srcset="))
    }

    @Test
    fun `buildReducedMobileUserAgentFromDefault strips PII while preserving Chrome major version`() {
        val rawPixelUa =
            "Mozilla/5.0 (Linux; Android 17; Pixel 10 Pro Build/BP2A.260105.001; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/145.0.7632.104 Mobile Safari/537.36"
        val reduced = WebPageXtchRenderer.buildReducedMobileUserAgentFromDefault(rawPixelUa)
        assertEquals(
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/145.0.0.0 Mobile Safari/537.36",
            reduced
        )
        assertFalse(reduced.contains("Pixel"))
        assertFalse(reduced.contains("BP2A"))
        assertFalse(reduced.contains("; wv"))

        assertEquals(
            WebPageXtchRenderer.MOBILE_USER_AGENT_PUBLIC,
            WebPageXtchRenderer.buildReducedMobileUserAgentFromDefault(null)
        )
        assertEquals(
            WebPageXtchRenderer.MOBILE_USER_AGENT_PUBLIC,
            WebPageXtchRenderer.buildReducedMobileUserAgentFromDefault("invalid-ua")
        )
    }

    @Test
    fun `pixel-bomb guard, backslash-slash URI block, and IPv6 transition SSRF checks hold`() {
        assertFalse(EInkImageOptimizer.isAllowedImageDimensions(65_000, 700))
        assertFalse(EInkImageOptimizer.isAllowedImageDimensions(0, 100))
        assertTrue(EInkImageOptimizer.isAllowedImageDimensions(1200, 1600))
        assertTrue(EInkImageOptimizer.computeBoundedSampleSize(8000, 400, 480, 800) >= 4)

        assertFalse(EInkImageOptimizer.isSafeHtmlUri("/\\evil.com", allowRelative = true))
        assertTrue(EInkImageOptimizer.isSafeHtmlUri("/articles/1", allowRelative = true))

        assertFalse(EInkImageOptimizer.isSafeHttpsExternalUrl("https://[64:ff9b:1::1]/admin"))
        assertFalse(EInkImageOptimizer.isSafeHttpsExternalUrl("https://[2002:7f00:0001::]/admin"))
        assertFalse(EInkImageOptimizer.isSafeHttpsExternalUrl("https://[2001::1]/admin"))
    }

    @Test
    fun `isSafeExternalImageUrl blocks trailing dot localhost and local suffixes`() {
        assertFalse(EInkImageOptimizer.isSafeExternalImageUrl("https://localhost./admin"))
        assertFalse(EInkImageOptimizer.isSafeExternalImageUrl("https://crosspoint.local./api/status"))
        assertFalse(EInkImageOptimizer.isSafeExternalImageUrl("https://metadata.google.internal./computeMetadata/v1/"))
        assertFalse(EInkImageOptimizer.isSafeHttpsExternalUrl("https://localhost./"))
    }

    @Test
    fun `isSafeInetAddress blocks IPv4-compatible IPv6 high octets`() {
        val compat128 = java.net.InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x80.toByte()))
        val compat255 = java.net.InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xFF.toByte()))
        assertFalse(EInkImageOptimizer.isSafeInetAddress(compat128))
        assertFalse(EInkImageOptimizer.isSafeInetAddress(compat255))
    }

    @Test
    fun `SyncManifestCodec rejects root remotePath slash`() {
        val json = """
            {
              "version": 1,
              "updatedAt": 1700000000,
              "entries": [
                {"id": "1", "remotePath": "/", "type": "ARTICLE", "status": "ACTIVE"},
                {"id": "2", "remotePath": "/crosssend/articles/valid.epub", "type": "ARTICLE", "status": "ACTIVE"}
              ]
            }
        """.trimIndent()
        val manifest = com.crosssend.app.sync.SyncManifestCodec.parse(json)
        org.junit.Assert.assertNotNull(manifest)
        assertEquals(1, manifest!!.entries.size)
        assertEquals("/crosssend/articles/valid.epub", manifest.entries[0].remotePath)
    }

    @Test
    fun `EpubBuilder strips HTML comments and normalizes sectioning tags`() {
        val doc = EpubBuilder().rewriteAndSanitizeBodyDocument(
            "<section><!-- double--dash comment --><p>Hello</p><time>2026</time></section>",
            emptyList()
        )
        val html = doc.body().html()
        assertFalse(html.contains("double--dash"))
        assertFalse(html.contains("<section"))
        assertFalse(html.contains("<time"))
        assertTrue(html.contains("Hello"))
    }
}
