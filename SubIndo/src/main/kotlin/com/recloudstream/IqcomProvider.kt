package com.recloudstream

import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import org.json.JSONObject
import org.jsoup.nodes.Document
import java.net.URLEncoder

/**
 * iq.com (iQIYI international) — `pcw-api.iq.com` feeds plus `em.iq.com` player.
 * Streams are almost always Widevine-protected; when no clear manifest is
 * exposed the provider reports the protected embed so the app can still open it.
 */
class IqcomProvider : MainAPI() {
    override var mainUrl = "https://www.iq.com"
    override var name = "iQ.com"
    override var lang = "id"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    private val apiUrl = "https://pcw-api.iq.com"
    private val embedUrl = "https://em.iq.com/player.html"
    private val deviceId = "abc123"
    private val defaultResId = "19518380412"
    private val homeResIds = listOf(
        "Terbaru" to "19518380412",
        "Trending" to "19518380421",
        "Film" to "19518380413",
        "Series" to "19518380414",
    )

    override val mainPage = mainPageOf(*homeResIds.map { (n, id) -> "/api/res?$id" to n }.toTypedArray())

    private fun httpHeaders(): Map<String, String> = buildMap {
        putAll(baseHeaders)
        put("Referer", "$mainUrl/")
        put("Origin", mainUrl)
    }

    private fun query(vararg pairs: Pair<String, String>): String {
        val base = mutableListOf(
            "langCode" to "en_us",
            "modeCode" to "intl",
            "platformId" to "3",
            "deviceId" to deviceId,
        )
        base.addAll(pairs)
        return base.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, "UTF-8")}" }
    }

    private suspend fun fetchJson(url: String): JSONObject? = runCatching {
        JSONObject(app.get(url, headers = httpHeaders()).text)
    }.getOrNull()

    private fun slugFromSuffix(suffix: String?): String? {
        val value = suffix?.trim().orEmpty()
        if (value.isBlank()) return null
        return value.split("/").lastOrNull { it.isNotBlank() }
    }

    private fun parseCard(item: JSONObject): SearchResponse? {
        val title = cleanText(item.optString("name"))
        if (title.isBlank()) return null
        val albumSuffix = slugFromSuffix(item.optString("albumLocSuffix"))
        val playSuffix = slugFromSuffix(item.optString("playLocSuffix"))
        val href = when {
            albumSuffix != null -> "$mainUrl/album/$albumSuffix?lang=en_us"
            playSuffix != null -> "$mainUrl/play/$playSuffix?lang=en_us"
            else -> return null
        }
        val isSeries = item.optInt("tvCount", 0) > 1 || item.optInt("maxOrder", 0) > 1 || item.optInt("total", 0) > 1
        val poster = item.optString("resWebpPic").ifBlank {
            item.optJSONObject("verticalCleanImage")?.optString("imageUrl").orEmpty()
        }.ifBlank { item.optString("pic") }.ifBlank { item.optString("albumPic") }
        val year = item.optString("publishTime").take(4).toIntOrNull()
        val score = scoreOf(item.optString("score"))

        return if (isSeries) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster.ifBlank { null }
                this.year = year
                this.score = score
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster.ifBlank { null }
                this.year = year
                this.score = score
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val resId = request.data.substringAfterLast('?')
        val url = "$apiUrl/api/res?" + query(
            "resId" to resId,
            "size" to "30",
            "pos" to ((page - 1) * 30).toString(),
            "forbidDegradation" to "False",
            "drmEnabled" to "",
            "filters" to "",
            "pspStatus" to "1",
            "sid" to "${deviceId}_1",
        )
        val json = fetchJson(url) ?: return newHomePageResponse(request.name, emptyList(), hasNext = false)
        val epg = json.optJSONObject("data")?.optJSONArray("epg")
        val items = ArrayList<SearchResponse>()
        if (epg != null) {
            for (i in 0 until epg.length()) {
                epg.optJSONObject(i)?.let { parseCard(it)?.let(items::add) }
            }
        }
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$apiUrl/api/search2?" + query(
            "key" to query,
            "pn" to "1",
            "ps" to "30",
            "intentPn" to "1",
            "intentPs" to "6",
            "chnId" to "0",
            "dataType" to "1;should,2;should",
            "isVip" to "0",
            "pspUid" to "",
            "pspStatus" to "-1",
        )
        val json = fetchJson(url) ?: return emptyList()
        val epg = json.optJSONObject("data")?.optJSONArray("epg") ?: return emptyList()
        val items = ArrayList<SearchResponse>()
        for (i in 0 until epg.length()) {
            epg.optJSONObject(i)?.let { parseCard(it)?.let(items::add) }
        }
        return items
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    /** `/api/v2/episodeListSource/<albumId>` episode feed. */
    private suspend fun fetchEpisodes(albumId: String, total: Int): List<JSONObject> {
        val end = total.coerceIn(1, 500)
        val url = "$apiUrl/api/v2/episodeListSource/$albumId?" + query(
            "startOrder" to "1",
            "endOrder" to end.toString(),
            "isVip" to "0",
        )
        val json = fetchJson(url) ?: return emptyList()
        val data = json.optJSONObject("data")
        val list = data?.optJSONArray("episode") ?: data?.optJSONArray("episodes") ?: return emptyList()
        val out = ArrayList<JSONObject>()
        for (i in 0 until list.length()) list.optJSONObject(i)?.let(out::add)
        return out
    }

    private fun nextState(doc: Document): JSONObject? {
        val raw = doc.selectFirst("script#__NEXT_DATA__")?.data() ?: return null
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        return root.optJSONObject("props")?.let {
            it.optJSONObject("initialState") ?: it.optJSONObject("pageProps")?.optJSONObject("initialState")
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val doc = app.get(url, headers = httpHeaders()).document
        val state = nextState(doc)?.toString().orEmpty()
        val jsonLd = doc.select("script[type=application/ld+json]").firstOrNull()?.data()

        val rawTitle = cleanText(doc.selectFirst("h1")?.text())
            .ifBlank { cleanText(doc.selectFirst("meta[property=og:title]")?.attr("content")) }
        val title = stripBoilerplate(rawTitle)
        val poster = absUrl(doc.selectFirst("meta[property=og:image]")?.attr("content"), url)
        val synopsis = cleanText(doc.selectFirst("meta[name=description]")?.attr("content"))
            .ifBlank { cleanText(jsonLd) }
        val year = yearOf(state) ?: yearOf(rawTitle)
        val albumId = Regex("\"albumId\"\\s*:\\s*\"?(\\d+)\"").find(state)?.groupValues?.getOrNull(1)
        val qipuId = Regex("\"qipuIdStr\"\\s*:\\s*\"([^\"]+)\"").find(state)?.groupValues?.getOrNull(1)
            ?: Regex("\"qipuId\"\\s*:\\s*\"?(\\d+)\"").find(state)?.groupValues?.getOrNull(1)

        if (albumId != null) {
            val total = Regex("\"maxOrder\"\\s*:\\s*(\\d+)").find(state)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
            val eps = fetchEpisodes(albumId, total)
            if (eps.isNotEmpty()) {
                val episodes = eps.map { ep ->
                    val order = ep.optInt("order", 0)
                    val epQipu = ep.optString("qipuIdStr")
                    val suffix = slugFromSuffix(ep.optString("playLocSuffix"))
                    val epPage = if (suffix != null) "$mainUrl/play/$suffix?lang=en_us" else url
                    newEpisode(epPage) {
                        this.name = cleanText(ep.optString("subTitle")).ifBlank {
                            cleanText(ep.optString("name")).ifBlank { "Episode $order" }
                        }
                        this.episode = order
                        this.posterUrl = absUrl(ep.optString("pic"), mainUrl)
                        this.data = "$embedUrl?id=${epQipu.ifBlank { qipuId ?: "" }}"
                    }
                }
                return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                    this.posterUrl = poster
                    this.plot = synopsis
                    this.year = year
                }
            }
        }

        val data = qipuId?.let { "$embedUrl?id=$it" } ?: url
        return newMovieLoadResponse(title, url, TvType.Movie, data) {
            this.posterUrl = poster
            this.plot = synopsis
            this.year = year
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        // em.iq.com serves a DRM-protected player; pass it through so the app can
        // open the embed, and report an upstream m3u8 only if one is reachable.
        if (data.startsWith("http")) {
            return resolveEmbed(data, mainUrl, subtitleCallback, callback)
        }
        return false
    }
}
