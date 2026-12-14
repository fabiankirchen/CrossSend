package com.crosssend.app.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.core.graphics.createBitmap
import com.crosssend.app.converter.EInkImageOptimizer
import com.crosssend.app.converter.XtcBuilder
import com.crosssend.app.data.settings.CrossPointReaderSettings
import com.crosssend.app.data.settings.CrossPointReaderSettingsCache
import com.crosssend.app.data.settings.ParagraphAlignment
import com.crosssend.app.data.settings.ReaderFontFamily
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.io.File
import java.util.Locale
import java.util.zip.ZipFile
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Pure-Android paginated E-Ink preview renderer for EPUB files.
 * Mirrors CrossPoint Reader's typography, margins, alignment, and 4-level grayscale E-Ink output,
 * using either CrossPoint's defaults or the cached settings synced from the connected device.
 */
object EpubEInkPreviewRenderer {

    private const val MAX_PREVIEW_PAGES = 40
    private const val MAX_PREVIEW_CHARS = 60_000
    private const val MAX_XHTML_BYTES = 2L * 1024L * 1024L
    private const val MAX_CSS_BYTES = 256L * 1024L
    private const val MAX_IMAGE_BYTES = 5L * 1024L * 1024L

    internal data class EpubCssOverrides(
        val fontScale: Float = 1f,
        val lineHeight: Float? = null,
        val horizontalMarginEm: Float = 0f
    )

    private val BODY_CSS_BLOCK_REGEX = Regex("(?is)\\bbody\\s*\\{([^}]*)\\}")
    private val CSS_FONT_SIZE_PCT_REGEX = Regex("(?i)font-size\\s*:\\s*(\\d+(?:\\.\\d+)?)\\s*%")
    private val CSS_FONT_SIZE_EM_REGEX = Regex("(?i)font-size\\s*:\\s*(\\d+(?:\\.\\d+)?)\\s*r?em\\b")
    private val CSS_LINE_HEIGHT_REGEX = Regex("(?i)line-height\\s*:\\s*(\\d+(?:\\.\\d+)?)\\s*(?:;|\\z)")
    private val CSS_MARGIN_SHORTHAND_REGEX = Regex("(?i)(?:^|;)\\s*margin\\s*:\\s*([^;]+)")
    private val CSS_MARGIN_SIDE_EM_REGEX = Regex("(?i)margin-(?:left|right)\\s*:\\s*(\\d+(?:\\.\\d+)?)\\s*em\\b")
    private val CSS_EM_TOKEN_REGEX = Regex("(?i)^(\\d+(?:\\.\\d+)?)\\s*em$")

    internal fun parseBodyCssOverrides(css: String?): EpubCssOverrides {
        if (css.isNullOrBlank()) return EpubCssOverrides()
        val bodyBlock = BODY_CSS_BLOCK_REGEX.find(css)?.groupValues?.getOrNull(1) ?: return EpubCssOverrides()

        val fontScale = CSS_FONT_SIZE_PCT_REGEX.find(bodyBlock)
            ?.groupValues?.getOrNull(1)?.toFloatOrNull()?.div(100f)
            ?: CSS_FONT_SIZE_EM_REGEX.find(bodyBlock)?.groupValues?.getOrNull(1)?.toFloatOrNull()
            ?: 1f

        val lineHeight = CSS_LINE_HEIGHT_REGEX.find(bodyBlock)
            ?.groupValues?.getOrNull(1)?.toFloatOrNull()
            ?.coerceIn(1.0f, 2.2f)

        var horizontalMarginEm = 0f
        val marginShorthand = CSS_MARGIN_SHORTHAND_REGEX.find(bodyBlock)?.groupValues?.getOrNull(1)?.trim()
        if (!marginShorthand.isNullOrBlank()) {
            val tokens = marginShorthand.split(Regex("\\s+")).filter { it.isNotBlank() }
            val horizToken = when (tokens.size) {
                1 -> tokens[0]
                2, 3 -> tokens[1]
                4 -> tokens[1]
                else -> null
            }
            if (horizToken != null) {
                CSS_EM_TOKEN_REGEX.find(horizToken)?.groupValues?.getOrNull(1)?.toFloatOrNull()?.let {
                    horizontalMarginEm = it
                }
            }
        }
        val sideMargins = CSS_MARGIN_SIDE_EM_REGEX.findAll(bodyBlock)
            .mapNotNull { it.groupValues.getOrNull(1)?.toFloatOrNull() }
            .toList()
        if (sideMargins.isNotEmpty()) {
            horizontalMarginEm = sideMargins.average().toFloat()
        }

        return EpubCssOverrides(
            fontScale = fontScale.coerceIn(0.8f, 1.4f),
            lineHeight = lineHeight,
            horizontalMarginEm = horizontalMarginEm.coerceIn(0f, 1.5f)
        )
    }

    internal fun computeBodyTextPx(
        fontSizePt: Float,
        ppi: Float,
        targetW: Int,
        cssFontScale: Float = 1f
    ): Float {
        val uiScale = (targetW / 480f).coerceIn(0.85f, 1.5f)
        val effectiveDpiScale = (ppi / 150f).coerceIn(1.0f, 1.85f)
        return (fontSizePt * effectiveDpiScale * cssFontScale.coerceIn(0.8f, 1.4f))
            .coerceIn(14f * uiScale, 38f * uiScale)
    }

    sealed interface ContentBlock {
        data class TextBlock(
            val text: String,
            val kind: TextKind
        ) : ContentBlock

        data class ImageBlock(
            val zipEntryPath: String,
            val caption: String? = null
        ) : ContentBlock
    }

    enum class TextKind {
        TITLE,
        SUBTITLE,
        BYLINE,
        HEADING_2,
        HEADING_3,
        BODY,
        QUOTE,
        LIST_ITEM,
        CODE
    }

    sealed interface PageDrawOp {
        data class TextSlice(
            val layout: StaticLayout,
            val x: Float,
            val y: Float,
            val startLine: Int,
            val endLine: Int,
            val hasQuoteBar: Boolean = false
        ) : PageDrawOp

        data class ImageDraw(
            val zipEntryPath: String,
            val destRect: RectF
        ) : PageDrawOp

        data class RuleLine(
            val startX: Float,
            val y: Float,
            val endX: Float
        ) : PageDrawOp
    }

    data class RenderedPageSpec(
        val ops: List<PageDrawOp>,
        val photoRects: List<Rect>
    )

    data class EpubPreviewDocument(
        val width: Int,
        val height: Int,
        val pageCount: Int,
        val isSyncedSettings: Boolean,
        internal val pages: List<RenderedPageSpec>,
        internal val epubPath: String,
        internal val title: String,
        internal val settings: CrossPointReaderSettings,
        internal val scratchLock: Any = Any(),
        internal val scratchBuffers: XtcBuilder.XthScratchBuffers = XtcBuilder.XthScratchBuffers(width * height, width)
    )

    private fun isInsideAppStorage(context: Context, file: File): Boolean {
        return try {
            val canonical = file.canonicalPath
            val allowedRoots = listOfNotNull(
                context.filesDir.canonicalPath,
                context.cacheDir.canonicalPath
            )
            allowedRoots.any { root -> canonical == root || canonical.startsWith(root + File.separator) }
        } catch (_: Exception) {
            false
        }
    }

    suspend fun buildPreviewPlan(
        context: Context,
        epubFile: File,
        fallbackTitle: String
    ): EpubPreviewDocument? = withContext(Dispatchers.Default) {
        if (!epubFile.exists() || !epubFile.canRead() || !isInsideAppStorage(context, epubFile)) return@withContext null

        val settings = CrossPointReaderSettingsCache.load(context)
        val (targetW, targetH) = EInkImageOptimizer.getTargetScreenDimensions(context)
        val prefs = context.getSharedPreferences("crosspoint_prefs", Context.MODE_PRIVATE)
        val profile = EInkImageOptimizer.Companion.CrossPointHardwareProfile.fromModelString(
            prefs.getString("device_model", "X4")
        )
        val ppi = (hypot(targetW.toDouble(), targetH.toDouble()) / profile.diagonalInches)
            .toFloat()
            .coerceIn(140f, 320f)

        val (blocks, cssOverrides, imageBoundsCache) = withContext(Dispatchers.IO) {
            ZipFile(epubFile).use { zip ->
                val extractedBlocks = extractContentBlocks(zip)
                val css = readCssOverrides(zip)
                val bounds = if (extractedBlocks.isNotEmpty()) readImageBoundsMap(zip, extractedBlocks) else emptyMap()
                Triple(extractedBlocks, css, bounds)
            }
        }
        if (blocks.isEmpty()) return@withContext null

        val pages = paginateBlocks(
            blocks = blocks,
            imageBoundsCache = imageBoundsCache,
            targetW = targetW,
            targetH = targetH,
            ppi = ppi,
            settings = settings,
            cssOverrides = cssOverrides
        )
        if (pages.isEmpty()) return@withContext null

        EpubPreviewDocument(
            width = targetW,
            height = targetH,
            pageCount = pages.size,
            isSyncedSettings = settings.isSyncedFromDevice,
            pages = pages,
            epubPath = epubFile.absolutePath,
            title = fallbackTitle,
            settings = settings
        )
    }

    suspend fun renderPageBitmap(
        plan: EpubPreviewDocument,
        pageIndex: Int
    ): Bitmap? = withContext(Dispatchers.Default) {
        val pageSpec = plan.pages.getOrNull(pageIndex) ?: return@withContext null
        val rawBmp = createBitmap(plan.width, plan.height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(rawBmp)
            canvas.drawColor(Color.WHITE)

            val uiScale = (plan.width / 480f).coerceIn(0.85f, 1.5f)
            val statusBarHeightPx = (28f * uiScale).roundToInt()

            val rulePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                strokeWidth = 1.5f * uiScale
            }
            val quoteBarPaint = Paint().apply {
                color = Color.BLACK
                strokeWidth = 3f * uiScale
            }
            val imgPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

            val imageOps = pageSpec.ops.filterIsInstance<PageDrawOp.ImageDraw>()
            val decodedImages = if (imageOps.isNotEmpty()) {
                withContext(Dispatchers.IO) {
                    loadImagesForPage(File(plan.epubPath), imageOps)
                }
            } else {
                emptyMap()
            }

            try {
                for (op in pageSpec.ops) {
                    when (op) {
                        is PageDrawOp.TextSlice -> {
                            val topOffset = op.layout.getLineTop(op.startLine)
                            val bottomOffset = op.layout.getLineBottom(op.endLine - 1)
                            val sliceH = (bottomOffset - topOffset).coerceAtLeast(1)
                            canvas.save()
                            canvas.translate(op.x, op.y - topOffset)
                            canvas.clipRect(0, topOffset, op.layout.width, bottomOffset)
                            op.layout.draw(canvas)
                            canvas.restore()

                            if (op.hasQuoteBar) {
                                val barX = op.x - 8f * uiScale
                                canvas.drawLine(
                                    barX,
                                    op.y + 2f * uiScale,
                                    barX,
                                    op.y + sliceH - 2f * uiScale,
                                    quoteBarPaint
                                )
                            }
                        }
                        is PageDrawOp.ImageDraw -> {
                            val bmp = decodedImages[op.zipEntryPath]
                            if (bmp != null && !bmp.isRecycled) {
                                canvas.drawBitmap(bmp, null, op.destRect, imgPaint)
                            }
                        }
                        is PageDrawOp.RuleLine -> {
                            canvas.drawLine(op.startX, op.y, op.endX, op.y, rulePaint)
                        }
                    }
                }
            } finally {
                decodedImages.values.forEach { bmp ->
                    if (!bmp.isRecycled) bmp.recycle()
                }
            }

            if (plan.settings.showStatusBar) {
                drawCrossPointStatusBar(
                    canvas = canvas,
                    width = plan.width,
                    height = plan.height,
                    pageIndex = pageIndex,
                    pageCount = plan.pageCount,
                    margin = plan.settings.screenMarginPx,
                    title = plan.title,
                    uiScale = uiScale,
                    statusBarHeightPx = statusBarHeightPx
                )
            }

            synchronized(plan.scratchLock) {
                XtcBuilder.quantizeBitmapToEInkPreview(rawBmp, pageSpec.photoRects, plan.scratchBuffers)
            }
        } finally {
            if (!rawBmp.isRecycled) rawBmp.recycle()
        }
    }

    private fun drawCrossPointStatusBar(
        canvas: Canvas,
        width: Int,
        height: Int,
        pageIndex: Int,
        pageCount: Int,
        margin: Int,
        title: String,
        uiScale: Float,
        statusBarHeightPx: Int
    ) {
        val barTop = (height - statusBarHeightPx).toFloat()
        val linePaint = Paint().apply {
            color = Color.rgb(170, 170, 170)
            strokeWidth = 1f * uiScale
        }
        canvas.drawLine(margin.toFloat(), barTop, (width - margin).toFloat(), barTop, linePaint)

        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(85, 85, 85)
            textSize = 13.5f * uiScale
            typeface = Typeface.SANS_SERIF
        }
        val pageLabel = "${pageIndex + 1} / $pageCount"
        val pageLabelW = textPaint.measureText(pageLabel)
        val baseline = barTop + statusBarHeightPx * 0.68f

        val maxTitleW = (width - margin * 2 - pageLabelW - 12f).coerceAtLeast(40f)
        val ellipsizedTitle = android.text.TextUtils.ellipsize(
            title,
            TextPaint(textPaint),
            maxTitleW,
            android.text.TextUtils.TruncateAt.END
        ).toString()

        canvas.drawText(ellipsizedTitle, margin.toFloat(), baseline, textPaint)
        canvas.drawText(pageLabel, (width - margin - pageLabelW), baseline, textPaint)
    }

    private fun loadImagesForPage(
        epubFile: File,
        imageOps: List<PageDrawOp.ImageDraw>
    ): Map<String, Bitmap> {
        val result = HashMap<String, Bitmap>(imageOps.size)
        try {
            ZipFile(epubFile).use { zip ->
                for (op in imageOps) {
                    if (result.containsKey(op.zipEntryPath)) continue
                    val entry = zip.getEntry(op.zipEntryPath) ?: continue
                    if (entry.size > MAX_IMAGE_BYTES) continue
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    zip.getInputStream(entry).use { raw ->
                        EInkImageOptimizer.BoundedInputStream(raw, MAX_IMAGE_BYTES).use { bounded ->
                            BitmapFactory.decodeStream(bounded, null, bounds)
                        }
                    }
                    if (!EInkImageOptimizer.isAllowedImageDimensions(bounds.outWidth, bounds.outHeight)) continue

                    val reqW = op.destRect.width().roundToInt().coerceAtLeast(64)
                    val reqH = op.destRect.height().roundToInt().coerceAtLeast(64)
                    val inSample = EInkImageOptimizer.computeBoundedSampleSize(bounds.outWidth, bounds.outHeight, reqW, reqH)
                    val opts = BitmapFactory.Options().apply {
                        inSampleSize = inSample
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    }
                    val bmp = zip.getInputStream(entry).use { raw ->
                        EInkImageOptimizer.BoundedInputStream(raw, MAX_IMAGE_BYTES).use { bounded ->
                            BitmapFactory.decodeStream(bounded, null, opts)
                        }
                    }
                    if (bmp != null) {
                        result[op.zipEntryPath] = bmp
                    }
                }
            }
        } catch (_: Exception) {}
        return result
    }

    private fun readCssOverrides(zip: ZipFile): EpubCssOverrides {
        return try {
            val cssEntry = zip.getEntry("OEBPS/style.css")
                ?: zip.entries().asSequence().take(500).firstOrNull {
                    it.name.endsWith(".css", ignoreCase = true)
                }
                ?: return EpubCssOverrides()
            if (cssEntry.size > MAX_CSS_BYTES) return EpubCssOverrides()
            val css = zip.getInputStream(cssEntry).use {
                String(EInkImageOptimizer.readBoundedStream(it, MAX_CSS_BYTES), Charsets.UTF_8)
            }
            parseBodyCssOverrides(css)
        } catch (_: Exception) {
            EpubCssOverrides()
        }
    }

    private fun extractContentBlocks(zip: ZipFile): List<ContentBlock> {
        val blocks = mutableListOf<ContentBlock>()
        var charBudget = MAX_PREVIEW_CHARS
        var totalDecompressedBytes = 0L
        val maxTotalDecompressedBytes = 12L * 1024 * 1024
        try {
            val spinePaths = resolveSpineXhtmlPaths(zip)
            for (xhtmlPath in spinePaths) {
                if (charBudget <= 0) break
                val entry = zip.getEntry(xhtmlPath) ?: continue
                if (entry.size > MAX_XHTML_BYTES) continue
                val remainingBytes = (maxTotalDecompressedBytes - totalDecompressedBytes).coerceAtMost(MAX_XHTML_BYTES)
                if (remainingBytes <= 0L) break
                val rawBytes = zip.getInputStream(entry).use {
                    EInkImageOptimizer.readBoundedStream(it, remainingBytes)
                }
                totalDecompressedBytes += rawBytes.size
                val rawHtml = String(rawBytes, Charsets.UTF_8)
                val baseDir = xhtmlPath.substringBeforeLast('/', "")
                val doc = Jsoup.parse(rawHtml, "", Parser.xmlParser())
                val body = doc.body() ?: doc
                charBudget = collectBlocksFromElement(body, baseDir, zip, blocks, charBudget)
            }
        } catch (_: Exception) {}
        return blocks
    }

    private fun resolveSpineXhtmlPaths(zip: ZipFile): List<String> {
        val allEntries = zip.entries().asSequence().take(2000).toList()
        val opfEntry = allEntries.firstOrNull { it.name.endsWith(".opf", ignoreCase = true) }
        if (opfEntry != null && opfEntry.size in 1L..MAX_XHTML_BYTES) {
            try {
                val opfXml = zip.getInputStream(opfEntry).use {
                    String(EInkImageOptimizer.readBoundedStream(it, MAX_XHTML_BYTES), Charsets.UTF_8)
                }
                val opfDoc = Jsoup.parse(opfXml, "", Parser.xmlParser())
                val opfDir = opfEntry.name.substringBeforeLast('/', "")
                val hrefById = HashMap<String, String>()
                for (item in opfDoc.select("manifest > item")) {
                    val id = item.attr("id")
                    val href = item.attr("href")
                    if (id.isNotBlank() && href.isNotBlank()) {
                        val resolved = if (opfDir.isBlank()) href else "$opfDir/$href"
                        hrefById[id] = normalizeZipPath(resolved)
                    }
                }
                val spine = opfDoc.select("spine > itemref").mapNotNull { ref ->
                    hrefById[ref.attr("idref")]
                }.filter { path ->
                    val lower = path.lowercase(Locale.ROOT)
                    !lower.contains("nav.") && !lower.contains("toc.")
                }
                if (spine.isNotEmpty()) return spine.take(15)
            } catch (_: Exception) {}
        }

        return allEntries.asSequence()
            .map { it.name }
            .filter { name ->
                val lower = name.lowercase(Locale.ROOT)
                (lower.endsWith(".xhtml") || lower.endsWith(".html") || lower.endsWith(".htm")) &&
                    !lower.contains("nav.") && !lower.contains("toc.")
            }
            .sorted()
            .take(15)
            .toList()
    }

    private fun collectBlocksFromElement(
        root: Element,
        baseDir: String,
        zip: ZipFile,
        out: MutableList<ContentBlock>,
        remainingChars: Int
    ): Int {
        var budget = remainingChars
        for (child in root.children()) {
            if (budget <= 0) break
            val tag = child.tagName().lowercase(Locale.ROOT)
            val cls = child.className().lowercase(Locale.ROOT)
            when {
                tag == "h1" -> {
                    val t = child.text().trim()
                    if (t.isNotBlank()) {
                        val kind = if (cls.contains("article-title")) TextKind.TITLE else TextKind.HEADING_2
                        out.add(ContentBlock.TextBlock(t, kind))
                        budget -= t.length
                    }
                }
                tag == "h2" -> {
                    val t = child.text().trim()
                    if (t.isNotBlank()) {
                        out.add(ContentBlock.TextBlock(t, TextKind.HEADING_2))
                        budget -= t.length
                    }
                }
                tag in setOf("h3", "h4", "h5", "h6") -> {
                    val t = child.text().trim()
                    if (t.isNotBlank()) {
                        out.add(ContentBlock.TextBlock(t, TextKind.HEADING_3))
                        budget -= t.length
                    }
                }
                tag == "img" -> {
                    resolveZipImagePath(baseDir, child.attr("src"), zip)?.let { imgPath ->
                        out.add(ContentBlock.ImageBlock(imgPath))
                    }
                }
                tag == "figure" -> {
                    val img = child.selectFirst("img")
                    val cap = child.selectFirst("figcaption")?.text()?.trim()?.takeIf { it.isNotBlank() }
                    val imgPath = img?.let { resolveZipImagePath(baseDir, it.attr("src"), zip) }
                    if (imgPath != null) {
                        out.add(ContentBlock.ImageBlock(imgPath, cap))
                        if (cap != null) {
                            out.add(ContentBlock.TextBlock(cap, TextKind.SUBTITLE))
                            budget -= cap.length
                        }
                    }
                }
                tag == "blockquote" -> {
                    val t = child.text().trim()
                    if (t.isNotBlank()) {
                        out.add(ContentBlock.TextBlock(t, TextKind.QUOTE))
                        budget -= t.length
                    }
                }
                tag == "pre" -> {
                    val t = child.text().trim()
                    if (t.isNotBlank()) {
                        out.add(ContentBlock.TextBlock(t, TextKind.CODE))
                        budget -= t.length
                    }
                }
                tag == "li" -> {
                    val t = child.text().trim()
                    if (t.isNotBlank()) {
                        out.add(ContentBlock.TextBlock("• $t", TextKind.LIST_ITEM))
                        budget -= t.length
                    }
                }
                tag == "p" -> {
                    val nestedImgs = child.select("img")
                    for (img in nestedImgs) {
                        resolveZipImagePath(baseDir, img.attr("src"), zip)?.let { imgPath ->
                            out.add(ContentBlock.ImageBlock(imgPath))
                        }
                    }
                    val t = child.text().trim()
                    if (t.isNotBlank()) {
                        val kind = when {
                            cls.contains("subtitle") || cls.contains("caption") -> TextKind.SUBTITLE
                            cls.contains("byline") -> TextKind.BYLINE
                            else -> TextKind.BODY
                        }
                        out.add(ContentBlock.TextBlock(t, kind))
                        budget -= t.length
                    }
                }
                else -> {
                    budget = collectBlocksFromElement(child, baseDir, zip, out, budget)
                }
            }
        }
        return budget
    }

    private fun resolveZipImagePath(baseDir: String, rawSrc: String, zip: ZipFile): String? {
        val cleanSrc = rawSrc.trim().substringBefore('#').substringBefore('?')
        if (cleanSrc.isBlank()) return null
        val candidate = normalizeZipPath(if (baseDir.isBlank()) cleanSrc else "$baseDir/$cleanSrc")
        if (zip.getEntry(candidate) != null) return candidate
        val oebpsCandidate = normalizeZipPath("OEBPS/$cleanSrc")
        if (zip.getEntry(oebpsCandidate) != null) return oebpsCandidate
        return null
    }

    private fun normalizeZipPath(path: String): String {
        val parts = ArrayDeque<String>()
        for (segment in path.replace('\\', '/').split('/')) {
            when {
                segment.isEmpty() || segment == "." -> Unit
                segment == ".." -> if (parts.isNotEmpty()) parts.removeLast()
                else -> parts.addLast(segment)
            }
        }
        return parts.joinToString("/")
    }

    private fun paginateBlocks(
        blocks: List<ContentBlock>,
        imageBoundsCache: Map<String, Pair<Int, Int>>,
        targetW: Int,
        targetH: Int,
        ppi: Float,
        settings: CrossPointReaderSettings,
        cssOverrides: EpubCssOverrides = EpubCssOverrides()
    ): List<RenderedPageSpec> {
        val uiScale = (targetW / 480f).coerceIn(0.85f, 1.5f)
        val statusBarHeightPx = (28f * uiScale).roundToInt()

        val baseTypeface = when (settings.fontFamily) {
            ReaderFontFamily.SERIF -> Typeface.SERIF
            ReaderFontFamily.SANS -> Typeface.SANS_SERIF
            ReaderFontFamily.MONO -> Typeface.MONOSPACE
        }
        val bodyTextPx = computeBodyTextPx(
            fontSizePt = settings.fontSizePt,
            ppi = ppi,
            targetW = targetW,
            cssFontScale = cssOverrides.fontScale
        )
        val extraCssMarginPx = (cssOverrides.horizontalMarginEm * bodyTextPx)
            .roundToInt()
            .coerceIn(0, (targetW * 0.12f).roundToInt())
        val marginX = (settings.screenMarginPx.coerceIn(5, 44) + extraCssMarginPx)
            .coerceIn(8, (targetW * 0.18f).roundToInt())
        val marginTop = settings.screenMarginPx.coerceIn(8, 36)
        val bottomReserve = if (settings.showStatusBar) {
            statusBarHeightPx + (8f * uiScale).roundToInt()
        } else {
            marginX
        }
        val contentW = (targetW - marginX * 2).coerceAtLeast(160)
        val maxY = (targetH - bottomReserve).toFloat()
        val effectiveLineSpacing = if (!settings.isSyncedFromDevice && cssOverrides.lineHeight != null) {
            cssOverrides.lineHeight
        } else {
            settings.lineSpacingFactor
        }
        val paraGapPx = if (settings.extraParagraphSpacing) (bodyTextPx * 0.45f) else (bodyTextPx * 0.16f)

        val boldTypeface = Typeface.create(baseTypeface, Typeface.BOLD)
        val italicTypeface = Typeface.create(baseTypeface, Typeface.ITALIC)
        val paintsByKind = HashMap<TextKind, TextPaint>(8)
        for (kind in TextKind.entries) {
            paintsByKind[kind] = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                typeface = when (kind) {
                    TextKind.TITLE, TextKind.HEADING_2, TextKind.HEADING_3 -> boldTypeface
                    TextKind.SUBTITLE, TextKind.QUOTE -> italicTypeface
                    TextKind.CODE -> Typeface.MONOSPACE
                    else -> baseTypeface
                }
                textSize = when (kind) {
                    TextKind.TITLE -> bodyTextPx * 1.32f
                    TextKind.HEADING_2 -> bodyTextPx * 1.18f
                    TextKind.HEADING_3 -> bodyTextPx * 1.08f
                    TextKind.BYLINE -> bodyTextPx * 0.84f
                    TextKind.SUBTITLE -> bodyTextPx * 0.94f
                    TextKind.CODE -> bodyTextPx * 0.86f
                    else -> bodyTextPx
                }
            }
        }

        val pages = mutableListOf<RenderedPageSpec>()
        var currentOps = mutableListOf<PageDrawOp>()
        var currentPhotoRects = mutableListOf<Rect>()
        var curY = marginTop.toFloat()

        fun finishPage() {
            if (currentOps.isNotEmpty() || pages.isEmpty()) {
                pages.add(RenderedPageSpec(currentOps, currentPhotoRects))
                currentOps = mutableListOf()
                currentPhotoRects = mutableListOf()
                curY = marginTop.toFloat()
            }
        }

        for (block in blocks) {
            if (pages.size >= MAX_PREVIEW_PAGES) break

            when (block) {
                is ContentBlock.ImageBlock -> {
                    val dims = imageBoundsCache[block.zipEntryPath] ?: continue
                    val availW = contentW.toFloat()
                    val maxImgH = ((maxY - marginTop) * 0.65f).coerceAtLeast(80f)
                    val scale = minOf(availW / dims.first, maxImgH / dims.second, 1.0f)
                    val drawW = (dims.first * scale).coerceAtLeast(24f)
                    val drawH = (dims.second * scale).coerceAtLeast(24f)

                    if (curY + drawH > maxY && currentOps.isNotEmpty()) {
                        finishPage()
                        if (pages.size >= MAX_PREVIEW_PAGES) break
                    }

                    val left = marginX + (contentW - drawW) / 2f
                    val rectF = RectF(left, curY, left + drawW, curY + drawH)
                    currentOps.add(PageDrawOp.ImageDraw(block.zipEntryPath, rectF))
                    currentPhotoRects.add(
                        Rect(
                            rectF.left.roundToInt(),
                            rectF.top.roundToInt(),
                            rectF.right.roundToInt(),
                            rectF.bottom.roundToInt()
                        )
                    )
                    curY += drawH + paraGapPx
                }

                is ContentBlock.TextBlock -> {
                    val isQuote = block.kind == TextKind.QUOTE
                    val isCode = block.kind == TextKind.CODE
                    val quoteIndent = if (isQuote) (16f * uiScale).roundToInt() else 0
                    val blockWidth = (contentW - quoteIndent).coerceAtLeast(100)

                    val paint = paintsByKind[block.kind] ?: paintsByKind.getValue(TextKind.BODY)

                    val layoutAlign = when {
                        block.kind == TextKind.TITLE ||
                            block.kind == TextKind.HEADING_2 ||
                            block.kind == TextKind.HEADING_3 ||
                            block.kind == TextKind.BYLINE ||
                            block.kind == TextKind.SUBTITLE ||
                            block.kind == TextKind.CODE -> Layout.Alignment.ALIGN_NORMAL
                        settings.paragraphAlignment == ParagraphAlignment.CENTER -> Layout.Alignment.ALIGN_CENTER
                        settings.paragraphAlignment == ParagraphAlignment.RIGHT -> Layout.Alignment.ALIGN_OPPOSITE
                        else -> Layout.Alignment.ALIGN_NORMAL
                    }

                    val spacingMult = when (block.kind) {
                        TextKind.TITLE, TextKind.HEADING_2, TextKind.HEADING_3 -> 1.15f
                        else -> effectiveLineSpacing
                    }

                    val builder = StaticLayout.Builder.obtain(block.text, 0, block.text.length, paint, blockWidth)
                        .setAlignment(layoutAlign)
                        .setLineSpacing(0f, spacingMult)
                        .setIncludePad(false)
                        .setHyphenationFrequency(
                            if (settings.hyphenation && !isCode) Layout.HYPHENATION_FREQUENCY_NORMAL
                            else Layout.HYPHENATION_FREQUENCY_NONE
                        )
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                        settings.paragraphAlignment == ParagraphAlignment.JUSTIFY &&
                        (block.kind == TextKind.BODY || block.kind == TextKind.LIST_ITEM || block.kind == TextKind.QUOTE)
                    ) {
                        builder.setJustificationMode(android.graphics.text.LineBreaker.JUSTIFICATION_MODE_INTER_WORD)
                    }
                    val layout = builder.build()

                    val spaceBefore = when (block.kind) {
                        TextKind.HEADING_2 -> bodyTextPx * 0.5f
                        TextKind.HEADING_3 -> bodyTextPx * 0.35f
                        else -> 0f
                    }
                    if (curY > marginTop + 2f) {
                        curY += spaceBefore
                    }

                    var lineIdx = 0
                    val totalLines = layout.lineCount
                    while (lineIdx < totalLines && pages.size < MAX_PREVIEW_PAGES) {
                        val startLine = lineIdx
                        val startTop = layout.getLineTop(startLine)
                        var endLine = startLine
                        while (endLine < totalLines) {
                            val nextH = (layout.getLineBottom(endLine) - startTop).toFloat()
                            if (curY + nextH > maxY) {
                                break
                            }
                            endLine++
                        }

                        if (endLine == startLine) {
                            if (currentOps.isNotEmpty()) {
                                finishPage()
                                continue
                            } else {
                                // Single oversized line: force at least 1 line so pagination always progresses
                                endLine = startLine + 1
                            }
                        }

                        val sliceH = (layout.getLineBottom(endLine - 1) - startTop).toFloat()
                        currentOps.add(
                            PageDrawOp.TextSlice(
                                layout = layout,
                                x = (marginX + quoteIndent).toFloat(),
                                y = curY,
                                startLine = startLine,
                                endLine = endLine,
                                hasQuoteBar = isQuote
                            )
                        )
                        curY += sliceH
                        lineIdx = endLine

                        if (lineIdx < totalLines) {
                            finishPage()
                        }
                    }

                    if (block.kind == TextKind.TITLE && curY + 6f <= maxY) {
                        curY += 4f
                        currentOps.add(PageDrawOp.RuleLine(marginX.toFloat(), curY, (targetW - marginX).toFloat()))
                        curY += 6f
                    } else {
                        curY += paraGapPx
                    }
                }
            }
        }

        if (currentOps.isNotEmpty() && pages.size < MAX_PREVIEW_PAGES) {
            pages.add(RenderedPageSpec(currentOps, currentPhotoRects))
        }
        return pages
    }

    private fun readImageBoundsMap(
        zip: ZipFile,
        blocks: List<ContentBlock>
    ): Map<String, Pair<Int, Int>> {
        val paths = blocks.filterIsInstance<ContentBlock.ImageBlock>()
            .map { it.zipEntryPath }
            .distinct()
        if (paths.isEmpty()) return emptyMap()

        val result = HashMap<String, Pair<Int, Int>>(paths.size)
        try {
            for (path in paths) {
                val entry = zip.getEntry(path) ?: continue
                if (entry.size > MAX_IMAGE_BYTES) continue
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                zip.getInputStream(entry).use { raw ->
                    EInkImageOptimizer.BoundedInputStream(raw, MAX_IMAGE_BYTES).use { bounded ->
                        BitmapFactory.decodeStream(bounded, null, opts)
                    }
                }
                if (EInkImageOptimizer.isAllowedImageDimensions(opts.outWidth, opts.outHeight)) {
                    result[path] = opts.outWidth to opts.outHeight
                }
            }
        } catch (_: Exception) {}
        return result
    }
}
