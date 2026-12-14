package com.crosssend.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

class EpubEInkPreviewRendererTest {

    @Test
    fun `computeBodyTextPx produces realistic E-Ink scale on X4 and stays monotonic`() {
        val x4Width = 480
        val x4Height = 800
        val x4Ppi = (hypot(x4Width.toDouble(), x4Height.toDouble()) / 4.3).toFloat() // ~217 PPI

        val small = EpubEInkPreviewRenderer.computeBodyTextPx(13f, x4Ppi, x4Width)
        val medium = EpubEInkPreviewRenderer.computeBodyTextPx(16f, x4Ppi, x4Width)
        val large = EpubEInkPreviewRenderer.computeBodyTextPx(19f, x4Ppi, x4Width)
        val xLarge = EpubEInkPreviewRenderer.computeBodyTextPx(22f, x4Ppi, x4Width)

        assertTrue("Medium 16pt on X4 should be ~23px (was $medium)", medium in 21f..25f)
        assertTrue("Small < Medium ($small < $medium)", small < medium)
        assertTrue("Medium < Large ($medium < $large)", medium < large)
        assertTrue("Large < XLarge ($large < $xLarge)", large < xLarge)
    }

    @Test
    fun `computeBodyTextPx stays monotonic on X3 without hitting ceiling`() {
        val x3Width = 528
        val x3Height = 792
        val x3Ppi = (hypot(x3Width.toDouble(), x3Height.toDouble()) / 3.7).toFloat() // ~257 PPI

        val small = EpubEInkPreviewRenderer.computeBodyTextPx(13f, x3Ppi, x3Width)
        val medium = EpubEInkPreviewRenderer.computeBodyTextPx(16f, x3Ppi, x3Width)
        val large = EpubEInkPreviewRenderer.computeBodyTextPx(19f, x3Ppi, x3Width)
        val xLarge = EpubEInkPreviewRenderer.computeBodyTextPx(22f, x3Ppi, x3Width)

        assertTrue("Small < Medium on X3 ($small < $medium)", small < medium)
        assertTrue("Medium < Large on X3 ($medium < $large)", medium < large)
        assertTrue("Large < XLarge on X3 ($large < $xLarge)", large < xLarge)
    }

    @Test
    fun `computeBodyTextPx applies cssFontScale proportionally`() {
        val base = EpubEInkPreviewRenderer.computeBodyTextPx(16f, 217f, 480, cssFontScale = 1.0f)
        val scaled = EpubEInkPreviewRenderer.computeBodyTextPx(16f, 217f, 480, cssFontScale = 1.15f)
        assertEquals(base * 1.15f, scaled, 0.05f)
    }

    @Test
    fun `parseBodyCssOverrides parses CrossSend defensive E-Ink CSS`() {
        val css = """
            body {
                margin: 0 0.50em;
                padding: 0;
                font-size: 110%;
                line-height: 1.45;
                color: #000000;
            }
            h1 { font-size: 1.35em; }
        """.trimIndent()

        val parsed = EpubEInkPreviewRenderer.parseBodyCssOverrides(css)
        assertEquals(1.10f, parsed.fontScale, 0.001f)
        assertEquals(1.45f, parsed.lineHeight ?: 0f, 0.001f)
        assertEquals(0.50f, parsed.horizontalMarginEm, 0.001f)
    }

    @Test
    fun `parseBodyCssOverrides returns safe defaults for empty or malformed CSS and clamps extremes`() {
        val emptyParsed = EpubEInkPreviewRenderer.parseBodyCssOverrides(null)
        assertEquals(1f, emptyParsed.fontScale, 0.001f)
        assertNull(emptyParsed.lineHeight)
        assertEquals(0f, emptyParsed.horizontalMarginEm, 0.001f)

        val extremeCss = """
            body {
                font-size: 500%;
                line-height: 9.0;
                margin-left: 5em;
                margin-right: 5em;
            }
        """.trimIndent()
        val clamped = EpubEInkPreviewRenderer.parseBodyCssOverrides(extremeCss)
        assertEquals(1.4f, clamped.fontScale, 0.001f)
        assertEquals(2.2f, clamped.lineHeight ?: 0f, 0.001f)
        assertEquals(1.5f, clamped.horizontalMarginEm, 0.001f)
    }
}
