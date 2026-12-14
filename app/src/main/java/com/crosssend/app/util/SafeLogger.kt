package com.crosssend.app.util

import android.util.Log
import com.crosssend.app.BuildConfig
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale

/**
 * Zero-PII logging helpers safe on both Android and plain JVM unit tests.
 *
 * Strips URL credentials, paths, query strings, fragments, IP/MAC addresses, and local
 * filesystem directories before forwarding log messages to [android.util.Log].
 * In release builds (`!isDebugBuild`), external hostnames and LAN IPs are also redacted.
 */
object SafeLogger {

    private const val MAX_MESSAGE_LENGTH = 500
    private const val MAX_EXTENSION_LENGTH = 10

    @Volatile
    internal var isDebugBuild: Boolean = BuildConfig.DEBUG

    private val EMBEDDED_URL_REGEX = Regex(
        """(?:https?|wss?|content|file)://[^\s"'<>)]+""",
        RegexOption.IGNORE_CASE
    )

    private val PRIVATE_PATH_REGEX = Regex(
        """(?:/data/user/\d+|/data/data|/storage/emulated/\d+|/sdcard|/Users|/home)/[^\s"']+"""
    )

    private val EMAIL_REGEX = Regex(
        """[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}"""
    )

    private val IPV4_REGEX = Regex(
        """(?<![\d.])(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)(?:\.(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)){3}(?![\d.])"""
    )

    private val MAC_REGEX = Regex(
        """\b(?:[0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}\b"""
    )

    private val IPV6_REGEX = Regex(
        """(?<![A-Fa-f0-9:])(?:[A-Fa-f0-9]{0,4}:){2,7}[A-Fa-f0-9]{0,4}(?![A-Fa-f0-9:])"""
    )

    /**
     * Redacts a standalone hostname or IP for release logs while preserving it in debug builds.
     */
    fun redactHost(host: String?): String {
        if (host.isNullOrBlank()) return "<empty>"
        return if (isDebugBuild) host.trim() else "<redacted-host>"
    }

    /**
     * Redacts sensitive components from [rawUrl].
     *
     * - Null or blank inputs return `"<empty>"`.
     * - HTTP/HTTPS URLs preserve scheme, host, and non-default port, replacing non-root
     *   paths with `"/..."` and omitting userinfo, query parameters, and fragments.
     * - `content://` URIs preserve only the sanitized authority (`"content://<authority>/..."`).
     * - `file:`, `mailto:`, and `data:` URIs collapse to `"<scheme>:<redacted>"`.
     * - Unrecognized or malformed URLs return `"<invalid-url>"`.
     */
    fun redactUrl(rawUrl: String?): String {
        if (rawUrl.isNullOrBlank()) return "<empty>"
        val trimmed = rawUrl.trim()
        val lower = trimmed.lowercase(Locale.ROOT)

        if (lower.startsWith("content://")) {
            val afterScheme = trimmed.substring("content://".length)
            val rawAuthority = afterScheme
                .substringBefore('/')
                .substringBefore('?')
                .substringBefore('#')
            val authority = rawAuthority.substringAfterLast('@').trim()
            return if (authority.isNotEmpty()) {
                "content://$authority/..."
            } else {
                "content:<redacted>"
            }
        }

        if (lower.startsWith("file:")) return "file:<redacted>"
        if (lower.startsWith("mailto:")) return "mailto:<redacted>"
        if (lower.startsWith("data:")) return "data:<redacted>"

        val isWs = lower.startsWith("ws://")
        val isWss = lower.startsWith("wss://")
        val httpUrl = if (isWs || isWss) {
            ("http" + trimmed.substring(2)).toHttpUrlOrNull()
        } else {
            trimmed.toHttpUrlOrNull()
        } ?: return "<invalid-url>"
        val effectiveScheme = when {
            isWss -> "wss"
            isWs -> "ws"
            else -> httpUrl.scheme
        }
        val formattedHost = if (':' in httpUrl.host) "[${httpUrl.host}]" else httpUrl.host
        val portSuffix = if (httpUrl.port != HttpUrl.defaultPort(httpUrl.scheme)) {
            ":${httpUrl.port}"
        } else {
            ""
        }
        val hasNonRootPath = httpUrl.pathSegments.any { it.isNotEmpty() }
        val pathSuffix = if (hasNonRootPath) "/..." else "/"
        return "$effectiveScheme://$formattedHost$portSuffix$pathSuffix"
    }

    /**
     * Redacts directory hierarchy, query strings, raw filenames, and embedded URLs from [rawPath].
     */
    fun redactPath(rawPath: String?): String {
        if (rawPath.isNullOrBlank()) return "<empty>"
        val trimmed = rawPath.trim()
        val lower = trimmed.lowercase(Locale.ROOT)

        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            return redactUrl(trimmed)
        }
        if ("http://" in lower || "https://" in lower) {
            return "<redacted-path>"
        }

        val withoutQuery = trimmed.substringBefore('?').substringBefore('#')
        val trimmedTrailing = withoutQuery.trimEnd('/', '\\')
        if (trimmedTrailing.isEmpty()) return "<root>"

        val baseName = trimmedTrailing
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .trim()
        if (baseName.isEmpty()) return "<empty>"

        val dotIndex = baseName.lastIndexOf('.')
        if (dotIndex > 0 && dotIndex < baseName.length - 1) {
            val ext = baseName.substring(dotIndex + 1)
            val isValidExt = ext.length <= MAX_EXTENSION_LENGTH &&
                ext.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }
            if (isValidExt) {
                return ".../<redacted>.${ext.lowercase(Locale.ROOT)}"
            }
        }
        return "<redacted-path>"
    }

    /**
     * Sanitizes [message] by redacting embedded URLs (`http(s)://`, `ws(s)://`, `content://`,
     * `file://`), private UNIX-style storage/home paths (including `/sdcard/...`), and email
     * addresses, and truncates messages longer than 500 characters.
     */
    fun sanitizeMessage(message: String?, redactHostsInUrls: Boolean = !isDebugBuild): String {
        if (message.isNullOrBlank()) return ""

        val urlPlaceholders = ArrayList<String>()
        var sanitized = EMBEDDED_URL_REGEX.replace(message) { match ->
            val rawMatch = match.value
            val coreUrl = rawMatch.trimEnd('.', ',', ';', ':')
            val trailing = rawMatch.substring(coreUrl.length)
            val redacted = if (coreUrl.isEmpty()) {
                rawMatch
            } else {
                val baseRedacted = redactUrl(coreUrl)
                val finalRedacted = if (redactHostsInUrls && baseRedacted.contains("://")) {
                    val scheme = baseRedacted.substringBefore("://")
                    val afterScheme = baseRedacted.substringAfter("://")
                    val suffix = if (afterScheme.endsWith("/...")) "/..." else "/"
                    "$scheme://<redacted-host>$suffix"
                } else {
                    baseRedacted
                }
                finalRedacted + trailing
            }
            val token = "\u0000URL_${urlPlaceholders.size}\u0000"
            urlPlaceholders.add(redacted)
            token
        }

        sanitized = PRIVATE_PATH_REGEX.replace(sanitized, "<local-path>")
        sanitized = EMAIL_REGEX.replace(sanitized, "<redacted-email>")
        sanitized = MAC_REGEX.replace(sanitized, "<redacted-mac>")
        sanitized = IPV4_REGEX.replace(sanitized, "<redacted-ip>")
        sanitized = IPV6_REGEX.replace(sanitized, "<redacted-ip>")

        for (i in urlPlaceholders.indices) {
            sanitized = sanitized.replace("\u0000URL_${i}\u0000", urlPlaceholders[i])
        }

        return if (sanitized.length > MAX_MESSAGE_LENGTH) {
            sanitized.take(MAX_MESSAGE_LENGTH - 3) + "..."
        } else {
            sanitized
        }
    }

    /**
     * Formats a sanitized log line with an optional sanitized [throwable] summary
     * so raw exception URLs or paths are never forwarded to logcat.
     */
    internal fun formatLogMessage(
        message: String,
        throwable: Throwable? = null,
        redactHostsInUrls: Boolean = !isDebugBuild
    ): String {
        val safeMessage = sanitizeMessage(message, redactHostsInUrls = redactHostsInUrls)
        if (throwable == null) return safeMessage

        val throwableName = throwable::class.java.simpleName.ifBlank { "Throwable" }
        val throwableSummary = if (redactHostsInUrls) {
            // In release builds, omit throwable.message because Java/OkHttp exceptions often
            // include bare hostnames or relative redirect paths with query tokens.
            throwableName
        } else {
            val throwableMessage = sanitizeMessage(throwable.message, redactHostsInUrls = false)
            if (throwableMessage.isNotEmpty()) "$throwableName: $throwableMessage" else throwableName
        }

        return if (safeMessage.isNotEmpty()) {
            "$safeMessage ($throwableSummary)"
        } else {
            throwableSummary
        }
    }

    @JvmStatic
    fun d(tag: String, message: String) {
        if (!isDebugBuild) return
        val formatted = formatLogMessage(message, redactHostsInUrls = false)
        try {
            Log.d(tag, formatted)
        } catch (_: Throwable) {
            // android.util.Log is stubbed in plain JVM unit tests.
        }
    }

    fun w(tag: String, message: String, throwable: Throwable? = null) {
        val formatted = formatLogMessage(message, throwable)
        try {
            Log.w(tag, formatted)
        } catch (_: Throwable) {
            // android.util.Log is stubbed in plain JVM unit tests.
        }
    }

    fun e(tag: String, message: String, throwable: Throwable? = null) {
        val formatted = formatLogMessage(message, throwable)
        try {
            Log.e(tag, formatted)
        } catch (_: Throwable) {
            // android.util.Log is stubbed in plain JVM unit tests.
        }
    }
}
