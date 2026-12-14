package com.crosssend.app.data.settings

import com.crosssend.app.network.CrossPointSettingItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CrossPointReaderSettingsCacheTest {

    @Test
    fun `parseFromDeviceSettings returns defaults when empty`() {
        val parsed = CrossPointReaderSettingsCache.parseFromDeviceSettings(emptyList())
        assertFalse(parsed.isSyncedFromDevice)
        assertEquals(16f, parsed.fontSizePt, 0.01f)
        assertEquals(1.25f, parsed.lineSpacingFactor, 0.01f)
        assertEquals(15, parsed.screenMarginPx)
        assertEquals(ParagraphAlignment.LEFT, parsed.paragraphAlignment)
        assertEquals(ReaderFontFamily.SERIF, parsed.fontFamily)
        assertTrue(parsed.extraParagraphSpacing)
        assertTrue(parsed.hyphenation)
        assertTrue(parsed.showStatusBar)
    }

    @Test
    fun `parseFromDeviceSettings maps official CrossPoint enum options and numeric values`() {
        val items = listOf(
            CrossPointSettingItem(
                key = "fontSize",
                name = "Font Size",
                category = "Reader",
                type = "enum",
                value = 2,
                options = listOf("Small", "Medium", "Large", "X Large")
            ),
            CrossPointSettingItem(
                key = "lineSpacing",
                name = "Line Spacing",
                category = "Reader",
                type = "enum",
                value = 4,
                options = listOf("0%", "+10%", "+20%", "+30%", "+45%", "+60%")
            ),
            CrossPointSettingItem(
                key = "screenMargin",
                name = "Screen Margin",
                category = "Reader",
                type = "value",
                value = 25
            ),
            CrossPointSettingItem(
                key = "paragraphAlignment",
                name = "Paragraph Alignment",
                category = "Reader",
                type = "enum",
                value = 0,
                options = listOf("Justified", "Left", "Center", "Right")
            ),
            CrossPointSettingItem(
                key = "extraParagraphSpacing",
                name = "Extra Paragraph Spacing",
                category = "Reader",
                type = "toggle",
                value = false
            ),
            CrossPointSettingItem(
                key = "fontFamily",
                name = "Font Family",
                category = "Reader",
                type = "enum",
                value = "Noto Sans"
            ),
            CrossPointSettingItem(
                key = "hyphenation",
                name = "Hyphenation",
                category = "Reader",
                type = "toggle",
                value = 0
            ),
            CrossPointSettingItem(
                key = "statusBar",
                name = "Status Bar",
                category = "Reader",
                type = "enum",
                value = "None"
            )
        )

        val parsed = CrossPointReaderSettingsCache.parseFromDeviceSettings(items)
        assertTrue(parsed.isSyncedFromDevice)
        assertEquals(19f, parsed.fontSizePt, 0.01f)
        assertEquals(1.55f, parsed.lineSpacingFactor, 0.01f)
        assertEquals(25, parsed.screenMarginPx)
        assertEquals(ParagraphAlignment.JUSTIFY, parsed.paragraphAlignment)
        assertFalse(parsed.extraParagraphSpacing)
        assertEquals(ReaderFontFamily.SANS, parsed.fontFamily)
        assertFalse(parsed.hyphenation)
        assertFalse(parsed.showStatusBar)
    }

    @Test
    fun `parseFromDeviceSettings handles direct pt font size and fork key variants`() {
        val items = listOf(
            CrossPointSettingItem(
                key = "reader_font_size",
                name = "Reader Font Size",
                category = "Reader",
                type = "value",
                value = "14pt"
            ),
            CrossPointSettingItem(
                key = "line_compression",
                name = "Line Compression",
                category = "Reader",
                type = "enum",
                value = "Wide"
            ),
            CrossPointSettingItem(
                key = "reader_font",
                name = "Font",
                category = "Reader",
                type = "string",
                value = "JetBrains Mono"
            )
        )

        val parsed = CrossPointReaderSettingsCache.parseFromDeviceSettings(items)
        assertTrue(parsed.isSyncedFromDevice)
        assertEquals(14f, parsed.fontSizePt, 0.01f)
        assertEquals(1.42f, parsed.lineSpacingFactor, 0.01f)
        assertEquals(ReaderFontFamily.MONO, parsed.fontFamily)
    }

    @Test
    fun `parseFromDeviceSettings maps CrossPoint 2_1 7-step line spacing indices`() {
        val items = listOf(
            CrossPointSettingItem(
                key = "lineSpacing",
                name = "Line Spacing",
                category = "Reader",
                type = "enum",
                value = 6
            )
        )
        val parsed = CrossPointReaderSettingsCache.parseFromDeviceSettings(items)
        assertEquals(1.85f, parsed.lineSpacingFactor, 0.01f)
    }
}
