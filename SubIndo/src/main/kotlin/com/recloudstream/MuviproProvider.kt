package com.recloudstream

import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * Shared implementation for WordPress "muvipro" themes: Dutamovie21 and Indomax21.
 * Listing: `article.item-infinite` / `article.item`, detail: `.gmr-server-wrap iframe`
 * (abyssplayer) and `.gmr-listseries a` episode links under `/eps/`.
 */
open class MuviproProvider(
    override var name: String,
    override var mainUrl: String,
    private val homePaths: List<Pair<String, String>> = listOf("/" to "Terbaru"),
    private val customMainPage: (suspend (MainPageRequest) -> HomePageResponse?)? = null,
) : MainAPI() {
    override var lang = "id"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(*homePaths.toTypedArray())

    private fun headers(referer: String? = null): Map<String, String> = buildMap {
        putAll(baseHeaders)
        if (referer != null) put("Referer", referer)
    }

    private suspend fun fetch(url: String): Document =
        app.get(url, headers = headers(mainUrl)).document

    private fun kindOf(url: String): TvType = when {
        url.contains("/tv/") -> TvType.TvSeries
        url.contains("/eps/") -> TvType.TvSeries
        else -> TvType.Movie
    }

    private fun parseCard(el: Element, base: String): SearchResponse? {
        val link = el.selectFirst("h2.entry-title a")
            ?: el.selectFirst("a[itemprop=url]")
            ?: el.selectFirst("a")
            ?: return null
        val href = absUrl(link.attr("href"), base) ?: return null
        val raw = cleanText(link.text()).ifBlank { cleanText(el.selectFirst("h2")?.text()) }
        if (raw.isBlank()) return null
        val title = stripBoilerplate(raw)
        val type = kindOf(href)
        val poster = pickImage(el.selectFirst("img"), base)
        val year = yearOf(raw) ?: yearOf(el.selectFirst("time[itemprop=dateCreated]")?.attr("datetime"))
        val score = scoreOf(el.selectFirst(".gmr-rating-item")?.text())

        return if (type == TvType.TvSeries) {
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
            }
        }
    }

    private fun parseListing(doc: Document, base: String): List<SearchResponse> {
        val out = LinkedHashMap<String, SearchResponse>()
        doc.select("article.item-infinite, article.item, article.item-infinite col-md-20").forEach { el ->
            val item = parseCard(el, base) ?: return@forEach
            out.putIfAbsent(item.url, item)
        }
        return out.values.toList()
    }

    private fun pageUrl(path: String, page: Int): String {
        val base = if (path.endsWith("/")) path.dropLast(1) else path
        return if (page <= 1) "$mainUrl$base/" else "$mainUrl$base/page/$page/"
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        customMainPage?.invoke(request)?.let { return it }
        val doc = fetch(pageUrl(request.data, page))
        val list = parseListing(doc, mainUrl)
        return newHomePageResponse(request.name, list, hasNext = page < 40)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val doc = fetch("$mainUrl/?s=$encoded")
        return parseListing(doc, mainUrl)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    private fun episodeLabel(anchor: Element): String {
        val label = cleanText(anchor.text())
        if (label.isNotBlank()) return label
        return cleanText(anchor.attr("title")).replace(Regex("^Permalink ke\\s*", RegexOption.IGNORE_CASE), "")
    }

    override suspend fun load(url: String): LoadResponse {
        val doc = fetch(url)
        val rawTitle = cleanText(doc.selectFirst("h1.entry-title")?.text())
            .ifBlank { cleanText(doc.selectFirst("meta[property=og:title]")?.attr("content")) }

        val poster = absUrl(doc.selectFirst("meta[property=og:image]")?.attr("content"), url)
        val synopsis = doc.select(".entry-content > p").map { cleanText(it.text()) }
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .ifBlank {
                cleanText(doc.selectFirst("meta[name=description]")?.attr("content"))
            }
        val year = yearOf(rawTitle) ?: yearOf(doc.selectFirst("time[itemprop=dateCreated]")?.attr("datetime"))
        val score = scoreOf(doc.selectFirst("[itemprop=ratingValue]")?.text())
            ?: scoreOf(doc.selectFirst(".gmr-rating-item")?.text())

        // Episode list (series)
        val episodes = ArrayList<Episode>()
        val seen = HashSet<String>()
        doc.select(".gmr-listseries a").forEach { anchor ->
            val href = absUrl(anchor.attr("href"), url) ?: return@forEach
            if (!href.contains("/eps/") || !seen.add(href)) return@forEach
            val label = episodeLabel(anchor)
            if (label.contains("lihat semua episode", true)) return@forEach
            episodes.add(newEpisode(href) { this.name = label.ifBlank { "Episode ${episodes.size + 1}" } })
        }

        val iframe = absUrl(
            doc.selectFirst(".gmr-server-wrap iframe")?.attr("src")
                ?: doc.selectFirst("iframe")?.attr("src"),
            url,
        )

        // Series page without episodes → still expose the page so loadLinks can dig for embeds.
        if (episodes.isNotEmpty()) {
            return newTvSeriesLoadResponse(rawTitle, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = synopsis
                this.year = year
                this.score = score
                this.tags = doc.select(".gmr-movie-on a[rel='category tag']").map { cleanText(it.text()) }
            }
        }

        // Series landing page that only holds a trailer iframe: mark as series with the page itself as episode.
        if (url.contains("/tv/")) {
            val dataUrl = iframe
            return newTvSeriesLoadResponse(rawTitle, url, TvType.TvSeries, listOf(
                newEpisode(dataUrl ?: url) { this.name = rawTitle },
            )) {
                this.posterUrl = poster
                this.plot = synopsis
                this.year = year
                this.score = score
            }
        }

        // Hand the page URL to loadLinks so every server tab (`?player=N`) gets tried,
        // not just the first iframe on the page.
        return newMovieLoadResponse(rawTitle, url, TvType.Movie, url) {
            this.posterUrl = poster
            this.plot = synopsis
            this.year = year
            this.score = score
            this.tags = doc.select(".gmr-movie-on a[rel='category tag']").map { cleanText(it.text()) }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (com.lagradost.cloudstream3.SubtitleFile) -> Unit,
        callback: (com.lagradost.cloudstream3.utils.ExtractorLink) -> Unit,
    ): Boolean = resolvePlayable(data, url = mainUrl, subtitleCallback = subtitleCallback, callback = callback)
}

class Dutamovie21Provider : MuviproProvider(
    name = "Dutamovie21",
    mainUrl = "https://dutamovie21.stream",
    homePaths = listOf(
        "/" to "Terbaru",
        "/tv/" to "Series",
        "/genre/action/" to "Action",
        "/genre/horor/" to "Horror",
    ),
)

class Indomax21Provider : MuviproProvider(
    name = "Indomax21",
    mainUrl = "https://akses19.indomax21.xyz",
    homePaths = listOf(
        "/" to "Terbaru",
        "/category/film/" to "Film",
        "/category/series/" to "Series",
        "/category/action/" to "Action",
    ),
)
