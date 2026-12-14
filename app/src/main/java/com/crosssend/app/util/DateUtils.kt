package com.crosssend.app.util

import android.content.res.Resources
import com.crosssend.app.R
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.util.Date
import java.util.Locale

object DateUtils {

    private val FILENAME_FORMATTER: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd_HHmm", Locale.ROOT)

    private val BYLINE_DE_FORMATTER: DateTimeFormatter =
        DateTimeFormatter.ofPattern("dd.MM.yyyy", Locale.GERMANY)

    private val BYLINE_US_FORMATTER: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.US)

    private val TIME_FORMATTER_DE: DateTimeFormatter =
        DateTimeFormatter.ofPattern("HH:mm", Locale.GERMANY)

    private val TIME_FORMATTER_US: DateTimeFormatter =
        DateTimeFormatter.ofPattern("HH:mm", Locale.US)

    private val DAY_MONTH_FORMATTER_DE: DateTimeFormatter =
        DateTimeFormatter.ofPattern("d. MMM", Locale.GERMANY)

    private val DAY_MONTH_FORMATTER_US: DateTimeFormatter =
        DateTimeFormatter.ofPattern("d. MMM", Locale.US)

    private val ISO_ZONED_FORMATTERS: List<DateTimeFormatter> = listOf(
        "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
        "yyyy-MM-dd'T'HH:mm:ssXXX",
        "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
        "yyyy-MM-dd'T'HH:mm:ss'Z'"
    ).map { pattern ->
        DateTimeFormatterBuilder()
            .parseCaseInsensitive()
            .parseLenient()
            .appendPattern(pattern)
            .toFormatter(Locale.US)
            .withZone(ZoneId.of("UTC"))
    }

    private val ZONED_FORMATTERS: List<DateTimeFormatter> = buildList {
        val zonedPatterns = listOf(
            "EEE, dd MMM yyyy HH:mm:ss Z",
            "EEE, dd MMM yyyy HH:mm:ss z",
            "EEE, d MMM yyyy HH:mm:ss Z",
            "EEE, d MMM yyyy HH:mm:ss z",
            "dd MMM yyyy HH:mm:ss Z",
            "dd MMM yyyy HH:mm:ss z",
            "d MMM yyyy HH:mm:ss Z",
            "EEE, dd MMM yyyy HH:mm Z",
            "EEE, d MMM yyyy HH:mm Z"
        )
        for (locale in listOf(Locale.US, Locale.GERMANY)) {
            for (pattern in zonedPatterns) {
                add(
                    DateTimeFormatterBuilder()
                        .parseCaseInsensitive()
                        .parseLenient()
                        .appendPattern(pattern)
                        .toFormatter(locale)
                        .withZone(ZoneId.of("UTC"))
                )
            }
        }
    }

    private val LOCAL_DATE_TIME_FORMATTERS: List<DateTimeFormatter> = listOf(
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss", Locale.US),
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.US),
        DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss", Locale.GERMANY),
        DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm", Locale.GERMANY)
    )

    private val LOCAL_DATE_FORMATTERS: List<DateTimeFormatter> = listOf(
        DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.US),
        DateTimeFormatter.ofPattern("dd.MM.yyyy", Locale.GERMANY)
    )

    private fun tryParseInstant(clean: String, formatter: DateTimeFormatter): Instant? {
        val pos = java.text.ParsePosition(0)
        val parsed = formatter.parseUnresolved(clean, pos) ?: return null
        if (pos.index != clean.length || pos.errorIndex >= 0) return null
        return try {
            Instant.from(formatter.parse(clean))
        } catch (_: Exception) {
            null
        }
    }

    private fun tryParseLocalDateTime(clean: String, formatter: DateTimeFormatter, zone: ZoneId): Instant? {
        val pos = java.text.ParsePosition(0)
        val parsed = formatter.parseUnresolved(clean, pos) ?: return null
        if (pos.index != clean.length || pos.errorIndex >= 0) return null
        return try {
            LocalDateTime.parse(clean, formatter).atZone(zone).toInstant()
        } catch (_: Exception) {
            null
        }
    }

    private fun tryParseLocalDate(clean: String, formatter: DateTimeFormatter, zone: ZoneId): Instant? {
        val pos = java.text.ParsePosition(0)
        val parsed = formatter.parseUnresolved(clean, pos) ?: return null
        if (pos.index != clean.length || pos.errorIndex >= 0) return null
        return try {
            LocalDate.parse(clean, formatter).atStartOfDay(zone).toInstant()
        } catch (_: Exception) {
            null
        }
    }

    fun parseDate(raw: String?): Date? {
        if (raw.isNullOrBlank()) return null
        val clean = raw.trim()

        // Fast-path ISO-8601 strings
        if (clean.length >= 19 && (clean[4] == '-' && (clean[10] == 'T' || clean[10] == ' '))) {
            tryParseInstant(clean, DateTimeFormatter.ISO_INSTANT)?.let { inst ->
                if (isPlausibleArticleInstant(inst)) return Date.from(inst)
            }
            tryParseInstant(clean, DateTimeFormatter.ISO_OFFSET_DATE_TIME)?.let { inst ->
                if (isPlausibleArticleInstant(inst)) return Date.from(inst)
            }
            tryParseInstant(clean, DateTimeFormatter.ISO_DATE_TIME)?.let { inst ->
                if (isPlausibleArticleInstant(inst)) return Date.from(inst)
            }
            for (formatter in ISO_ZONED_FORMATTERS) {
                tryParseInstant(clean, formatter)?.let { inst ->
                    if (isPlausibleArticleInstant(inst)) return Date.from(inst)
                }
            }
        }

        // RFC-1123 / zoned strings
        for (formatter in ZONED_FORMATTERS) {
            tryParseInstant(clean, formatter)?.let { inst ->
                if (isPlausibleArticleInstant(inst)) return Date.from(inst)
            }
        }

        val zone = ZoneId.systemDefault()
        for (formatter in LOCAL_DATE_TIME_FORMATTERS) {
            tryParseLocalDateTime(clean, formatter, zone)?.let { inst ->
                if (isPlausibleArticleInstant(inst)) return Date.from(inst)
            }
        }

        for (formatter in LOCAL_DATE_FORMATTERS) {
            tryParseLocalDate(clean, formatter, zone)?.let { inst ->
                if (isPlausibleArticleInstant(inst)) return Date.from(inst)
            }
        }

        return null
    }

    private fun isPlausibleArticleInstant(instant: Instant): Boolean {
        val zone = ZoneId.systemDefault()
        val currentYear = LocalDate.now(zone).year
        val parsedYear = instant.atZone(zone).year
        return parsedYear in 1990..(currentYear + 2)
    }

    private val filenameTimestampRegex = Regex("^(\\d{8}_\\d{4})_.*")

    fun formatForFilename(date: Date): String {
        return FILENAME_FORMATTER.format(date.toInstant().atZone(ZoneId.systemDefault()))
    }

    fun parseFilenameTimestamp(fileName: String): Date? {
        val match = filenameTimestampRegex.matchEntire(fileName) ?: return null
        return try {
            val ldt = LocalDateTime.parse(match.groupValues[1], FILENAME_FORMATTER)
            Date.from(ldt.atZone(ZoneId.systemDefault()).toInstant())
        } catch (_: Exception) {
            null
        }
    }

    fun formatForByline(date: Date, locale: Locale = Locale.getDefault()): String {
        val zoned = date.toInstant().atZone(ZoneId.systemDefault())
        return if (locale.language == "de") {
            BYLINE_DE_FORMATTER.format(zoned)
        } else {
            BYLINE_US_FORMATTER.format(zoned)
        }
    }

    fun formatRelativeOrDate(
        date: Date,
        locale: Locale = Locale.getDefault(),
        resources: Resources? = null
    ): String {
        val zone = ZoneId.systemDefault()
        val nowInstant = Instant.now()
        val targetInstant = date.toInstant()
        val nowZoned = nowInstant.atZone(zone)
        val targetZoned = targetInstant.atZone(zone)

        val diffMillis = nowInstant.toEpochMilli() - targetInstant.toEpochMilli()
        val isGerman = locale.language == "de"

        if (diffMillis in 0 until 60 * 1000) {
            return resources?.getString(R.string.date_just_now)
                ?: if (isGerman) "Gerade eben" else "Just now"
        } else if (diffMillis in 60 * 1000 until 60 * 60 * 1000) {
            val mins = (diffMillis / (60 * 1000)).toInt()
            return resources?.getString(R.string.date_minutes_ago, mins)
                ?: if (isGerman) "Vor $mins Min." else "${mins}m ago"
        } else if (diffMillis in 60 * 60 * 1000 until 24 * 60 * 60 * 1000 &&
            nowZoned.toLocalDate() == targetZoned.toLocalDate()
        ) {
            val hours = (diffMillis / (60 * 60 * 1000)).toInt()
            return resources?.getString(R.string.date_hours_ago, hours)
                ?: if (isGerman) "Vor $hours Std." else "${hours}h ago"
        }

        val todayDate = nowZoned.toLocalDate()
        val targetDate = targetZoned.toLocalDate()
        val timeStr = (if (isGerman) TIME_FORMATTER_DE else TIME_FORMATTER_US).format(targetZoned)

        return when {
            targetDate == todayDate -> {
                val todayLabel = resources?.getString(R.string.date_today)
                    ?: if (isGerman) "Heute" else "Today"
                "$todayLabel, $timeStr"
            }
            targetDate == todayDate.minusDays(1) -> {
                val yesterdayLabel = resources?.getString(R.string.date_yesterday)
                    ?: if (isGerman) "Gestern" else "Yesterday"
                "$yesterdayLabel, $timeStr"
            }
            targetZoned.year == nowZoned.year -> {
                (if (isGerman) DAY_MONTH_FORMATTER_DE else DAY_MONTH_FORMATTER_US).format(targetZoned)
            }
            else -> {
                (if (isGerman) BYLINE_DE_FORMATTER else BYLINE_US_FORMATTER).format(targetZoned)
            }
        }
    }
}
