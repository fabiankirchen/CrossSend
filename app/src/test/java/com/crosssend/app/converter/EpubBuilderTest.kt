package com.crosssend.app.converter

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

class EpubBuilderTest {

    private val builder = EpubBuilder()

    private inline fun withTempDir(block: (File) -> Unit) {
        val tempDir = Files.createTempDirectory("epub_builder_test_").toFile()
        try {
            block(tempDir)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun readZipEntryText(zipFile: ZipFile, entryPath: String): String {
        val entry = zipFile.getEntry(entryPath)
            ?: throw AssertionError("Missing ZIP entry: $entryPath")
        return zipFile.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    @Test
    fun `buildEpub writes compliant mimetype first entry and container xml`() {
        withTempDir { tempDir ->
            val outputFile = File(tempDir, "spec.epub")
            val success = runBlocking {
                builder.buildEpub(
                    title = "EPUB Spec Test",
                    author = "CrossSend Author",
                    contentHtml = "<p>Hello CrossPoint reader.</p>",
                    coverImage = null,
                    inlineImages = emptyList(),
                    outputFile = outputFile,
                    language = "en"
                )
            }

            assertTrue("buildEpub should succeed", success)
            assertTrue("Output EPUB file should exist", outputFile.exists())

            ZipInputStream(FileInputStream(outputFile)).use { zis ->
                val firstEntry = zis.nextEntry
                    ?: throw AssertionError("EPUB archive must have a first entry")
                assertEquals("mimetype", firstEntry.name)
                assertEquals(ZipEntry.STORED, firstEntry.method)
                val extra = firstEntry.extra
                assertTrue("mimetype must have no extra field", extra == null || extra.isEmpty())

                val mimetypeContent = zis.readBytes().toString(Charsets.US_ASCII)
                assertEquals("application/epub+zip", mimetypeContent)
            }

            ZipFile(outputFile).use { zipFile ->
                val mimeZipEntry = zipFile.getEntry("mimetype")
                    ?: throw AssertionError("ZipFile should contain mimetype entry")
                assertEquals(ZipEntry.STORED, mimeZipEntry.method)
                assertEquals(20L, mimeZipEntry.size)
                assertEquals(20L, mimeZipEntry.compressedSize)

                val containerXml = readZipEntryText(zipFile, "META-INF/container.xml")
                assertTrue(
                    "container.xml must point to OEBPS/content.opf",
                    containerXml.contains("full-path=\"OEBPS/content.opf\"")
                )
                assertTrue(
                    "container.xml must declare OPF media-type",
                    containerXml.contains("media-type=\"application/oebps-package+xml\"")
                )
            }
        }
    }

    @Test
    fun `buildEpub rewrites bundled images and strips unbundled or missing images`() {
        withTempDir { tempDir ->
            val validImgFile = File(tempDir, "pic.jpg").apply {
                writeBytes(
                    byteArrayOf(
                        0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(),
                        0x00, 0x10, 0x4A, 0x46, 0x49, 0x46, 0x00, 0x01
                    )
                )
            }
            val missingImgFile = File(tempDir, "does_not_exist.jpg")

            val inlineImg = OptimizedImage(
                originalUrl = "https://cdn.example.com/pic.jpg?utm_source=x",
                localFile = validImgFile,
                relativePath = "images/img_1.jpg",
                width = 400,
                height = 300,
                mediaType = "image/jpeg",
                isCover = false,
                colorCoverFile = null
            )
            val missingImg = OptimizedImage(
                originalUrl = "https://missing.example/broken.jpg",
                localFile = missingImgFile,
                relativePath = "images/img_missing.jpg",
                width = 200,
                height = 100,
                mediaType = "image/jpeg",
                isCover = false,
                colorCoverFile = null
            )

            val html = """
                <p><img src="https://cdn.example.com/pic.jpg?utm_source=x" srcset="big.jpg 2x" data-src="lazy.jpg" alt="Photo"></p>
                <p><img src="https://tracker.evil.example/pixel.gif" alt="Pixel"></p>
                <p><img src="https://missing.example/broken.jpg" alt="Missing"></p>
            """.trimIndent()

            val outputFile = File(tempDir, "images.epub")
            val success = runBlocking {
                builder.buildEpub(
                    title = "Image Rewriting Test",
                    author = "Tester",
                    contentHtml = html,
                    coverImage = null,
                    inlineImages = listOf(inlineImg, missingImg),
                    outputFile = outputFile,
                    language = "en"
                )
            }

            assertTrue("buildEpub should succeed", success)

            ZipFile(outputFile).use { zipFile ->
                val chapterXhtml = readZipEntryText(zipFile, "OEBPS/chapter_1.xhtml")
                assertTrue("Valid image src must be rewritten", chapterXhtml.contains("src=\"images/img_1.jpg\""))
                assertTrue("Valid image width must be added", chapterXhtml.contains("width=\"400\""))
                assertTrue("Valid image height must be added", chapterXhtml.contains("height=\"300\""))
                assertTrue("Valid image alt must be preserved", chapterXhtml.contains("alt=\"Photo\""))

                assertFalse("srcset must be stripped", chapterXhtml.contains("srcset"))
                assertFalse("data-src must be stripped", chapterXhtml.contains("data-src"))
                assertFalse("Original external image URL must be removed", chapterXhtml.contains("cdn.example.com"))
                assertFalse("Unbundled tracker img must be removed", chapterXhtml.contains("tracker.evil.example"))
                assertFalse("Unbundled tracker pixel alt must be removed", chapterXhtml.contains("alt=\"Pixel\""))
                assertFalse("Missing localFile img URL must be removed", chapterXhtml.contains("missing.example"))
                assertFalse("Missing localFile img alt must be removed", chapterXhtml.contains("alt=\"Missing\""))
                assertFalse("Missing image relativePath must not appear in XHTML", chapterXhtml.contains("images/img_missing.jpg"))

                val contentOpf = readZipEntryText(zipFile, "OEBPS/content.opf")
                assertTrue("OPF manifest must include bundled image", contentOpf.contains("images/img_1.jpg"))
                assertFalse("OPF manifest must exclude missing image", contentOpf.contains("images/img_missing.jpg"))

                assertNotNull("Bundled image entry should exist in ZIP", zipFile.getEntry("OEBPS/images/img_1.jpg"))
                assertNull("Missing image entry must not exist in ZIP", zipFile.getEntry("OEBPS/images/img_missing.jpg"))
            }
        }
    }

    @Test
    fun `buildEpub enforces XHTML 1_1 compatibility sanitization and language`() {
        withTempDir { tempDir ->
            val outputFile = File(tempDir, "sanitize.epub")
            val html = """<p><mark>highlighted</mark> and <a href="javascript:alert(1)" onclick="bad()">bad</a></p><script>alert(2)</script>"""

            val success = runBlocking {
                builder.buildEpub(
                    title = "Sanitization Test",
                    author = "Auteur",
                    contentHtml = html,
                    coverImage = null,
                    inlineImages = emptyList(),
                    outputFile = outputFile,
                    language = "fr-FR"
                )
            }

            assertTrue("buildEpub should succeed", success)

            ZipFile(outputFile).use { zipFile ->
                val chapterXhtml = readZipEntryText(zipFile, "OEBPS/chapter_1.xhtml")
                assertTrue("XHTML must declare xml:lang=\"fr\"", chapterXhtml.contains("xml:lang=\"fr\""))
                assertTrue("XHTML must convert <mark> to <strong>", chapterXhtml.contains("<strong>highlighted</strong>"))
                assertFalse("XHTML must not contain <mark>", chapterXhtml.contains("<mark"))
                assertFalse("XHTML must omit <script>", chapterXhtml.contains("<script"))
                assertFalse("XHTML must omit script body", chapterXhtml.contains("alert(2)"))
                assertFalse("XHTML must omit onclick attribute", chapterXhtml.contains("onclick"))
                assertFalse("XHTML must omit javascript: URI", chapterXhtml.contains("javascript:"))

                val contentOpf = readZipEntryText(zipFile, "OEBPS/content.opf")
                assertTrue("OPF must declare <dc:language>fr</dc:language>", contentOpf.contains("<dc:language>fr</dc:language>"))
            }
        }
    }

    @Test
    fun `buildEpub applies custom EpubStylingOptions to style css`() {
        withTempDir { tempDir ->
            val outputFile = File(tempDir, "styled.epub")
            val styling = EpubStylingOptions(
                fontScale = 1.2f,
                lineHeight = 1.6f,
                marginEm = 0.75f
            )

            val success = runBlocking {
                builder.buildEpub(
                    title = "Styling Test",
                    author = "Designer",
                    contentHtml = "<p>Styled E-Ink paragraph.</p>",
                    coverImage = null,
                    inlineImages = emptyList(),
                    outputFile = outputFile,
                    language = "en",
                    styling = styling
                )
            }

            assertTrue("buildEpub should succeed", success)

            ZipFile(outputFile).use { zipFile ->
                val styleCss = readZipEntryText(zipFile, "OEBPS/style.css")
                assertTrue("style.css must include font-size: 120%", styleCss.contains("font-size: 120%"))
                assertTrue("style.css must include line-height: 1.6", styleCss.contains("line-height: 1.6"))
                assertTrue("style.css must include margin: 0 0.75em", styleCss.contains("margin: 0 0.75em"))
            }
        }
    }

    @Test
    fun `buildEpub toc ncx supports more than 12 chapters`() {
        withTempDir { tempDir ->
            val outputFile = File(tempDir, "longread.epub")
            val paragraphFiller = "CrossPoint e-reader pagination test sentence with steady text payload. ".repeat(14)
            val bodyBuilder = StringBuilder()
            val sectionCount = 16
            for (i in 1..sectionCount) {
                bodyBuilder.append("<h2>Section Heading ").append(i).append("</h2>\n")
                for (p in 1..48) {
                    bodyBuilder.append("<p>Item ").append(i).append("-").append(p).append(": ")
                        .append(paragraphFiller).append("</p>\n")
                }
            }

            val success = runBlocking {
                builder.buildEpub(
                    title = "Long Read Anthology",
                    author = "Author",
                    contentHtml = bodyBuilder.toString(),
                    coverImage = null,
                    inlineImages = emptyList(),
                    outputFile = outputFile,
                    language = "en"
                )
            }

            assertTrue("buildEpub should succeed", success)

            ZipFile(outputFile).use { zipFile ->
                val tocNcx = readZipEntryText(zipFile, "OEBPS/toc.ncx")
                val navPointCount = Regex("<navPoint\\b").findAll(tocNcx).count()
                assertTrue(
                    "toc.ncx must contain > 12 navPoint entries (found $navPointCount)",
                    navPointCount > 12
                )
                assertEquals("Expected one navPoint per split chapter", sectionCount, navPointCount)
                assertTrue(
                    "toc.ncx should include later chapter headings",
                    tocNcx.contains("Section Heading 15")
                )
                assertNotNull("chapter_13.xhtml should exist in ZIP", zipFile.getEntry("OEBPS/chapter_13.xhtml"))
            }
        }
    }

    @Test
    fun `buildEpub strips svg math and foreignObject elements from chapter XHTML`() {
        withTempDir { tempDir ->
            val outputFile = File(tempDir, "strip_svg_math.epub")
            val html = """
                <p>Safe paragraph before.</p>
                <svg width="100" height="100">
                    <circle cx="50" cy="50" r="40" />
                    <foreignObject width="100" height="100">
                        <div>Embedded foreign content</div>
                    </foreignObject>
                </svg>
                <math xmlns="http://www.w3.org/1998/Math/MathML">
                    <mi>x</mi><mo>+</mo><mn>1</mn>
                </math>
                <p>Safe paragraph after.</p>
            """.trimIndent()

            val success = runBlocking {
                builder.buildEpub(
                    title = "SVG and Math Strip Test",
                    author = "Tester",
                    contentHtml = html,
                    coverImage = null,
                    inlineImages = emptyList(),
                    outputFile = outputFile,
                    language = "en"
                )
            }

            assertTrue("buildEpub should succeed", success)

            ZipFile(outputFile).use { zipFile ->
                val chapterXhtml = readZipEntryText(zipFile, "OEBPS/chapter_1.xhtml")
                assertTrue(chapterXhtml.contains("Safe paragraph before."))
                assertTrue(chapterXhtml.contains("Safe paragraph after."))
                assertFalse("XHTML must not contain <svg", chapterXhtml.contains("<svg"))
                assertFalse("XHTML must not contain <math", chapterXhtml.contains("<math"))
                assertFalse("XHTML must not contain <foreignObject", chapterXhtml.contains("<foreignObject", ignoreCase = true))
                assertFalse("XHTML must not contain foreignObject inner content", chapterXhtml.contains("Embedded foreign content"))
            }
        }
    }

    @Test
    fun `buildEpub strips illegal XML 1_0 control characters from metadata and content`() {
        withTempDir { tempDir ->
            val outputFile = File(tempDir, "control_chars.epub")
            val html = "<p>Clean\u0000Text\u0007With\u000BControl\u001FChars\uFFFEAnd\uFFFFEnd.</p>"

            val success = runBlocking {
                builder.buildEpub(
                    title = "Title\u0001With\u0002Control",
                    author = "Author\u0008Name",
                    contentHtml = html,
                    coverImage = null,
                    inlineImages = emptyList(),
                    outputFile = outputFile,
                    language = "en"
                )
            }

            assertTrue("buildEpub should succeed", success)

            val illegalRegex = Regex("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\uFFFE\\uFFFF]")
            ZipFile(outputFile).use { zipFile ->
                val chapterXhtml = readZipEntryText(zipFile, "OEBPS/chapter_1.xhtml")
                val contentOpf = readZipEntryText(zipFile, "OEBPS/content.opf")
                val tocNcx = readZipEntryText(zipFile, "OEBPS/toc.ncx")

                assertFalse("chapter XHTML must not contain illegal XML chars", illegalRegex.containsMatchIn(chapterXhtml))
                assertFalse("content.opf must not contain illegal XML chars", illegalRegex.containsMatchIn(contentOpf))
                assertFalse("toc.ncx must not contain illegal XML chars", illegalRegex.containsMatchIn(tocNcx))
                assertTrue("Text content should remain intact", chapterXhtml.contains("CleanTextWithControlCharsAndEnd."))
            }
        }
    }

    @Test
    fun `buildEpub enforces maxChunkBytes on huge paragraphs and runaway headings while keeping img paragraphs`() {
        withTempDir { tempDir ->
            val validImgFile = File(tempDir, "inline.jpg").apply {
                writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10))
            }
            val inlineImg = OptimizedImage(
                originalUrl = "https://cdn.example.com/inline.jpg",
                localFile = validImgFile,
                relativePath = "images/img_1.jpg",
                width = 300,
                height = 200,
                mediaType = "image/jpeg"
            )

            val sentence = "This is a steady sentence for testing EPUB chunk boundaries on CrossPoint. "
            val hugeParagraph = "<p>${sentence.repeat(1200)}</p>" // > 85 KB in a single <p>
            val runawayHeading = "<h2>${sentence.repeat(950)}</h2>" // > 68 KB in a single runaway heading
            val imgParagraph = "<p><img src=\"https://cdn.example.com/inline.jpg\" alt=\"KeepMe\">${sentence.repeat(30)}</p>"

            val outputFile = File(tempDir, "chunk_limit.epub")
            val success = runBlocking {
                builder.buildEpub(
                    title = "Chunk Limit Test",
                    author = "Tester",
                    contentHtml = "$runawayHeading\n$hugeParagraph\n$imgParagraph",
                    coverImage = null,
                    inlineImages = listOf(inlineImg),
                    outputFile = outputFile,
                    language = "en"
                )
            }

            assertTrue("buildEpub should succeed", success)

            ZipFile(outputFile).use { zipFile ->
                val chapterEntries = zipFile.entries().asSequence()
                    .filter { it.name.startsWith("OEBPS/chapter_") && it.name.endsWith(".xhtml") }
                    .toList()
                assertTrue("Huge content should be split across multiple chapters", chapterEntries.size >= 3)

                for (entry in chapterEntries) {
                    val xhtml = readZipEntryText(zipFile, entry.name)
                    val byteSize = xhtml.toByteArray(Charsets.UTF_8).size
                    assertTrue(
                        "${entry.name} should stay bounded near 65KB (actual: $byteSize bytes)",
                        byteSize < 68_000
                    )
                }

                val allChaptersText = chapterEntries.joinToString("\n") { readZipEntryText(zipFile, it.name) }
                assertTrue("Paragraph containing <img> must not be collapsed via el.text()", allChaptersText.contains("src=\"images/img_1.jpg\""))
            }
        }
    }

    @Test
    fun `buildEpub maps HTML5 tags to XHTML 1_1 and strips invalid or duplicate ids`() {
        withTempDir { tempDir ->
            val outputFile = File(tempDir, "xhtml11_map.epub")
            val html = """
                <figure id="123-invalid">
                    <figcaption id="valid_id">Caption text</figcaption>
                </figure>
                <p id="valid_id"><s>Strikethrough</s> and <u>Underline</u></p>
                <p id="bad id with spaces">Spaces in id</p>
            """.trimIndent()

            val success = runBlocking {
                builder.buildEpub(
                    title = "XHTML 1.1 Mapping",
                    author = "Tester",
                    contentHtml = html,
                    coverImage = null,
                    inlineImages = emptyList(),
                    outputFile = outputFile,
                    language = "en"
                )
            }

            assertTrue("buildEpub should succeed", success)

            ZipFile(outputFile).use { zipFile ->
                val chapterXhtml = readZipEntryText(zipFile, "OEBPS/chapter_1.xhtml")
                assertFalse("<figure> must be mapped to <div>", chapterXhtml.contains("<figure"))
                assertFalse("<figcaption> must be mapped to <p class=\"caption\">", chapterXhtml.contains("<figcaption"))
                assertTrue("Mapped figure div should be present", chapterXhtml.contains("<div class=\"figure\">"))
                assertTrue("Mapped caption p should be present", chapterXhtml.contains("<p id=\"valid_id\" class=\"caption\">"))
                assertFalse("<s> must be mapped to <del>", chapterXhtml.contains("<s>"))
                assertTrue("<del> should be present", chapterXhtml.contains("<del>Strikethrough</del>"))
                assertFalse("<u> must be mapped to <span class=\"underline\">", chapterXhtml.contains("<u>"))
                assertTrue("<span class=\"underline\"> should be present", chapterXhtml.contains("<span class=\"underline\">Underline</span>"))
                assertFalse("Invalid numeric-leading id must be stripped", chapterXhtml.contains("123-invalid"))
                assertFalse("Invalid space-containing id must be stripped", chapterXhtml.contains("bad id with spaces"))
                assertEquals("Duplicate valid_id must appear only once", 1, Regex("id=\"valid_id\"").findAll(chapterXhtml).count())
            }
        }
    }

    @Test
    fun `buildEpub stores jpg image entries with STORED method and exact CRC32`() {
        withTempDir { tempDir ->
            val jpgBytes = byteArrayOf(
                0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(),
                0x00, 0x10, 0x4A, 0x46, 0x49, 0x46, 0x00, 0x01, 0x01, 0x00
            )
            val jpgFile = File(tempDir, "cover.jpg").apply { writeBytes(jpgBytes) }
            val coverImg = OptimizedImage(
                originalUrl = "https://cdn.example.com/cover.jpg",
                localFile = jpgFile,
                relativePath = "images/cover.jpg",
                width = 480,
                height = 800,
                mediaType = "image/jpeg",
                isCover = true
            )

            val outputFile = File(tempDir, "stored_jpg.epub")
            val success = runBlocking {
                builder.buildEpub(
                    title = "Stored JPEG Test",
                    author = "Tester",
                    contentHtml = "<p>Body text.</p>",
                    coverImage = coverImg,
                    inlineImages = emptyList(),
                    outputFile = outputFile,
                    language = "en"
                )
            }

            assertTrue("buildEpub should succeed", success)

            ZipFile(outputFile).use { zipFile ->
                val jpgEntry = zipFile.getEntry("OEBPS/images/cover.jpg")
                    ?: throw AssertionError("Missing OEBPS/images/cover.jpg entry")
                assertEquals("JPEG entry must use ZipEntry.STORED", ZipEntry.STORED, jpgEntry.method)
                assertEquals(jpgBytes.size.toLong(), jpgEntry.size)
                assertEquals(jpgBytes.size.toLong(), jpgEntry.compressedSize)
                val expectedCrc = java.util.zip.CRC32().apply { update(jpgBytes) }.value
                assertEquals(expectedCrc, jpgEntry.crc)
            }
        }
    }
}
