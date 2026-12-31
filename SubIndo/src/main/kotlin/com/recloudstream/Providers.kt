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
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/** layarkaca21.pro — WordPress lk21 theme, movie-only catalogue. */
class Layarkaca21Provider : MainAPI() {
    override var mainUrl = "https://layarkaca21.pro"
    override var name = "Layarkaca21"
    override var lang = "id"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Movie)

    override val mainPage = mainPageOf(
        "/terbaru/" to "Terbaru",
        "/film/" to "Film",
        "/genre/action/" to "Action",
        "/genre/horor/" to "Horror",
        "/genre/drama/" to "Drama",
    )

    private suspend fun fetch(url: String): Document = app.get(url, headers = baseHeaders).document

    private fun parseCard(el: Element, base: String): SearchResponse? {
        val href = absUrl(
            el.selectFirst("h3 a")?.attr("href") ?: el.selectFirst("a.lk1-bing")?.attr("href"),
            base,
        ) ?: return null
        val title = stripBoilerplate(
            cleanText(el.selectFirst("h3")?.text()).ifBlank {
                cleanText(el.selectFirst("a.lk1-bing")?.attr("title"))
            },
        ).ifBlank { return null }

        return newMovieSearchResponse(title, href, TvType.Movie) {
            this.posterUrl = pickImage(el.selectFirst("img"), base)
            this.year = yearOf(cleanText(el.selectFirst(".lk1-thn")?.text()))
                ?: yearOf(cleanText(el.selectFirst("small")?.text()))
            this.score = scoreOf(el.selectFirst(".lk1-skor")?.text())
                ?: scoreOf(el.selectFirst("small")?.text())
            this.quality = searchQualityFrom(el.selectFirst(".lk1-pita")?.text())
        }
    }

    private fun parseListing(doc: Document, base: String): List<SearchResponse> {
        val seen = LinkedHashMap<String, SearchResponse>()
        doc.select("article.lk1-sel, article.lk1-rank").forEach { el ->
            val item = parseCard(el, base) ?: return@forEach
            seen.putIfAbsent(item.url, item)
        }
        return seen.values.toList()
    }

    private fun pageUrl(path: String, page: Int): String {
        val base = path.trimEnd('/')
        return if (page <= 1) "$mainUrl$base/" else "$mainUrl$base/page/$page/"
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val doc = fetch(pageUrl(request.data, page))
        return newHomePageResponse(request.name, parseListing(doc, mainUrl), hasNext = page < 100)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        return parseListing(fetch("$mainUrl/?s=$encoded"), mainUrl)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun load(url: String): LoadResponse {
        val doc = fetch(url)
        val rawTitle = cleanText(doc.selectFirst("h1")?.text())
            .ifBlank { cleanText(doc.selectFirst("meta[property=og:title]")?.attr("content")) }
        val caps = doc.select(".lk1-cap span").map { cleanText(it.text()) }.filter { it.isNotBlank() }
        val embed = absUrl(
            doc.selectFirst(".lk1-layar iframe")?.attr("src") ?: doc.selectFirst("iframe")?.attr("src"),
            url,
        )
        val synopsis = cleanText(doc.selectFirst(".lk1-cerita")?.text())
            .ifBlank { cleanText(doc.selectFirst("meta[name=description]")?.attr("content")) }

        return newMovieLoadResponse(stripBoilerplate(rawTitle), url, TvType.Movie, embed ?: url) {
            this.posterUrl = absUrl(doc.selectFirst("meta[property=og:image]")?.attr("content"), url)
            this.plot = synopsis
            this.year = yearOf(rawTitle) ?: yearOf(doc.selectFirst(".lk1-fakta-v")?.text())
            this.score = scoreOf(caps.firstOrNull { it.contains("★") })
            this.duration = numberIn(caps.firstOrNull { it.contains("menit", true) })?.toIntOrNull()
            this.tags = doc.select(".lk1-fakta-b")
                .firstOrNull { cleanText(it.selectFirst(".lk1-fakta-k")?.text()).contains("genre", true) }
                ?.select("a")?.map { cleanText(it.text()) }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean = resolvePlayable(data, mainUrl, subtitleCallback, callback)
}

/** CGVINDO on a bare IP — WordPress "muvipro" theme with `/tv/` and `/eps/` routes. */
class CgvindoProvider : MainAPI() {
    override var mainUrl = "http://178.62.62.73"
    override var name = "CGVINDO"
    override var lang = "id"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "/" to "Terbaru",
        "/tv/" to "Series",
        "/genre/action/" to "Action",
        "/genre/drama/" to "Drama",
        "/genre/horor/" to "Horror",
    )

    private suspend fun fetch(url: String): Document = app.get(url, headers = baseHeaders).document

    private fun kindOf(url: String): TvType = when {
        url.contains("/tv/") || url.contains("/eps/") -> TvType.TvSeries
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
        val poster = pickImage(el.selectFirst("img"), base)
        val year = yearOf(raw)
        val score = scoreOf(el.selectFirst(".gmr-rating-item")?.text())
        val quality = searchQualityFrom(el.selectFirst(".gmr-quality-item a")?.text())

        return if (kindOf(href) == TvType.TvSeries) {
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
        doc.select("article.item, article.item-infinite").forEach { el ->
            val item = parseCard(el, base) ?: return@forEach
            seen.putIfAbsent(item.url, item)
        }
        return seen.values.toList()
    }

    private fun pageUrl(path: String, page: Int): String {
        val base = path.trimEnd('/')
        return if (page <= 1) "$mainUrl$base/" else "$mainUrl$base/page/$page/"
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val doc = fetch(pageUrl(request.data, page))
        return newHomePageResponse(request.name, parseListing(doc, mainUrl), hasNext = page < 40)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        return parseListing(fetch("$mainUrl/?s=$encoded"), mainUrl)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun load(url: String): LoadResponse {
        val doc = fetch(url)
        val rawTitle = cleanText(doc.selectFirst("h1.entry-title")?.text())
            .ifBlank { cleanText(doc.selectFirst("meta[property=og:title]")?.attr("content")) }

        val facts = HashMap<String, String>()
        doc.select(".content-moviedata .gmr-moviedata").forEach { row ->
            val label = cleanText(row.selectFirst("strong")?.text()).trimEnd(':', ' ').lowercase()
            if (label.isNotBlank()) {
                val value = row.clone().also { it.selectFirst("strong")?.remove() }.text()
                facts[label] = cleanText(value).trimStart(':', ' ')
            }
        }

        val poster = absUrl(doc.selectFirst("meta[property=og:image]")?.attr("content"), url)
        val synopsis = doc.select(".entry-content > p").map { cleanText(it.text()) }
            .filter { it.isNotBlank() }.joinToString(" ")
            .ifBlank { cleanText(doc.selectFirst("meta[name=description]")?.attr("content")) }
        val year = facts["tahun"]?.let { yearOf(it) } ?: yearOf(rawTitle)
        val score = scoreOf(doc.selectFirst("[itemprop=ratingValue]")?.text())
            ?: scoreOf(doc.selectFirst(".gmr-rating-item")?.text())

        val episodes = ArrayList<com.lagradost.cloudstream3.Episode>()
        val seen = HashSet<String>()
        doc.select(".gmr-listseries a").forEach { anchor ->
            val href = absUrl(anchor.attr("href"), url) ?: return@forEach
            if (!href.contains("/eps/") || !seen.add(href)) return@forEach
            val label = cleanText(anchor.text())
            if (label.contains("lihat semua episode", true)) return@forEach
            episodes.add(newEpisode(href) { this.name = label.ifBlank { "Episode ${episodes.size + 1}" } })
        }

        val embed = absUrl(
            doc.selectFirst(".gmr-server-wrap iframe")?.attr("src") ?: doc.selectFirst("iframe")?.attr("src"),
            url,
        )

        if (episodes.isNotEmpty()) {
            return newTvSeriesLoadResponse(stripBoilerplate(rawTitle), url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = synopsis
                this.year = year
                this.score = score
            }
        }
        return newMovieLoadResponse(stripBoilerplate(rawTitle), url, TvType.Movie, embed ?: url) {
            this.posterUrl = poster
            this.plot = synopsis
            this.year = year
            this.score = score
            this.duration = numberIn(facts["durasi"])?.toIntOrNull()
            this.tags = doc.select(".gmr-movie-on a[rel='category tag']").map { cleanText(it.text()) }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean = resolvePlayable(data, mainUrl, subtitleCallback, callback)
}

/** bioskopkeren.top — custom theme, JSON-LD metadata, `#bk-pemutar[data-embed]`. */
class BioskopkerenProvider : MainAPI() {
    override var mainUrl = "https://bioskopkeren.top"
    override var name = "BioskopKeren"
    override var lang = "id"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "/" to "Terbaru",
        "/genre/action/" to "Action",
        "/genre/drama/" to "Drama",
        "/genre/horor/" to "Horror",
        "/genre/komedi/" to "Komedi",
    )

    private suspend fun fetch(url: String): Document = app.get(url, headers = baseHeaders).document

    private fun parseCard(el: Element, base: String): SearchResponse? {
        val link = el.selectFirst("a.bk-kartu-tautan") ?: el.selectFirst("a") ?: return null
        val href = absUrl(link.attr("href"), base) ?: return null
        val title = stripBoilerplate(
            cleanText(el.selectFirst(".bk-kartu-judul")?.text()).ifBlank { cleanText(link.attr("title")) },
        ).ifBlank { return null }
        val isSeries = el.selectFirst(".bk-lencana-serial") != null
        val poster = pickImage(el.selectFirst("img"), base)
        val year = yearOf(title) ?: yearOf(el.selectFirst("small")?.text())
        val score = scoreOf(el.selectFirst(".bk-nilai")?.text())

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
                this.quality = searchQualityFrom(el.selectFirst(".bk-lencana")?.text())
            }
        }
    }

    private fun parseListing(doc: Document, base: String): List<SearchResponse> {
        val seen = LinkedHashMap<String, SearchResponse>()
        doc.select("article.bk-kartu").forEach { el ->
            val item = parseCard(el, base) ?: return@forEach
            seen.putIfAbsent(item.url, item)
        }
        return seen.values.toList()
    }

    private fun pageUrl(path: String, page: Int): String {
        val base = path.trimEnd('/')
        return if (page <= 1) "$mainUrl$base/" else "$mainUrl$base/page/$page/"
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val doc = fetch(pageUrl(request.data, page))
        return newHomePageResponse(request.name, parseListing(doc, mainUrl), hasNext = page < 50)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        return parseListing(fetch("$mainUrl/?s=$encoded"), mainUrl)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun load(url: String): LoadResponse {
        val doc = fetch(url)
        val jsonLd = doc.select("script[type=application/ld+json]").firstOrNull()?.data()
        val ld = jsonLd?.let { runCatching { org.json.JSONObject(it) }.getOrNull() }

        val title = stripBoilerplate(
            doc.selectFirst("h1")?.text()
                ?: ld?.optString("name")
                ?: cleanText(doc.selectFirst("meta[property=og:title]")?.attr("content")),
        )
        val year = ld?.optString("datePublished")?.let { yearOf(it) } ?: yearOf(title)
        val poster = absUrl(
            doc.selectFirst("meta[property=og:image]")?.attr("content")
                ?: doc.selectFirst(".bk-detail-poster img")?.attr("src")
                ?: ld?.optString("image"),
            url,
        )
        val synopsis = cleanText(doc.selectFirst(".bk-detail-ringkas")?.text())
            .ifBlank { ld?.optString("description") }

        val iframe = absUrl(
            doc.selectFirst("#bk-pemutar")?.attr("data-embed")
                ?: doc.selectFirst(".bk-pemutar iframe")?.attr("src"),
            url,
        )

        val episodes = ArrayList<com.lagradost.cloudstream3.Episode>()
        val seen = HashSet<String>()
        doc.select(".bk-eps-btn").forEach { anchor ->
            val href = absUrl(anchor.attr("href"), url) ?: return@forEach
            if (!seen.add(href)) return@forEach
            val label = cleanText(anchor.text()).ifBlank { cleanText(anchor.attr("title")) }
            episodes.add(newEpisode(href) { this.name = label.ifBlank { "Episode ${episodes.size + 1}" } })
        }

        if (episodes.isNotEmpty()) {
            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = synopsis
                this.year = year
            }
        }
        return newMovieLoadResponse(title, url, TvType.Movie, iframe ?: url) {
            this.posterUrl = poster
            this.plot = synopsis
            this.year = year
            this.score = scoreOf(doc.selectFirst(".bk-nilai")?.text())
            this.duration = numberIn(doc.selectFirst(".bk-durasi")?.text())?.toIntOrNull()
            this.tags = doc.select(".bk-detail-baris")
                .firstOrNull { cleanText(it.text()).startsWith("Genre", true) }
                ?.select("a")?.map { cleanText(it.text()) }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean = resolvePlayable(data, mainUrl, subtitleCallback, callback)
}
