package com.crosssend.app.converter

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.os.Build
import androidx.core.content.edit
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import com.crosssend.app.util.SafeLogger
import com.crosssend.app.util.UrlSanitizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import java.io.File
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

data class OptimizedImage(
    val originalUrl: String,
    val localFile: File,
    val relativePath: String, // e.g. "images/img_1.jpg"
    val width: Int,
    val height: Int,
    val mediaType: String = "image/jpeg",
    val isCover: Boolean = false,
    val colorCoverFile: File? = null
)

class EInkImageOptimizer(
    private val cacheDir: File,
    private val context: Context? = null
) {
    constructor(context: Context) : this(context.cacheDir, context)

    private val tag = "EInkImageOptimizer"

    class BoundedInputStream(
        delegate: java.io.InputStream,
        private val maxBytes: Long
    ) : java.io.FilterInputStream(delegate) {
        private var bytesRead = 0L

        override fun read(): Int {
            val b = super.read()
            if (b != -1) {
                bytesRead++
                if (bytesRead > maxBytes) {
                    throw java.io.IOException("Stream exceeds maximum allowed size ($maxBytes bytes)")
                }
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n > 0) {
                bytesRead += n
                if (bytesRead > maxBytes) {
                    throw java.io.IOException("Stream exceeds maximum allowed size ($maxBytes bytes)")
                }
            }
            return n
        }
    }

    companion object {
        fun isSafeInetAddress(addr: InetAddress): Boolean {
            if (addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress ||
                addr.isAnyLocalAddress || addr.isMulticastAddress) {
                return false
            }
            val bytes = addr.address
            if (bytes.size == 4) {
                val b0 = bytes[0].toInt() and 0xFF
                val b1 = bytes[1].toInt() and 0xFF
                val b2 = bytes[2].toInt() and 0xFF
                // 0.0.0.0/8, 10.0.0.0/8, 100.64.0.0/10 (CGNAT), 127.0.0.0/8, 169.254.0.0/16, 172.16.0.0/12,
                // 192.0.0.0/24, 192.0.2.0/24, 192.168.0.0/16, 198.18.0.0/15, 198.51.100.0/24, 203.0.113.0/24, 240.0.0.0/4
                if (b0 == 0 || b0 == 10 || b0 == 127 ||
                    (b0 == 100 && b1 in 64..127) ||
                    (b0 == 169 && b1 == 254) ||
                    (b0 == 172 && b1 in 16..31) ||
                    (b0 == 192 && b1 == 0 && (b2 == 0 || b2 == 2)) ||
                    (b0 == 192 && b1 == 168) ||
                    (b0 == 198 && (b1 == 18 || b1 == 19)) ||
                    (b0 == 198 && b1 == 51 && b2 == 100) ||
                    (b0 == 203 && b1 == 0 && b2 == 113) ||
                    b0 >= 240
                ) {
                    return false
                }
            } else if (bytes.size == 16) {
                val b0 = bytes[0].toInt() and 0xFF
                val b1 = bytes[1].toInt() and 0xFF
                // Unique Local IPv6 (fc00::/7), Link-Local (fe80::/10), or deprecated Site-Local (fec0::/10)
                if ((b0 and 0xFE) == 0xFC || (b0 == 0xFE && (b1 and 0xC0) == 0x80) || (b0 == 0xFE && (b1 and 0xC0) == 0xC0)) {
                    return false
                }
                // NAT64 well-known prefix 64:ff9b::/96 and local-use prefix 64:ff9b:1::/48 (RFC 8215)
                if (bytes[0] == 0x00.toByte() && bytes[1] == 0x64.toByte() &&
                    bytes[2] == 0xFF.toByte() && bytes[3] == 0x9B.toByte() &&
                    ((4..11).all { bytes[it] == 0.toByte() } ||
                        (bytes[4] == 0x00.toByte() && bytes[5] == 0x01.toByte()))
                ) {
                    return false
                }
                // 6to4 prefix 2002::/16 (embeds IPv4 in bytes 2..5)
                if (b0 == 0x20 && b1 == 0x02) {
                    val v4 = InetAddress.getByAddress(bytes.copyOfRange(2, 6))
                    if (!isSafeInetAddress(v4)) return false
                }
                // Teredo prefix 2001::/32
                if (b0 == 0x20 && b1 == 0x01 && bytes[2] == 0.toByte() && bytes[3] == 0.toByte()) {
                    return false
                }
                // IPv4-mapped IPv6 ::ffff:x.x.x.x (and IPv4-translated ::ffff:0:x.x.x.x)
                val isV4Mapped = (0..9).all { bytes[it] == 0.toByte() } &&
                    bytes[10] == 0xFF.toByte() && bytes[11] == 0xFF.toByte()
                if (isV4Mapped) {
                    val v4 = InetAddress.getByAddress(bytes.copyOfRange(12, 16))
                    if (!isSafeInetAddress(v4)) return false
                }
                val isV4Translated = (0..7).all { bytes[it] == 0.toByte() } &&
                    bytes[8] == 0xFF.toByte() && bytes[9] == 0xFF.toByte() &&
                    bytes[10] == 0.toByte() && bytes[11] == 0.toByte()
                if (isV4Translated) {
                    val v4 = InetAddress.getByAddress(bytes.copyOfRange(12, 16))
                    if (!isSafeInetAddress(v4)) return false
                }
                // IPv4-compatible IPv6 ::x.x.x.x
                val isV4Compatible = (0..11).all { bytes[it] == 0.toByte() } &&
                    !(bytes[12] == 0.toByte() && bytes[13] == 0.toByte() && bytes[14] == 0.toByte() && (bytes[15].toInt() and 0xFF) <= 1)
                if (isV4Compatible) {
                    val v4 = InetAddress.getByAddress(bytes.copyOfRange(12, 16))
                    if (!isSafeInetAddress(v4)) return false
                }
            }
            return true
        }

        fun wrapWithSafeDns(baseDns: Dns = Dns.SYSTEM): Dns {
            return object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    val addresses = baseDns.lookup(hostname)
                    val safe = addresses.filter { isSafeInetAddress(it) }
                    if (safe.isEmpty() || safe.size != addresses.size) {
                        throw UnknownHostException(
                            "Blocked SSRF resolution to internal/private IP for host: ${com.crosssend.app.util.SafeLogger.redactHost(hostname)}"
                        )
                    }
                    return safe
                }
            }
        }

        val ssrfSafeDns: Dns = wrapWithSafeDns(Dns.SYSTEM)

        fun readBoundedBytes(body: ResponseBody, maxBytes: Long = 15L * 1024 * 1024): ByteArray {
            val contentLength = body.contentLength()
            if (contentLength > maxBytes) {
                throw java.io.IOException("Response content-length ($contentLength) exceeds limit ($maxBytes bytes)")
            }
            val source = body.source()
            source.request(maxBytes + 1)
            if (source.buffer.size > maxBytes) {
                throw java.io.IOException("Response stream exceeds limit ($maxBytes bytes)")
            }
            return source.buffer.readByteArray()
        }

        fun readBoundedString(body: ResponseBody, maxBytes: Long = 10L * 1024 * 1024): String {
            val charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
            return String(readBoundedBytes(body, maxBytes), charset)
        }

        fun readBoundedStream(input: java.io.InputStream, maxBytes: Long = 15L * 1024 * 1024): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0L
            while (true) {
                val read = input.read(buf)
                if (read == -1) break
                total += read
                if (total > maxBytes) {
                    throw java.io.IOException("Stream exceeds maximum allowed size ($maxBytes bytes)")
                }
                out.write(buf, 0, read)
            }
            return out.toByteArray()
        }

        fun createSleepScreenBmp(bitmap: Bitmap): ByteArray {
            return bitmapTo1BitBmp(bitmap)
        }

        enum class CrossPointHardwareProfile(
            val id: String,
            val displayName: String,
            val screenWidth: Int,
            val screenHeight: Int,
            val diagonalInches: Double
        ) {
            X4("X4", "Xteink X4 / X4 Pro / X4 Classic", 480, 800, 4.3),
            PICCO("PICCO", "Onyx Boox Picco (Pico)", 480, 800, 3.97),
            X3("X3", "Xteink X3", 528, 792, 3.7),
            EEGOREAD_A4("EEGOREAD_A4", "EEGOREAD A4 / A4 Lite", 552, 768, 3.98),
            RETERMINAL("RETERMINAL", "Seeed reTerminal Sticky / Metalio E-Ink 4", 480, 800, 3.97),
            METALIO_4_PLUS("METALIO_4_PLUS", "Metalio E-Ink 4 Plus", 684, 1216, 4.9),
            ONEPAGE("ONEPAGE", "OnePage Reader", 480, 800, 4.0),
            PAPERMONO("PAPERMONO", "M5Stack PaperMono", 480, 800, 4.26),
            M5PAPER("M5PAPER", "M5Stack M5Paper / M5PaperS3", 540, 960, 4.7),
            MURPHY_M4("MURPHY_M4", "Murphy M4", 480, 800, 4.0);

            companion object {
                private val TOKEN_X3_REGEX = Regex("(?<![A-Z0-9])X3(?![A-Z0-9])")
                private val TOKEN_A4_REGEX = Regex("(?<![A-Z0-9])A4(?![A-Z0-9])")
                private val TOKEN_M5_REGEX = Regex("(?<![A-Z0-9])M5(?![A-Z0-9])")
                private val TOKEN_M4_REGEX = Regex("(?<![A-Z0-9])M4(?![A-Z0-9])")

                fun fromModelString(model: String?): CrossPointHardwareProfile {
                    if (model.isNullOrBlank()) return X4
                    val upper = model.uppercase(Locale.ROOT)
                    return when {
                        TOKEN_X3_REGEX.containsMatchIn(upper) -> X3
                        TOKEN_A4_REGEX.containsMatchIn(upper) || upper.contains("EEGOREAD") || upper.contains("EEGO") -> EEGOREAD_A4
                        upper.contains("PAPERMONO") -> PAPERMONO
                        upper.contains("M5PAPER") || upper.contains("M5STACK") || TOKEN_M5_REGEX.containsMatchIn(upper) -> M5PAPER
                        upper.contains("PICCO") || upper.contains("PICO") || upper.contains("BOOX") -> PICCO
                        upper.contains("MURPHY") || TOKEN_M4_REGEX.containsMatchIn(upper) -> MURPHY_M4
                        upper.contains("ONEPAGE") -> ONEPAGE
                        upper.contains("METALIO") && upper.contains("PLUS") -> METALIO_4_PLUS
                        upper.contains("RETERMINAL") || upper.contains("METALIO") || upper.contains("STICKY") -> RETERMINAL
                        else -> X4
                    }
                }
            }
        }

        fun saveDetectedModel(context: Context, model: String) {
            context.getSharedPreferences("crosspoint_prefs", Context.MODE_PRIVATE)
                .edit {
                    putString("device_model", model)
                }
        }

        /**
         * Persists a manually selected hardware profile and clears auto-detected custom screen
         * dimensions so the chosen profile's dimensions take immediate effect.
         */
        fun saveSelectedHardwareProfile(context: Context, profile: CrossPointHardwareProfile) {
            context.getSharedPreferences("crosspoint_prefs", Context.MODE_PRIVATE)
                .edit {
                    putString("device_model", profile.id)
                    remove("screen_width")
                    remove("screen_height")
                }
        }

        fun getTargetScreenDimensions(context: Context? = null): Pair<Int, Int> {
            val ctx = context ?: try { com.crosssend.app.CrossSendApp.instance } catch (_: Exception) { null }
            val prefs = ctx?.getSharedPreferences("crosspoint_prefs", Context.MODE_PRIVATE)
            val customW = prefs?.getInt("screen_width", 0)?.takeIf { it > 0 }
            val customH = prefs?.getInt("screen_height", 0)?.takeIf { it > 0 }
            if (customW != null && customH != null) {
                return customW to customH
            }

            val model = prefs?.getString("device_model", "X4") ?: "X4"
            val profile = CrossPointHardwareProfile.fromModelString(model)
            return profile.screenWidth to profile.screenHeight
        }

        fun applyAtkinsonDithering(source: Bitmap, inPlace: Boolean = false): Bitmap {
            val width = source.width
            val height = source.height
            val pixels = IntArray(width * height)
            source.getPixels(pixels, 0, width, 0, 0, width, height)

            // 3-row rolling error buffer cuts peak heap allocation by ~70% vs full-frame FloatArray
            val errRows = FloatArray(3 * width)
            var r0 = 0
            var r1 = width
            var r2 = 2 * width

            for (y in 0 until height) {
                val rowBase = y * width
                for (x in 0 until width) {
                    val idx = rowBase + x
                    val c = pixels[idx]
                    val lum = 0.299f * ((c shr 16) and 0xFF) +
                        0.587f * ((c shr 8) and 0xFF) +
                        0.114f * (c and 0xFF)
                    val oldVal = (lum + errRows[r0 + x]).coerceIn(0f, 255f)
                    val newVal = if (oldVal > 127.5f) 255f else 0f
                    pixels[idx] = if (newVal > 127.5f) -0x1 else -0x1000000

                    val error = (oldVal - newVal) / 8.0f
                    if (x + 1 < width) errRows[r0 + x + 1] += error
                    if (x + 2 < width) errRows[r0 + x + 2] += error
                    if (y + 1 < height) {
                        if (x - 1 >= 0) errRows[r1 + x - 1] += error
                        errRows[r1 + x] += error
                        if (x + 1 < width) errRows[r1 + x + 1] += error
                    }
                    if (y + 2 < height) {
                        errRows[r2 + x] += error
                    }
                }
                errRows.fill(0f, r0, r0 + width)
                val nextR0 = r1
                r1 = r2
                r2 = r0
                r0 = nextR0
            }

            val result = if (inPlace && source.isMutable) {
                source
            } else {
                createBitmap(width, height, Bitmap.Config.RGB_565)
            }
            result.setPixels(pixels, 0, width, 0, 0, width, height)
            return result
        }

        fun bitmapTo1BitBmp(bitmap: Bitmap): ByteArray {
            val width = bitmap.width
            val height = bitmap.height
            val rowStride = ((width + 31) / 32) * 4
            val imageSize = rowStride * height
            val fileSize = 62 + imageSize

            val buffer = ByteBuffer.allocate(fileSize).order(ByteOrder.LITTLE_ENDIAN)

            // BITMAPFILEHEADER (14 bytes)
            buffer.put('B'.code.toByte())
            buffer.put('M'.code.toByte())
            buffer.putInt(fileSize)
            buffer.putShort(0)
            buffer.putShort(0)
            buffer.putInt(62) // offset to pixel data (14 + 40 + 8)

            // BITMAPINFOHEADER (40 bytes)
            buffer.putInt(40)
            buffer.putInt(width)
            buffer.putInt(height) // positive = bottom-up
            buffer.putShort(1) // biPlanes
            buffer.putShort(1) // biBitCount = 1 (monochrome)
            buffer.putInt(0) // biCompression = BI_RGB
            buffer.putInt(imageSize)
            buffer.putInt(2835) // biXPelsPerMeter (~72 DPI)
            buffer.putInt(2835) // biYPelsPerMeter (~72 DPI)
            buffer.putInt(2) // biClrUsed = 2
            buffer.putInt(2) // biClrImportant = 2

            // Color Table (8 bytes: Index 0 = Black, Index 1 = White)
            buffer.put(0x00.toByte()) // Blue
            buffer.put(0x00.toByte()) // Green
            buffer.put(0x00.toByte()) // Red
            buffer.put(0x00.toByte()) // Reserved

            buffer.put(0xFF.toByte()) // Blue
            buffer.put(0xFF.toByte()) // Green
            buffer.put(0xFF.toByte()) // Red
            buffer.put(0x00.toByte()) // Reserved

            val pixels = IntArray(width)
            val rowBytes = ByteArray(rowStride)

            // Bottom-up: y from height - 1 down to 0
            for (y in height - 1 downTo 0) {
                bitmap.getPixels(pixels, 0, width, 0, y, width, 1)
                rowBytes.fill(0)
                for (x in 0 until width) {
                    val color = pixels[x]
                    val r = (color shr 16) and 0xFF
                    val g = (color shr 8) and 0xFF
                    val b = color and 0xFF
                    val isWhite = (r * 299 + g * 587 + b * 114) / 1000 > 127
                    if (isWhite) {
                        val byteIndex = x / 8
                        val bitIndex = 7 - (x and 7)
                        rowBytes[byteIndex] = (rowBytes[byteIndex].toInt() or (1 shl bitIndex)).toByte()
                    }
                }
                buffer.put(rowBytes)
            }

            return buffer.array()
        }

        private val STRICT_IPV4_REGEX = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")

        private fun parseNumericIpLiteralOrNull(host: String): InetAddress? {
            if (host.matches(STRICT_IPV4_REGEX)) {
                val parts = host.split('.')
                val octets = ByteArray(4)
                for (i in 0 until 4) {
                    val v = parts[i].toIntOrNull() ?: return null
                    if (v !in 0..255) return null
                    octets[i] = v.toByte()
                }
                return InetAddress.getByAddress(octets)
            }
            if (':' in host) {
                return try {
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                        android.net.InetAddresses.parseNumericAddress(host)
                    } else {
                        InetAddress.getByName(host)
                    }
                } catch (_: Exception) {
                    null
                }
            }
            return null
        }

        fun isSafeExternalImageUrl(url: String): Boolean {
            return try {
                val trimmed = url.trim()
                if (trimmed.isEmpty() || trimmed.any { it == '\r' || it == '\n' || it == '\u0000' }) {
                    return false
                }
                val schemeEnd = trimmed.indexOf("://")
                if (schemeEnd <= 0) return false
                val rawAuthority = trimmed.substring(schemeEnd + 3)
                    .substringBefore('/')
                    .substringBefore('?')
                    .substringBefore('#')
                    .substringAfterLast('@')
                val rawHostLiteral = rawAuthority.let { auth ->
                    if (auth.startsWith("[")) auth.substringAfter("[").substringBefore("]")
                    else auth.substringBefore(':')
                }.lowercase(Locale.ROOT).trim().trimEnd('.')
                if (rawHostLiteral.isBlank()) return false
                if (rawHostLiteral.startsWith("0x") ||
                    (rawHostLiteral.all { it.isDigit() } && rawHostLiteral.isNotEmpty()) ||
                    rawHostLiteral.split('.').any { it.length > 1 && it.startsWith("0") && it.all { c -> c.isDigit() } }
                ) {
                    return false
                }

                val httpUrl = trimmed.toHttpUrlOrNull() ?: return false
                val scheme = httpUrl.scheme.lowercase(Locale.ROOT)
                if (scheme != "http" && scheme != "https") return false
                val host = httpUrl.host.lowercase(Locale.ROOT).removeSurrounding("[", "]").trim().trimEnd('.')
                if (host.isBlank() || host == "localhost" || host.endsWith(".localhost")) return false
                if (host.all { it.isDigit() || it == '.' } && !host.matches(STRICT_IPV4_REGEX)) return false
                if (host.startsWith("0x", ignoreCase = true) || host.split('.').any { it.length > 1 && it.startsWith("0") && it.all { c -> c.isDigit() } }) return false
                if (host == "local" || host.endsWith(".local")) return false
                if (host == "internal" || host.endsWith(".internal")) return false
                if (host == "lan" || host.endsWith(".lan")) return false
                parseNumericIpLiteralOrNull(host)?.let { numericAddr ->
                    return isSafeInetAddress(numericAddr)
                }
                if (':' in host) return false
                true
            } catch (_: Exception) {
                false
            }
        }

        fun isSafeExternalUrl(url: String): Boolean = isSafeExternalImageUrl(url)

        fun isSafeHttpsExternalUrl(url: String): Boolean {
            val trimmed = url.trim()
            return trimmed.startsWith("https://", ignoreCase = true) && isSafeExternalImageUrl(trimmed)
        }

        const val DEFAULT_BROWSER_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        const val DEFAULT_ACCEPT_LANGUAGE = "en-US,en;q=0.9"
        const val MAX_DECODE_DIMENSION = 12_000
        const val MAX_DECODE_PIXELS = 40_000_000L

        fun isAllowedImageDimensions(width: Int, height: Int): Boolean {
            if (width <= 0 || height <= 0) return false
            if (width > MAX_DECODE_DIMENSION || height > MAX_DECODE_DIMENSION) return false
            return width.toLong() * height.toLong() <= MAX_DECODE_PIXELS
        }

        fun computeBoundedSampleSize(rawWidth: Int, rawHeight: Int, maxTargetW: Int, maxTargetH: Int): Int {
            var sampleSize = 1
            while ((rawWidth / (sampleSize * 2) >= maxTargetW && rawHeight / (sampleSize * 2) >= maxTargetH) ||
                (rawWidth / sampleSize > maxTargetW * 4 || rawHeight / sampleSize > maxTargetH * 4)
            ) {
                sampleSize *= 2
            }
            return sampleSize
        }

        const val UNSAFE_HTML_ELEMENTS_SELECTOR =
            "img, script, style, noscript, iframe, object, embed, form, input, button, " +
                "svg, math, foreignObject, template, title, xmp, applet, plaintext, noembed, noframes, " +
                "textarea, select, canvas, video, audio, meta, link, base"

        private val CONTROL_AND_WHITESPACE_REGEX = Regex("[\\u0000-\\u0020]+")

        fun sanitizeHtmlUriValue(rawValue: String): String =
            rawValue.replace(CONTROL_AND_WHITESPACE_REGEX, "").trim()

        /**
         * Strict allowlist for sanitized HTML attribute URIs (`href`, `src`, etc.).
         * Strips ASCII control characters and whitespace before verifying that the URI uses
         * `https://` or `http://` (or `#anchor` / `/path` when [allowRelative] is true).
         */
        fun isSafeHtmlUri(rawValue: String, allowRelative: Boolean = true): Boolean {
            val cleaned = rawValue
                .replace(CONTROL_AND_WHITESPACE_REGEX, "")
                .lowercase(Locale.ROOT)
            if (cleaned.isEmpty()) return false
            if (cleaned.startsWith("https://") || cleaned.startsWith("http://")) {
                return true
            }
            if (allowRelative) {
                if (cleaned.startsWith("#")) return true
                if (cleaned.startsWith("/") && !cleaned.startsWith("//") && !cleaned.startsWith("/\\")) return true
            }
            return false
        }

        val httpsOnlyInterceptor = okhttp3.Interceptor { chain ->
            val req = chain.request()
            if (!req.isHttps) {
                throw java.io.IOException("Cleartext HTTP is blocked for external internet requests")
            }
            val response = chain.proceed(req)
            if (!response.request.isHttps) {
                response.close()
                throw java.io.IOException("Blocked cleartext HTTP redirect target")
            }
            if (response.isRedirect) {
                val location = response.header("Location")
                if (location != null) {
                    val resolved = response.request.url.resolve(location)
                    if (resolved == null || !resolved.isHttps) {
                        response.close()
                        throw java.io.IOException("Blocked cleartext HTTP redirect Location")
                    }
                }
            }
            response
        }

        val ssrfSafeInterceptor = okhttp3.Interceptor { chain ->
            val reqUrl = chain.request().url.toString()
            if (!isSafeExternalImageUrl(reqUrl)) {
                throw java.io.IOException("Blocked unsafe external URL")
            }
            val response = chain.proceed(chain.request())
            val finalUrl = response.request.url.toString()
            if (!isSafeExternalImageUrl(finalUrl)) {
                response.close()
                throw java.io.IOException("Blocked unsafe redirect target URL")
            }
            if (response.isRedirect) {
                val location = response.header("Location")
                if (location != null) {
                    val resolved = response.request.url.resolve(location)?.toString()
                    if (resolved == null || !isSafeExternalImageUrl(resolved)) {
                        response.close()
                        throw java.io.IOException("Blocked unsafe redirect Location")
                    }
                }
            }
            response
        }

        private data class FallbackClientKey(
            val connectTimeoutSeconds: Long,
            val readTimeoutSeconds: Long,
            val followRedirects: Boolean
        )

        val fallbackInternetClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .dns(ssrfSafeDns)
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .addInterceptor(httpsOnlyInterceptor)
                .addNetworkInterceptor(httpsOnlyInterceptor)
                .addInterceptor(ssrfSafeInterceptor)
                .addNetworkInterceptor(ssrfSafeInterceptor)
                .build()
        }

        private val fallbackClientLock = Any()
        private val cachedFallbackClients = HashMap<FallbackClientKey, OkHttpClient>()

        /**
         * Returns a cached SSRF-safe, HTTPS-only OkHttpClient via [CrossPointWifiManager] when
         * the Application singleton is active, or falls back to a shared [fallbackInternetClient]
         * in plain JVM unit-test / non-Application contexts.
         */
        fun getSafeInternetClient(
            connectTimeoutSeconds: Long = 15,
            readTimeoutSeconds: Long = connectTimeoutSeconds,
            followRedirects: Boolean = true,
            extraNetworkInterceptor: okhttp3.Interceptor? = null
        ): OkHttpClient {
            try {
                return com.crosssend.app.CrossSendApp.instance.wifiManager.getSafeInternetClient(
                    connectTimeoutSeconds = connectTimeoutSeconds,
                    readTimeoutSeconds = readTimeoutSeconds,
                    followRedirects = followRedirects,
                    extraNetworkInterceptor = extraNetworkInterceptor
                )
            } catch (_: Exception) {
                // Fall back to shared standalone client when Application context is unavailable
            }
            if (connectTimeoutSeconds == 15L &&
                readTimeoutSeconds == 15L &&
                followRedirects &&
                extraNetworkInterceptor == null
            ) {
                return fallbackInternetClient
            }
            val key = FallbackClientKey(
                connectTimeoutSeconds = connectTimeoutSeconds,
                readTimeoutSeconds = readTimeoutSeconds,
                followRedirects = followRedirects
            )
            val base = synchronized(fallbackClientLock) {
                cachedFallbackClients.getOrPut(key) {
                    fallbackInternetClient.newBuilder()
                        .connectTimeout(connectTimeoutSeconds, TimeUnit.SECONDS)
                        .readTimeout(readTimeoutSeconds, TimeUnit.SECONDS)
                        .followRedirects(followRedirects)
                        .followSslRedirects(followRedirects)
                        .build()
                }
            }
            return if (extraNetworkInterceptor != null) {
                base.newBuilder().addNetworkInterceptor(extraNetworkInterceptor).build()
            } else {
                base
            }
        }
    }

    fun isSafeExternalImageUrl(url: String): Boolean = Companion.isSafeExternalImageUrl(url)
    fun isSafeExternalUrl(url: String): Boolean = Companion.isSafeExternalImageUrl(url)
    fun isSafeHttpsExternalUrl(url: String): Boolean = Companion.isSafeHttpsExternalUrl(url)

    // 380px fits comfortably on 480x800 screens, keeping decode times under 80ms on ESP32
    private val maxInlineDimension = 380
    private val maxCoverDimension = 300

    /**
     * Downloads an image, scales it down, converts to 8-bit grayscale, compresses as fast-decoding JPEG
     * and records exact width/height so ESP32 reader doesn't need to decode image during pagination!
     */
    suspend fun optimizeImage(
        imageUrl: String,
        index: Int,
        isCover: Boolean = false,
        maxDimOverride: Int? = null,
        jpegQualityOverride: Int? = null
    ): OptimizedImage? = withContext(Dispatchers.IO) {
        if (!isSafeExternalImageUrl(imageUrl)) {
            SafeLogger.w(tag, "Blocked unsafe image URL: ${SafeLogger.redactUrl(imageUrl)}")
            return@withContext null
        }
        val fetchUrl = UrlSanitizer.stripTrackingParams(
            if (imageUrl.startsWith("http://", ignoreCase = true)) {
                "https://" + imageUrl.substring(7)
            } else {
                imageUrl
            }
        )
        if (!isSafeHttpsExternalUrl(fetchUrl)) {
            SafeLogger.w(tag, "Blocked unsafe upgraded image URL: ${SafeLogger.redactUrl(fetchUrl)}")
            return@withContext null
        }

        var originalBitmap: Bitmap? = null
        var scaledBitmap: Bitmap? = null
        var grayscaleBitmap: Bitmap? = null
        var tempDownloadFile: File? = null
        try {
            val request = Request.Builder()
                .url(fetchUrl)
                .header("User-Agent", DEFAULT_BROWSER_USER_AGENT)
                .header("Accept-Language", DEFAULT_ACCEPT_LANGUAGE)
                .build()
            val client = getSafeInternetClient(connectTimeoutSeconds = 10, readTimeoutSeconds = 15)
            val dlFile = File.createTempFile("img_dl_", ".tmp", cacheDir)
            tempDownloadFile = dlFile
            val copiedBytes = client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    SafeLogger.w(tag, "Failed to download image (${SafeLogger.redactUrl(fetchUrl)}), HTTP ${response.code}")
                    return@withContext null
                }

                val responseBody = response.body ?: return@withContext null
                FileOutputStream(dlFile).use { out ->
                    responseBody.byteStream().use { input ->
                        DocumentProcessor.copyBounded(input, out, 15L * 1024 * 1024)
                    }
                }
            }
            if (copiedBytes <= 0L) {
                SafeLogger.w(tag, "Image exceeds byte limit or is empty (${SafeLogger.redactUrl(fetchUrl)})")
                return@withContext null
            }

            // 1. Decode bounds
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(dlFile.absolutePath, options)

            val rawWidth = options.outWidth
            val rawHeight = options.outHeight
            val hasBitmapFactoryBounds = rawWidth > 0 && rawHeight > 0
            if (hasBitmapFactoryBounds && !isAllowedImageDimensions(rawWidth, rawHeight)) {
                SafeLogger.w(tag, "Rejected oversized image (${rawWidth}x${rawHeight}) from ${SafeLogger.redactUrl(fetchUrl)}")
                return@withContext null
            }
            if (!hasBitmapFactoryBounds && Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
                return@withContext null
            }
            val maxDim = (maxDimOverride ?: if (isCover) maxCoverDimension else maxInlineDimension).coerceIn(240, 1400)
            val jpegQuality = (jpegQualityOverride ?: 60).coerceIn(35, 92)

            if (hasBitmapFactoryBounds) {
                val sampleSize = computeBoundedSampleSize(rawWidth, rawHeight, maxDim, maxDim)
                val decodeOptions = BitmapFactory.Options().apply {
                    inSampleSize = sampleSize
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                originalBitmap = BitmapFactory.decodeFile(dlFile.absolutePath, decodeOptions)
            }
            if (originalBitmap == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                originalBitmap = try {
                    val source = ImageDecoder.createSource(dlFile)
                    ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                        val srcW = info.size.width
                        val srcH = info.size.height
                        if (!isAllowedImageDimensions(srcW, srcH)) {
                            throw java.io.IOException("Rejected oversized decoded image (${srcW}x${srcH})")
                        }
                        val s = minOf(maxDim.toFloat() / srcW, maxDim.toFloat() / srcH, 1.0f)
                        decoder.setTargetSize(
                            (srcW * s).roundToInt().coerceAtLeast(1),
                            (srcH * s).roundToInt().coerceAtLeast(1)
                        )
                    }
                } catch (_: Exception) {
                    null
                }
            }
            val decodedBitmap = originalBitmap ?: return@withContext null

            // 3. Scale precisely
            val scale = minOf(
                maxDim.toFloat() / decodedBitmap.width,
                maxDim.toFloat() / decodedBitmap.height,
                1.0f
            )
            val targetWidth = (decodedBitmap.width * scale).roundToInt().coerceAtLeast(1)
            val targetHeight = (decodedBitmap.height * scale).roundToInt().coerceAtLeast(1)

            scaledBitmap = if (scale < 1.0f) {
                decodedBitmap.scale(targetWidth, targetHeight)
            } else {
                decodedBitmap
            }

            // 4. Convert to Grayscale with E-Ink Contrast-Boost (Deeper blacks, crisp whites)
            grayscaleBitmap = createBitmap(targetWidth, targetHeight, Bitmap.Config.RGB_565)
            val canvas = Canvas(grayscaleBitmap)
            canvas.drawColor(Color.WHITE)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

            // Saturation 0 + Contrast Boost
            val satMatrix = ColorMatrix().apply { setSaturation(0f) }
            val contrast = 1.22f
            val brightness = -10f
            val contrastMatrix = ColorMatrix(floatArrayOf(
                contrast, 0f, 0f, 0f, brightness,
                0f, contrast, 0f, 0f, brightness,
                0f, 0f, contrast, 0f, brightness,
                0f, 0f, 0f, 1f, 0f
            ))
            satMatrix.postConcat(contrastMatrix)
            paint.colorFilter = ColorMatrixColorFilter(satMatrix)
            canvas.drawBitmap(scaledBitmap, 0f, 0f, paint)

            // 5. Save to disk (Quality 60% is indistinguishable on 4-bit e-ink but decodes 3x faster)
            val imagesDir = File(cacheDir, "epub_images").apply { mkdirs() }
            val uniqueId = java.util.UUID.randomUUID().toString().take(8)
            val diskFileName = if (isCover) "cover_${uniqueId}.jpg" else "img_${uniqueId}_${index}.jpg"
            val epubRelativeName = if (isCover) "cover.jpg" else "img_${index}.jpg"
            val targetFile = File(imagesDir, diskFileName)

            FileOutputStream(targetFile).use { out ->
                grayscaleBitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality, out)
            }

            var colorCoverFile: File? = null
            if (isCover) {
                val colorFile = File(imagesDir, "color_cover_${uniqueId}.jpg")
                if (scaledBitmap.hasAlpha()) {
                    val flattened = createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
                    try {
                        val c = Canvas(flattened)
                        c.drawColor(Color.WHITE)
                        c.drawBitmap(scaledBitmap, 0f, 0f, null)
                        FileOutputStream(colorFile).use { out ->
                            flattened.compress(Bitmap.CompressFormat.JPEG, 82, out)
                        }
                    } finally {
                        if (!flattened.isRecycled) flattened.recycle()
                    }
                } else {
                    FileOutputStream(colorFile).use { out ->
                        scaledBitmap.compress(Bitmap.CompressFormat.JPEG, 82, out)
                    }
                }
                colorCoverFile = colorFile
            }

            OptimizedImage(
                originalUrl = imageUrl,
                localFile = targetFile,
                relativePath = "images/$epubRelativeName",
                width = targetWidth,
                height = targetHeight,
                isCover = isCover,
                colorCoverFile = colorCoverFile
            )
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            SafeLogger.e(tag, "Error optimizing image ${SafeLogger.redactUrl(imageUrl)}", e)
            null
        } finally {
            if (grayscaleBitmap != null && !grayscaleBitmap.isRecycled) grayscaleBitmap.recycle()
            if (scaledBitmap != null && scaledBitmap !== originalBitmap && !scaledBitmap.isRecycled) scaledBitmap.recycle()
            if (originalBitmap != null && !originalBitmap.isRecycled) originalBitmap.recycle()
            try { tempDownloadFile?.delete() } catch (_: Exception) {}
        }
    }

    /**
     * Safely decodes a downsampled bitmap from an image URI to prevent OutOfMemoryError.
     */
    fun decodeSampledBitmapFromUri(
        context: android.content.Context,
        uri: android.net.Uri,
        reqWidth: Int = 960,
        reqHeight: Int = 1600
    ): Bitmap? {
        return try {
            val maxUriBytes = 50L * 1024L * 1024L
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { raw ->
                BoundedInputStream(raw, maxUriBytes).use { stream ->
                    BitmapFactory.decodeStream(stream, null, options)
                }
            }
            if (!isAllowedImageDimensions(options.outWidth, options.outHeight)) {
                SafeLogger.w(tag, "Rejected oversized URI image (${options.outWidth}x${options.outHeight})")
                return null
            }

            val inSampleSize = computeBoundedSampleSize(options.outWidth, options.outHeight, reqWidth, reqHeight)

            val decodeOptions = BitmapFactory.Options().apply {
                this.inSampleSize = inSampleSize
                inPreferredConfig = Bitmap.Config.RGB_565
            }

            context.contentResolver.openInputStream(uri)?.use { raw ->
                BoundedInputStream(raw, maxUriBytes).use { stream ->
                    BitmapFactory.decodeStream(stream, null, decodeOptions)
                }
            }
        } catch (e: Exception) {
            SafeLogger.e(tag, "Failed to decode bitmap from URI", e)
            null
        }
    }

    /**
     * Crops and scales any bitmap to target resolution (X4: 480x800, X3: 528x792) and applies
     * grayscale conversion with custom contrast and brightness adjustments.
     * panX: 0.0 (left) to 1.0 (right), default 0.5 (center)
     * panY: 0.0 (top) to 1.0 (bottom), default 0.5 (center)
     * zoom: 1.0 (fit) to 3.0 (zoomed in)
     */
    fun processSleepScreenBitmap(
        source: Bitmap,
        contrast: Float = 1.3f,
        brightness: Float = -8f,
        panX: Float = 0.5f,
        panY: Float = 0.5f,
        zoom: Float = 1.0f,
        targetWidth: Int = getTargetScreenDimensions(context).first,
        targetHeight: Int = getTargetScreenDimensions(context).second
    ): Bitmap {
        val targetRatio = targetWidth.toFloat() / targetHeight.toFloat()
        val srcRatio = source.width.toFloat() / source.height.toFloat()

        val clampedZoom = zoom.coerceIn(1.0f, 3.0f)
        val clampedPanX = panX.coerceIn(0.0f, 1.0f)
        val clampedPanY = panY.coerceIn(0.0f, 1.0f)

        val baseCropWidth: Float
        val baseCropHeight: Float

        if (srcRatio > targetRatio) {
            baseCropHeight = source.height.toFloat()
            baseCropWidth = baseCropHeight * targetRatio
        } else {
            baseCropWidth = source.width.toFloat()
            baseCropHeight = baseCropWidth / targetRatio
        }

        // Apply zoom: higher zoom means smaller crop window in the source bitmap
        val cropWidth = (baseCropWidth / clampedZoom).roundToInt().coerceIn(10, source.width)
        val cropHeight = (baseCropHeight / clampedZoom).roundToInt().coerceIn(10, source.height)

        val maxOffsetX = (source.width - cropWidth).coerceAtLeast(0)
        val maxOffsetY = (source.height - cropHeight).coerceAtLeast(0)

        val cropX = (maxOffsetX * clampedPanX).roundToInt().coerceIn(0, maxOffsetX)
        val cropY = (maxOffsetY * clampedPanY).roundToInt().coerceIn(0, maxOffsetY)

        var resultBitmap: Bitmap? = null
        return try {
            resultBitmap = createBitmap(targetWidth, targetHeight, Bitmap.Config.RGB_565)
            val canvas = Canvas(resultBitmap)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

            val satMatrix = ColorMatrix().apply { setSaturation(0f) }
            val contrastMatrix = ColorMatrix(floatArrayOf(
                contrast, 0f, 0f, 0f, brightness,
                0f, contrast, 0f, 0f, brightness,
                0f, 0f, contrast, 0f, brightness,
                0f, 0f, 0f, 1f, 0f
            ))
            satMatrix.postConcat(contrastMatrix)
            paint.colorFilter = ColorMatrixColorFilter(satMatrix)

            val srcRect = android.graphics.Rect(cropX, cropY, cropX + cropWidth, cropY + cropHeight)
            val dstRect = android.graphics.Rect(0, 0, targetWidth, targetHeight)
            canvas.drawBitmap(source, srcRect, dstRect, paint)

            val dithered = applyAtkinsonDithering(resultBitmap, inPlace = true)
            if (dithered === resultBitmap) {
                resultBitmap = null
            }
            dithered
        } finally {
            if (resultBitmap != null && !resultBitmap.isRecycled) resultBitmap.recycle()
        }
    }

    /**
     * Converts raw image bytes into a 1-bit monochrome BMP with Atkinson dithering
     * at target hardware resolution (480x800 for X4, 528x792 for X3).
     */
    fun optimizeSleepImage(
        imageBytes: ByteArray,
        contrast: Float = 1.3f,
        brightness: Float = -8f,
        panX: Float = 0.5f,
        panY: Float = 0.5f,
        zoom: Float = 1.0f
    ): ByteArray? {
        return try {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size, options)
            val rawWidth = options.outWidth
            val rawHeight = options.outHeight
            if (!isAllowedImageDimensions(rawWidth, rawHeight)) return null

            val (w, h) = getTargetScreenDimensions(context)
            val sampleSize = computeSleepSampleSize(rawWidth, rawHeight, w, h)
            val decodeOptions = BitmapFactory.Options().apply {
                this.inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val originalBitmap = BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size, decodeOptions)
                ?: return null
            finalizeSleepImage(originalBitmap, contrast, brightness, panX, panY, zoom, w, h)
        } catch (e: Exception) {
            SafeLogger.e(tag, "Failed to optimize sleep image", e)
            null
        }
    }

    fun optimizeSleepImage(
        file: File,
        contrast: Float = 1.3f,
        brightness: Float = -8f,
        panX: Float = 0.5f,
        panY: Float = 0.5f,
        zoom: Float = 1.0f
    ): ByteArray? {
        return try {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, options)
            val rawWidth = options.outWidth
            val rawHeight = options.outHeight
            if (!isAllowedImageDimensions(rawWidth, rawHeight)) return null

            val (w, h) = getTargetScreenDimensions(context)
            val sampleSize = computeSleepSampleSize(rawWidth, rawHeight, w, h)
            val decodeOptions = BitmapFactory.Options().apply {
                this.inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val originalBitmap = BitmapFactory.decodeFile(file.absolutePath, decodeOptions)
                ?: return null
            finalizeSleepImage(originalBitmap, contrast, brightness, panX, panY, zoom, w, h)
        } catch (e: Exception) {
            SafeLogger.e(tag, "Failed to optimize sleep image file", e)
            null
        }
    }

    fun optimizeSleepImage(
        openStream: () -> java.io.InputStream?,
        contrast: Float = 1.3f,
        brightness: Float = -8f,
        panX: Float = 0.5f,
        panY: Float = 0.5f,
        zoom: Float = 1.0f
    ): ByteArray? {
        return try {
            val maxSleepBytes = 50L * 1024L * 1024L
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            openStream()?.use { raw ->
                BoundedInputStream(raw, maxSleepBytes).use { stream ->
                    BitmapFactory.decodeStream(stream, null, options)
                }
            } ?: return null
            val rawWidth = options.outWidth
            val rawHeight = options.outHeight
            if (!isAllowedImageDimensions(rawWidth, rawHeight)) return null

            val (w, h) = getTargetScreenDimensions(context)
            val sampleSize = computeSleepSampleSize(rawWidth, rawHeight, w, h)
            val decodeOptions = BitmapFactory.Options().apply {
                this.inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val originalBitmap = openStream()?.use { raw ->
                BoundedInputStream(raw, maxSleepBytes).use { stream ->
                    BitmapFactory.decodeStream(stream, null, decodeOptions)
                }
            } ?: return null
            finalizeSleepImage(originalBitmap, contrast, brightness, panX, panY, zoom, w, h)
        } catch (e: Exception) {
            SafeLogger.e(tag, "Failed to optimize sleep image stream", e)
            null
        }
    }

    private fun computeSleepSampleSize(rawWidth: Int, rawHeight: Int, targetW: Int, targetH: Int): Int {
        return computeBoundedSampleSize(rawWidth, rawHeight, targetW, targetH)
    }

    private fun finalizeSleepImage(
        originalBitmap: Bitmap,
        contrast: Float,
        brightness: Float,
        panX: Float,
        panY: Float,
        zoom: Float,
        targetWidth: Int,
        targetHeight: Int
    ): ByteArray {
        var processedBitmap: Bitmap? = null
        try {
            processedBitmap = processSleepScreenBitmap(
                source = originalBitmap,
                contrast = contrast,
                brightness = brightness,
                panX = panX,
                panY = panY,
                zoom = zoom,
                targetWidth = targetWidth,
                targetHeight = targetHeight
            )
            return bitmapTo1BitBmp(processedBitmap)
        } finally {
            if (processedBitmap != null && processedBitmap !== originalBitmap && !processedBitmap.isRecycled) {
                processedBitmap.recycle()
            }
            if (!originalBitmap.isRecycled) {
                originalBitmap.recycle()
            }
        }
    }

    /**
     * Converts a bitmap to a 1-bit monochrome BMP for sleepscreens.
     */
    fun createSleepScreenBmp(bitmap: Bitmap): ByteArray {
        return bitmapTo1BitBmp(bitmap)
    }

    /**
     * Scales any bitmap (e.g. PDF first page cover) to fit E-Ink display (max 480x800),
     * converts to 8-bit grayscale with contrast boost, and saves as an optimized JPEG.
     */
    fun optimizeBitmap(
        source: Bitmap,
        isCover: Boolean = true,
        fileName: String = if (isCover) "cover.jpg" else "img_${System.currentTimeMillis()}.jpg"
    ): OptimizedImage? {
        var scaledBitmap: Bitmap? = null
        var grayscaleBitmap: Bitmap? = null
        return try {
            val rawWidth = source.width
            val rawHeight = source.height
            if (rawWidth <= 0 || rawHeight <= 0) return null

            val maxWidth = if (isCover) 480 else 380
            val maxHeight = if (isCover) 800 else 380

            val scale = minOf(
                maxWidth.toFloat() / rawWidth,
                maxHeight.toFloat() / rawHeight,
                1.0f
            )
            val targetWidth = (rawWidth * scale).roundToInt().coerceAtLeast(1)
            val targetHeight = (rawHeight * scale).roundToInt().coerceAtLeast(1)

            scaledBitmap = if (scale < 1.0f) {
                source.scale(targetWidth, targetHeight)
            } else {
                source
            }

            // Grayscale conversion with E-Ink Contrast-Boost
            grayscaleBitmap = createBitmap(targetWidth, targetHeight, Bitmap.Config.RGB_565)
            val canvas = Canvas(grayscaleBitmap)
            canvas.drawColor(Color.WHITE)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

            val satMatrix = ColorMatrix().apply { setSaturation(0f) }
            val contrast = 1.25f
            val brightness = -8f
            val contrastMatrix = ColorMatrix(floatArrayOf(
                contrast, 0f, 0f, 0f, brightness,
                0f, contrast, 0f, 0f, brightness,
                0f, 0f, contrast, 0f, brightness,
                0f, 0f, 0f, 1f, 0f
            ))
            satMatrix.postConcat(contrastMatrix)
            paint.colorFilter = ColorMatrixColorFilter(satMatrix)
            canvas.drawBitmap(scaledBitmap, 0f, 0f, paint)

            val imagesDir = File(cacheDir, "epub_images").apply { mkdirs() }
            val uniqueLocalName = if (isCover) "cover_${System.currentTimeMillis()}.jpg" else fileName
            val targetFile = File(imagesDir, uniqueLocalName)

            FileOutputStream(targetFile).use { out ->
                grayscaleBitmap.compress(Bitmap.CompressFormat.JPEG, if (isCover) 75 else 60, out)
            }

            var colorCoverFile: File? = null
            if (isCover) {
                val colorFile = File(imagesDir, "color_cover_${System.nanoTime()}.jpg")
                FileOutputStream(colorFile).use { out ->
                    scaledBitmap.compress(Bitmap.CompressFormat.JPEG, 82, out)
                }
                colorCoverFile = colorFile
            }

            OptimizedImage(
                originalUrl = "pdf://first_page",
                localFile = targetFile,
                relativePath = "images/$fileName",
                width = targetWidth,
                height = targetHeight,
                isCover = isCover,
                colorCoverFile = colorCoverFile
            )
        } catch (e: Exception) {
            SafeLogger.e(tag, "Error optimizing bitmap for E-Ink", e)
            null
        } finally {
            if (grayscaleBitmap != null && !grayscaleBitmap.isRecycled) grayscaleBitmap.recycle()
            if (scaledBitmap != null && scaledBitmap !== source && !scaledBitmap.isRecycled) scaledBitmap.recycle()
        }
    }
}
