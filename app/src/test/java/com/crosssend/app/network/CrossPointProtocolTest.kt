package com.crosssend.app.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CrossPointProtocolTest {

    @Test
    fun `parseStatusJson preserves v1x compatibility when v20 fields are missing`() {
        val v1Json = """
            {
              "ip": "192.168.4.1",
              "mode": "AP",
              "rssi": -42,
              "version": "0.9.5",
              "freeHeap": 98304,
              "battery": 85,
              "uptime": 120,
              "device": "Xteink X4"
            }
        """.trimIndent()

        val status = CrossPointDeviceClient.parseStatusJson(v1Json, "192.168.4.1")

        assertEquals("192.168.4.1", status.ip)
        assertEquals("AP", status.wifiMode)
        assertEquals("0.9.5", status.firmwareVersion)
        assertEquals(98304L, status.freeHeap)
        assertEquals(85, status.batteryPercent)
        assertNull(status.pluginApi)
        assertTrue(status.pluginCapabilities.isEmpty())
        assertFalse(status.vectorFonts)
    }

    @Test
    fun `parseStatusJson parses v20 fields with comma-separated capabilities`() {
        val v2Json = """
            {
              "ip": "192.168.1.50",
              "mode": "STA",
              "version": "2.0.0",
              "firmwareFamily": "crosspoint",
              "device": "Xteink X3",
              "pluginApi": 2,
              "pluginCapabilities": "crypto, jobs, fs-scoped, vector-fonts",
              "vectorFonts": true
            }
        """.trimIndent()

        val status = CrossPointDeviceClient.parseStatusJson(v2Json)

        assertEquals("192.168.1.50", status.ip)
        assertEquals("STA", status.wifiMode)
        assertEquals("CrossPoint 2.0.0", status.firmwareVersion)
        assertEquals("X3", status.deviceModel)
        assertEquals(2, status.pluginApi)
        assertEquals(listOf("crypto", "jobs", "fs-scoped", "vector-fonts"), status.pluginCapabilities)
        assertTrue(status.vectorFonts)
    }

    @Test
    fun `parseStatusJson parses v20 JSON array capabilities and snake_case fallback`() {
        val v2ArrayJson = """
            {
              "ip": "10.0.0.12",
              "wifi_mode": "STA",
              "plugin_api": 2,
              "plugin_capabilities": ["crypto", "jobs", " "],
              "vector_fonts": true
            }
        """.trimIndent()

        val status = CrossPointDeviceClient.parseStatusJson(v2ArrayJson)

        assertEquals(2, status.pluginApi)
        assertEquals(listOf("crypto", "jobs"), status.pluginCapabilities)
        assertTrue(status.vectorFonts)
    }

    @Test
    fun `parseStatusJson infers vectorFonts from pluginCapabilities when boolean field is omitted`() {
        val inferredJson = """
            {
              "ip": "192.168.4.1",
              "mode": "AP",
              "version": "2.0.0",
              "pluginApi": 2,
              "pluginCapabilities": ["crypto", "jobs", "vector-fonts"]
            }
        """.trimIndent()

        val status = CrossPointDeviceClient.parseStatusJson(inferredJson)

        assertEquals(2, status.pluginApi)
        assertEquals(listOf("crypto", "jobs", "vector-fonts"), status.pluginCapabilities)
        assertTrue(status.vectorFonts)
    }

    @Test
    fun `buildHttpUploadUrl always appends overwrite=1 for root and nested dirs`() {
        assertEquals(
            "http://192.168.4.1/upload?overwrite=1",
            WebDavClient.buildHttpUploadUrl("http://192.168.4.1/", "/book.epub")
        )
        assertEquals(
            "http://crosspoint.local/upload?dir=%2FBooks%2FFiction&path=%2FBooks%2FFiction&overwrite=1",
            WebDavClient.buildHttpUploadUrl("http://crosspoint.local", "/Books/Fiction/book.epub")
        )
    }

    @Test
    fun `buildWebSocketUploadUrl maps http and https to port 81 and strips path or port`() {
        assertEquals(
            "ws://crosspoint.local:81/",
            WebDavClient.buildWebSocketUploadUrl("http://crosspoint.local")
        )
        assertEquals(
            "ws://192.168.4.1:81/",
            WebDavClient.buildWebSocketUploadUrl("http://192.168.4.1:8080/dav/files")
        )
        assertEquals(
            "wss://reader.example.com:81/",
            WebDavClient.buildWebSocketUploadUrl("https://reader.example.com:8443/api")
        )
        assertNull(WebDavClient.buildWebSocketUploadUrl("ftp://192.168.4.1"))
        assertNull(WebDavClient.buildWebSocketUploadUrl(""))
    }

    @Test
    fun `formatWsStartFrame formats normalized directory and sanitized filename`() {
        assertEquals(
            "START:test.epub:123456:/",
            WebDavClient.formatWsStartFrame("test.epub", 123456L, "/")
        )
        assertEquals(
            "START:sub_article.xtch:4096:/Articles/News",
            WebDavClient.formatWsStartFrame("sub/article.xtch", 4096L, "Articles/News/")
        )
    }

    @Test
    fun `parseWsServerFrame parses READY PROGRESS DONE ERROR and unknown frames`() {
        assertEquals(WebDavClient.Companion.WsServerFrame.Ready, WebDavClient.parseWsServerFrame("READY"))
        assertEquals(WebDavClient.Companion.WsServerFrame.Ready, WebDavClient.parseWsServerFrame("  READY \n"))
        assertEquals(
            WebDavClient.Companion.WsServerFrame.Progress(32768L, 65536L),
            WebDavClient.parseWsServerFrame("PROGRESS:32768:65536")
        )
        assertEquals(WebDavClient.Companion.WsServerFrame.Done, WebDavClient.parseWsServerFrame("DONE"))
        assertEquals(
            WebDavClient.Companion.WsServerFrame.Error("SD card full"),
            WebDavClient.parseWsServerFrame("ERROR:SD card full")
        )
        assertTrue(WebDavClient.parseWsServerFrame("PROGRESS:bad:data") is WebDavClient.Companion.WsServerFrame.Unknown)
        assertTrue(WebDavClient.parseWsServerFrame("PING") is WebDavClient.Companion.WsServerFrame.Unknown)
    }

    @Test
    fun `sanitizeRemotePath strips traversal segments backslashes null bytes and extra slashes`() {
        assertEquals("/etc/passwd", WebDavClient.sanitizeRemotePath("../../etc/passwd"))
        assertEquals("/secret/book.epub", WebDavClient.sanitizeRemotePath("\\..\\secret\\book.epub"))
        assertEquals("/Books/sub/a.xtch", WebDavClient.sanitizeRemotePath("//Books//sub/./a.xtch"))
        assertEquals("/", WebDavClient.sanitizeRemotePath(" "))
        assertEquals("/", WebDavClient.sanitizeRemotePath("../.."))
        assertEquals("/Books/note.txt", WebDavClient.sanitizeRemotePath("Books/note\u0000.txt"))
        assertEquals("/Books/clean/my file.epub", WebDavClient.sanitizeRemotePath("  Books\u0007 / \u001Fclean\u007F /  my file.epub \r\n "))
    }

    @Test
    fun `formatWsStartFrame strips colons and newlines from directory path`() {
        assertEquals(
            "START:test.epub:123456:/Articles/News",
            WebDavClient.formatWsStartFrame("test.epub", 123456L, "/Articles:\r\n/News")
        )
        assertEquals(
            "START:test.epub:123456:/",
            WebDavClient.formatWsStartFrame("test.epub", 123456L, ":\r\n")
        )
    }

    @Test
    fun `buildMkcolUrl encodes spaces and special characters in path segments`() {
        assertEquals(
            "http://192.168.4.1/Books/Sci%20Fi/My%20Collection%20%231",
            WebDavClient.buildMkcolUrl("http://192.168.4.1", "/Books/Sci Fi/My Collection #1")
        )
    }

    @Test
    fun `CrossPointHardwareProfile detects Sticky and EEGO A4 Lite aliases`() {
        val sticky = com.crosssend.app.converter.EInkImageOptimizer.Companion.CrossPointHardwareProfile.fromModelString("Seeed reTerminal Sticky")
        assertEquals(com.crosssend.app.converter.EInkImageOptimizer.Companion.CrossPointHardwareProfile.RETERMINAL, sticky)
        assertEquals(480, sticky.screenWidth)
        assertEquals(800, sticky.screenHeight)

        val eego = com.crosssend.app.converter.EInkImageOptimizer.Companion.CrossPointHardwareProfile.fromModelString("EEGO A4 Lite")
        assertEquals(com.crosssend.app.converter.EInkImageOptimizer.Companion.CrossPointHardwareProfile.EEGOREAD_A4, eego)
        assertEquals(552, eego.screenWidth)
        assertEquals(768, eego.screenHeight)
    }

    @Test
    fun `isSpecificDetectedModel rejects generic fallback and accepts hardware models`() {
        assertFalse(CrossPointDeviceClient.isSpecificDetectedModel(null))
        assertFalse(CrossPointDeviceClient.isSpecificDetectedModel(""))
        assertFalse(CrossPointDeviceClient.isSpecificDetectedModel("   "))
        assertFalse(CrossPointDeviceClient.isSpecificDetectedModel("CrossPoint Reader"))
        assertFalse(CrossPointDeviceClient.isSpecificDetectedModel("crosspoint"))
        assertTrue(CrossPointDeviceClient.isSpecificDetectedModel("X3"))
        assertTrue(CrossPointDeviceClient.isSpecificDetectedModel("Xteink X4"))
        assertTrue(CrossPointDeviceClient.isSpecificDetectedModel("M5Paper"))
        assertTrue(CrossPointDeviceClient.isSpecificDetectedModel("PICCO"))
    }

    @Test
    fun `isLocalDeviceHost allows valid RFC1918 and mDNS local hosts and rejects internal or obfuscated hosts`() {
        assertTrue(LocalDeviceHostValidator.isLocalDeviceHost("192.168.4.1", null))
        assertTrue(LocalDeviceHostValidator.isLocalDeviceHost("192.168.1.50", null))
        assertTrue(LocalDeviceHostValidator.isLocalDeviceHost("10.0.0.12", null))
        assertTrue(LocalDeviceHostValidator.isLocalDeviceHost("172.16.0.1", null))
        assertTrue(LocalDeviceHostValidator.isLocalDeviceHost("172.31.255.254", null))
        assertTrue(LocalDeviceHostValidator.isLocalDeviceHost("crosspoint.local", null))
        assertTrue(LocalDeviceHostValidator.isLocalDeviceHost("onepage.local", null))

        assertFalse(LocalDeviceHostValidator.isLocalDeviceHost("foo.internal", null))
        assertFalse(LocalDeviceHostValidator.isLocalDeviceHost("0x7f000001", null))
        assertFalse(LocalDeviceHostValidator.isLocalDeviceHost("0177.0.0.1", null))
        assertFalse(LocalDeviceHostValidator.isLocalDeviceHost("2130706433", null))
        assertFalse(LocalDeviceHostValidator.isLocalDeviceHost("localhost", null))
        assertFalse(LocalDeviceHostValidator.isLocalDeviceHost("127.0.0.1", null))
        assertFalse(LocalDeviceHostValidator.isLocalDeviceHost("0.0.0.0", null))
        assertFalse(LocalDeviceHostValidator.isLocalDeviceHost("::1", null))
        assertFalse(LocalDeviceHostValidator.isLocalDeviceHost("169.254.169.254", null))
        assertFalse(LocalDeviceHostValidator.isLocalDeviceHost("172.32.0.1", null))
        assertFalse(LocalDeviceHostValidator.isLocalDeviceHost("8.8.8.8", null))
        assertFalse(LocalDeviceHostValidator.isLocalDeviceHost(".local", null))
        assertFalse(LocalDeviceHostValidator.isLocalDeviceHost("foo..local", null))
        assertFalse(LocalDeviceHostValidator.isLocalDeviceHost("", null))
    }

    @Test
    fun `parseFontsJson parses CrossPoint v20 fonts endpoint response`() {
        val fontsJson = """
            {
              "maxFamilies": 128,
              "vectorFonts": true,
              "families": ["Literata", "NotoSans", " "]
            }
        """.trimIndent()
        val info = CrossPointDeviceClient.parseFontsJson(fontsJson)
        assertTrue(info.supported)
        assertTrue(info.vectorFonts)
        assertEquals(128, info.maxFamilies)
        assertEquals(listOf("Literata", "NotoSans"), info.families)
    }

    @Test
    fun `hardware profiles detect OnePage and Metalio E-Ink 4 Plus without false paper match`() {
        val onePage = com.crosssend.app.converter.EInkImageOptimizer.Companion.CrossPointHardwareProfile.fromModelString("OnePage Reader")
        assertEquals("ONEPAGE", onePage.id)
        assertEquals(480, onePage.screenWidth)
        assertEquals(800, onePage.screenHeight)

        val metalioPlus = com.crosssend.app.converter.EInkImageOptimizer.Companion.CrossPointHardwareProfile.fromModelString("Metalio E-Ink 4 Plus")
        assertEquals("METALIO_4_PLUS", metalioPlus.id)
        assertEquals(684, metalioPlus.screenWidth)
        assertEquals(1216, metalioPlus.screenHeight)

        // Generic "ePaper" should not falsely trigger M5PAPER (540x960)
        val genericEpaper = com.crosssend.app.converter.EInkImageOptimizer.Companion.CrossPointHardwareProfile.fromModelString("Generic ePaper")
        assertEquals("X4", genericEpaper.id)
    }

    @Test
    fun `normalizeLocalDeviceUrl normalizes valid local URLs and rejects unsafe inputs`() {
        assertEquals("http://192.168.1.50", LocalDeviceHostValidator.normalizeLocalDeviceUrl("192.168.1.50"))
        assertEquals("http://192.168.4.1", LocalDeviceHostValidator.normalizeLocalDeviceUrl("http://192.168.4.1/"))
        assertEquals("http://crosspoint.local:8080", LocalDeviceHostValidator.normalizeLocalDeviceUrl("http://crosspoint.local:8080/"))
        assertEquals("http://crosspoint.local:8080", LocalDeviceHostValidator.normalizeLocalDeviceUrl("  HTTP://CrossPoint.LOCAL:8080/  "))

        assertNull(LocalDeviceHostValidator.normalizeLocalDeviceUrl("https://192.168.1.50"))
        assertNull(LocalDeviceHostValidator.normalizeLocalDeviceUrl("ftp://192.168.4.1"))
        assertNull(LocalDeviceHostValidator.normalizeLocalDeviceUrl("http://user:pass@192.168.4.1"))
        assertNull(LocalDeviceHostValidator.normalizeLocalDeviceUrl("http://user@192.168.4.1"))
        assertNull(LocalDeviceHostValidator.normalizeLocalDeviceUrl("http://192.168.4.1/api"))
        assertNull(LocalDeviceHostValidator.normalizeLocalDeviceUrl("http://192.168.4.1/?q=1"))
        assertNull(LocalDeviceHostValidator.normalizeLocalDeviceUrl("http://192.168.4.1#frag"))
        assertNull(LocalDeviceHostValidator.normalizeLocalDeviceUrl("127.0.0.1"))
        assertNull(LocalDeviceHostValidator.normalizeLocalDeviceUrl("localhost"))
        assertNull(LocalDeviceHostValidator.normalizeLocalDeviceUrl("169.254.169.254"))
        assertNull(LocalDeviceHostValidator.normalizeLocalDeviceUrl("8.8.8.8"))
        assertNull(LocalDeviceHostValidator.normalizeLocalDeviceUrl("example.com"))
        assertNull(LocalDeviceHostValidator.normalizeLocalDeviceUrl(""))
    }

    @Test
    fun `createLocalDeviceOnlyDns rejects non-local public loopback and link-local IPs`() {
        LocalDeviceHostValidator.clearMdnsCacheForTests()
        val dns = LocalDeviceHostValidator.createLocalDeviceOnlyDns()

        assertEquals(listOf(java.net.InetAddress.getByName("192.168.4.1")), dns.lookup("192.168.4.1"))
        assertEquals(listOf(java.net.InetAddress.getByName("10.0.0.12")), dns.lookup("10.0.0.12"))
        assertEquals(listOf(java.net.InetAddress.getByName("172.16.0.1")), dns.lookup("172.16.0.1"))

        for (blockedHost in listOf("127.0.0.1", "8.8.8.8", "169.254.169.254", "::1", "localhost")) {
            assertThrows(java.net.UnknownHostException::class.java) {
                dns.lookup(blockedHost)
            }
        }
    }

    @Test
    fun `CrossPointHardwareProfile uses word-boundary matching so custom hostnames do not misclassify X4`() {
        val x4Custom = com.crosssend.app.converter.EInkImageOptimizer.Companion.CrossPointHardwareProfile.fromModelString("crosspoint-a4f2")
        assertEquals(com.crosssend.app.converter.EInkImageOptimizer.Companion.CrossPointHardwareProfile.X4, x4Custom)

        val eego = com.crosssend.app.converter.EInkImageOptimizer.Companion.CrossPointHardwareProfile.fromModelString("EEGOREAD A4")
        assertEquals(com.crosssend.app.converter.EInkImageOptimizer.Companion.CrossPointHardwareProfile.EEGOREAD_A4, eego)

        val status = CrossPointDeviceClient.parseStatusJson("""{"version":"2.1.0","device":"Xteink X4","hostname":"reader-m4-lab"}""")
        assertEquals("Xteink X4", status.deviceModel)
        assertEquals(480, status.screenWidth)
        assertEquals(800, status.screenHeight)
    }

    @Test
    fun `isValidCrossPointStatusJson rejects empty or unrelated JSON and accepts valid reader status`() {
        assertFalse(CrossPointWifiManager.isValidCrossPointStatusJson("{}"))
        assertFalse(CrossPointWifiManager.isValidCrossPointStatusJson("""{"hello":"world"}"""))
        assertFalse(CrossPointWifiManager.isValidCrossPointStatusJson("not json"))
        assertTrue(CrossPointWifiManager.isValidCrossPointStatusJson("""{"version":"2.1.0","mode":"STA"}"""))
        assertTrue(CrossPointWifiManager.isValidCrossPointStatusJson("""{"firmwareFamily":"crosspoint","freeHeap":120000}"""))
    }

    @Test
    fun `buildWebSocketUploadUrl uses advertised custom port when valid`() {
        assertEquals("ws://192.168.1.50:8181/", WebDavClient.buildWebSocketUploadUrl("http://192.168.1.50", 8181))
        assertEquals("ws://192.168.4.1:81/", WebDavClient.buildWebSocketUploadUrl("http://192.168.4.1"))
    }

    @Test
    fun `CrossPointHardwareProfile distinguishes PaperMono 480x800 from M5Paper 540x960`() {
        val paperMono = com.crosssend.app.converter.EInkImageOptimizer.Companion.CrossPointHardwareProfile.fromModelString("M5Stack PaperMono")
        assertEquals("PAPERMONO", paperMono.id)
        assertEquals(480, paperMono.screenWidth)
        assertEquals(800, paperMono.screenHeight)

        val m5Paper = com.crosssend.app.converter.EInkImageOptimizer.Companion.CrossPointHardwareProfile.fromModelString("M5Stack M5PaperS3")
        assertEquals("M5PAPER", m5Paper.id)
        assertEquals(540, m5Paper.screenWidth)
        assertEquals(960, m5Paper.screenHeight)

        val status = CrossPointDeviceClient.parseStatusJson("""{"version":"2.1.0","device":"PaperMono"}""")
        assertTrue(status.isPaperMono)
        assertFalse(status.isM5)
        assertEquals(480, status.screenWidth)
        assertEquals(800, status.screenHeight)
    }

    @Test
    fun `normalizeLocalDeviceUrlFast preserves dot-local hostnames without DNS lookup`() {
        assertEquals("http://picco.local", LocalDeviceHostValidator.normalizeLocalDeviceUrlFast("http://picco.local/"))
        assertEquals("http://crosspoint.local:8080", LocalDeviceHostValidator.normalizeLocalDeviceUrlFast("crosspoint.local:8080"))
        assertNull(LocalDeviceHostValidator.normalizeLocalDeviceUrlFast("example.com"))
    }
}
