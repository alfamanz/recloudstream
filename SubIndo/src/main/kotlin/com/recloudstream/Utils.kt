package com.recloudstream

import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchQuality
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.base64DecodeArray
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Element
import java.net.URL
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

const val UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

val baseHeaders = mapOf(
    "User-Agent" to UA,
    "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
    "Accept-Language" to "id-ID,id;q=0.9,en-US;q=0.8,en;q=0.7",
)

/** Collapse whitespace, like `clean()` in the Node backend. */
fun cleanText(text: String?): String =
    (text ?: "").replace(Regex("\\s+"), " ").trim()

/** Resolve a possibly relative href against a base URL. Returns null when unusable. */
fun absUrl(href: String?, base: String): String? {
    val h = href?.trim().orEmpty()
    if (h.isEmpty() || h.startsWith("data:") || h.startsWith("javascript:") || h.startsWith("#")) return null
    return try {
        URL(URL(base), h).toString()
    } catch (_: Throwable) {
        null
    }
}

/** Same as protocol-relative or absolute check. */
fun absOrNull(href: String?, base: String): String? = absUrl(href, base)

/** Last non-empty path segment of a URL. */
fun slugOf(url: String?): String? = try {
    URL(url).path.trim('/').split('/').lastOrNull()?.takeIf { it.isNotBlank() }
} catch (_: Throwable) {
    url?.trim('/')?.split('/')?.lastOrNull()?.takeIf { it.isNotBlank() }
}

/** First 4-digit year found in the text. */
fun yearOf(text: String?): Int? =
    Regex("\\b(19|20)\\d{2}\\b").find(text ?: "")?.value?.toIntOrNull()

/** First decimal number found in the text. */
fun numberIn(text: String?): String? =
    Regex("(\\d+(?:\\.\\d+)?)").find(text ?: "")?.groupValues?.getOrNull(1)

/** Score string like "7.4" -> [Score] on a 0..100 scale. */
fun scoreOf(text: String?): Score? {
    val value = numberIn(text)?.toDoubleOrNull() ?: return null
    if (value <= 0.0) return null
    return if (value <= 10.0) Score.from10(value) else Score.from100(value)
}

/** Map a quality badge/label to the searchable [SearchQuality] enum. */
fun searchQualityFrom(text: String?): SearchQuality? {
    if (text.isNullOrBlank()) return null
    return when {
        text.contains("2160", true) || text.contains("4K", true) || text.contains("UHD", true) -> SearchQuality.FourK
        text.contains("1080", true) -> SearchQuality.HD
        text.contains("720", true) -> SearchQuality.HD
        text.contains("WEB", true) -> SearchQuality.WebRip
        text.contains("BLU", true) -> SearchQuality.BlueRay
        text.contains("CAM", true) -> SearchQuality.Cam
        text.contains("480", true) || text.contains("360", true) || text.contains("SD", true) -> SearchQuality.SD
        text.contains("HD", true) -> SearchQuality.HD
        else -> null
    }
}

/** Strip Indonesian "Nonton Film ... Sub Indo" boilerplate from a title. */
fun stripBoilerplate(raw: String?): String {
    var title = cleanText(raw)
    title = title.replace(Regex("^Nonton\\s+(Film\\s+)?(Semi\\s+)?(Serial\\s+|Series\\s+)?", RegexOption.IGNORE_CASE), "")
    title = title.replace(Regex("\\s*\\((\\d{4})\\)\\s*Sub\\s*Indo.*$", RegexOption.IGNORE_CASE), " ($1)")
    title = title.replace(Regex("\\s+Sub\\s*Indo.*$", RegexOption.IGNORE_CASE), "")
    title = title.replace(Regex("\\s*\\(\\d{4}\\)\\s*$"), "")
    return cleanText(title)
}

/** Pick the best image candidate from src / data-src / srcset / lazy attributes. */
fun pickImage(img: Element?, base: String): String? {
    if (img == null) return null
    val candidates = listOf(
        img.attr("data-src"),
        img.attr("data-original"),
        img.attr("data-lazy-src"),
        img.attr("src"),
        img.attr("data-srcset").split(",").firstOrNull()?.trim()?.substringBefore(" "),
        img.attr("srcset").split(",").firstOrNull()?.trim()?.substringBefore(" "),
    )
    for (candidate in candidates) {
        val resolved = absUrl(candidate, base)
        if (resolved != null && !resolved.endsWith(".svg")) return resolved
    }
    return null
}

/** Movie cards generally host year in title text like "Title (2024)". */
fun isSeriesPath(url: String): Boolean {
    val path = try {
        URL(url).path.lowercase()
    } catch (_: Throwable) {
        url.lowercase()
    }
    return path.contains("/tv/") || path.contains("/series/") || path.contains("/episode")
}

fun qualityFrom(text: String?): Int = when {
    text == null -> Qualities.Unknown.value
    text.contains("2160", true) || text.contains("4K", true) -> Qualities.P2160.value
    text.contains("1440", true) -> Qualities.P1440.value
    text.contains("1080", true) -> Qualities.P1080.value
    text.contains("720", true) -> Qualities.P720.value
    text.contains("480", true) -> Qualities.P480.value
    text.contains("360", true) -> Qualities.P360.value
    else -> Qualities.Unknown.value
}

fun hexToBytes(hex: String): ByteArray {
    val cleanHex = hex.trim().replace(Regex("[^0-9a-fA-F]"), "")
    val out = ByteArray(cleanHex.length / 2)
    for (i in out.indices) {
        out[i] = cleanHex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
    }
    return out
}

fun base64ToBytes(data: String): ByteArray = base64DecodeArray(data.replace(Regex("\\s"), ""))

/** AES-256-GCM decrypt, matching the putarin `/api/pk` scheme (first 12 bytes = IV). */
fun aesGcmDecrypt(keyHex: String, payload: ByteArray): ByteArray {
    val key = SecretKeySpec(hexToBytes(keyHex), "AES")
    val iv = payload.copyOfRange(0, 12)
    val body = payload.copyOfRange(12, payload.size)
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
    return cipher.doFinal(body)
}

fun sha256Hex(text: String): String =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") {
        "%02x".format(it)
    }

/**
 * Extract a balanced JSON object that starts at the first `{` following [marker]
 * inside [haystack]. Used for `window.__PX = {...}` and `const datas = "..."`.
 */
fun jsonObjectAfter(haystack: String, marker: String): String? {
    val markerAt = haystack.indexOf(marker)
    if (markerAt < 0) return null
    val braceStart = haystack.indexOf('{', markerAt)
    if (braceStart < 0) return null
    var depth = 0
    var inString = false
    var escaped = false
    var index = braceStart
    while (index < haystack.length) {
        val c = haystack[index]
        when {
            escaped -> escaped = false
            inString && c == '\\' -> escaped = true
            c == '"' -> inString = !inString
            inString -> { }
            c == '{' -> depth++
            c == '}' -> {
                depth--
                if (depth == 0) return haystack.substring(braceStart, index + 1)
            }
        }
        index++
    }
    return null
}

/** Regex helper that returns group 1 or null. */
fun String.groupOrNull(pattern: String, options: Set<RegexOption> = emptySet()): String? =
    Regex(pattern, options).find(this)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }

/** Build a plain extractor link with referer/headers. */
suspend fun emitLink(
    source: String,
    name: String,
    url: String,
    referer: String?,
    quality: Int = Qualities.Unknown.value,
    headers: Map<String, String> = emptyMap(),
    type: ExtractorLinkType? = null,
    callback: (ExtractorLink) -> Unit,
) {
    val link = newExtractorLink(
        source = source,
        name = name,
        url = url,
        type = type,
    ) {
        this.referer = referer ?: ""
        this.quality = quality
        if (headers.isNotEmpty()) this.headers = headers
    }
    callback(link)
}

/** Fetch text with the shared UA headers. */
suspend fun fetchText(url: String, referer: String? = null, extra: Map<String, String> = emptyMap()): String {
    val headers = buildMap {
        putAll(baseHeaders)
        if (referer != null) put("Referer", referer)
        putAll(extra)
    }
    return app.get(url, headers = headers).text
}
