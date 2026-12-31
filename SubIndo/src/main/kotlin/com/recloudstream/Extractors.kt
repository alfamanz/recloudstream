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

        val listed = LinkedHashSet<String>()
        kp.attr("data-first").takeIf { it.isNotBlank() }?.let { listed.add(it) }
        kp.select("button[data-p]").forEach { listed.add(it.attr("data-p")) }

        // The embed's `data-first` is not always the provider that actually has a
        // stream (vikingfile/gdriveplayer often lead nowhere) and every source call
        // counts against the origin's 30 req/min per-IP budget. Try hydrax first and
        // stop as soon as one provider produced a link.
        val providers = LinkedHashSet<String>()
        listed.filter { it.startsWith("hydrax") }.forEach { providers.add(it) }
        listed.filterNot { it.startsWith("hydrax") }.forEach { providers.add(it) }

        var produced = 0
        val counter: (ExtractorLink) -> Unit = { link ->
            produced++
            callback(link)
        }

        for (provider in providers) {
            if (provider.startsWith("streamtape")) continue
            val api = "$mainUrl/embed/$share/source/$provider?t=$token"
            // The origin rate-limits bursts with 429 (30 req/min, shared IP). Respect
            // X-RateLimit-Reset / Retry-After and add jitter; retry up to 6 times.
            var body: String? = null
            for (attempt in 0 until 6) {
                val res = try {
                    app.get(api, headers = baseHeaders + mapOf("Referer" to url, "X-Requested-With" to "XMLHttpRequest"))
                } catch (_: Throwable) {
                    null
                } ?: break
                if (res.code == 429) {
                    val now = System.currentTimeMillis()
                    val resetMs = res.headers["x-ratelimit-reset"]?.toLongOrNull()?.let { v ->
                        if (v > 10_000_000_000L) v else v * 1000
                    }
                    val retryMs = res.headers["retry-after"]?.toLongOrNull()?.times(1000)
                    val wait = when {
                        resetMs != null && resetMs > now -> resetMs - now + 300
                        retryMs != null -> retryMs + 300
                        else -> 1500L * (attempt + 1)
                    }
                    val jitter = (200..600).random().toLong()
                    runCatching { Thread.sleep(wait.coerceIn(500, 6000) + jitter) }
                    continue
                }
                body = res.text
                break
            }
            if (body == null) continue
            val target = runCatching { JSONObject(body).optString("u") }.getOrNull()?.takeIf { it.isNotBlank() } ?: continue
            val resolved = if (target.startsWith("//")) "https:$target" else target
            resolveEmbed(resolved, referer ?: url, subtitleCallback, counter)
            if (produced > 0) break
        }
    }
}

/** player.abyssplayer.com and superplayer.my.id — `const datas` → local decrypt, enc-dec.app fallback. */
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
        // The superplayer/abyss origin intermittently answers a 204 "Service Unavailable"
        // interstitial or hangs; retry a couple of times before giving up.
        var fetched: String? = null
        for (attempt in 0 until 3) {
            fetched = try {
                app.get(url, headers = ABYSS_HEADERS).text
            } catch (_: Throwable) {
                null
            }
            if (fetched != null && (fetched.contains("const datas") || !fetched.contains("Service Unavailable", true))) break
            if (attempt < 2) runCatching { Thread.sleep(2500L * (attempt + 1)) }
        }
        val html = fetched ?: return
        val datas = Regex("""const\s+datas\s*=\s*"([^"]*)"""").find(html)?.groupValues?.getOrNull(1) ?: return

        // Decrypt the page payload locally first (same scheme as abyssplayer.stream.js).
        // enc-dec.app stays as a fallback when the payload fails to parse.
        val directLinks = AbyssCrypto.parseDatas(datas)
            ?.let { parsed -> runCatching { AbyssCrypto.links(parsed) }.getOrNull() }
            .orEmpty()
        if (directLinks.isNotEmpty()) {
            for (link in directLinks) {
                val label = if (link.codec.isBlank()) link.label else "${link.label} ${link.codec}"
                emitLink(
                    source = name,
                    name = "$name $label".trim(),
                    url = link.url,
                    referer = "$mainUrl/",
                    quality = qualityFrom(link.label),
                    headers = baseHeaders,
                    callback = callback,
                )
            }
            return
        }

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
            val label = item.optString("type").ifBlank { item.optString("size") }
            val quality = when {
                label.contains("1080", true) -> Qualities.P1080.value
                label.contains("720", true) -> Qualities.P720.value
                label.contains("480", true) -> Qualities.P480.value
                label.contains("360", true) -> Qualities.P360.value
                else -> Qualities.Unknown.value
            }
            emitLink(
                source = name,
                name = "$name $label".trim(),
                url = streamUrl,
                referer = "$mainUrl/",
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
 * vidhide.org — the embed page ships an emoji-obfuscated inline script (jjencode +
 * Dean Edwards packer) carrying `window.kaken/qsx/__ts/__nc/__sg`. The config and
 * source endpoints answer base64: plain JSON or salt || AES-256-CBC with a
 * PBKDF2-HMAC-SHA256 key. Upstream currently answers `Not found` for every id.
 */
private object VidhideCrypto {
    private const val STATIC = "V8xK2mP9qR4wT6yA3bN7cJ5dF1gH0eL"

    private val VAL = mapOf(
        "(ﾟΘﾟ)" to "1",
        "(ﾟｰﾟ)" to "4",
        "((ﾟｰﾟ) + (ﾟΘﾟ))" to "5",
        "((o^_^o) +(o^_^o))" to "6",
        "((o^_^o) - (ﾟΘﾟ))" to "2",
        "((ﾟｰﾟ) + (o^_^o))" to "7",
        "(o^_^o)" to "3",
        "(c^_^o)" to "0",
    )

    private fun termsIn(chunk: String): List<String> {
        val out = ArrayList<String>()
        var i = 0
        while (i < chunk.length) {
            if (chunk[i] == '(') {
                var depth = 0
                var j = i
                while (j < chunk.length) {
                    if (chunk[j] == '(') depth++
                    else if (chunk[j] == ')') {
                        depth--
                        if (depth == 0) break
                    }
                    j++
                }
                out.add(chunk.substring(i, minOf(j + 1, chunk.length)))
                i = j + 1
            } else i++
        }
        return out
    }

    private fun decodeN(n: Int, a: Int): String {
        val base = if (n < a) "" else decodeN(n / a, a)
        val r = n % a
        val ch = if (r > 35) (r + 29).toChar() else "0123456789abcdefghijklmnopqrstuvwxyz"[r]
        return base + ch
    }

    /** jjencode emoji decode + Dean Edwards unpack; returns plain JS. */
    fun decodeScript(script: String): String {
        val start = script.indexOf("( (ﾟДﾟ) ['_'] (ﾟεﾟ+")
        if (start < 0) return ""
        val region = script.substring(start)
        val out = StringBuilder()
        for (chunk in region.split("(ﾟДﾟ)[ﾟεﾟ]")) {
            val terms = termsIn(chunk)
            if (terms.isEmpty() || terms.any { it !in VAL }) continue
            val oct = terms.joinToString("") { VAL[it] ?: "" }
            val code = oct.toIntOrNull(8) ?: continue
            if (code > 0) out.append(code.toChar())
        }
        val payload = out.toString()
        val m = Regex(
            "\\}\\('([^']*)',(\\d+),(\\d+),'([^']*)'\\.split\\('\\|'\\)",
            RegexOption.DOT_MATCHES_ALL,
        ).find(payload) ?: return payload
        var p = m.groupValues[1]
        val a = m.groupValues[2].toIntOrNull() ?: return payload
        val c = m.groupValues[3].toIntOrNull() ?: return payload
        val k = m.groupValues[4].split('|')
        for (i in c - 1 downTo 0) {
            if (i < k.size && k[i].isNotEmpty()) {
                p = Regex("\\b" + Regex.escape(decodeN(i, a)) + "\\b")
                    .replace(p, Regex.escapeReplacement(k[i]))
            }
        }
        return p
    }

    private fun pbkdf2(password: ByteArray, salt: ByteArray, iterations: Int, dkLen: Int): ByteArray {
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(password, "HmacSHA256"))
        val out = ByteArray(dkLen)
        var offset = 0
        var block = 1
        while (offset < dkLen) {
            mac.reset()
            mac.update(salt)
            mac.update(
                byteArrayOf(
                    (block ushr 24).toByte(),
                    (block ushr 16).toByte(),
                    (block ushr 8).toByte(),
                    block.toByte(),
                ),
            )
            var u = mac.doFinal()
            val t = u.copyOf()
            for (i in 1 until iterations) {
                mac.reset()
                mac.update(u)
                u = mac.doFinal()
                for (j in t.indices) t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
            }
            val take = minOf(t.size, dkLen - offset)
            System.arraycopy(t, 0, out, offset, take)
            offset += take
            block++
        }
        return out
    }

    private fun b64(text: String): ByteArray {
        var s = text.trim()
        val pad = (4 - s.length % 4) % 4
        if (pad > 0) s += "=".repeat(pad)
        return runCatching { android.util.Base64.decode(s, android.util.Base64.DEFAULT) }
            .getOrDefault(ByteArray(0))
    }

    /** API body: plain JSON stays as-is, otherwise salt || AES-256-CBC ciphertext. */
    fun decryptBody(body: String, ts: String, nc: String): String? {
        val raw = b64(body)
        if (raw.isEmpty()) return null
        if (raw[0] == '{'.code.toByte()) return String(raw, Charsets.UTF_8)
        if (raw.size <= 16) return null
        val salt = raw.copyOfRange(0, 16)
        val ct = raw.copyOfRange(16, raw.size)
        val km = pbkdf2((STATIC + ts + nc).toByteArray(Charsets.UTF_8), salt, 10000, 48)
        val key = SecretKeySpec(km.copyOfRange(0, 32), "AES")
        val iv = IvParameterSpec(km.copyOfRange(32, 48))
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, key, iv)
        return runCatching { String(cipher.doFinal(ct), Charsets.UTF_8) }.getOrNull()
    }

    fun windowVar(js: String, name: String): String? =
        Regex("window\\." + Regex.escape(name) + "=\"([^\"]*)\"").find(js)?.groupValues?.getOrNull(1)
}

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

        val inline = Regex("<script(?![^>]*src)[^>]*>([\\s\\S]*?)</script>")
            .findAll(html)
            .map { it.groupValues[1] }
            .firstOrNull { it.contains("window.kaken") }
        if (inline != null) {
            try {
                val js = VidhideCrypto.decodeScript(inline)
                val kaken = VidhideCrypto.windowVar(js, "kaken")
                val qsx = VidhideCrypto.windowVar(js, "qsx")
                val ts = VidhideCrypto.windowVar(js, "__ts")
                val nc = VidhideCrypto.windowVar(js, "__nc")
                val sg = VidhideCrypto.windowVar(js, "__sg")
                val apxRaw = VidhideCrypto.windowVar(js, "apx")
                if (kaken != null && qsx != null && ts != null && nc != null && sg != null && apxRaw != null) {
                    val apx = String(
                        runCatching { android.util.Base64.decode(apxRaw, android.util.Base64.DEFAULT) }
                            .getOrDefault(ByteArray(0)),
                        Charsets.UTF_8,
                    )
                    if (apx.startsWith("http")) {
                        val api = apx.replace("-config", "")
                        val headers = baseHeaders + mapOf(
                            "X-Ts" to ts,
                            "X-Nc" to nc,
                            "X-Sg" to sg,
                            "Referer" to "$mainUrl/",
                            "Origin" to mainUrl,
                        )
                        // Config request primes the session; sources come from the POST below.
                        runCatching { app.get(apx + qsx, headers = headers) }

                        val response = try {
                            app.post(
                                api,
                                headers = headers + mapOf("Content-Type" to "text/plain"),
                                requestBody = kaken.toRequestBody("text/plain".toMediaTypeOrNull()),
                            )
                        } catch (_: Throwable) {
                            null
                        }
                        if (response != null && response.code == 200) {
                            val plain = VidhideCrypto.decryptBody(response.text, ts, nc)
                            val json = plain?.let { runCatching { JSONObject(it) }.getOrNull() }
                            if (json != null && json.optString("status") != "fail") {
                                val sources = json.optJSONArray("sources")
                                if (sources != null) {
                                    for (idx in 0 until sources.length()) {
                                        val item = sources.optJSONObject(idx) ?: continue
                                        val file = item.optString("file")
                                            .takeIf { it.startsWith("http") } ?: continue
                                        val isHls = item.optString("type").equals("hls", true) ||
                                            file.contains(".m3u8")
                                        emitLink(
                                            source = name,
                                            name = name,
                                            url = file,
                                            referer = "$mainUrl/",
                                            quality = qualityFrom(
                                                item.optString("label") + " " + item.optString("size"),
                                            ),
                                            headers = baseHeaders + mapOf("Referer" to "$mainUrl/"),
                                            type = if (isHls) ExtractorLinkType.M3U8 else null,
                                            callback = callback,
                                        )
                                    }
                                }
                            }
                        }
                        return
                    }
                }
            } catch (_: Throwable) {
                // Fall through to the direct m3u8 scan below.
            }
        }

        Regex("""https?://[^"']+?\.m3u8[^"']*""").find(html)?.value?.let { direct ->
            emitLink(name, name, direct, referer ?: mainUrl, Qualities.P720.value, baseHeaders, callback = callback)
        }
    }
}
