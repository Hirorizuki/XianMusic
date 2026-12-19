package com.hirorizuki.xianmusic.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.widget.RemoteViews
import android.os.Bundle
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.hirorizuki.xianmusic.data.FavoritesStoreLock
import com.hirorizuki.xianmusic.data.JsonGuard
import com.hirorizuki.xianmusic.data.player.PlayerQueueManager
import coil.Coil
import coil.request.ImageRequest
import coil.request.SuccessResult
import com.hirorizuki.xianmusic.MainActivity
import com.hirorizuki.xianmusic.R
import com.hirorizuki.xianmusic.data.model.ArtworkUrls
import com.hirorizuki.xianmusic.data.model.Track
import com.hirorizuki.xianmusic.data.remote.MusicRepository
import com.hirorizuki.xianmusic.service.PlaybackService
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private const val COMMAND_ACTION = "com.hirorizuki.xianmusic.widget.COMMAND"
const val WIDGET_SOURCE_URL_KEY = "kuro_source_url"
const val WIDGET_FAVORITES_CHANGED = "com.hirorizuki.xianmusic.widget.FAVORITES_CHANGED"
private const val PREFS = "kuro_widget_state"
private const val KEY_TRACK = "track"
private const val KEY_PLAYING = "playing"
private const val KEY_POSITION = "position"
private const val KEY_DURATION = "duration"
private const val KEY_REPEAT_MODE = "repeat_mode"
private const val KEY_ACCOUNT_FP = "account_fp"

/**
 * The one lock serializing writers of the `kuro_widget_state`
 * SharedPreferences against the logout/account-switch clear
 * ([clearKuroWidgetState]), mirroring FavoritesStoreLock for
 * `kuro_favorites`.
 */
internal object WidgetStateStoreLock {
    val lock: Any = Any()
}

private val VIDEO_ID_PATTERN = Regex("[A-Za-z0-9_-]{1,64}")

internal fun watchUrlForMediaId(mediaId: String): String =
    if (mediaId.matches(VIDEO_ID_PATTERN)) {
        "https://www.youtube.com/watch?v=$mediaId"
    } else {
        ""
    }

internal const val MAX_PERSISTED_TRACK_ARRAY_NODES = 262_144
private const val MAX_PERSISTED_TRACK_JSON_DEPTH = 16

internal fun parsePersistedTrackArray(
    raw: String?,
    maxNodes: Int = MAX_PERSISTED_TRACK_ARRAY_NODES
): org.json.JSONArray? {
    if (raw.isNullOrBlank()) return org.json.JSONArray()
    if (JsonGuard.exceeds(raw, MAX_PERSISTED_TRACK_JSON_DEPTH, maxNodes)) {
        return null
    }
    return try {
        org.json.JSONArray(raw)
    } catch (_: Exception) {
        null
    } catch (_: StackOverflowError) {
        null
    }
}

internal fun sanitizedPersistedTrackUrl(url: String?, mediaId: String): String {
    val candidate = url?.takeIf { it.isNotBlank() } ?: return watchUrlForMediaId(mediaId)
    return if (isGoogleVideoHostUrl(candidate)) watchUrlForMediaId(mediaId) else candidate
}

private fun isGoogleVideoHost(host: String): Boolean {
    val normalized = host.lowercase().trimEnd('.')
    return normalized == "googlevideo.com" || normalized.endsWith(".googlevideo.com")
}

private fun isGoogleVideoHostUrl(url: String): Boolean {
    val trimmed = url.trim { it <= ' ' }
    if (trimmed.isEmpty()) return false
    trimmed.toHttpUrlOrNull()?.let { return isGoogleVideoHost(it.host) }

    val tabStripped = trimmed.filterNot { it == '\t' || it == '\r' || it == '\n' }
    if (tabStripped != trimmed) {
        tabStripped.toHttpUrlOrNull()?.let { return isGoogleVideoHost(it.host) }
    }

    val controlStripped = tabStripped.filterNot { it < ' ' || it == '\u007F' }
    val spaceStripped = controlStripped.filterNot { it == ' ' }
    return listOf(tabStripped, controlStripped, spaceStripped)
        .distinct()
        .any { isGoogleVideoHostUrlFallback(it) }
}

private fun googleVideoAuthorityCandidate(url: String): String? {
    if (url.isEmpty()) return null
    val colon = url.indexOf(':')
    val firstSeparator = url.indexOfFirst { it == '/' || it == '\\' || it == '?' || it == '#' }
    if (colon > 0 && (firstSeparator < 0 || colon < firstSeparator)) {
        val prefix = url.substring(0, colon)
        val rest = url.substring(colon + 1)
        val separators = rest.takeWhile { it == '/' || it == '\\' }.length
        if (separators >= 2 && !prefix.contains('@')) {
            return "https://" + rest.drop(separators)
        }
        val cleanedPrefix = prefix.filterNot { it <= ' ' }
        val schemeLike = cleanedPrefix.isNotEmpty() &&
            cleanedPrefix.first().isLetter() &&
            cleanedPrefix.all { it.isLetterOrDigit() || it == '+' || it == '-' || it == '.' } &&
            !cleanedPrefix.contains('.')
        if (schemeLike) {
            val scheme = cleanedPrefix.lowercase()
            return when {
                scheme in setOf("http", "https", "ws", "wss", "ftp") ->
                    "https://" + rest.drop(separators)
                rest.takeWhile { it != '/' && it != '\\' && it != '?' && it != '#' }
                    .contains('@') -> "https://$url"
                else -> null
            }
        }
    }
    if (url.length >= 2 && url[0] in "/\\" && url[1] in "/\\") {
        return "https://" + url.trimStart('/', '\\')
    }
    if (url[0] in "/\\?#") return null
    return "https://$url"
}

private fun isGoogleVideoHostUrlFallback(url: String): Boolean {
    val candidate = googleVideoAuthorityCandidate(url) ?: return false
    candidate.toHttpUrlOrNull()?.let { return isGoogleVideoHost(it.host) }
    val authority = candidate.substringAfter("://")
        .takeWhile { it != '/' && it != '\\' && it != '?' && it != '#' && it > ' ' && it != '\u007F' }
    if (authority.isEmpty()) return false
    val hostPort = authority.substringAfterLast('@')
    if (hostPort.startsWith("[")) return false
    return isGoogleVideoHost(normalizeHostForDetection(hostPort.substringBefore(':')))
}

private fun normalizeHostForDetection(rawHost: String): String {
    var host = rawHost
    repeat(3) {
        host = percentDecodeHost(host)
    }
    host = host.map(::normalizeDecodedHostChar).joinToString("")
    host = host.takeWhile { it != '/' && it != '\\' && it != '@' && it != '?' && it != '#' && it != ':' }
    host = host.filterNot {
        it <= ' ' || it == '\u007F' || it == '\u00AD' ||
            it in '\u200B'..'\u200D' || it == '\u2060' || it == '\uFEFF'
    }
    return host.lowercase().trim('.')
}

private fun percentDecodeHost(host: String): String {
    if (!host.contains('%') && !host.contains('\\')) return host
    val out = StringBuilder(host.length)
    var i = 0
    while (i < host.length) {
        val unicodeDot = when {
            host.startsWith("%e3%80%82", i, ignoreCase = true) -> '。'
            host.startsWith("%ef%bc%8e", i, ignoreCase = true) -> '．'
            host.startsWith("%ef%bd%a1", i, ignoreCase = true) -> '｡'
            else -> null
        }
        val percentByte = if (host[i] == '%' && i + 2 < host.length) {
            val hi = host[i + 1].digitToIntOrNull(16)
            val lo = host[i + 2].digitToIntOrNull(16)
            if (hi != null && lo != null) hi * 16 + lo else null
        } else {
            null
        }
        val escapedChar = if (i + 5 < host.length &&
            ((host[i] == '\\' && host[i + 1] == 'u') ||
                (host[i] == '%' && (host[i + 1] == 'u' || host[i + 1] == 'U')))
        ) {
            host.substring(i + 2, i + 6).toIntOrNull(16)?.toChar()
        } else {
            null
        }
        when {
            unicodeDot != null -> {
                out.append(unicodeDot)
                i += 9
            }
            escapedChar != null -> {
                out.append(escapedChar)
                i += 6
            }
            percentByte != null -> {
                out.append(percentByte.toChar())
                i += 3
            }
            else -> {
                out.append(host[i])
                i++
            }
        }
    }
    return out.toString()
}

internal fun scrubGoogleVideoUrlsForBackup(raw: String): String {
    val out = StringBuilder(raw.length)
    var copiedUpTo = 0
    var searchFrom = 0
    while (searchFrom < raw.length) {
        var candidate = -1
        var labelEnd = -1
        var i = searchFrom
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == 'g' || ch == 'G' || ch == 'ｇ' || ch == 'Ｇ' ||
                ch == '\u210A' ||
                ch == '\\' || ch == '%' || ch == '&' ||
                ch in '\u24B6'..'\u24E9'
            ) {
                val end = matchEncodedHostLabel(raw, i, "googlevideo")
                if (end != null) {
                    candidate = i
                    labelEnd = end
                    break
                }
            }
            i++
        }
        if (candidate < 0) break
        val span = googleVideoUrlSpanInText(raw, candidate, labelEnd)
        if (span == null || span.first < copiedUpTo) {
            searchFrom = candidate + 1
            continue
        }
        out.append(raw, copiedUpTo, span.first)
        out.append("https://www.youtube.com/watch?v=REDACTED")
        copiedUpTo = span.second
        searchFrom = span.second
    }
    if (copiedUpTo == 0) return raw
    out.append(raw, copiedUpTo, raw.length)
    return out.toString()
}

private fun matchEncodedHostLabel(raw: String, start: Int, label: String): Int? {
    var pos = start
    for (index in label.indices) {
        if (index > 0) pos = skipIgnoredHostChars(raw, pos)
        val unit = decodeHostUnitAt(raw, pos) ?: return null
        if (unit.second.lowercaseChar() != label[index]) return null
        pos += unit.first
    }
    return pos
}

private fun normalizeDecodedHostChar(ch: Char): Char = when {
    ch == '。' || ch == '．' || ch == '｡' -> '.'
    ch in '\uFF01'..'\uFF5E' -> (ch.code - 0xFEE0).toChar()
    ch in '\u24B6'..'\u24CF' -> ('A'.code + (ch.code - 0x24B6)).toChar()
    ch in '\u24D0'..'\u24E9' -> ('a'.code + (ch.code - 0x24D0)).toChar()
    ch == '\u210A' -> 'g'
    else -> ch
}

private fun percentByteAt(raw: String, pos: Int): Int? {
    if (pos + 2 >= raw.length || raw[pos] != '%') return null
    val hi = raw[pos + 1].digitToIntOrNull(16) ?: return null
    val lo = raw[pos + 2].digitToIntOrNull(16) ?: return null
    return hi * 16 + lo
}

private fun hex4At(raw: String, pos: Int): Int? {
    if (pos + 3 >= raw.length) return null
    var value = 0
    for (i in pos until pos + 4) {
        val digit = raw[i].digitToIntOrNull(16) ?: return null
        value = value * 16 + digit
    }
    return value
}

private fun escapeAfterEncodedBackslash(raw: String, pos: Int): Pair<Int, Char>? {
    if (pos >= raw.length) return null
    if (raw[pos] == 'u' || raw[pos] == 'U') {
        hex4At(raw, pos + 1)?.let {
            return 5 to normalizeDecodedHostChar(it.toChar())
        }
    }
    val escaped = when (raw[pos]) {
        't' -> '\t'
        'r' -> '\r'
        'n' -> '\n'
        '/' -> '/'
        '\\' -> '\\'
        '.' -> '.'
        'b' -> '\b'
        'f' -> '\u000C'
        '"' -> '"'
        '\'' -> '\''
        else -> null
    } ?: return null
    return 1 to escaped
}

private fun namedEntityChar(body: String): Char? = when (body) {
    "period" -> '.'
    "sol" -> '/'
    "bsol" -> '\\'
    "colon" -> ':'
    "commat" -> '@'
    "quest" -> '?'
    "num" -> '#'
    "semi" -> ';'
    "Tab" -> '\t'
    "NewLine" -> '\n'
    "quot" -> '"'
    "apos" -> '\''
    "lt" -> '<'
    "gt" -> '>'
    "amp" -> '&'
    "percnt" -> '%'
    "equals" -> '='
    "comma" -> ','
    "lpar" -> '('
    "rpar" -> ')'
    "lsqb" -> '['
    "rsqb" -> ']'
    "lcub" -> '{'
    "rcub" -> '}'
    "verbar" -> '|'
    "Hat" -> '^'
    "grave" -> '`'
    "lowbar" -> '_'
    "hyphen" -> '-'
    "ZeroWidthSpace" -> '\u200B'
    else -> null
}

private fun decodeHostUnitAt(raw: String, pos: Int, depth: Int = 0): Pair<Int, Char>? {
    if (pos >= raw.length) return null
    when (raw[pos]) {
        '%' -> {
            if (depth < 3 && raw.startsWith("%25", pos, ignoreCase = true)) {
                val synthetic = "%" + raw.substring(pos + 3, minOf(raw.length, pos + 32))
                val decoded = decodeHostUnitAt(synthetic, 0, depth + 1)
                if (decoded != null && decoded.first > 1) {
                    return (decoded.first + 2) to decoded.second
                }
            }
            if (pos + 1 < raw.length && (raw[pos + 1] == 'u' || raw[pos + 1] == 'U')) {
                hex4At(raw, pos + 2)?.let {
                    return 6 to normalizeDecodedHostChar(it.toChar())
                }
            }
            val byte = percentByteAt(raw, pos) ?: return 1 to '%'
            if (byte >= 0xC2) {
                val needed = when {
                    byte < 0xE0 -> 2
                    byte < 0xF0 -> 3
                    byte < 0xF5 -> 4
                    else -> 0
                }
                if (needed > 0) {
                    var codePoint = byte and when (needed) {
                        2 -> 0x1F
                        3 -> 0x0F
                        else -> 0x07
                    }
                    var valid = true
                    for (k in 1 until needed) {
                        val continuation = percentByteAt(raw, pos + 3 * k)
                        if (continuation == null || continuation !in 0x80..0xBF) {
                            valid = false
                            break
                        }
                        codePoint = (codePoint shl 6) or (continuation and 0x3F)
                    }
                    val minCodePoint = when (needed) {
                        2 -> 0x80
                        3 -> 0x800
                        else -> 0x10000
                    }
                    if (valid && codePoint >= minCodePoint && codePoint <= 0xFFFF &&
                        codePoint !in 0xD800..0xDFFF
                    ) {
                        return (3 * needed) to
                            normalizeDecodedHostChar(codePoint.toChar())
                    }
                }
            }
            val decodedChar = byte.toChar()
            if (decodedChar == '\\') {
                escapeAfterEncodedBackslash(raw, pos + 3)?.let {
                    return (3 + it.first) to it.second
                }
            }
            if (decodedChar == '&' && depth < 3) {
                val synthetic = "&" + raw.substring(pos + 3, minOf(raw.length, pos + 24))
                val decoded = decodeHostUnitAt(synthetic, 0, depth + 1)
                if (decoded != null && decoded.first > 1) {
                    return (decoded.first + 2) to decoded.second
                }
            }
            return 3 to normalizeDecodedHostChar(decodedChar)
        }
        '\\' -> {
            if (depth < 3 && pos + 1 < raw.length && raw[pos + 1] == '\\') {
                val decoded = decodeHostUnitAt(raw, pos + 1, depth + 1)
                if (decoded != null && decoded.first > 1) {
                    return (decoded.first + 1) to decoded.second
                }
            }
            if (pos + 1 < raw.length && (raw[pos + 1] == 'u' || raw[pos + 1] == 'U')) {
                hex4At(raw, pos + 2)?.let { value ->
                    val decodedChar = value.toChar()
                    if (decodedChar == '\\') {
                        escapeAfterEncodedBackslash(raw, pos + 6)?.let {
                            return (6 + it.first) to it.second
                        }
                    }
                    return 6 to normalizeDecodedHostChar(decodedChar)
                }
            }
            if (pos + 1 < raw.length) {
                val escaped = when (raw[pos + 1]) {
                    't' -> '\t'
                    'r' -> '\r'
                    'n' -> '\n'
                    '/' -> '/'
                    '\\' -> '\\'
                    '.' -> '.'
                    'b' -> '\b'
                    'f' -> '\u000C'
                    '"' -> '"'
                    '\'' -> '\''
                    else -> null
                }
                if (escaped != null) return 2 to escaped
            }
            return 1 to '\\'
        }
        '&' -> {
            var end = pos + 1
            while (end < raw.length && end < pos + 19 && raw[end] != ';') {
                end++
            }
            if (end < raw.length && raw[end] == ';' && end > pos + 1) {
                val body = raw.substring(pos + 1, end)
                val decoded: Char? = when {
                    body.startsWith("#x") || body.startsWith("#X") ->
                        body.substring(2)
                            .takeIf { digits ->
                                digits.isNotEmpty() && digits.length <= 6 &&
                                    digits.all { it.digitToIntOrNull(16) != null }
                            }
                            ?.toIntOrNull(16)
                            ?.takeIf { it <= 0xFFFF }
                            ?.toChar()
                    body.startsWith("#") ->
                        body.substring(1)
                            .takeIf { digits ->
                                digits.isNotEmpty() && digits.length <= 7 &&
                                    digits.all { it.isDigit() }
                            }
                            ?.toIntOrNull()
                            ?.takeIf { it <= 0xFFFF }
                            ?.toChar()
                    else -> namedEntityChar(body)
                }
                if (decoded != null) {
                    return (end - pos + 1) to normalizeDecodedHostChar(decoded)
                }
            }
            return 1 to '&'
        }
        else -> return 1 to normalizeDecodedHostChar(raw[pos])
    }
}

private fun decodeHostUnitEndingAt(raw: String, end: Int): Pair<Int, Char>? {
    if (end <= 0) return null
    var hasIntroducer = false
    var i = maxOf(0, end - 16)
    while (i < end - 1) {
        if (raw[i] == '%' || raw[i] == '\\' || raw[i] == '&') {
            hasIntroducer = true
            break
        }
        i++
    }
    if (!hasIntroducer) return 1 to normalizeDecodedHostChar(raw[end - 1])
    var length = minOf(16, end)
    while (length > 1) {
        val decoded = decodeHostUnitAt(raw, end - length)
        if (decoded != null && decoded.first == length) return decoded
        length--
    }
    return 1 to normalizeDecodedHostChar(raw[end - 1])
}

private fun dotVariantLengthAt(raw: String, pos: Int): Int {
    val unit = decodeHostUnitAt(raw, pos) ?: return 0
    return if (unit.second == '.') unit.first else 0
}

private fun dotVariantLengthEndingAt(raw: String, end: Int): Int {
    val unit = decodeHostUnitEndingAt(raw, end) ?: return 0
    return if (unit.second == '.') unit.first else 0
}

private fun isIgnoredHostUnit(unit: Pair<Int, Char>): Boolean {
    val ch = unit.second
    return ch < ' ' || ch == '\u007F' || ch == '\u00AD' ||
        ch in '\u200B'..'\u200D' || ch == '\u2060' || ch == '\uFEFF' ||
        (ch == ' ' && unit.first > 1)
}

private fun ignoredHostCharLengthAt(raw: String, pos: Int): Int {
    val unit = decodeHostUnitAt(raw, pos) ?: return 0
    return if (isIgnoredHostUnit(unit)) unit.first else 0
}

private fun ignoredHostCharLengthEndingAt(raw: String, end: Int): Int {
    val unit = decodeHostUnitEndingAt(raw, end) ?: return 0
    return if (isIgnoredHostUnit(unit)) unit.first else 0
}

private fun skipIgnoredHostChars(raw: String, pos: Int): Int {
    var result = pos
    while (true) {
        val length = ignoredHostCharLengthAt(raw, result)
        if (length == 0) return result
        result += length
    }
}

private fun skipIgnoredHostCharsBackward(raw: String, end: Int): Int {
    var result = end
    while (true) {
        val length = ignoredHostCharLengthEndingAt(raw, result)
        if (length == 0) return result
        result -= length
    }
}

private fun separatorUnitEndingAt(raw: String, end: Int): Pair<Int, Boolean> {
    val unit = decodeHostUnitEndingAt(raw, end) ?: return 0 to false
    return when (unit.second) {
        '/' -> unit.first to false
        '\\' -> unit.first to true
        else -> 0 to false
    }
}

private fun colonUnitLengthAt(raw: String, pos: Int): Int {
    val unit = decodeHostUnitAt(raw, pos) ?: return 0
    return if (unit.second == ':') unit.first else 0
}

private fun colonUnitLengthEndingAt(raw: String, end: Int): Int {
    val unit = decodeHostUnitEndingAt(raw, end) ?: return 0
    return if (unit.second == ':') unit.first else 0
}

private fun atUnitLengthEndingAt(raw: String, end: Int): Int {
    val unit = decodeHostUnitEndingAt(raw, end) ?: return 0
    return if (unit.second == '@') unit.first else 0
}

private fun googleVideoUrlSpanInText(raw: String, index: Int, labelEnd: Int): Pair<Int, Int>? {
    var before = index
    while (true) {
        val ignored = ignoredHostCharLengthEndingAt(raw, before)
        if (ignored == 0) break
        before -= ignored
    }
    if (before > 0 && dotVariantLengthEndingAt(raw, before) == 0) {
        val previous = decodeHostUnitEndingAt(raw, before)
        if (previous != null && (previous.second.isLetterOrDigit() ||
                previous.second == '-' || previous.second == '_')
        ) {
            return null
        }
    }

    var pos = skipIgnoredHostChars(raw, labelEnd)
    val dotLength = dotVariantLengthAt(raw, pos)
    if (dotLength == 0) return null
    pos = skipIgnoredHostChars(raw, pos + dotLength)
    val comEnd = matchEncodedHostLabel(raw, pos, "com") ?: return null
    pos = skipIgnoredHostChars(raw, comEnd)
    var hostEnd = pos
    if (pos < raw.length) {
        val next = decodeHostUnitAt(raw, pos)
        if (next != null && (next.second.isLetterOrDigit() ||
                next.second == '-' || next.second == '_' || next.second == '@')
        ) {
            return null
        }
        val trailingDotLength = dotVariantLengthAt(raw, pos)
        if (trailingDotLength > 0) {
            val afterDot = skipIgnoredHostChars(raw, pos + trailingDotLength)
            if (afterDot < raw.length) {
                val after = decodeHostUnitAt(raw, afterDot)
                if (after != null && (after.second.isLetterOrDigit() ||
                        after.second == '-' || after.second == '_')
                ) {
                    return null
                }
            }
            hostEnd = afterDot
            pos = afterDot
        }
        val colonLength = colonUnitLengthAt(raw, pos)
        if (colonLength > 0) {
            var portEnd = skipIgnoredHostChars(raw, pos + colonLength)
            var digits = 0
            while (portEnd < raw.length) {
                val digit = decodeHostUnitAt(raw, portEnd)
                if (digit == null || !digit.second.isDigit()) break
                digits++
                portEnd = skipIgnoredHostChars(raw, portEnd + digit.first)
            }
            if (digits > 0) {
                if (portEnd < raw.length) {
                    val after = decodeHostUnitAt(raw, portEnd)
                    if (after != null && (after.second.isLetterOrDigit() ||
                            after.second == '-' || after.second == '_' ||
                            after.second == '@')
                    ) {
                        return null
                    }
                }
                hostEnd = portEnd
                pos = portEnd
            }
        }
    }

    var hostStart = index
    var labels = 0
    while (labels < 16) {
        var dotEnd = hostStart
        while (true) {
            val ignored = ignoredHostCharLengthEndingAt(raw, dotEnd)
            if (ignored == 0) break
            dotEnd -= ignored
        }
        val labelDotLength = dotVariantLengthEndingAt(raw, dotEnd)
        if (labelDotLength == 0) break
        var labelEndBeforeDot = dotEnd - labelDotLength
        while (true) {
            val ignored = ignoredHostCharLengthEndingAt(raw, labelEndBeforeDot)
            if (ignored == 0) break
            labelEndBeforeDot -= ignored
        }
        var labelStart = labelEndBeforeDot
        while (labelStart > 0) {
            val ignored = ignoredHostCharLengthEndingAt(raw, labelStart)
            if (ignored > 0) {
                labelStart -= ignored
                continue
            }
            if (separatorUnitEndingAt(raw, labelStart).first > 0) break
            val unit = decodeHostUnitEndingAt(raw, labelStart) ?: break
            if (unit.second.isLetterOrDigit() || unit.second == '-' ||
                unit.second == '_'
            ) {
                labelStart -= unit.first
            } else {
                break
            }
        }
        if (labelStart == labelEndBeforeDot) {
            hostStart = dotEnd - labelDotLength
            break
        }
        hostStart = labelStart
        labels++
    }

    var tokenEnd = hostEnd
    while (tokenEnd < raw.length) {
        val ch = raw[tokenEnd]
        if (ch.isWhitespace() || ch == '"' || ch == '\'' || ch == '<' || ch == '>' ||
            ch == '(' || ch == ')' || ch == '[' || ch == ']' || ch == '{' || ch == '}' ||
            ch == '|' || ch == '^' || ch == '`' ||
            ch == '＂' || ch == '＇' || ch == '＜' || ch == '＞' ||
            ch == '（' || ch == '）' || ch == '［' || ch == '］' ||
            ch == '｛' || ch == '｝' || ch == '｜' || ch == '＾' || ch == '｀'
        ) {
            break
        }
        if (ch == ',' || ch == '，') {
            val following = raw.getOrNull(tokenEnd + 1)
            if (following == null || following.isWhitespace() || following == '"' ||
                following == '\'' || following == '}' || following == ']' ||
                following == '＂' || following == '＇' ||
                following == '｝' || following == '］'
            ) {
                break
            }
        }
        if (ch == '\\') {
            val following = raw.getOrNull(tokenEnd + 1)
            if (following == null || following.isWhitespace() ||
                following == '"' || following == '＂' ||
                following == '\'' || following == '＇' ||
                following == '}' || following == ']' ||
                following == '｝' || following == '］' ||
                following == ',' || following == '，'
            ) {
                break
            }
            tokenEnd += 2
            continue
        }
        tokenEnd++
    }

    var scan = hostEnd
    while (scan < tokenEnd) {
        val unit = decodeHostUnitAt(raw, scan) ?: break
        if (unit.second == '/' || unit.second == '\\' ||
            unit.second == '?' || unit.second == '#'
        ) {
            break
        }
        if (unit.second == '@') return null
        scan += unit.first
    }

    fun tokenTailContains(chars: String): Boolean {
        var tail = hostEnd
        while (tail < tokenEnd) {
            val unit = decodeHostUnitAt(raw, tail) ?: break
            if (unit.second in chars) return true
            tail += unit.first
        }
        return false
    }
    val hasQuery = tokenTailContains("?#;")

    var prefixEnd = skipIgnoredHostCharsBackward(raw, hostStart)
    val atLength = atUnitLengthEndingAt(raw, prefixEnd)
    if (atLength > 0) {
        var userinfoStart = prefixEnd - atLength
        while (userinfoStart > 0) {
            if (separatorUnitEndingAt(raw, userinfoStart).first > 0) break
            val unit = decodeHostUnitEndingAt(raw, userinfoStart) ?: break
            if (unit.second.isWhitespace() || unit.second == '"' ||
                unit.second == '\'' || unit.second == '<' || unit.second == '>' ||
                unit.second == '/' || unit.second == '\\' ||
                unit.second == '?' || unit.second == '#' ||
                unit.second == '[' || unit.second == ']' ||
                unit.second == '{' || unit.second == '}' ||
                unit.second == ',' || unit.second == ';' ||
                unit.second == '(' || unit.second == ')'
            ) {
                break
            }
            userinfoStart -= unit.first
        }
        prefixEnd = userinfoStart
    }

    var separatorStart = prefixEnd
    var separatorCount = 0
    var firstSeparatorIsBackslash = false
    while (true) {
        val stripped = skipIgnoredHostCharsBackward(raw, separatorStart)
        val (unitLength, isBackslash) = separatorUnitEndingAt(raw, stripped)
        if (unitLength == 0) break
        if (separatorCount == 0) firstSeparatorIsBackslash = isBackslash
        separatorCount++
        separatorStart = stripped - unitLength
    }
    val contextEnd = skipIgnoredHostCharsBackward(raw, separatorStart)

    fun schemeStart(end: Int): Int {
        var start = end
        while (start > 0) {
            val unit = decodeHostUnitEndingAt(raw, start) ?: break
            if (unit.second.isLetterOrDigit() || unit.second == '+' ||
                unit.second == '-' || unit.second == '.'
            ) {
                start -= unit.first
            } else {
                break
            }
        }
        return start
    }

    if (separatorCount >= 2 || (separatorCount == 1 &&
            colonUnitLengthEndingAt(raw, contextEnd) > 0)
    ) {
        val colonLength = colonUnitLengthEndingAt(raw, contextEnd)
        if (colonLength == 0) return separatorStart to tokenEnd
        return schemeStart(contextEnd - colonLength) to tokenEnd
    }
    if (separatorCount == 1) {
        return if (firstSeparatorIsBackslash && hasQuery) {
            separatorStart to tokenEnd
        } else {
            null
        }
    }

    val colonLength = colonUnitLengthEndingAt(raw, prefixEnd)
    if (colonLength > 0) {
        if (!tokenTailContains("/\\?#;")) return null
        return schemeStart(prefixEnd - colonLength) to tokenEnd
    }
    if (!hasQuery) return null
    if (prefixEnd == 0) return prefixEnd to tokenEnd
    val previous = decodeHostUnitEndingAt(raw, prefixEnd)?.second
    val atValueBoundary = previous != null && (previous.isWhitespace() ||
        previous == '"' || previous == '\'' || previous == '(' ||
        previous == '[' || previous == '{' || previous == ',' ||
        previous == ';' || previous == '=' || previous == '<' ||
        previous == '>' || previous == '&' || previous == '?' ||
        previous == '#' || previous == '|' || previous == '!' ||
        previous == '.')
    return if (atValueBoundary) prefixEnd to tokenEnd else null
}

internal fun sanitizedFavoriteEntries(
    array: org.json.JSONArray,
    excludeIndex: Int = -1
): org.json.JSONArray {
    val next = org.json.JSONArray()
    for (index in 0 until array.length()) {
        if (index == excludeIndex) continue
        val entry = array.optJSONObject(index) ?: continue
        val id = entry.optString("id")
        entry.put("url", sanitizedPersistedTrackUrl(entry.optString("url"), id))
        next.put(entry)
    }
    return next
}

private object WidgetRenderer {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val stateLock = Any()
    private val renderLock = Any()
    private var renderEpoch = 0L
    private var artworkLoadedFor: String? = null
    private var artworkLoadInProgressFor: String? = null
    @Volatile private var artworkJob: Job? = null
    private var cachedArtworkBitmap: Bitmap? = null
    private var cachedSourceBitmap: Bitmap? = null
    private var cachedLargeArtKey: String? = null
    private var cachedLargeArtBitmap: Bitmap? = null
    private val largeUsesCompactLayout = mutableMapOf<Int, Boolean>()

    private const val EXTERNAL_UPDATE_MIN_INTERVAL_MS = 1_000L
    private const val FULL_UPDATE_MIN_INTERVAL_MS = 250L
    private const val WIDGET_IDS_TTL_MS = 60_000L
    private const val MAX_WIDGET_IDS_PER_PROVIDER = 128
    private const val ARTWORK_RETRY_BASE_MS = 5_000L
    private const val ARTWORK_RETRY_MAX_MS = 300_000L

    private var lastExternalUpdateMs = 0L
    private var pendingExternalUpdateJob: Job? = null
    private var lastFullUpdateMs = 0L
    private var pendingFullUpdateJob: Job? = null
    private var lastRenderedSignature: String? = null
    private var cachedCompactIds: IntArray? = null
    private var cachedSquareIds: IntArray? = null
    private var cachedWidgetIdsAtMs = 0L
    private var cachedProgressBitmap: Bitmap? = null

    private val progressTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        strokeCap = Paint.Cap.ROUND
        color = Color.argb(64, 255, 255, 255)
    }
    private val progressFilledPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
        strokeCap = Paint.Cap.ROUND
        color = Color.WHITE
    }
    private val progressKnobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }

    private var artworkFailureTrackId: String? = null
    private var artworkFailureCount = 0
    private var artworkNextRetryMs = 0L

    fun update(context: Context, onComplete: (() -> Unit)? = null) {
        val appContext = context.applicationContext
        val doneOnce = AtomicBoolean(false)
        val fireDone: () -> Unit = {
            if (doneOnce.compareAndSet(false, true)) onComplete?.invoke()
        }
        val now = android.os.SystemClock.elapsedRealtime()
        val waitMs = synchronized(stateLock) {
            val elapsed = now - lastExternalUpdateMs
            when {
                elapsed >= EXTERNAL_UPDATE_MIN_INTERVAL_MS -> {
                    lastExternalUpdateMs = now
                    0L
                }
                pendingExternalUpdateJob?.isActive == true -> -1L
                else -> EXTERNAL_UPDATE_MIN_INTERVAL_MS - elapsed
            }
        }
        when {
            waitMs == 0L -> updateNow(appContext, force = false, onComplete = fireDone)
            waitMs > 0L -> {
                var handedOff = false
                synchronized(stateLock) {
                    if (pendingExternalUpdateJob?.isActive != true) {
                        handedOff = true
                        pendingExternalUpdateJob = scope.launch(Dispatchers.IO) {
                            var forwarded = false
                            try {
                                delay(waitMs)
                                synchronized(stateLock) {
                                    lastExternalUpdateMs = android.os.SystemClock.elapsedRealtime()
                                    if (pendingExternalUpdateJob === coroutineContext[Job]) {
                                        pendingExternalUpdateJob = null
                                    }
                                }
                                forwarded = true
                                updateNow(appContext, force = false, onComplete = fireDone)
                            } finally {
                                synchronized(stateLock) {
                                    if (pendingExternalUpdateJob === coroutineContext[Job]) {
                                        pendingExternalUpdateJob = null
                                    }
                                }
                                if (!forwarded) fireDone()
                            }
                        }
                    }
                }
                if (!handedOff) fireDone()
            }
            else -> fireDone()
        }
    }

    fun updateNow(
        context: Context,
        force: Boolean = false,
        onComplete: (() -> Unit)? = null
    ) {
        val appContext = context.applicationContext
        val doneOnce = AtomicBoolean(false)
        val fireDone: () -> Unit = {
            if (doneOnce.compareAndSet(false, true)) onComplete?.invoke()
        }
        if (force) {
            synchronized(stateLock) {
                pendingFullUpdateJob?.cancel()
                pendingFullUpdateJob = null
                lastFullUpdateMs = android.os.SystemClock.elapsedRealtime()
            }
            scope.launch(Dispatchers.IO) {
                try {
                    renderNow(appContext, force = true)
                } finally {
                    fireDone()
                }
            }
            return
        }
        val now = android.os.SystemClock.elapsedRealtime()
        val waitMs = synchronized(stateLock) {
            val elapsed = now - lastFullUpdateMs
            when {
                lastFullUpdateMs == 0L || elapsed >= FULL_UPDATE_MIN_INTERVAL_MS -> {
                    lastFullUpdateMs = now
                    0L
                }
                pendingFullUpdateJob?.isActive == true -> -1L
                else -> FULL_UPDATE_MIN_INTERVAL_MS - elapsed
            }
        }
        when {
            waitMs == 0L -> {
                scope.launch(Dispatchers.IO) {
                    try {
                        renderNow(appContext, force = false)
                    } finally {
                        fireDone()
                    }
                }
            }
            waitMs > 0L -> {
                var scheduled = false
                synchronized(stateLock) {
                    if (pendingFullUpdateJob?.isActive != true) {
                        scheduled = true
                        pendingFullUpdateJob = scope.launch(Dispatchers.IO) {
                            try {
                                delay(waitMs)
                                synchronized(stateLock) {
                                    lastFullUpdateMs = android.os.SystemClock.elapsedRealtime()
                                    if (pendingFullUpdateJob === coroutineContext[Job]) {
                                        pendingFullUpdateJob = null
                                    }
                                }
                                renderNow(appContext, force = false)
                            } finally {
                                synchronized(stateLock) {
                                    if (pendingFullUpdateJob === coroutineContext[Job]) {
                                        pendingFullUpdateJob = null
                                    }
                                }
                                fireDone()
                            }
                        }
                    }
                }
                if (!scheduled) fireDone()
            }
            else -> fireDone()
        }
    }

    private fun renderNow(context: Context, force: Boolean) {
        synchronized(renderLock) {
            try {
                updateInternal(context, force)
            } catch (_: Exception) {}
        }
    }

    private fun widgetIds(context: Context): Pair<IntArray, IntArray> {
        val now = android.os.SystemClock.elapsedRealtime()
        synchronized(stateLock) {
            val compact = cachedCompactIds
            val square = cachedSquareIds
            if (compact != null && square != null && now - cachedWidgetIdsAtMs < WIDGET_IDS_TTL_MS) {
                return compact.copyOf() to square.copyOf()
            }
        }
        val manager = AppWidgetManager.getInstance(context)
        val compact = manager.getAppWidgetIds(ComponentName(context, KuroCompactWidgetProvider::class.java))
            .take(MAX_WIDGET_IDS_PER_PROVIDER).toIntArray()
        val square = manager.getAppWidgetIds(ComponentName(context, KuroSquareWidgetProvider::class.java))
            .take(MAX_WIDGET_IDS_PER_PROVIDER).toIntArray()
        synchronized(stateLock) {
            cachedCompactIds = compact
            cachedSquareIds = square
            cachedWidgetIdsAtMs = now
            largeUsesCompactLayout.keys.retainAll(square.toSet())
        }
        return compact.copyOf() to square.copyOf()
    }

    fun hasWidgets(context: Context): Boolean {
        val (compactIds, squareIds) = widgetIds(context)
        return compactIds.isNotEmpty() || squareIds.isNotEmpty()
    }

    fun onWidgetsUpdated(@Suppress("UNUSED_PARAMETER") compact: Boolean, @Suppress("UNUSED_PARAMETER") ids: IntArray) {
        invalidateWidgetIdsCache()
    }

    fun onWidgetsDeleted(@Suppress("UNUSED_PARAMETER") compact: Boolean, @Suppress("UNUSED_PARAMETER") ids: IntArray) {
        invalidateWidgetIdsCache()
    }

    private fun invalidateWidgetIdsCache() {
        synchronized(stateLock) {
            cachedCompactIds = null
            cachedSquareIds = null
            cachedWidgetIdsAtMs = 0L
        }
    }

    private fun isArtworkInBackoffLocked(
        trackId: String,
        nowMs: Long = android.os.SystemClock.elapsedRealtime()
    ): Boolean = artworkFailureTrackId == trackId && nowMs < artworkNextRetryMs

    private fun recordArtworkFailure(trackId: String, expectedEpoch: Long) {
        synchronized(stateLock) {
            if (renderEpoch != expectedEpoch) return
            artworkFailureCount = if (artworkFailureTrackId == trackId) {
                artworkFailureCount + 1
            } else {
                artworkFailureTrackId = trackId
                1
            }
            val shift = (artworkFailureCount - 1).coerceAtMost(6)
            val backoffMs = (ARTWORK_RETRY_BASE_MS shl shift).coerceAtMost(ARTWORK_RETRY_MAX_MS)
            artworkNextRetryMs = android.os.SystemClock.elapsedRealtime() + backoffMs
        }
    }

    private fun clearArtworkFailureLocked() {
        artworkFailureTrackId = null
        artworkFailureCount = 0
        artworkNextRetryMs = 0L
    }

    private fun clearArtworkInProgress(trackId: String, expectedEpoch: Long) {
        synchronized(stateLock) {
            if (renderEpoch == expectedEpoch && artworkLoadInProgressFor == trackId) {
                artworkLoadInProgressFor = null
            }
        }
    }

    fun clearCachedState() {
        invalidateFavoriteIdsCache()
        synchronized(stateLock) {
            renderEpoch++
            artworkJob?.cancel()
            artworkJob = null
            pendingExternalUpdateJob?.cancel()
            pendingExternalUpdateJob = null
            pendingFullUpdateJob?.cancel()
            pendingFullUpdateJob = null
            clearArtworkFailureLocked()
            lastFullUpdateMs = 0L
            lastRenderedSignature = null
            artworkLoadedFor = null
            artworkLoadInProgressFor = null
            cachedArtworkBitmap = null
            cachedSourceBitmap = null
            cachedLargeArtKey = null
            cachedLargeArtBitmap = null
        }
    }

    fun trimMemoryCache() {
        synchronized(stateLock) {
            cachedSourceBitmap = null
            cachedLargeArtKey = null
            cachedLargeArtBitmap = null
        }
        synchronized(renderLock) {
            cachedProgressBitmap = null
        }
    }

    private fun updateInternal(context: Context, force: Boolean) {
        val startEpoch = synchronized(stateLock) { renderEpoch }
        val manager = AppWidgetManager.getInstance(context)
        val (compactIds, squareIds) = widgetIds(context)
        if (compactIds.isEmpty() && squareIds.isEmpty()) {
            synchronized(stateLock) {
                if (renderEpoch == startEpoch) {
                    lastRenderedSignature = null
                }
            }
            return
        }

        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val storedFp = prefs.getString(KEY_ACCOUNT_FP, null)?.takeIf { it.isNotBlank() }
        val trackRaw = prefs.getString(KEY_TRACK, null)
        val fpState = currentAccountFingerprintState()
        val track = if (!fpState.isKnown || (storedFp != null && storedFp != fpState.fingerprint)) {
            null
        } else {
            trackRaw?.let(::decodeTrack)
        }

        val optionsById = HashMap<Int, Bundle?>(compactIds.size + squareIds.size)
        for (id in compactIds) {
            optionsById[id] = readWidgetOptions(manager, id)
        }
        for (id in squareIds) {
            if (!optionsById.containsKey(id)) {
                optionsById[id] = readWidgetOptions(manager, id)
            }
        }

        val playing = prefs.getBoolean(KEY_PLAYING, false)
        val position = prefs.getLong(KEY_POSITION, 0)
        val duration = prefs.getLong(KEY_DURATION, 0)
        val repeatMode = prefs.getInt(KEY_REPEAT_MODE, Player.REPEAT_MODE_OFF)

        val (loadedForSnapshot, artworkInBackoff, prevSignature, epochChanged) = synchronized(stateLock) {
            if (renderEpoch != startEpoch) {
                Quad(null, false, null, true)
            } else {
                if (track == null || artworkLoadedFor != track.id) {
                    cachedArtworkBitmap = null
                    cachedSourceBitmap = null
                    cachedLargeArtKey = null
                    cachedLargeArtBitmap = null
                }
                val inBackoff = track != null && isArtworkInBackoffLocked(track.id)
                Quad(artworkLoadedFor, inBackoff, lastRenderedSignature, false)
            }
        }
        if (epochChanged) return

        val signature = buildString {
            append(storedFp.orEmpty()).append('|')
            append(if (track != null) trackRaw.orEmpty() else "").append('|')
            append(playing).append('|').append(repeatMode).append('|').append(duration).append('|')
            append(if (playing) 0L else position / 1000L).append('|')
            append(loadedForSnapshot.orEmpty()).append('|').append(artworkInBackoff).append('|')
            append((volumeFraction(context) * 100).toInt()).append('|')
            appendPlacedWidgetsSignature(this, compactIds, optionsById)
            append('|')
            appendPlacedWidgetsSignature(this, squareIds, optionsById)
        }
        if (!force && signature == prevSignature) return
        if (synchronized(stateLock) { renderEpoch != startEpoch }) return

        val fraction = if (duration > 0) (position.toFloat() / duration.toFloat()).coerceIn(0f, 1f) else 0f
        val progressBitmap = renderHairlineProgress(fraction)
        compactIds.forEach { id ->
            render(context, manager, id, false, optionsById[id], track, playing, position, duration, repeatMode, progressBitmap)
        }
        squareIds.forEach { id ->
            render(context, manager, id, true, optionsById[id], track, playing, position, duration, repeatMode, progressBitmap)
        }

        val shouldLoadArtwork = synchronized(stateLock) {
            if (renderEpoch != startEpoch) return
            lastRenderedSignature = signature
            if (track != null &&
                !isArtworkInBackoffLocked(track.id) &&
                artworkLoadedFor != track.id &&
                artworkLoadInProgressFor != track.id
            ) {
                artworkLoadInProgressFor = track.id
                true
            } else {
                false
            }
        }
        if (shouldLoadArtwork && track != null) {
            loadArtwork(context, manager, track, fpState.fingerprint, startEpoch)
        }
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    private fun readWidgetOptions(manager: AppWidgetManager, id: Int): Bundle? =
        try {
            manager.getAppWidgetOptions(id)
        } catch (_: Exception) {
            null
        }

    private fun appendPlacedWidgetsSignature(
        signature: StringBuilder,
        ids: IntArray,
        optionsById: Map<Int, Bundle?>
    ) {
        for (id in ids) {
            signature.append(id).append(':')
            val options = optionsById[id]
            if (options == null) {
                signature.append('?')
            } else {
                signature
                    .append(options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0))
                    .append(',')
                    .append(options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 0))
                    .append(',')
                    .append(options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0))
                    .append(',')
                    .append(options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0))
            }
            signature.append(';')
        }
    }

    private fun widgetSizeDp(options: Bundle?, large: Boolean): Pair<Float, Float> {
        val defaultW = 340
        val defaultH = if (large) 255 else 160
        val minW = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0)?.takeIf { it > 0 } ?: defaultW
        val maxW = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 0)?.takeIf { it > 0 } ?: minW
        val minH = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0)?.takeIf { it > 0 } ?: defaultH
        val maxH = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0)?.takeIf { it > 0 } ?: minH
        return ((minW + maxW) / 2f) to ((minH + maxH) / 2f)
    }

    private fun usesLargeLayout(id: Int, options: Bundle?): Boolean {
        val (widthDp, heightDp) = widgetSizeDp(options, large = true)
        val large = widthDp >= 260f && heightDp >= 190f
        synchronized(stateLock) { largeUsesCompactLayout[id] = !large }
        return large
    }

    private fun volumeFraction(context: Context): Float {
        return try {
            val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            if (max <= 0) 0f else audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max
        } catch (_: Exception) {
            0f
        }
    }

    private fun artworkBitmapFor(trackId: String?, large: Boolean, options: Bundle?): Bitmap? {
        val source = synchronized(stateLock) {
            if (trackId == null || artworkLoadedFor != trackId) return null
            if (!large) return cachedArtworkBitmap?.takeIf { !it.isRecycled }
            cachedSourceBitmap?.takeIf { !it.isRecycled }
                ?: return cachedArtworkBitmap?.takeIf { !it.isRecycled }
        }
        val (widthDp, heightDp) = widgetSizeDp(options, large = true)
        val boxW = (widthDp - 32f) * 0.42f
        val boxH = (heightDp - 32f).coerceAtLeast(80f)
        val aspect = (boxW / boxH).coerceIn(0.45f, 1.6f)
        val bucket = (aspect * 10).toInt()
        val key = "${trackId}_$bucket"
        synchronized(stateLock) {
            val existing = cachedLargeArtBitmap
            if (cachedLargeArtKey == key && existing != null && !existing.isRecycled) return existing
        }
        val widthPx = 320
        val heightPx = (widthPx / aspect).toInt().coerceIn(200, 560)
        val bitmap = roundedBitmap(source, widthPx, heightPx, 36f) ?: return null
        synchronized(stateLock) {
            if (artworkLoadedFor == trackId) {
                cachedLargeArtKey = key
                cachedLargeArtBitmap = bitmap
            }
        }
        return bitmap
    }

    private fun render(
        context: Context,
        manager: AppWidgetManager,
        id: Int,
        square: Boolean,
        options: Bundle?,
        track: Track?,
        playing: Boolean,
        position: Long,
        duration: Long,
        repeatMode: Int,
        progressBitmap: Bitmap?
    ) {
        val large = square && usesLargeLayout(id, options)
        val views = RemoteViews(context.packageName, if (large) R.layout.widget_kuro_square else R.layout.widget_kuro_compact)
        val open = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(MainActivity.EXTRA_EXPAND_PLAYER, true)
        }
        views.setOnClickPendingIntent(
            R.id.widget_root,
            PendingIntent.getActivity(context, 1, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        )
        val title = track?.title?.takeIf(String::isNotBlank) ?: context.getString(R.string.widget_placeholder_title)
        val artist = track?.artist?.takeIf(String::isNotBlank) ?: context.getString(R.string.widget_placeholder_artist)
        views.setTextViewText(R.id.widget_title, title)
        views.setTextViewText(R.id.widget_artist, artist)
        val artwork = artworkBitmapFor(track?.id, large, options)
        if (artwork != null) {
            views.setImageViewBitmap(R.id.widget_artwork, artwork)
        } else {
            views.setImageViewResource(R.id.widget_artwork, R.drawable.widget_artwork_placeholder)
        }
        val fraction = if (duration > 0) (position.toFloat() / duration.toFloat()).coerceIn(0f, 1f) else 0f
        views.setImageViewBitmap(R.id.widget_progress_wave, progressBitmap ?: renderHairlineProgress(fraction))
        views.setTextViewText(R.id.widget_time_elapsed, formatWidgetTime(position))
        if (large) {
            views.setTextViewText(R.id.widget_time_total, formatWidgetTime(duration))
            views.setImageViewBitmap(R.id.widget_volume_level, renderHairlineBitmap(volumeFraction(context)))
            views.setContentDescription(R.id.widget_volume_down, context.getString(R.string.widget_volume_down_desc))
            views.setContentDescription(R.id.widget_volume_up, context.getString(R.string.widget_volume_up_desc))
            setAction(context, views, R.id.widget_volume_down, KuroWidgetActionReceiver.ACTION_VOLUME_DOWN, id * 10 + 6)
            setAction(context, views, R.id.widget_volume_up, KuroWidgetActionReceiver.ACTION_VOLUME_UP, id * 10 + 7)
        } else {
            val remaining = (duration - position).coerceAtLeast(0L)
            views.setTextViewText(R.id.widget_time_remaining, "-" + formatWidgetTime(remaining))
            views.setImageViewResource(
                R.id.widget_favorite,
                if (track?.isFavorite == true) R.drawable.ic_widget_star_filled else R.drawable.ic_widget_star_outline
            )
            views.setContentDescription(R.id.widget_favorite, context.getString(R.string.widget_favorite_desc))
            setAction(context, views, R.id.widget_favorite, KuroWidgetActionReceiver.ACTION_FAVORITE, id * 10 + 4)
        }
        views.setImageViewResource(R.id.widget_play, if (playing) R.drawable.ic_kuro_pause else R.drawable.ic_kuro_play)
        views.setContentDescription(R.id.widget_play, context.getString(R.string.widget_play_desc))
        views.setContentDescription(R.id.widget_previous, context.getString(R.string.widget_previous_desc))
        views.setContentDescription(R.id.widget_next, context.getString(R.string.widget_next_desc))
        val repeatRes = when (repeatMode) {
            Player.REPEAT_MODE_ONE -> R.drawable.ic_notif_repeat_one
            Player.REPEAT_MODE_ALL -> R.drawable.ic_notif_repeat_all
            else -> R.drawable.ic_notif_repeat_off
        }
        views.setImageViewResource(R.id.widget_repeat, repeatRes)
        views.setContentDescription(R.id.widget_repeat, context.getString(R.string.widget_repeat_desc))
        setAction(context, views, R.id.widget_play, KuroWidgetActionReceiver.ACTION_PLAY_PAUSE, id * 10 + 1)
        setAction(context, views, R.id.widget_next, KuroWidgetActionReceiver.ACTION_NEXT, id * 10 + 2)
        setAction(context, views, R.id.widget_previous, KuroWidgetActionReceiver.ACTION_PREVIOUS, id * 10 + 3)
        setAction(context, views, R.id.widget_repeat, KuroWidgetActionReceiver.ACTION_REPEAT, id * 10 + 5)
        manager.updateAppWidget(id, views)
    }

    fun updateProgressOnly(context: Context, positionMs: Long, durationMs: Long, @Suppress("UNUSED_PARAMETER") playing: Boolean) {
        synchronized(renderLock) {
            try {
                val (compactIds, squareIds) = widgetIds(context)
                if (compactIds.isEmpty() && squareIds.isEmpty()) return
                val manager = AppWidgetManager.getInstance(context)
                val position = positionMs.coerceAtLeast(0L)
                val duration = durationMs.coerceAtLeast(0L)
                val fraction = if (duration > 0) (position.toFloat() / duration.toFloat()).coerceIn(0f, 1f) else 0f
                val progressBitmap = renderHairlineProgress(fraction)
                val remaining = (duration - position).coerceAtLeast(0L)
                compactIds.forEach { id ->
                    val views = RemoteViews(context.packageName, R.layout.widget_kuro_compact)
                    views.setImageViewBitmap(R.id.widget_progress_wave, progressBitmap)
                    views.setTextViewText(R.id.widget_time_elapsed, formatWidgetTime(position))
                    views.setTextViewText(R.id.widget_time_remaining, "-" + formatWidgetTime(remaining))
                    manager.partiallyUpdateAppWidget(id, views)
                }
                squareIds.forEach { id ->
                    val known = synchronized(stateLock) { largeUsesCompactLayout[id] }
                    val compactFallback = known ?: !usesLargeLayout(id, readWidgetOptions(manager, id))
                    if (compactFallback) {
                        val views = RemoteViews(context.packageName, R.layout.widget_kuro_compact)
                        views.setImageViewBitmap(R.id.widget_progress_wave, progressBitmap)
                        views.setTextViewText(R.id.widget_time_elapsed, formatWidgetTime(position))
                        views.setTextViewText(R.id.widget_time_remaining, "-" + formatWidgetTime(remaining))
                        manager.partiallyUpdateAppWidget(id, views)
                    } else {
                        val views = RemoteViews(context.packageName, R.layout.widget_kuro_square)
                        views.setImageViewBitmap(R.id.widget_progress_wave, progressBitmap)
                        views.setTextViewText(R.id.widget_time_elapsed, formatWidgetTime(position))
                        views.setTextViewText(R.id.widget_time_total, formatWidgetTime(duration))
                        manager.partiallyUpdateAppWidget(id, views)
                    }
                }
            } catch (_: Exception) {}
        }
    }

    private fun renderHairlineBitmap(fraction: Float): Bitmap {
        val width = 480
        val height = 28
        val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val midY = height / 2f
        val knobRadius = 8f
        val startX = knobRadius
        val endX = width - knobRadius
        val knobX = startX + (endX - startX) * fraction.coerceIn(0f, 1f)
        canvas.drawLine(startX, midY, endX, midY, progressTrackPaint)
        if (knobX > startX) {
            canvas.drawLine(startX, midY, knobX, midY, progressFilledPaint)
        }
        canvas.drawCircle(knobX, midY, knobRadius, progressKnobPaint)
        return output
    }

    private fun formatWidgetTime(ms: Long): String {
        val totalSeconds = (ms.coerceAtLeast(0) / 1000L)
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) {
            String.format(java.util.Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(java.util.Locale.US, "%d:%02d", minutes, seconds)
        }
    }

    private fun renderHairlineProgress(fraction: Float): Bitmap {
        val width = 640
        val height = 28
        val output = cachedProgressBitmap?.takeIf { !it.isRecycled && it.width == width && it.height == height }
            ?: Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { cachedProgressBitmap = it }
        output.eraseColor(Color.TRANSPARENT)
        val canvas = Canvas(output)
        val midY = height / 2f
        val knobRadius = 8f
        val startX = knobRadius
        val endX = width - knobRadius
        val knobX = startX + (endX - startX) * fraction.coerceIn(0f, 1f)
        canvas.drawLine(startX, midY, endX, midY, progressTrackPaint)
        if (knobX > startX) {
            canvas.drawLine(startX, midY, knobX, midY, progressFilledPaint)
        }
        canvas.drawCircle(knobX, midY, knobRadius, progressKnobPaint)
        return output
    }

    private fun setAction(context: Context, views: RemoteViews, viewId: Int, action: String, requestCode: Int) {
        val intent = Intent(context, KuroWidgetActionReceiver::class.java).apply {
            this.action = COMMAND_ACTION
            putExtra("widget_command", action)
        }
        views.setOnClickPendingIntent(
            viewId,
            PendingIntent.getBroadcast(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        )
    }

    private fun isTrackStillCurrent(
        context: Context,
        trackId: String,
        expectedFingerprint: String?
    ): Boolean {
        val fpState = currentAccountFingerprintState()
        if (!fpState.isKnown || fpState.fingerprint != expectedFingerprint) return false
        return loadPersistedTrack(context)?.id == trackId
    }

    private fun loadArtwork(
        context: Context,
        manager: AppWidgetManager,
        track: Track,
        expectedFingerprint: String?,
        expectedEpoch: Long
    ) {
        synchronized(stateLock) {
            if (renderEpoch != expectedEpoch) return
            artworkJob?.cancel()
            artworkJob = scope.launch(Dispatchers.IO) {
                try {
                    val localThumb = com.hirorizuki.xianmusic.data.offline.OfflineMusicManager
                        .getInstance(context)
                        .getLocalThumbnailUri(track.id)
                    val artworkUrl = ArtworkUrls.sanitizedArtworkUrl(localThumb, context.filesDir)
                        ?: ArtworkUrls.sanitizedArtworkUrl(track.thumbnailUrlForDisplay(256), context.filesDir)
                    if (artworkUrl == null) {
                        recordArtworkFailure(track.id, expectedEpoch)
                        return@launch
                    }
                    val request = ImageRequest.Builder(context)
                        .data(artworkUrl)
                        .size(256, 256)
                        .allowHardware(false)
                        .build()
                    val result = Coil.imageLoader(context).execute(request) as? SuccessResult
                    val bitmap = (result?.drawable as? BitmapDrawable)?.bitmap
                    if (bitmap == null || bitmap.isRecycled || bitmap.width > 1024 || bitmap.height > 1024) {
                        recordArtworkFailure(track.id, expectedEpoch)
                        return@launch
                    }
                    coroutineContext.ensureActive()
                    if (!isTrackStillCurrent(context, track.id, expectedFingerprint)) {
                        return@launch
                    }
                    val rounded = roundedBitmap(bitmap, 192, 192, 38f)
                    if (rounded == null || bitmap.isRecycled) {
                        recordArtworkFailure(track.id, expectedEpoch)
                        return@launch
                    }
                    coroutineContext.ensureActive()
                    val committed = synchronized(stateLock) {
                        if (renderEpoch != expectedEpoch) {
                            false
                        } else {
                            clearArtworkFailureLocked()
                            cachedArtworkBitmap = rounded
                            cachedSourceBitmap = bitmap
                            cachedLargeArtKey = null
                            cachedLargeArtBitmap = null
                            artworkLoadedFor = track.id
                            true
                        }
                    }
                    if (!committed) return@launch
                    val (compactIds, squareIds) = widgetIds(context)
                    if (isTrackStillCurrent(context, track.id, expectedFingerprint)) {
                        compactIds.forEach { id ->
                            if (synchronized(stateLock) { renderEpoch != expectedEpoch }) return@launch
                            val views = RemoteViews(context.packageName, R.layout.widget_kuro_compact)
                            views.setImageViewBitmap(R.id.widget_artwork, rounded)
                            manager.partiallyUpdateAppWidget(id, views)
                        }
                    }
                    if (isTrackStillCurrent(context, track.id, expectedFingerprint)) {
                        squareIds.forEach { id ->
                            if (synchronized(stateLock) { renderEpoch != expectedEpoch }) return@launch
                            val options = readWidgetOptions(manager, id)
                            val large = usesLargeLayout(id, options)
                            val views = RemoteViews(
                                context.packageName,
                                if (large) R.layout.widget_kuro_square else R.layout.widget_kuro_compact
                            )
                            views.setImageViewBitmap(
                                R.id.widget_artwork,
                                artworkBitmapFor(track.id, large, options) ?: rounded
                            )
                            manager.partiallyUpdateAppWidget(id, views)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    recordArtworkFailure(track.id, expectedEpoch)
                } finally {
                    clearArtworkInProgress(track.id, expectedEpoch)
                }
            }
        }
    }

    private fun roundedBitmap(source: Bitmap, width: Int, height: Int, radius: Float): Bitmap? {
        if (source.isRecycled || source.width <= 0 || source.height <= 0 || width <= 0 || height <= 0) {
            return null
        }
        val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val shader = android.graphics.BitmapShader(
            source,
            android.graphics.Shader.TileMode.CLAMP,
            android.graphics.Shader.TileMode.CLAMP
        )
        val scale = maxOf(width.toFloat() / source.width, height.toFloat() / source.height)
        val dx = (width.toFloat() - source.width * scale) * 0.5f
        val dy = (height.toFloat() - source.height * scale) * 0.5f
        val matrix = android.graphics.Matrix().apply {
            setScale(scale, scale)
            postTranslate(dx, dy)
        }
        shader.setLocalMatrix(matrix)
        paint.shader = shader
        val rect = RectF(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawRoundRect(rect, radius, radius, paint)
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.5f
            color = Color.argb(38, 255, 255, 255)
        }
        canvas.drawRoundRect(
            RectF(0.75f, 0.75f, width - 0.75f, height - 0.75f),
            (radius - 0.75f).coerceAtLeast(0f),
            (radius - 0.75f).coerceAtLeast(0f),
            borderPaint
        )
        return output
    }
}

private fun android.content.BroadcastReceiver.dispatchWidgetUpdate(
    context: Context,
    timeoutMs: Long = 2_500L
) {
    val pendingResult = goAsync()
    val handler = android.os.Handler(android.os.Looper.getMainLooper())
    val finished = AtomicBoolean(false)
    val finishOnce = {
        if (finished.compareAndSet(false, true)) {
            handler.removeCallbacksAndMessages(null)
            try {
                pendingResult.finish()
            } catch (_: Exception) {}
        }
    }
    handler.postDelayed(finishOnce, timeoutMs)
    WidgetRenderer.update(context.applicationContext, onComplete = finishOnce)
}

class KuroCompactWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        WidgetRenderer.onWidgetsUpdated(compact = true, ids)
        dispatchWidgetUpdate(context)
    }
    override fun onDeleted(context: Context, ids: IntArray) = WidgetRenderer.onWidgetsDeleted(compact = true, ids)
    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, newOptions: Bundle) {
        WidgetRenderer.onWidgetsUpdated(compact = true, intArrayOf(id))
        dispatchWidgetUpdate(context)
    }
}

class KuroSquareWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        WidgetRenderer.onWidgetsUpdated(compact = false, ids)
        dispatchWidgetUpdate(context)
    }
    override fun onDeleted(context: Context, ids: IntArray) = WidgetRenderer.onWidgetsDeleted(compact = false, ids)
    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, newOptions: Bundle) {
        WidgetRenderer.onWidgetsUpdated(compact = false, intArrayOf(id))
        dispatchWidgetUpdate(context)
    }
}

class KuroWidgetActionReceiver : android.content.BroadcastReceiver() {
    companion object {
        private const val TAG = "KuroWidgetReceiver"
        const val ACTION_PLAY_PAUSE = "com.hirorizuki.xianmusic.widget.PLAY_PAUSE"
        const val ACTION_NEXT = "com.hirorizuki.xianmusic.widget.NEXT"
        const val ACTION_PREVIOUS = "com.hirorizuki.xianmusic.widget.PREVIOUS"
        const val ACTION_FAVORITE = "com.hirorizuki.xianmusic.widget.FAVORITE"
        const val ACTION_REPEAT = "com.hirorizuki.xianmusic.widget.REPEAT"
        const val ACTION_VOLUME_DOWN = "com.hirorizuki.xianmusic.widget.VOLUME_DOWN"
        const val ACTION_VOLUME_UP = "com.hirorizuki.xianmusic.widget.VOLUME_UP"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val command = intent.getStringExtra("widget_command") ?: intent.action
        if (command == null) return

        val appContext = context.applicationContext
        val pendingResult = goAsync()
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val finished = AtomicBoolean(false)
        val released = AtomicBoolean(false)
        val futureRef = AtomicReference<com.google.common.util.concurrent.ListenableFuture<MediaController>?>(null)

        fun releaseControllerOnce() {
            if (!released.compareAndSet(false, true)) return
            futureRef.get()?.let { future ->
                try {
                    MediaController.releaseFuture(future)
                } catch (_: Exception) {}
            }
        }

        fun finishOnce(triggerUpdate: Boolean = true) {
            if (!finished.compareAndSet(false, true)) return
            handler.removeCallbacksAndMessages(null)
            releaseControllerOnce()
            if (triggerUpdate) {
                try {
                    WidgetRenderer.updateNow(appContext)
                } catch (_: Exception) {}
            }
            try {
                pendingResult.finish()
            } catch (_: Exception) {}
        }

        if (command == ACTION_VOLUME_DOWN || command == ACTION_VOLUME_UP) {
            handler.postDelayed({ finishOnce(triggerUpdate = false) }, 2_000L)
            try {
                val audio = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                audio.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    if (command == ACTION_VOLUME_UP) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
                    0
                )
            } catch (e: Exception) {
                android.util.Log.e(TAG, "Widget volume command failed: ${e.message}")
            }
            WidgetRenderer.updateNow(appContext, force = true) {
                finishOnce(triggerUpdate = false)
            }
            return
        }

        val future = try {
            val token = SessionToken(appContext, ComponentName(appContext, PlaybackService::class.java))
            MediaController.Builder(appContext, token).buildAsync()
        } catch (e: Exception) {
            android.util.Log.e(TAG, "Unable to build MediaController: ${e.message}")
            finishOnce()
            return
        }
        futureRef.set(future)

        handler.postDelayed({ finishOnce() }, 3_500L)

        val mainExecutor = androidx.core.content.ContextCompat.getMainExecutor(appContext)
        future.addListener({
            if (finished.get() || future.isCancelled) return@addListener
            try {
                val controller = future.get()
                if (!controller.isConnected) {
                    finishOnce()
                    return@addListener
                }
                when (command) {
                    ACTION_PLAY_PAUSE -> {
                        if (controller.playWhenReady) controller.pause() else controller.play()
                    }
                    ACTION_NEXT -> {
                        if (controller.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)) {
                            controller.seekToNextMediaItem()
                        } else {
                            controller.seekToNext()
                        }
                    }
                    ACTION_PREVIOUS -> {
                        if (controller.isCommandAvailable(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)) {
                            controller.seekToPreviousMediaItem()
                        } else {
                            controller.seekToPrevious()
                        }
                    }
                    ACTION_FAVORITE -> {
                        val remoteJob = toggleFavorite(appContext, controller)
                        releaseControllerOnce()
                        WidgetRenderer.updateNow(appContext)
                        if (remoteJob != null) {
                            remoteJob.invokeOnCompletion { finishOnce(triggerUpdate = false) }
                        } else {
                            finishOnce(triggerUpdate = false)
                        }
                        return@addListener
                    }
                    ACTION_REPEAT -> {
                        val cmdFuture = controller.sendCustomCommand(
                            SessionCommand(PlaybackService.CUSTOM_ACTION_REPEAT, Bundle.EMPTY),
                            Bundle.EMPTY
                        )
                        cmdFuture.addListener({
                            if (finished.get()) return@addListener
                            if (future.isDone && !future.isCancelled && controller.isConnected) {
                                runCatching { persist(appContext, controller) }
                            }
                            finishOnce(triggerUpdate = true)
                        }, mainExecutor)
                        return@addListener
                    }
                }
                handler.postDelayed({
                    if (finished.get()) return@postDelayed
                    if (future.isDone && !future.isCancelled && controller.isConnected) {
                        runCatching { persist(appContext, controller) }
                    }
                    finishOnce(triggerUpdate = true)
                }, 350L)
            } catch (e: Exception) {
                android.util.Log.e(TAG, "Widget command '$command' failed: ${e.message}")
                finishOnce(triggerUpdate = true)
            }
        }, mainExecutor)
    }

    private fun toggleFavorite(context: Context, controller: MediaController): Job? {
        val generation = runCatching {
            com.hirorizuki.xianmusic.data.auth.AuthManager.getInstance().currentAccountGeneration()
        }.getOrNull()
        val fingerprintState = currentAccountFingerprintState()
        if (generation == null || !fingerprintState.isKnown) return null
        val fingerprint = fingerprintState.fingerprint
        val persisted = loadPersistedTrack(context)
        val metadata = controller.currentMediaItem?.mediaMetadata
        val id = controller.currentMediaItem?.mediaId?.takeIf { it.isNotBlank() } ?: persisted?.id ?: return null
        val prefs = context.getSharedPreferences("kuro_favorites", Context.MODE_PRIVATE)

        val isNowLiked = synchronized(FavoritesStoreLock.lock) {
            if (!isToggleSessionCurrent(generation, fingerprint)) return null
            val array = readFavoritesArray(prefs)
            val match = (0 until array.length()).firstOrNull { array.optJSONObject(it)?.optString("id") == id }
            val liked = match == null
            val next = if (match != null) {
                sanitizedFavoriteEntries(array, excludeIndex = match)
            } else {
                org.json.JSONArray().apply {
                    put(org.json.JSONObject().apply {
                        put("id", id)
                        put("url", sanitizedPersistedTrackUrl(
                            metadata?.extras?.getString(WIDGET_SOURCE_URL_KEY)
                                ?.takeIf { it.isNotBlank() }
                                ?: persisted?.url?.takeIf { it.isNotBlank() },
                            id
                        ))
                        put("title", metadata?.title?.toString() ?: persisted?.title.orEmpty())
                        put("artist", metadata?.artist?.toString() ?: persisted?.artist.orEmpty())
                        put("thumbnailUrl", metadata?.artworkUri?.toString() ?: persisted?.thumbnailUrl.orEmpty())
                        put("durationSeconds", (controller.duration.takeIf { it > 0 }?.div(1000L)) ?: persisted?.durationSeconds ?: 0L)
                    })
                    val carried = sanitizedFavoriteEntries(array)
                    for (index in 0 until carried.length()) {
                        put(carried.getJSONObject(index))
                    }
                }
            }
            if (!isToggleSessionCurrent(generation, fingerprint)) return null
            prefs.edit().putString("fav_list", next.toString())
                .putString("fav_account_fp", fingerprint.orEmpty()).apply()
            invalidateFavoriteIdsCache()
            liked
        }

        if (persisted != null && persisted.id == id) {
            var updatedWidget = false
            synchronized(WidgetStateStoreLock.lock) {
                if (!isToggleSessionCurrent(generation, fingerprint)) return@synchronized
                val widgetPrefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val storedFp = widgetPrefs.getString(KEY_ACCOUNT_FP, null)?.takeIf { it.isNotBlank() }
                if (storedFp != null && storedFp != fingerprint) return@synchronized
                val currentTrack = widgetPrefs.getString(KEY_TRACK, null)?.let(::decodeTrack)
                if (currentTrack?.id == id) {
                    widgetPrefs.edit()
                        .putString(
                            KEY_TRACK,
                            encodeTrack(currentTrack.copy(isFavorite = isNowLiked))
                        )
                        .apply()
                    updatedWidget = true
                }
            }
            if (updatedWidget) invalidatePersistedTrackPresenceCache()
        }

        context.sendBroadcast(Intent(WIDGET_FAVORITES_CHANGED).setPackage(context.packageName))
        return WidgetRenderer.scope.launch(Dispatchers.IO) {
            MusicRepository.getInstance(context)
                .setTrackLikeStatus(id, isLiked = isNowLiked, expectedGeneration = generation)
        }
    }
}

internal fun persist(context: Context, controller: Player) {
    val generation = runCatching {
        com.hirorizuki.xianmusic.data.auth.AuthManager.getInstance().currentAccountGeneration()
    }.getOrNull()
    val fingerprintState = currentAccountFingerprintState()
    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val item = controller.currentMediaItem
    val metadata = item?.mediaMetadata
    val metadataDurationMs = metadata?.extras?.getLong("duration_ms", 0L) ?: 0L
    val durationMs = controller.duration.takeIf { it > 0 }
        ?: metadataDurationMs.takeIf { it > 0 }
        ?: 0L
    val positionMs = controller.currentPosition.coerceAtLeast(0)
    val clampedPos = if (durationMs > 0) positionMs.coerceAtMost(durationMs) else positionMs
    val playing = controller.playWhenReady
    val repeatMode = PlayerQueueManager.repeatMode.value

    val isFav = if (item != null && metadata != null && fingerprintState.isKnown) {
        isFavorite(context, item.mediaId)
    } else {
        false
    }

    val shouldWriteTrack = item != null && metadata != null && generation != null && fingerprintState.isKnown
    val editor = prefs.edit()
    if (shouldWriteTrack) {
        val track = Track(
            id = item!!.mediaId,
            url = sanitizedPersistedTrackUrl(
                metadata!!.extras?.getString(WIDGET_SOURCE_URL_KEY)
                    ?.takeIf { it.isNotBlank() },
                item.mediaId
            ),
            title = metadata.title?.toString().orEmpty(),
            artist = metadata.artist?.toString().orEmpty(),
            thumbnailUrl = metadata.artworkUri?.toString().orEmpty(),
            durationSeconds = durationMs / 1000L,
            isFavorite = isFav
        )
        editor.putString(KEY_TRACK, encodeTrack(track))
            .putString(KEY_ACCOUNT_FP, fingerprintState.fingerprint.orEmpty())
    }
    editor.putBoolean(KEY_PLAYING, playing)
        .putLong(KEY_POSITION, clampedPos)
        .putLong(KEY_DURATION, durationMs)
        .putInt(KEY_REPEAT_MODE, repeatMode)

    var wroteTrack = false
    synchronized(WidgetStateStoreLock.lock) {
        if (generation != null && fingerprintState.isKnown) {
            if (!isToggleSessionCurrent(generation, fingerprintState.fingerprint)) {
                return
            }
        }
        editor.apply()
        wroteTrack = shouldWriteTrack
    }
    if (wroteTrack) invalidatePersistedTrackPresenceCache()
}

internal fun hasKuroWidgets(context: Context): Boolean = WidgetRenderer.hasWidgets(context)

private val favoriteIdsLock = Any()
private var cachedFavoriteRaw: String? = null
private var cachedFavoriteIdSet: Set<String>? = null
private var favoriteIdsCached = false

internal fun invalidateFavoriteIdsCache() {
    synchronized(favoriteIdsLock) {
        cachedFavoriteRaw = null
        cachedFavoriteIdSet = null
        favoriteIdsCached = false
    }
}

private class AccountFingerprintState(
    val isKnown: Boolean,
    val fingerprint: String?
)

private fun currentAccountFingerprintState(): AccountFingerprintState =
    runCatching {
        com.hirorizuki.xianmusic.data.auth.AuthManager.getInstance()
            .currentAccountFingerprint()
    }.fold(
        onSuccess = { AccountFingerprintState(isKnown = true, fingerprint = it) },
        onFailure = { AccountFingerprintState(isKnown = false, fingerprint = null) }
    )

private fun isToggleSessionCurrent(generation: Long?, fingerprint: String?): Boolean {
    if (generation == null) return false
    val state = currentAccountFingerprintState()
    if (!state.isKnown || state.fingerprint != fingerprint) return false
    return runCatching {
        com.hirorizuki.xianmusic.data.auth.AuthManager.getInstance()
            .isCurrentAccountGeneration(generation)
    }.getOrDefault(false)
}

private enum class StaleFavoritesCheck {
    CURRENT,
    DROPPED_STALE,
    UNKNOWN
}

private fun dropStaleFavorites(
    prefs: android.content.SharedPreferences
): StaleFavoritesCheck {
    return synchronized(FavoritesStoreLock.lock) {
        val state = currentAccountFingerprintState()
        if (!state.isKnown) {
            StaleFavoritesCheck.UNKNOWN
        } else {
            val storedFp = prefs.getString("fav_account_fp", null)
                ?.takeIf { it.isNotBlank() }
            if (storedFp == null || storedFp == state.fingerprint) {
                StaleFavoritesCheck.CURRENT
            } else {
                prefs.edit().remove("fav_list").remove("fav_account_fp").commit()
                invalidateFavoriteIdsCache()
                StaleFavoritesCheck.DROPPED_STALE
            }
        }
    }
}

private fun readFavoritesArray(
    prefs: android.content.SharedPreferences
): org.json.JSONArray {
    if (dropStaleFavorites(prefs) != StaleFavoritesCheck.CURRENT) {
        return org.json.JSONArray()
    }
    return parsePersistedTrackArray(prefs.getString("fav_list", "[]"))
        ?: org.json.JSONArray()
}

internal fun cachedFavoriteIds(context: Context): Set<String>? {
    val prefs = context.getSharedPreferences("kuro_favorites", Context.MODE_PRIVATE)
    if (dropStaleFavorites(prefs) != StaleFavoritesCheck.CURRENT) {
        return emptySet()
    }
    val raw = prefs.getString("fav_list", null)
    synchronized(favoriteIdsLock) {
        if (favoriteIdsCached && (raw === cachedFavoriteRaw || raw == cachedFavoriteRaw)) {
            return cachedFavoriteIdSet
        }
    }
    val parsed: Set<String>? = raw?.let {
        parsePersistedTrackArray(it)?.let { array ->
            val ids = HashSet<String>(array.length())
            for (index in 0 until array.length()) {
                array.optJSONObject(index)?.optString("id")?.takeIf(String::isNotBlank)?.let(ids::add)
            }
            ids
        }
    }
    synchronized(favoriteIdsLock) {
        cachedFavoriteRaw = raw
        cachedFavoriteIdSet = parsed
        favoriteIdsCached = true
    }
    return parsed
}

private fun isFavorite(context: Context, id: String): Boolean =
    cachedFavoriteIds(context)?.contains(id) == true

private fun encodeTrack(track: Track) = org.json.JSONObject().apply {
    put("id", track.id); put("url", sanitizedPersistedTrackUrl(track.url, track.id))
    put("title", track.title); put("artist", track.artist)
    put("thumbnailUrl", track.thumbnailUrl); put("durationSeconds", track.durationSeconds); put("isFavorite", track.isFavorite)
}.toString()

private fun decodeTrack(raw: String): Track? {
    if (raw.isBlank() ||
        JsonGuard.exceeds(raw, MAX_PERSISTED_TRACK_JSON_DEPTH, MAX_WIDGET_SNAPSHOT_JSON_NODES)
    ) {
        return null
    }
    return try {
        val data = org.json.JSONObject(raw)
        val id = data.getString("id")
        Track(
            id,
            sanitizedPersistedTrackUrl(data.optString("url"), id),
            data.optString("title"),
            data.optString("artist"),
            data.optString("thumbnailUrl"),
            data.optLong("durationSeconds"),
            isFavorite = data.optBoolean("isFavorite")
        )
    } catch (_: Exception) {
        null
    } catch (_: StackOverflowError) {
        null
    }
}

private const val MAX_WIDGET_SNAPSHOT_JSON_NODES = 1_024

fun updateKuroWidgets(context: Context) = WidgetRenderer.updateNow(context)

fun updateKuroWidgetProgress(context: Context, positionMs: Long, durationMs: Long, playing: Boolean) =
    WidgetRenderer.updateProgressOnly(context, positionMs, durationMs, playing)

internal fun currentAccountFingerprint(): String? = runCatching {
    com.hirorizuki.xianmusic.data.auth.AuthManager.getInstance().currentAccountFingerprint()
}.getOrNull()

fun clearKuroWidgetState(context: Context) {
    synchronized(WidgetStateStoreLock.lock) {
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().clear().commit()
        }
    }
    invalidatePersistedTrackPresenceCache()
    WidgetRenderer.clearCachedState()
    updateKuroWidgets(context)
}

internal fun trimKuroWidgetMemoryCache() = WidgetRenderer.trimMemoryCache()

private val persistedTrackPresenceLock = Any()
private var presenceCacheEpoch = 0L
private var cachedPresenceRaw: String? = null
private var cachedPresenceStoredFp: String? = null
private var cachedPresenceAccount: Any? = null
private var cachedPersistedTrackPresence: Boolean? = null

internal fun invalidatePersistedTrackPresenceCache() {
    synchronized(persistedTrackPresenceLock) {
        presenceCacheEpoch++
        cachedPresenceRaw = null
        cachedPresenceStoredFp = null
        cachedPresenceAccount = null
        cachedPersistedTrackPresence = null
    }
}

private fun loadPersistedTrackFrom(raw: String?, storedFp: String?): Track? {
    val fpState = currentAccountFingerprintState()
    if (!fpState.isKnown) return null
    val normalizedStoredFp = storedFp?.takeIf { it.isNotBlank() }
    if (normalizedStoredFp != null && normalizedStoredFp != fpState.fingerprint) return null
    return raw?.let(::decodeTrack)
}

internal fun hasPersistedTrack(context: Context): Boolean {
    val startEpoch = synchronized(persistedTrackPresenceLock) { presenceCacheEpoch }
    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val raw = prefs.getString(KEY_TRACK, null)
    val storedFp = prefs.getString(KEY_ACCOUNT_FP, null)
    val account: Any? = try {
        com.hirorizuki.xianmusic.data.auth.AuthManager.getInstance().authState.value
    } catch (_: Throwable) {
        return false
    }
    synchronized(persistedTrackPresenceLock) {
        val cached = cachedPersistedTrackPresence
        if (presenceCacheEpoch == startEpoch &&
            cached != null &&
            raw === cachedPresenceRaw &&
            storedFp === cachedPresenceStoredFp &&
            account === cachedPresenceAccount
        ) {
            return cached
        }
    }
    val present = loadPersistedTrackFrom(raw, storedFp) != null
    synchronized(persistedTrackPresenceLock) {
        if (presenceCacheEpoch == startEpoch) {
            cachedPresenceRaw = raw
            cachedPresenceStoredFp = storedFp
            cachedPresenceAccount = account
            cachedPersistedTrackPresence = present
        }
    }
    return present
}

fun loadPersistedTrack(context: Context): Track? {
    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    return loadPersistedTrackFrom(
        prefs.getString(KEY_TRACK, null),
        prefs.getString(KEY_ACCOUNT_FP, null)
    )
}
