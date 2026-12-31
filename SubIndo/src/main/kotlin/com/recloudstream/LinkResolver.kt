package com.recloudstream

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.Qualities

/**
 * Resolve an embed/page URL into playable links.
 *
 * Strategy, mirroring the Node backend's `extract` step:
 * 1. If the target host has a custom extractor, use it.
 * 2. Otherwise ask CloudStream's registered extractors (`loadExtractor`).
 * 3. If nothing matched, fetch the page, pull the first iframe/`data-embed`
 *    and recurse (bounded depth), so nested players still resolve.
 */
suspend fun resolveEmbed(
    target: String,
    referer: String?,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit,
    depth: Int = 0,
): Boolean {
    if (depth > 2) return false
    val url = if (target.startsWith("//")) "https:$target" else target
    val host = runCatching { java.net.URL(url).host.lowercase() }.getOrNull() ?: return false

    val produced = ArrayList<ExtractorLink>()
    val collector: (ExtractorLink) -> Unit = { link ->
        if (link.url.isNotBlank()) {
            produced.add(link)
            callback(link)
        }
    }

    try {
        when {
            host.endsWith("putarin.biz") || host.endsWith("putarin.xyz") || host.endsWith("putarin.com") ->
                PutarinExtractor().getUrl(url, referer, subtitleCallback, collector)

            host.endsWith("kotakajaib.me") ->
                KotakajaibExtractor().getUrl(url, referer, subtitleCallback, collector)

            host.contains("abyssplayer") ->
                AbyssPlayerExtractor().getUrl(url, referer, subtitleCallback, collector)

            host.contains("superplayer") ->
                SuperplayerExtractor().getUrl(url, referer, subtitleCallback, collector)

            host.endsWith("vidhide.org") ->
                VidhideOrgExtractor().getUrl(url, referer, subtitleCallback, collector)

            host.endsWith("embedpyrox.xyz") ->
                EmbedpyroxExtractor().getUrl(url, referer, subtitleCallback, collector)

            host.endsWith("vidhigh-stream.com") || host.endsWith("vidhigh-embed.com") ||
                host.endsWith("vidhigh-player.com") || host.endsWith("ryderjet.com") ||
                host.endsWith("imaxstreams.com") || host.endsWith("morencius.com") ->
                VidhighExtractor().getUrl(url, referer, subtitleCallback, collector)

            else -> {
                if (loadExtractor(url, referer, subtitleCallback, collector)) return true
                // Fall back to digging for a nested iframe on the page.
                val html = runCatching { app.get(url, headers = baseHeaders + mapOf("Referer" to (referer ?: ""))).text }
                    .getOrNull() ?: return false
                val nested = Regex("""(?i)<iframe[^>]+src=["']([^"']+)["']""").find(html)?.groupValues?.getOrNull(1)
                    ?: Regex("""(?i)data-embed=["']([^"']+)["']""").find(html)?.groupValues?.getOrNull(1)
                if (nested != null) {
                    val next = absUrl(nested, url) ?: return false
                    return resolveEmbed(next, url, subtitleCallback, callback, depth + 1)
                }
                // Last resort: a bare m3u8 in the page source.
                Regex("""https?://[^"'\\\s]+\.m3u8[^"'\\\s]*""").find(html)?.value?.let { direct ->
                    emitLink("Web", host, direct, url, Qualities.P720.value, baseHeaders, callback = collector)
                }
            }
        }
    } catch (e: Throwable) {
        if (produced.isEmpty()) return false
    }
    return produced.isNotEmpty()
}

/**
 * Entry point used by providers' `loadLinks`. `data` is either an embed URL
 * (already extracted from a detail page) or a plain page URL that still
 * contains the player iframe.
 */
suspend fun resolvePlayable(
    data: String,
    url: String,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit,
): Boolean {
    val isDirect = !data.contains(url.substringAfter("://").substringBefore("/"))
    if (isDirect) {
        return resolveEmbed(data, url, subtitleCallback, callback)
    }

    val doc = runCatching { app.get(data, headers = baseHeaders).document }.getOrNull() ?: return false
    val candidates = LinkedHashSet<String>()
    doc.select("iframe[src], #bk-pemutar[data-embed], [data-embed]").forEach { el ->
        val raw = el.attr("data-embed").ifBlank { el.attr("src") }
        absUrl(raw, data)?.let { candidates.add(it) }
    }
    if (candidates.isEmpty()) {
        doc.select("a[href]").forEach { a ->
            val href = a.attr("href")
            if (href.contains("/embed/") || href.contains("player")) {
                absUrl(href, data)?.let { candidates.add(it) }
            }
        }
    }

    var ok = false
    for (target in candidates) {
        if (resolveEmbed(target, data, subtitleCallback, callback)) ok = true
    }
    return ok
}
