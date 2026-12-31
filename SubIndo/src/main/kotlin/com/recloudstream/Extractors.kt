package com.recloudstream

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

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
        val doc = app.get(url, headers = baseHeaders).document
        val scripts = doc.select("script").joinToString("\n") { it.data() }
        val pxRaw = jsonObjectAfter(scripts, "window.__PX") ?: return
        val px = JSONObject(pxRaw)
        val n = px.optString("n")
        val payload = px.optString("d")
        if (n.isBlank() || payload.isBlank()) return

        val origin = "https://putarin.biz"
        val keyRes = app.get(
            "$origin/api/pk?n=$n",
            headers = baseHeaders + mapOf("Referer" to url, "Origin" to origin),
        ).text
        val keyHex = JSONObject(keyRes).optString("key")
        if (keyHex.isBlank()) return

        val plain = try {
            String(aesGcmDecrypt(keyHex, base64ToBytes(payload)), Charsets.UTF_8)
        } catch (_: Throwable) {
            return
        }
        val meta = JSONObject(plain)
        val file = meta.optString("file")
        if (file.isBlank()) return

        val streamUrl = if (file.startsWith("http")) file else origin + file
        val quality = qualityFrom(meta.optString("type"))

        emitLink(
            source = name,
            name = name,
            url = streamUrl,
            referer = "$origin/",
            quality = quality,
            headers = baseHeaders + mapOf("Referer" to "$origin/", "Origin" to origin),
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
            val body = try {
                val res = app.get(api, headers = baseHeaders + mapOf("Referer" to url, "X-Requested-With" to "XMLHttpRequest"))
                if (res.code == 429) continue
                res.text
            } catch (_: Throwable) {
                continue
            }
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
