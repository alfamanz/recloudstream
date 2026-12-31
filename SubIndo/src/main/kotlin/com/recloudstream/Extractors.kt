package com.recloudstream

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

private val ABYSS_HEADERS = mapOf(
    "User-Agent" to UA,
    "Origin" to "https://playhydrax.com",
    "Referer" to "https://playhydrax.com/",
)

private fun jsonPost(url: String, body: String, headers: Map<String, String>): String =
    """{"text":${JSONObject.quote(body)}}"""

/** putarin.biz / putarin.xyz — `window.__PX` + AES-256-GCM key from `/api/pk`. */
class PutarinExtractor : ExtractorApi() {
    override val name = "Putarin"
    override val mainUrl = "https://putarin.biz"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val page = try {
            app.get(url, headers = baseHeaders)
        } catch (_: Throwable) {
            return
        }
        if (page.code != 200) return
        val doc = page.document
        val scripts = doc.select("script").joinToString("\n") { it.data() }
        val pxRaw = jsonObjectAfter(scripts, "window.__PX") ?: return
        val px = runCatching { JSONObject(pxRaw) }.getOrNull() ?: return
        val n = px.optString("n")
        val payload = px.optString("d")
        if (n.isBlank() || payload.isBlank()) return

        val origin = "https://putarin.biz"
        val keyRes = try {
            app.get(
                "$origin/api/pk?n=$n",
                headers = baseHeaders + mapOf("Referer" to url, "Origin" to origin),
            ).text.trim()
        } catch (_: Throwable) {
            return
        }
        // The endpoint answers a bare hex key; some deployments wrap it in {"key": "..."}.
        val keyHex = if (keyRes.startsWith("{")) {
            runCatching { JSONObject(keyRes).optString("key") }.getOrDefault("")
        } else {
            keyRes.trim('"', '\n', '\r', ' ')
        }
        if (keyHex.length < 32) return

        val plain = try {
            String(aesGcmDecrypt(keyHex, base64ToBytes(payload)), Charsets.UTF_8)
        } catch (_: Throwable) {
            return
        }
        val meta = JSONObject(plain)
        val file = meta.optString("file")
        if (file.isBlank()) return

        val streamUrl = if (file.startsWith("http")) file else origin + file
        val quality = when (meta.optString("type").lowercase()) {
            "hls" -> Qualities.P720.value
            else -> qualityFrom(meta.optString("type"))
        }

        val isHls = meta.optString("type").equals("hls", true) || streamUrl.contains("/api/hls")
        emitLink(
            source = name,
            name = name,
            url = streamUrl,
            referer = "$origin/",
            quality = quality,
            headers = baseHeaders + mapOf("Referer" to "$origin/", "Origin" to origin),
            type = if (isHls) ExtractorLinkType.M3U8 else null,
            callback = callback,
        )
        val poster = meta.optString("image")
        if (poster.isNotBlank() && poster.startsWith("http")) {
            // poster is informational only; nothing to emit for subtitles here
        }
    }
}

/** kotakajaib.me — `#kp[data-share]` + `/source/<p>?t=<token>` returning `{"u": "..."}`. */
class KotakajaibExtractor : ExtractorApi() {
    override val name = "Kotakajaib"
    override val mainUrl = "https://kotakajaib.me"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val doc = app.get(url, headers = baseHeaders + mapOf("Referer" to (referer ?: mainUrl))).document
        val kp = doc.selectFirst("#kp") ?: return
        val share = kp.attr("data-share")
        val token = kp.attr("data-token")
        if (share.isBlank()) return

        val providers = LinkedHashSet<String>()
        kp.attr("data-first").takeIf { it.isNotBlank() }?.let { providers.add(it) }
        kp.select("button[data-p]").forEach { providers.add(it.attr("data-p")) }

        for (provider in providers) {
            if (provider.startsWith("streamtape")) continue
            val api = "$mainUrl/embed/$share/source/$provider?t=$token"
            // The origin rate-limits bursts with 429 + Retry-After; retry a few times
            // with a growing backoff before giving up on this provider.
            var body: String? = null
            for (attempt in 0 until 3) {
                val res = try {
                    app.get(api, headers = baseHeaders + mapOf("Referer" to url, "X-Requested-With" to "XMLHttpRequest"))
                } catch (_: Throwable) {
                    null
                } ?: break
                if (res.code == 429) {
                    val wait = res.headers["Retry-After"]?.toLongOrNull()?.times(1000)?.coerceAtMost(4000)
                        ?: (1200L * (attempt + 1))
                    runCatching { Thread.sleep(wait) }
                    continue
                }
                body = res.text
                break
            }
            if (body == null) continue
            val target = runCatching { JSONObject(body).optString("u") }.getOrNull()?.takeIf { it.isNotBlank() } ?: continue
            val resolved = if (target.startsWith("//")) "https:$target" else target
            resolveEmbed(resolved, referer ?: url, subtitleCallback, callback)
        }
    }
}

/** player.abyssplayer.com and superplayer.my.id — `const datas` → enc-dec.app decode. */
open class AbyssPlayerExtractor(
    override val name: String = "AbyssPlayer",
    override val mainUrl: String = "https://player.abyssplayer.com",
) : ExtractorApi() {
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val html = try {
            app.get(url, headers = ABYSS_HEADERS).text
        } catch (_: Throwable) {
            return
        }
        val datas = Regex("""const\s+datas\s*=\s*"([^"]*)"""").find(html)?.groupValues?.getOrNull(1) ?: return
        val body = jsonPost("https://enc-dec.app/api/dec-abyss", datas, ABYSS_HEADERS)

        val response = try {
            app.post(
                "https://enc-dec.app/api/dec-abyss",
                headers = ABYSS_HEADERS + mapOf("content-type" to "application/json"),
                requestBody = body.toRequestBody("application/json".toMediaTypeOrNull()),
            ).text
        } catch (_: Throwable) {
            return
        }

        val sources = runCatching { JSONObject(response).getJSONObject("result").getJSONArray("sources") }
            .getOrNull() ?: return
        for (index in 0 until sources.length()) {
            val item = sources.optJSONObject(index) ?: continue
            if (!item.optBoolean("status", false)) continue
            val streamUrl = item.optString("url")
            if (streamUrl.isBlank()) continue
            val quality = when (item.optString("size")) {
                "1080" -> Qualities.P1080.value
                "720" -> Qualities.P720.value
                "480" -> Qualities.P480.value
                "360" -> Qualities.P360.value
                else -> Qualities.Unknown.value
            }
            emitLink(
                source = name,
                name = "$name ${item.optString("size")}".trim(),
                url = streamUrl,
                referer = "https://abyssplayer.com/",
                quality = quality,
                headers = baseHeaders,
                callback = callback,
            )
        }
    }
}

class SuperplayerExtractor : AbyssPlayerExtractor(
    name = "Superplayer",
    mainUrl = "https://superplayer.my.id",
)

/**
 * embedpyrox.xyz — server player yang dipakai Indomax21.
 *
 * At the time of writing the whole origin answers 521 (Cloudflare, origin down)
 * for every path and protocol, so the page layout could not be inspected. This
 * extractor therefore scrapes the player config in the usual shapes (JWPlayer
 * `file:`, `sources: [...]`, bare `.m3u8`) and falls back to a nested iframe.
 * When the host comes back it will resolve without further changes; if the
 * shape turns out to differ, only the patterns here need updating.
 */
class EmbedpyroxExtractor : ExtractorApi() {
    override val name = "Embedpyrox"
    override val mainUrl = "https://embedpyrox.xyz"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val html = try {
            app.get(url, headers = baseHeaders + mapOf("Referer" to (referer ?: mainUrl))).text
        } catch (_: Throwable) {
            return
        }

        val candidates = LinkedHashSet<String>()
        // JWPlayer style: file: "..." / sources: [{file: "..."}]
        Regex("""(?i)\bfile\s*[:=]\s*["']([^"']+)["']""").findAll(html).forEach {
            candidates.add(it.groupValues[1])
        }
        Regex("""(?i)["'](?:src|url)["']\s*:\s*["']([^"']+\.m3u8[^"']*)["']""").findAll(html).forEach {
            candidates.add(it.groupValues[1])
        }
        Regex("""https?://[^"'\\\s]+\.m3u8[^"'\\\s]*""").findAll(html).forEach {
            candidates.add(it.value)
        }

        for (raw in candidates) {
            val stream = if (raw.startsWith("//")) "https:$raw" else absUrl(raw, url) ?: continue
            if (!stream.startsWith("http")) continue
            if (!stream.contains(".m3u8") && !raw.startsWith("http")) continue
            emitLink(
                source = name,
                name = name,
                url = stream,
                referer = "$mainUrl/",
                quality = Qualities.P720.value,
                headers = baseHeaders + mapOf("Referer" to "$mainUrl/", "Origin" to mainUrl),
                type = if (stream.contains(".m3u8")) ExtractorLinkType.M3U8 else null,
                callback = callback,
            )
        }
        if (candidates.isNotEmpty()) return

        // Nested player still pointing somewhere else.
        val nested = Regex("""(?i)<iframe[^>]+src=["']([^"']+)["']""").find(html)?.groupValues?.getOrNull(1)
        if (nested != null) {
            absUrl(nested, url)?.let { resolveEmbed(it, url, subtitleCallback, callback, 1) }
        }
    }
}

/**
 * vidhide.org — the `/embed/<id>` page exposes a config endpoint through
 * `window.apx`. The upstream source call currently answers
 * `{"status":"fail","message":"Not found"}` for every id we probed, so this
 * extractor only surfaces the m3u8 when the API actually returns one.
 */
class VidhideOrgExtractor : ExtractorApi() {
    override val name = "VidhideOrg"
    override val mainUrl = "https://vidhide.org"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val html = try {
            app.get(url, headers = baseHeaders + mapOf("Referer" to (referer ?: mainUrl))).text
        } catch (_: Throwable) {
            return
        }
        Regex("""https?://[^"']+?\.m3u8[^"']*""").find(html)?.value?.let { direct ->
            emitLink(name, name, direct, referer ?: mainUrl, Qualities.P720.value, baseHeaders, callback = callback)
        }
    }
}

/**
 * vidhigh-stream.com / vidhigh-embed.com / vidhigh-player.com, plus the redirect fronts
 * (ryderjet.com, imaxstreams.com, morencius.com) used by Indomax21 player 2.
 *
 * `c` = AES-128-CBC(slug) with key/iv derived from the hostname; the tracking endpoint
 * answers 204 with the payload hex in the `x-tracking` header.
 */
class VidhighExtractor : ExtractorApi() {
    override val name = "Vidhigh"
    override val mainUrl = "https://vidhigh-stream.com"
    override val requiresReferer = true

    private val keyChars = listOf("𝕊", "𝔼", "𝕮", "𝚁", "𝔼", "𝚃", "𝓚", "𝓔", "𝓨", "𝟙", "𝟚", "𝟛")
    private val saltChars = listOf("🔐", "🗝️", "🔑", "🚪", "🛡️", "⚡")
    private val hosts = listOf("vidhigh-stream.com", "vidhigh-embed.com", "vidhigh-player.com")

    private fun keyHex(): String {
        val base = keyChars.joinToString("") { it.codePointAt(0).toString(16) }
        val day = (System.currentTimeMillis() / 86_400_000L).toString(16)
        return (base + day).take(32).padEnd(32, '0')
    }

    private fun ivHex(host: String): String {
        val base = saltChars.joinToString("") { it.codePointAt(0).toString(16) }
        val hostHex = host.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }
        return (base + hostHex).take(32).padEnd(32, '0')
    }

    private fun aesCbc(encrypt: Boolean, hexKey: String, hexIv: String, input: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        val key = SecretKeySpec(hexToBytes(hexKey), "AES")
        val iv = IvParameterSpec(hexToBytes(hexIv))
        cipher.init(if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE, key, iv)
        return cipher.doFinal(input)
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        var finalUrl = url
        val pageHost = runCatching { java.net.URL(url).host.lowercase() }.getOrNull() ?: return
        if (hosts.none { pageHost.endsWith(it) }) {
            // Redirect front: follow to the real player page.
            val res = try {
                app.get(url, headers = baseHeaders + mapOf("Referer" to (referer ?: url)), allowRedirects = true)
            } catch (_: Throwable) {
                return
            }
            finalUrl = res.url
        }

        val parsed = runCatching { java.net.URL(finalUrl) }.getOrNull() ?: return
        val host = parsed.host.lowercase()
        if (hosts.none { host.endsWith(it) }) {
            loadExtractor(finalUrl, referer, subtitleCallback, callback)
            return
        }
        val slug = parsed.path.trim('/').substringAfterLast('/')
        if (slug.isBlank()) return

        val key = keyHex()
        val iv = ivHex(host)
        val c = try {
            aesCbc(true, key, iv, slug.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        } catch (_: Throwable) {
            return
        }

        val origin = "https://$host"
        val res = try {
            app.get(
                "$origin/api/stream/tracking?c=$c&transport=body",
                headers = baseHeaders + mapOf(
                    "Referer" to "$origin/",
                    "Accept" to "application/json, text/plain, */*",
                ),
            )
        } catch (_: Throwable) {
            return
        }

        val trackingHex = res.headers["x-tracking"]?.takeIf { it.isNotBlank() }
            ?: runCatching {
                if (res.code == 200) JSONObject(res.text).optString("tracking") else null
            }.getOrNull()
            ?: return

        val plain = try {
            String(aesCbc(false, key, iv, hexToBytes(trackingHex)), Charsets.UTF_8)
        } catch (_: Throwable) {
            return
        }
        val stream = runCatching { JSONObject(plain).optJSONObject("stream") }.getOrNull() ?: return
        val hls = stream.optString("hls").takeIf { it.startsWith("http") } ?: return

        emitLink(
            source = name,
            name = name,
            url = hls,
            referer = "$origin/",
            quality = Qualities.P1080.value,
            headers = baseHeaders + mapOf("Referer" to "$origin/", "Origin" to origin),
            type = ExtractorLinkType.M3U8,
            callback = callback,
        )
    }
}
