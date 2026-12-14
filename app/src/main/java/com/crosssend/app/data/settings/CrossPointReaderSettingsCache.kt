package com.crosssend.app.data.settings

import android.content.Context
import androidx.core.content.edit
import com.crosssend.app.network.CrossPointSettingItem
import java.util.Locale

enum class ParagraphAlignment {
    LEFT,
    JUSTIFY,
    CENTER,
    RIGHT
}

enum class ReaderFontFamily {
    SERIF,
    SANS,
    MONO
}

/**
 * Snapshot of the connected CrossPoint reader's typography & layout settings.
 * Used by [com.crosssend.app.util.EpubEInkPreviewRenderer] so EPUB previews match
 * either CrossPoint's defaults or the user's synced device settings.
 */
data class CrossPointReaderSettings(
    val isSyncedFromDevice: Boolean = false,
    val fontSizePt: Float = 16f,
    val lineSpacingFactor: Float = 1.25f,
    val screenMarginPx: Int = 15,
    val paragraphAlignment: ParagraphAlignment = ParagraphAlignment.LEFT,
    val extraParagraphSpacing: Boolean = true,
    val fontFamily: ReaderFontFamily = ReaderFontFamily.SERIF,
    val hyphenation: Boolean = true,
    val showStatusBar: Boolean = true
)

object CrossPointReaderSettingsCache {

    private val NUMBER_REGEX = Regex("(\\d+(?:\\.\\d+)?)")
    private val SIGNED_NUMBER_REGEX = Regex("([+-]?\\d+(?:\\.\\d+)?)")
    private val INT_REGEX = Regex("(\\d+)")

    private const val PREFS_NAME = "crosspoint_prefs"
    private const val KEY_IS_SYNCED = "cp_reader_settings_synced"
    private const val KEY_FONT_SIZE_PT = "cp_reader_font_size_pt"
    private const val KEY_LINE_SPACING = "cp_reader_line_spacing"
    private const val KEY_SCREEN_MARGIN = "cp_reader_screen_margin"
    private const val KEY_ALIGNMENT = "cp_reader_alignment"
    private const val KEY_EXTRA_PARA_SPACING = "cp_reader_extra_para_spacing"
    private const val KEY_FONT_FAMILY = "cp_reader_font_family"
    private const val KEY_HYPHENATION = "cp_reader_hyphenation"
    private const val KEY_STATUS_BAR = "cp_reader_status_bar"

    fun load(context: Context): CrossPointReaderSettings {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val alignment = parseEnum(
            prefs.getString(KEY_ALIGNMENT, null),
            ParagraphAlignment.LEFT
        )
        val fontFamily = parseEnum(
            prefs.getString(KEY_FONT_FAMILY, null),
            ReaderFontFamily.SERIF
        )
        return CrossPointReaderSettings(
            isSyncedFromDevice = prefs.getBoolean(KEY_IS_SYNCED, false),
            fontSizePt = prefs.getFloat(KEY_FONT_SIZE_PT, 16f).coerceIn(10f, 32f),
            lineSpacingFactor = prefs.getFloat(KEY_LINE_SPACING, 1.25f).coerceIn(1.0f, 2.2f),
            screenMarginPx = prefs.getInt(KEY_SCREEN_MARGIN, 15).coerceIn(5, 44),
            paragraphAlignment = alignment,
            extraParagraphSpacing = prefs.getBoolean(KEY_EXTRA_PARA_SPACING, true),
            fontFamily = fontFamily,
            hyphenation = prefs.getBoolean(KEY_HYPHENATION, true),
            showStatusBar = prefs.getBoolean(KEY_STATUS_BAR, true)
        )
    }

    fun save(context: Context, settings: CrossPointReaderSettings) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit {
            putBoolean(KEY_IS_SYNCED, settings.isSyncedFromDevice)
            putFloat(KEY_FONT_SIZE_PT, settings.fontSizePt.coerceIn(10f, 32f))
            putFloat(KEY_LINE_SPACING, settings.lineSpacingFactor.coerceIn(1.0f, 2.2f))
            putInt(KEY_SCREEN_MARGIN, settings.screenMarginPx.coerceIn(5, 44))
            putString(KEY_ALIGNMENT, settings.paragraphAlignment.name)
            putBoolean(KEY_EXTRA_PARA_SPACING, settings.extraParagraphSpacing)
            putString(KEY_FONT_FAMILY, settings.fontFamily.name)
            putBoolean(KEY_HYPHENATION, settings.hyphenation)
            putBoolean(KEY_STATUS_BAR, settings.showStatusBar)
        }
    }

    fun parseFromDeviceSettings(items: List<CrossPointSettingItem>): CrossPointReaderSettings {
        if (items.isEmpty()) return CrossPointReaderSettings()

        var result = CrossPointReaderSettings(isSyncedFromDevice = true)
        for (item in items) {
            val keyNorm = item.key.lowercase(Locale.ROOT).replace("_", "").replace("-", "")
            val resolvedText = resolveOptionText(item)

            when (keyNorm) {
                "fontsize", "readerfontsize", "textsize" -> {
                    parseFontSizePt(item.value, resolvedText)?.let { pt ->
                        result = result.copy(fontSizePt = pt.coerceIn(10f, 32f))
                    }
                }
                "linespacing", "linecompression", "readerlinespacing", "lineheight" -> {
                    parseLineSpacingFactor(item.value, resolvedText)?.let { factor ->
                        result = result.copy(lineSpacingFactor = factor.coerceIn(1.0f, 2.2f))
                    }
                }
                "screenmargin", "margin", "readerscreenmargin", "pagemargin" -> {
                    parseMarginPx(item.value, resolvedText)?.let { px ->
                        result = result.copy(screenMarginPx = px.coerceIn(5, 44))
                    }
                }
                "paragraphalignment", "textalign", "alignment", "justify" -> {
                    parseAlignment(item.value, resolvedText)?.let { align ->
                        result = result.copy(paragraphAlignment = align)
                    }
                }
                "extraparagraphspacing", "paragraphspacing", "paraspacing" -> {
                    parseBooleanSetting(item.value, resolvedText)?.let { enabled ->
                        result = result.copy(extraParagraphSpacing = enabled)
                    }
                }
                "fontfamily", "readerfont", "font" -> {
                    parseFontFamily(resolvedText)?.let { family ->
                        result = result.copy(fontFamily = family)
                    }
                }
                "hyphenation", "hyphenationenabled", "hyphenate" -> {
                    parseBooleanSetting(item.value, resolvedText)?.let { enabled ->
                        result = result.copy(hyphenation = enabled)
                    }
                }
                "statusbar", "showstatusbar" -> {
                    val lower = resolvedText.lowercase(Locale.ROOT)
                    val shown = when {
                        lower == "false" || lower == "0" || lower == "off" || lower == "none" -> false
                        else -> parseBooleanSetting(item.value, resolvedText) ?: true
                    }
                    result = result.copy(showStatusBar = shown)
                }
            }
        }
        return result
    }

    private fun resolveOptionText(item: CrossPointSettingItem): String {
        val raw = item.value
        if (raw is Number && item.options.isNotEmpty()) {
            val idx = raw.toInt()
            if (idx in item.options.indices) {
                return item.options[idx].trim()
            }
        }
        val str = raw.toString().trim()
        val strIdx = str.toIntOrNull()
        if (strIdx != null && item.options.isNotEmpty() && strIdx in item.options.indices) {
            return item.options[strIdx].trim()
        }
        return str
    }

    private fun parseFontSizePt(raw: Any, resolvedText: String): Float? {
        val lower = resolvedText.lowercase(Locale.ROOT)
        val numMatch = NUMBER_REGEX.find(lower)
        if (numMatch != null && (lower.contains("pt") || lower.contains("px") || (raw is Number && raw.isDirectPt(numMatch.groupValues[1])))) {
            val num = numMatch.groupValues[1].toFloatOrNull()
            if (num != null && num in 10f..32f) return num
        }
        return when {
            lower.contains("x large") || lower.contains("xlarge") || lower.contains("xl") -> 22f
            lower.contains("large") || lower.contains("groß") -> 19f
            lower.contains("medium") || lower.contains("normal") || lower.contains("mittel") -> 16f
            lower.contains("small") || lower.contains("klein") -> 13f
            else -> {
                val n = (raw as? Number)?.toInt() ?: resolvedText.toIntOrNull()
                when (n) {
                    0 -> 13f
                    1 -> 16f
                    2 -> 19f
                    3 -> 22f
                    in 10..32 -> n?.toFloat()
                    else -> null
                }
            }
        }
    }

    private fun Any.isDirectPt(numText: String): Boolean {
        val n = numText.toFloatOrNull() ?: return false
        return n >= 10f
    }

    private fun parseLineSpacingFactor(raw: Any, resolvedText: String): Float? {
        val lower = resolvedText.lowercase(Locale.ROOT)
        if (lower.contains("%")) {
            val pct = SIGNED_NUMBER_REGEX.find(lower)?.groupValues?.get(1)?.toFloatOrNull()
            if (pct != null) {
                return (1.10f + (pct / 100f)).coerceIn(1.0f, 2.2f)
            }
        }
        return when {
            lower.contains("extra wide") || lower.contains("extra_wide") -> 1.60f
            lower.contains("wide") || lower.contains("weit") -> 1.42f
            lower.contains("tight") || lower.contains("compact") || lower.contains("eng") -> 1.12f
            lower.contains("normal") -> 1.25f
            else -> {
                val f = (raw as? Number)?.toFloat() ?: resolvedText.toFloatOrNull()
                when {
                    f == null -> null
                    f in 0.95f..2.2f -> f
                    f == 0f -> 1.12f
                    f == 1f -> 1.25f
                    f == 2f -> 1.42f
                    f == 3f -> 1.60f
                    f == 4f -> 1.60f
                    f == 5f -> 1.725f
                    f == 6f -> 1.85f
                    else -> null
                }
            }
        }
    }

    private fun parseMarginPx(raw: Any, resolvedText: String): Int? {
        val match = INT_REGEX.find(resolvedText)?.groupValues?.get(1)?.toIntOrNull()
        val num = match ?: (raw as? Number)?.toInt()
        return num?.takeIf { it in 0..80 }?.coerceIn(5, 44)
    }

    private fun parseAlignment(raw: Any, resolvedText: String): ParagraphAlignment? {
        val lower = resolvedText.lowercase(Locale.ROOT)
        return when {
            lower.contains("justif") || lower == "blocksatz" -> ParagraphAlignment.JUSTIFY
            lower.contains("center") || lower == "zentriert" -> ParagraphAlignment.CENTER
            lower.contains("right") || lower == "rechts" -> ParagraphAlignment.RIGHT
            lower.contains("left") || lower == "links" -> ParagraphAlignment.LEFT
            else -> when ((raw as? Number)?.toInt() ?: resolvedText.toIntOrNull()) {
                0 -> ParagraphAlignment.JUSTIFY
                1 -> ParagraphAlignment.LEFT
                2 -> ParagraphAlignment.CENTER
                3 -> ParagraphAlignment.RIGHT
                else -> null
            }
        }
    }

    private fun parseFontFamily(resolvedText: String): ReaderFontFamily? {
        val lower = resolvedText.lowercase(Locale.ROOT)
        if (lower.isBlank()) return null
        return when {
            lower.contains("mono") || lower.contains("code") || lower.contains("courier") -> ReaderFontFamily.MONO
            lower.contains("sans") || lower.contains("inter") || lower.contains("roboto") ||
                lower.contains("helvetica") || lower.contains("arial") -> ReaderFontFamily.SANS
            else -> ReaderFontFamily.SERIF
        }
    }

    private fun parseBooleanSetting(raw: Any, resolvedText: String): Boolean? {
        if (raw is Boolean) return raw
        return when (resolvedText.lowercase(Locale.ROOT)) {
            "true", "1", "on", "yes", "ja", "enabled" -> true
            "false", "0", "off", "no", "nein", "disabled" -> false
            else -> null
        }
    }

    private inline fun <reified T : Enum<T>> parseEnum(raw: String?, fallback: T): T {
        if (raw.isNullOrBlank()) return fallback
        return try {
            enumValueOf<T>(raw)
        } catch (_: IllegalArgumentException) {
            fallback
        }
    }
}
