package com.crosssend.app.converter

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.core.graphics.createBitmap
import com.crosssend.app.R
import com.crosssend.app.util.SafeLogger
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import kotlin.math.roundToInt

data class ExtractedPdf(
    val title: String,
    val author: String? = null,
    val pageCount: Int,
    val contentHtml: String,
    val wordCount: Int,
    val readingTimeMinutes: Int
)

class PdfExtractor(private val context: Context) {
    private val tag = "PdfExtractor"

    suspend fun extractFromUri(uri: Uri, defaultTitle: String): ExtractedPdf = withContext(Dispatchers.IO) {
        ensureInitialized(context)
        val inputStream = context.contentResolver.openInputStream(uri)
            ?: throw IllegalArgumentException(context.getString(R.string.proc_error_pdf_open))
        inputStream.use { stream ->
            extractFromStream(stream, defaultTitle)
        }
    }

    suspend fun extractFromFile(file: File, defaultTitle: String): ExtractedPdf = withContext(Dispatchers.IO) {
        ensureInitialized(context)
        if (file.length() > MAX_PDF_STREAM_BYTES) {
            throw IllegalArgumentException(context.getString(R.string.proc_error_file_too_large))
        }
        PDDocument.load(file, MemoryUsageSetting.setupTempFileOnly()).use { doc ->
            extractFromDocument(doc, defaultTitle)
        }
    }

    /**
     * Renders the first page of a PDF as a Bitmap downsampled for E-Ink cover display (width 480px).
     */
    fun renderFirstPageAsBitmap(uri: Uri): Bitmap? {
        var tempFile: File? = null
        var pfd: ParcelFileDescriptor? = null
        var renderer: PdfRenderer? = null
        var page: PdfRenderer.Page? = null
        try {
            pfd = try {
                context.contentResolver.openFileDescriptor(uri, "r")
            } catch (e: Exception) {
                null
            }

            if (pfd == null) {
                tempFile = File.createTempFile("pdf_cover_", ".pdf", context.cacheDir)
                val copied = context.contentResolver.openInputStream(uri)?.use { input ->
                    tempFile.outputStream().use { output ->
                        DocumentProcessor.copyBounded(input, output, DocumentProcessor.MAX_FILE_COPY_BYTES)
                    }
                } ?: -1L
                if (copied < 0L) return null
                pfd = ParcelFileDescriptor.open(tempFile, ParcelFileDescriptor.MODE_READ_ONLY)
            }

            renderer = PdfRenderer(pfd)
            if (renderer.pageCount <= 0) return null

            page = renderer.openPage(0)
            val origWidth = page.width
            val origHeight = page.height
            if (origWidth <= 0 || origHeight <= 0) return null

            // Target dimensions: E-Ink screen width 480px, maintaining aspect ratio
            val targetWidth = 480
            val targetHeight = ((origHeight.toFloat() / origWidth.toFloat()) * targetWidth).roundToInt().coerceIn(200, 1000)

            val bitmap = createBitmap(targetWidth, targetHeight)
            val canvas = Canvas(bitmap)
            canvas.drawColor(android.graphics.Color.WHITE)

            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            return bitmap
        } catch (e: Exception) {
            SafeLogger.w(tag, "Could not render first page of PDF", e)
            return null
        } finally {
            try { page?.close() } catch (_: Exception) {}
            try { renderer?.close() } catch (_: Exception) {}
            try { pfd?.close() } catch (_: Exception) {}
            try { tempFile?.delete() } catch (_: Exception) {}
        }
    }

    fun renderFirstPageAsBitmap(file: File): Bitmap? {
        var pfd: ParcelFileDescriptor? = null
        var renderer: PdfRenderer? = null
        var page: PdfRenderer.Page? = null
        try {
            pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            renderer = PdfRenderer(pfd)
            if (renderer.pageCount <= 0) return null

            page = renderer.openPage(0)
            val origWidth = page.width
            val origHeight = page.height
            if (origWidth <= 0 || origHeight <= 0) return null

            val targetWidth = 480
            val targetHeight = ((origHeight.toFloat() / origWidth.toFloat()) * targetWidth).roundToInt().coerceIn(200, 1000)

            val bitmap = createBitmap(targetWidth, targetHeight)
            val canvas = Canvas(bitmap)
            canvas.drawColor(android.graphics.Color.WHITE)

            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            return bitmap
        } catch (e: Exception) {
            SafeLogger.w(tag, "Could not render first page of PDF file", e)
            return null
        } finally {
            try { page?.close() } catch (_: Exception) {}
            try { renderer?.close() } catch (_: Exception) {}
            try { pfd?.close() } catch (_: Exception) {}
        }
    }

    fun getPageCount(file: File): Int {
        var pfd: ParcelFileDescriptor? = null
        var renderer: PdfRenderer? = null
        return try {
            pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            renderer = PdfRenderer(pfd)
            renderer.pageCount
        } catch (_: Exception) {
            0
        } finally {
            try { renderer?.close() } catch (_: Exception) {}
            try { pfd?.close() } catch (_: Exception) {}
        }
    }

    suspend fun renderPdfFileToXtch(
        file: File,
        outputFile: File,
        title: String,
        author: String?,
        targetWidth: Int,
        targetHeight: Int,
        maxPages: Int = 500
    ): Int = withContext(Dispatchers.IO) {
        if (targetWidth <= 0 || targetHeight <= 0 || !file.exists()) return@withContext 0
        var pfd: ParcelFileDescriptor? = null
        var renderer: PdfRenderer? = null
        var pageBitmap: Bitmap? = null
        val pageBlobFile = File.createTempFile("pdf_xtch_pages_", ".bin", context.cacheDir)
        try {
            pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            renderer = PdfRenderer(pfd)
            val totalPages = renderer.pageCount.coerceAtMost(maxPages)
            if (totalPages <= 0) return@withContext 0

            val bitmap = createBitmap(targetWidth, targetHeight)
            pageBitmap = bitmap
            val canvas = Canvas(bitmap)
            val scratch = XtcBuilder.XthScratchBuffers(targetWidth * targetHeight)
            val pageSizes = ArrayList<Int>(totalPages)
            val matrix = android.graphics.Matrix()

            java.io.BufferedOutputStream(pageBlobFile.outputStream(), 32 * 1024).use { bos ->
                for (i in 0 until totalPages) {
                    var page: PdfRenderer.Page? = null
                    try {
                        page = renderer.openPage(i)
                        val pw = page.width.toFloat().coerceAtLeast(1f)
                        val ph = page.height.toFloat().coerceAtLeast(1f)
                        val scale = minOf(targetWidth.toFloat() / pw, targetHeight.toFloat() / ph)
                        val dx = (targetWidth - pw * scale) * 0.5f
                        val dy = (targetHeight - ph * scale) * 0.5f
                        matrix.reset()
                        matrix.postScale(scale, scale)
                        matrix.postTranslate(dx, dy)

                        canvas.drawColor(android.graphics.Color.WHITE)
                        page.render(bitmap, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)

                        val xthBlob = XtcBuilder.bitmapToXthPage(bitmap, scratch = scratch)
                        bos.write(xthBlob)
                        pageSizes.add(xthBlob.size)
                    } finally {
                        try { page?.close() } catch (_: Exception) {}
                    }
                }
                bos.flush()
            }

            val ok = XtcBuilder.buildXtchFromPageFile(
                outputFile = outputFile,
                title = title,
                author = author,
                pageBlobFile = pageBlobFile,
                pageSizes = pageSizes,
                width = targetWidth,
                height = targetHeight
            )
            if (ok) pageSizes.size else 0
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            SafeLogger.e(tag, "PDF to XTCH rendering failed", e)
            0
        } finally {
            try { pageBitmap?.recycle() } catch (_: Exception) {}
            try { renderer?.close() } catch (_: Exception) {}
            try { pfd?.close() } catch (_: Exception) {}
            try { pageBlobFile.delete() } catch (_: Exception) {}
        }
    }

    private fun extractFromStream(stream: InputStream, fallbackTitle: String): ExtractedPdf {
        val tempFile = File.createTempFile("pdf_extract_", ".pdf", context.cacheDir)
        try {
            val copied = tempFile.outputStream().use { output ->
                DocumentProcessor.copyBounded(stream, output, MAX_PDF_STREAM_BYTES)
            }
            if (copied < 0L) {
                throw IllegalArgumentException(context.getString(R.string.proc_error_file_too_large))
            }
            return PDDocument.load(tempFile, MemoryUsageSetting.setupTempFileOnly()).use { doc ->
                extractFromDocument(doc, fallbackTitle)
            }
        } finally {
            try { tempFile.delete() } catch (_: Exception) {}
        }
    }

    private fun extractFromDocument(doc: PDDocument, fallbackTitle: String): ExtractedPdf {
        val pageCount = doc.numberOfPages
        val info = doc.documentInformation

            val stripper = StructuredTextStripper().apply {
                sortByPosition = true
                startPage = 1
                endPage = minOf(pageCount, 1500)
            }

            // Extract all lines with position and font metadata
            stripper.writeText(doc, NullWriter)
            val allLines = stripper.collectedLines

            if (allLines.isEmpty()) {
                throw IllegalStateException(context.getString(R.string.proc_error_pdf_no_text_ocr))
            }

            // 1. Calculate typography metrics
            val longLines = allLines.filter { it.text.length >= 20 }
            val bodyFontSize = if (longLines.isNotEmpty()) {
                val sizeCounts = longLines.groupingBy { (it.fontSize * 10).roundToInt() / 10f }.eachCount()
                sizeCounts.maxByOrNull { it.value }?.key ?: 10f
            } else {
                10f
            }

            val bodyFontName = if (longLines.isNotEmpty()) {
                val fontCounts = longLines.groupingBy { it.fontName }.eachCount()
                fontCounts.maxByOrNull { it.value }?.key ?: ""
            } else {
                ""
            }

            // Calculate median line spacing
            val spacings = mutableListOf<Float>()
            for (i in 0 until allLines.size - 1) {
                val cur = allLines[i]
                val next = allLines[i + 1]
                if (cur.page == next.page && next.y > cur.y) {
                    val delta = next.y - cur.y
                    if (delta in 6f..40f) {
                        spacings.add(delta)
                    }
                }
            }
            spacings.sort()
            val normalLineSpacing = if (spacings.isNotEmpty()) spacings[spacings.size / 2] else (bodyFontSize * 1.35f)

            // 2. Detect title & author from metadata or page 1
            val metaTitle = info?.title?.trim()?.takeIf { it.isNotBlank() && !it.endsWith(".pdf", ignoreCase = true) }
            val metaAuthor = info?.author?.trim()?.takeIf { it.isNotBlank() }

            val (detectedTitle, detectedAuthor, hasCoverPage) = detectTitleAndAuthor(
                lines = allLines,
                bodyFontSize = bodyFontSize,
                fallbackTitle = metaTitle ?: fallbackTitle,
                metaAuthor = metaAuthor
            )

            // 3. Filter running headers and footers
            val filteredLines = filterHeadersAndFooters(
                lines = allLines,
                skipPage1 = hasCoverPage
            )

            // 4. Dehyphenate across lines
            dehyphenateLines(filteredLines)

            // 5. Build structured HTML and count words in a single pass
            val (contentHtml, totalWordCount) = buildHtmlContent(
                lines = filteredLines,
                bodyFontSize = bodyFontSize,
                bodyFontName = bodyFontName,
                normalLineSpacing = normalLineSpacing
            )

            if (totalWordCount < 20) {
                throw IllegalStateException(context.getString(R.string.proc_error_pdf_no_text))
            }

            val readingTimeMinutes = maxOf(1, (totalWordCount / 210.0).roundToInt())

            SafeLogger.d(tag, "Successfully extracted $totalWordCount words across $pageCount pages")

            return ExtractedPdf(
                title = detectedTitle,
                author = detectedAuthor,
                pageCount = pageCount,
                contentHtml = contentHtml,
                wordCount = totalWordCount,
                readingTimeMinutes = readingTimeMinutes
            )
    }

    companion object {
        internal const val MAX_EXTRACTED_CHARS = 15_000_000
        private const val MAX_PDF_STREAM_BYTES = 150L * 1024L * 1024L
        private val initLock = Any()

        private val WHITESPACE_REGEX = Regex("\\s+")
        private val NON_ALNUM_GERMAN_REGEX = Regex("[^a-z0-9äöüß]")
        private val URL_LINE_REGEX = Regex("(?i)^(https?://|www\\.).*")
        private val PAGE_NUM_DASH_REGEX = Regex("^(?:-\\s*)?\\d+(?:\\s*-)?$")
        private val PAGE_NUM_LABEL_REGEX = Regex("(?i)^(?:Seite|Page)\\s+\\d+(?:\\s+(?:von|of)\\s+\\d+)?$")
        private val PAGE_NUM_PREFIX_REGEX = Regex("^\\d+\\s*[|/–—-]\\s*.*$")
        private val PAGE_NUM_SUFFIX_REGEX = Regex("^.*[|/–—-]\\s*\\d+$")
        private val HYPHEN_END_REGEX = Regex("([A-Za-zÄÖÜäöüß]+)\\s*[-‐‑‒–—\u00ad]\\s*$")
        private val LOWER_CONT_REGEX = Regex("^([a-zäöüß]+)(.*)$")
        private val UPPER_CONT_REGEX = Regex("^([A-ZÄÖÜ][a-zäöüß]+)(.*)$")
        private val TOC_ITEM_REGEX = Regex(".*\\s+\\d+$")
        private val BULLET_SYMBOL_REGEX = Regex("^[•\\u2022\\u25cf\\u25cb\\u25aa\\u25ab\\*]\\s*(.*)$")
        private val BULLET_DASH_REGEX = Regex("^-\\s+([A-Za-zÄÖÜäöü].*)$")
        private val CAPTION_REGEX = Regex("^(?:Figure|Abbildung|Abb\\.|Table|Tabelle|Tab\\.)\\s+\\d+.*$", RegexOption.IGNORE_CASE)
        private val NUMBERED_SECTION_REGEX = Regex("^(\\d+(\\.\\d+)*\\.?\\s+[A-ZÄÖÜ].*)$")
        private val CHAPTER_PREFIX_REGEX = Regex("^(?:Kapitel|Chapter|Section|Teil|Part)\\s+\\d+.*$", RegexOption.IGNORE_CASE)

        @JvmStatic
        fun ensureInitialized(context: Context) {
            if (PDFBoxResourceLoader.isReady()) return
            synchronized(initLock) {
                if (!PDFBoxResourceLoader.isReady()) {
                    PDFBoxResourceLoader.init(context.applicationContext ?: context)
                }
            }
        }
    }

    private object NullWriter : java.io.Writer() {
        override fun write(cbuf: CharArray, off: Int, len: Int) = Unit
        override fun flush() = Unit
        override fun close() = Unit
    }

    private data class RawPdfLine(
        var text: String,
        val page: Int,
        val x: Float,
        val y: Float,
        val pageWidth: Float,
        val pageHeight: Float,
        val fontSize: Float,
        val isBold: Boolean,
        val isItalic: Boolean,
        val fontName: String
    )

    private class StructuredTextStripper : PDFTextStripper() {
        val collectedLines = mutableListOf<RawPdfLine>()
        private var currentPage = 0
        private var totalCharsExtracted = 0

        init {
            sortByPosition = true
        }

        override fun startPage(page: PDPage) {
            super.startPage(page)
            currentPage = currentPageNo
        }

        override fun writeString(text: String, textPositions: MutableList<TextPosition>) {
            val trimmed = text.trim()
            if (trimmed.isEmpty() || textPositions.isEmpty()) return
            if (totalCharsExtracted >= MAX_EXTRACTED_CHARS) return
            totalCharsExtracted += trimmed.length

            val first = textPositions.first()
            val font = first.font
            val fontName = font?.name ?: ""
            val fnLower = fontName.lowercase()
            val isBold = fnLower.contains("bold") || fnLower.contains("black") ||
                    fnLower.contains("heavy") || fnLower.contains("semibold")
            val isItalic = fnLower.contains("italic") || fnLower.contains("oblique")

            var sumSize = 0f
            for (pos in textPositions) {
                sumSize += pos.fontSizeInPt
            }
            val avgSize = sumSize / textPositions.size

            collectedLines.add(
                RawPdfLine(
                    text = trimmed,
                    page = currentPage,
                    x = first.xDirAdj,
                    y = first.yDirAdj,
                    pageWidth = first.pageWidth,
                    pageHeight = first.pageHeight,
                    fontSize = avgSize,
                    isBold = isBold,
                    isItalic = isItalic,
                    fontName = fontName
                )
            )
        }
    }

    private data class TitleAuthorResult(
        val title: String,
        val author: String?,
        val hasCoverPage: Boolean
    )

    private fun detectTitleAndAuthor(
        lines: List<RawPdfLine>,
        bodyFontSize: Float,
        fallbackTitle: String,
        metaAuthor: String?
    ): TitleAuthorResult {
        val page1Lines = lines.filter { it.page == 1 }
        if (page1Lines.isEmpty()) {
            return TitleAuthorResult(fallbackTitle, metaAuthor, false)
        }

        val isCoverPage = page1Lines.size <= 25
        val maxFontSize = page1Lines.maxOfOrNull { it.fontSize } ?: bodyFontSize

        var title = fallbackTitle
        var author = metaAuthor

        if (maxFontSize >= bodyFontSize * 1.3f) {
            val titleLines = page1Lines.filter { it.fontSize >= maxFontSize * 0.72f && it.text.length in 3..140 }
            if (titleLines.isNotEmpty()) {
                val candidateTitle = titleLines.joinToString(" ") { it.text }
                    .replace(WHITESPACE_REGEX, " ")
                    .trim()
                if (candidateTitle.length >= 4 && candidateTitle.any { it.isLetter() }) {
                    title = candidateTitle
                }
            }
        }

        if (author == null) {
            for (line in page1Lines) {
                val t = line.text
                val authorPrefixes = listOf("whitepaper by ", "written by ", "authored by ", "by ", "von ", "autor: ", "author: ")
                val matched = authorPrefixes.firstOrNull { t.startsWith(it, ignoreCase = true) }
                if (matched != null) {
                    author = t.substring(matched.length).trim()
                    break
                }
            }
        }

        return TitleAuthorResult(title, author, isCoverPage)
    }

    private fun filterHeadersAndFooters(
        lines: List<RawPdfLine>,
        skipPage1: Boolean
    ): MutableList<RawPdfLine> {
        val topBottomNormalizedTexts = mutableListOf<String>()
        for (l in lines) {
            val isMargin = l.y < l.pageHeight * 0.09f || l.y > l.pageHeight * 0.91f
            if (isMargin) {
                val norm = l.text.lowercase().replace(NON_ALNUM_GERMAN_REGEX, "")
                if (norm.length in 3..60) {
                    topBottomNormalizedTexts.add(norm)
                }
            }
        }
        val freqMap = topBottomNormalizedTexts.groupingBy { it }.eachCount()

        val result = mutableListOf<RawPdfLine>()
        for (l in lines) {
            if (skipPage1 && l.page == 1) continue

            val isMargin = l.y < l.pageHeight * 0.09f || l.y > l.pageHeight * 0.91f

            if (isPageNumber(l.text)) continue

            if (isMargin) {
                val norm = l.text.lowercase().replace(NON_ALNUM_GERMAN_REGEX, "")
                if (norm.isNotBlank() && (freqMap[norm] ?: 0) >= 2) {
                    continue
                }
                if (l.text.matches(URL_LINE_REGEX)) {
                    continue
                }
            }
            result.add(l)
        }
        return result
    }

    private fun isPageNumber(text: String): Boolean {
        val trimmed = text.trim()
        return trimmed.matches(PAGE_NUM_DASH_REGEX) ||
                trimmed.matches(PAGE_NUM_LABEL_REGEX) ||
                trimmed.matches(PAGE_NUM_PREFIX_REGEX) ||
                trimmed.matches(PAGE_NUM_SUFFIX_REGEX)
    }

    private fun dehyphenateLines(lines: List<RawPdfLine>) {
        var i = 0
        while (i < lines.size - 1) {
            val cur = lines[i]
            val next = lines[i + 1]

            val match = HYPHEN_END_REGEX.find(cur.text)
            if (match != null) {
                val prefix = match.groupValues[1]
                val nextTrimmed = next.text.trimStart()

                val lowerContMatch = LOWER_CONT_REGEX.find(nextTrimmed)
                if (lowerContMatch != null) {
                    val cont = lowerContMatch.groupValues[1]
                    val remainder = lowerContMatch.groupValues[2].trim()
                    cur.text = cur.text.substring(0, match.range.first) + prefix + cont
                    next.text = remainder
                } else {
                    val upperContMatch = UPPER_CONT_REGEX.find(nextTrimmed)
                    if (upperContMatch != null) {
                        val cont = upperContMatch.groupValues[1]
                        val remainder = upperContMatch.groupValues[2].trim()
                        cur.text = cur.text.substring(0, match.range.first) + prefix + "-" + cont
                        next.text = remainder
                    }
                }
            }
            i++
        }
    }

    private fun countWords(text: String): Int {
        var count = 0
        var inWord = false
        for (ch in text) {
            if (ch.isWhitespace()) {
                inWord = false
            } else if (!inWord) {
                inWord = true
                count++
            }
        }
        return count
    }

    private fun buildHtmlContent(
        lines: List<RawPdfLine>,
        bodyFontSize: Float,
        bodyFontName: String,
        normalLineSpacing: Float
    ): Pair<String, Int> {
        val html = StringBuilder()
        val currentPara = StringBuilder()
        var inList = false
        var inToc = false
        var totalWords = 0

        fun flushPara() {
            if (currentPara.isNotBlank()) {
                val text = currentPara.toString().trim()
                if (text.isNotBlank()) {
                    totalWords += countWords(text)
                    html.append("<p>${escapeHtml(text)}</p>\n")
                }
                currentPara.clear()
            }
        }

        fun closeList() {
            if (inList) {
                html.append("</ul>\n")
                inList = false
            }
        }

        val majorKeywords = setOf(
            "executive summary", "abstract", "zusammenfassung",
            "content", "contents", "table of contents", "inhaltsverzeichnis",
            "references", "literaturverzeichnis", "bibliography",
            "acknowledgments", "acknowledgements", "danksagung",
            "appendix", "anhang", "conclusion", "fazit"
        )

        val nonBlankLines = lines.filter { it.text.isNotBlank() }

        for (idx in nonBlankLines.indices) {
            val line = nonBlankLines[idx]
            val text = line.text
            val lower = text.lowercase()

            // 1. Table of contents detection
            if (lower in setOf("content", "contents", "table of contents", "inhaltsverzeichnis")) {
                flushPara()
                closeList()
                inToc = true
                totalWords += countWords(text)
                html.append("<h2>${escapeHtml(text)}</h2>\n")
                continue
            }

            if (inToc) {
                if (text.matches(TOC_ITEM_REGEX)) {
                    totalWords += countWords(text)
                    html.append("<p class=\"toc-item\">${escapeHtml(text)}</p>\n")
                    continue
                } else if (line.fontSize >= bodyFontSize * 1.3f || line.page > 3) {
                    inToc = false
                }
            }

            // 2. Bullet list detection
            val bulletMatch = BULLET_SYMBOL_REGEX.find(text)
                ?: BULLET_DASH_REGEX.find(text)

            if (bulletMatch != null) {
                flushPara()
                if (!inList) {
                    html.append("<ul>\n")
                    inList = true
                }
                val itemText = bulletMatch.groupValues[1]
                totalWords += countWords(itemText)
                html.append("<li>${escapeHtml(itemText)}</li>\n")
                continue
            } else {
                closeList()
            }

            // 3. Caption detection (Figure / Table)
            if (text.matches(CAPTION_REGEX)) {
                flushPara()
                totalWords += countWords(text)
                html.append("<p class=\"caption\"><em>${escapeHtml(text)}</em></p>\n")
                continue
            }

            // 4. Heading classification
            val isNumberedSection = text.matches(NUMBERED_SECTION_REGEX)
            val isChapterPrefix = text.matches(CHAPTER_PREFIX_REGEX)
            val isMajorKeyword = lower in majorKeywords

            val isMajorHeading = (line.fontSize >= bodyFontSize * 1.32f && text.length in 3..90) ||
                    (isNumberedSection && text.length in 3..90 && !text.endsWith(",")) ||
                    (isChapterPrefix && text.length in 3..90) ||
                    (isMajorKeyword && text.length in 3..50)

            val isSubHeading = !isMajorHeading && (
                    (line.fontSize >= bodyFontSize * 1.14f && text.length in 3..75 && !text.endsWith(",") && !text.endsWith(".")) ||
                    (line.isBold && text.length in 3..60 && !text.endsWith(",") && !text.endsWith(".") && !text.endsWith(";")) ||
                    (line.fontName != bodyFontName && text.length in 3..60 && !text.endsWith(",") && !text.endsWith(".") && !text.endsWith(";") && !text.endsWith(":"))
            )

            if (isMajorHeading) {
                flushPara()
                totalWords += countWords(text)
                html.append("<h2>${escapeHtml(text)}</h2>\n")
                continue
            } else if (isSubHeading) {
                flushPara()
                totalWords += countWords(text)
                html.append("<h3>${escapeHtml(text)}</h3>\n")
                continue
            }

            // 5. Body Paragraph construction
            if (currentPara.isEmpty()) {
                currentPara.append(text)
            } else {
                val prevLine = nonBlankLines[idx - 1]
                val samePage = prevLine.page == line.page
                val verticalGap = line.y - prevLine.y

                val isVisualParaBreak = samePage && verticalGap > 1.65f * normalLineSpacing

                val prevEndsTerminal = prevLine.text.endsWith(".") || prevLine.text.endsWith("!") ||
                        prevLine.text.endsWith("?") || prevLine.text.endsWith(".\"") || prevLine.text.endsWith("!”")
                val nextStartsCapital = text.firstOrNull()?.isUpperCase() == true

                val isPageBoundaryParaBreak = !samePage && prevEndsTerminal && nextStartsCapital

                if (isVisualParaBreak || isPageBoundaryParaBreak) {
                    flushPara()
                    currentPara.append(text)
                } else {
                    currentPara.append(" ").append(text)
                }
            }
        }

        flushPara()
        closeList()
        return html.toString() to totalWords
    }

    private fun escapeHtml(str: String): String {
        return str.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&#39;")
    }
}
