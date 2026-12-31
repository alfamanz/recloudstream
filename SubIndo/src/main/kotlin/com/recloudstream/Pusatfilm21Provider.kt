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
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * Pusatfilm21 — Next.js App Router. Listing cards in `div.card-grid > a`,
 * metadata from JSON-LD, player + seasons from the RSC flight payload
 * (`self.__next_f.push`), embed on `kotakajaib.me`.
 */
class Pusatfilm21Provider : MainAPI() {
    override var mainUrl = "https://new3.pusatfilm21info.com"
    override var name = "Pusatfilm21"
    override var lang = "id"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "/" to "Terbaru",
        "/movie" to "Movie",
        "/series" to "Series",
    )

    private val filterCard = Regex("filter konten", RegexOption.IGNORE_CASE)

    private suspend fun fetch(url: String): Document = app.get(url, headers = baseHeaders).document

    private suspend fun fetchHtml(url: String): String = app.get(url, headers = baseHeaders).text

    private fun parseCard(el: Element, base: String): SearchResponse? {
        val href = absUrl(el.attr("href"), base) ?: return null
        if (filterCard.containsMatchIn(cleanText(el.text()))) return null

        val rawTitle = cleanText(el.selectFirst("h2")?.text().orEmpty().ifBlank {
            el.selectFirst("p")?.text().orEmpty()
        })
        val title = stripBoilerplate(rawTitle.ifBlank { el.selectFirst("img")?.attr("alt").orEmpty() })
        if (title.isBlank()) return null

        val badges = el.select("span").map { cleanText(it.text()) }.filter { it.isNotEmpty() && it.length <= 24 }
        val score = badges.firstOrNull { it.startsWith("★") }?.let { scoreOf(it) }
        val quality = searchQualityFrom(badges.firstOrNull { Regex("^(4K|HD|SD|WEB|BLU|CAM)").containsMatchIn(it) })
        val year = yearOf(rawTitle)
        val poster = pickImage(el.selectFirst("img"), base)
        val isSeries = href.contains("/series/")

        return if (isSeries) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
                this.score = score
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
                this.score = score
                this.quality = quality
            }
        }
    }

    private fun parseListing(doc: Document, base: String): List<SearchResponse> {
        val seen = LinkedHashMap<String, SearchResponse>()
        val cards = doc.select(".card-grid > a")
        if (cards.isNotEmpty()) {
            cards.forEach { el ->
                val item = parseCard(el, base) ?: return@forEach
                seen.putIfAbsent(item.url, item)
            }
            return seen.values.toList()
        }
        // Home `/` renders hero carousels instead of `.card-grid`; cards link straight to
        // `/movie/<slug>` or `/series/<slug>`. Skip the wide logo anchors of the hero banner.
        val simpleLink = Regex("^/(movie|series)/[^/]+$")
        doc.select("a[href]").forEach { el ->
            val raw = el.attr("href")
            val path = (if (raw.startsWith("http")) raw.removePrefix(mainUrl) else raw).substringBefore('?')
            if (!simpleLink.matches(path)) return@forEach
            val img = el.selectFirst("img") ?: return@forEach
            if (img.attr("width") == "440" || img.className().contains("h-20")) return@forEach
            val item = parseCard(el, base) ?: return@forEach
            seen.putIfAbsent(item.url, item)
        }
        return seen.values.toList()
    }

    private fun pageUrl(path: String, page: Int): String {
        val base = path.trimEnd('/')
        return if (page <= 1) "$mainUrl$base" else "$mainUrl$base/page/$page"
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val doc = fetch(pageUrl(request.data, page))
        return newHomePageResponse(request.name, parseListing(doc, mainUrl), hasNext = page < 100)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        return parseListing(fetch("$mainUrl/search?q=$encoded"), mainUrl)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    /** Join `self.__next_f.push([1,"..."])` chunks and return the JSON rows. */
    private fun flightRows(html: String): List<Any> {
        val chunks = Regex("""self\.__next_f\.push\(\[1,"((?:[^"\\]|\\.)*)"\]\)""")
            .findAll(html)
            .mapNotNull { match ->
                runCatching { JSONObject("{\"v\":${JSONObject.quote(match.groupValues[1])}}").optString("v") }
                    .getOrNull()
            }
            .toList()
        val flight = chunks.joinToString("")
        val rows = ArrayList<Any>()
        for (line in flight.split("\n")) {
            val body = line.substringAfter(':', "")
            if (body.isBlank()) continue
            val parsed = runCatching { JSONObject(body) }.getOrNull()
                ?: runCatching { JSONArray(body) }.getOrNull()
                ?: continue
            rows.add(parsed)
        }
        return rows
    }

    private fun walk(value: Any?, visit: (JSONObject) -> Unit, depth: Int = 0) {
        if (value == null || depth > 20) return
        when (value) {
            is JSONObject -> {
                visit(value)
                value.keys().forEach { key -> walk(value.opt(key), visit, depth + 1) }
            }
            is JSONArray -> for (i in 0 until value.length()) walk(value.opt(i), visit, depth + 1)
        }
    }

    private fun findEmbed(rows: List<Any>): String? {
        var found: String? = null
        for (row in rows) {
            walk(row, { obj ->
                if (found == null) {
                    val embed = obj.optString("embedUrl")
                    if (embed.startsWith("http")) found = embed
                }
            })
            if (found != null) break
        }
        return found
    }

    private fun findSeasons(rows: List<Any>): JSONObject? {
        var found: JSONObject? = null
        for (row in rows) {
            walk(row, { obj ->
                if (found == null) {
                    val seasons = obj.optJSONArray("seasons") ?: return@walk
                    if (seasons.length() > 0 && seasons.optJSONObject(0)?.optJSONArray("episodes") != null) {
                        found = obj
                    }
                }
            })
            if (found != null) break
        }
        return found
    }

    /** First meaningful JSON-LD object (skip BreadcrumbList and other metadata blocks). */
    private fun pickJsonLd(doc: Document): JSONObject? {
        val wanted = setOf("Movie", "TVSeries", "TVEpisode")
        for (script in doc.select("script[type=application/ld+json]")) {
            val raw = script.data()
            val candidates = ArrayList<JSONObject>()
            runCatching { JSONObject(raw) }.getOrNull()?.let { candidates.add(it) }
            runCatching { JSONArray(raw) }.getOrNull()?.let { arr ->
                for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { candidates.add(it) }
            }
            val hit = candidates.firstOrNull { it.optString("@type") in wanted }
            if (hit != null) return hit
        }
        return null
    }

    override suspend fun load(url: String): LoadResponse {
        val doc = fetch(url)
        val html = doc.outerHtml()

        val ld = pickJsonLd(doc)

        val rawTitle = ld?.optString("name")?.takeIf { it.isNotBlank() }
            ?: cleanText(doc.selectFirst("meta[property=og:title]")?.attr("content")).takeIf { it.isNotBlank() }
            ?: cleanText(doc.selectFirst("h1")?.text())
        val title = stripBoilerplate(rawTitle)
        val poster = absUrl(
            doc.selectFirst("meta[property=og:image]")?.attr("content") ?: ld?.optString("image"),
            url,
        )
        val synopsis = cleanText(ld?.optString("description")).ifBlank {
            cleanText(doc.selectFirst("meta[name=description]")?.attr("content"))
        }
        val year = yearOf(ld?.optString("datePublished")) ?: yearOf(rawTitle)
        val score = scoreOf(doc.selectFirst("[itemprop=ratingValue]")?.text())

        val rows = runCatching { flightRows(html) }.getOrDefault(emptyList())
        val embed = findEmbed(rows)
        val seriesData = findSeasons(rows)

        if (seriesData != null) {
            val seriesSlug = seriesData.optString("seriesSlug").ifBlank { slugOf(url) ?: "" }
            val episodes = ArrayList<com.lagradost.cloudstream3.Episode>()
            val seasons = seriesData.optJSONArray("seasons") ?: JSONArray()
            for (s in 0 until seasons.length()) {
                val seasonObj = seasons.optJSONObject(s) ?: continue
                val seasonNumber = seasonObj.optInt("number", s + 1)
                val eps = seasonObj.optJSONArray("episodes") ?: continue
                for (e in 0 until eps.length()) {
                    val ep = eps.optJSONObject(e) ?: continue
                    val number = ep.optInt("number", e + 1)
                    val epEmbed = ep.optString("embedUrl")
                    val epUrl = "$mainUrl/series/$seriesSlug/season/$seasonNumber/episode/$number"
                    episodes.add(newEpisode(epUrl) {
                        this.name = ep.optString("name").ifBlank { "S${seasonNumber}E$number" }
                        this.season = seasonNumber
                        this.episode = number
                        this.posterUrl = absUrl(ep.optString("posterUrl"), mainUrl)
                        if (epEmbed.startsWith("http")) this.data = epEmbed
                    })
                }
            }
            if (episodes.isNotEmpty()) {
                return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                    this.posterUrl = poster
                    this.plot = synopsis
                    this.year = year
                    this.score = score
                }
            }
        }

        return newMovieLoadResponse(title, url, TvType.Movie, embed ?: url) {
            this.posterUrl = poster
            this.plot = synopsis
            this.year = year
            this.score = score
            this.duration = numberIn(doc.selectFirst("span.flex.flex-col")?.text())?.toIntOrNull()
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        if (data.startsWith("http") && !data.startsWith(mainUrl)) {
            return resolveEmbed(data, mainUrl, subtitleCallback, callback)
        }
        // Episode URLs need a fresh flight parse to locate that episode's embedUrl.
        val html = runCatching { fetchHtml(data) }.getOrNull() ?: return false
        val rows = runCatching { flightRows(html) }.getOrDefault(emptyList())
        val embed = findEmbed(rows)
        if (embed != null) return resolveEmbed(embed, data, subtitleCallback, callback)
        return resolvePlayable(data, mainUrl, subtitleCallback, callback)
    }
}
