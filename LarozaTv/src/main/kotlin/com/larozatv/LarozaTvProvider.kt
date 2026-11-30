package com.larozatv

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Element
import java.net.URLEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

class LarozaTvProvider : MainAPI() {
    override var mainUrl = "https://laroza1.skin"
    override var name = "LarozaTv"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val defaultHeaders = mapOf(
        "Referer" to "$mainUrl/",
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    )

    override val mainPage = mainPageOf(
        "$mainUrl/moslslat4.php" to "المسلسلات",
        "$mainUrl/category.php?cat=all_movies_13" to "الأفلام الأجنبية",
        "$mainUrl/category.php?cat=arabic-movies35" to "الأفلام العربية",
        "$mainUrl/newvideos1.php" to "جديد الحلقات"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) request.data
        else request.data + (if (request.data.contains("?")) "&" else "?") + "page=$page"
        val doc = app.get(url, headers = defaultHeaders).document
        val items = doc.select("div.thumbnail").mapNotNull { it.toSearchResult() }
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun quickSearch(query: String): List<SearchResponse>? =
        search(query, 1)?.items

    override suspend fun search(query: String, page: Int): SearchResponseList? = coroutineScope {
        val searchUrl = if (page <= 1) {
            "$mainUrl/search.php?keywords=${query.enc()}"
        } else {
            "$mainUrl/search.php?keywords=${query.enc()}&page=$page"
        }

        val doc = try {
            app.get(searchUrl, headers = defaultHeaders).document
        } catch (e: Exception) {
            return@coroutineScope null
        }
        val items = doc.select("ul.pm-ul-browse-videos > li")
            .mapNotNull { it.toSearchResult() }
            .distinctBy { it.url }
        val hasNext = doc.select("ul.pagination li a").any {
            it.attr("href").contains("page=${page + 1}")
        } || (items.size >= 12) // احتياطياً في حال كانت القائمة مكتملة

        newSearchResponseList(items, hasNext = hasNext)
    }
    override suspend fun search(query: String): List<SearchResponse> {
        return search(query, 1)?.items ?: emptyList()
    }

    override suspend fun load(url: String): LoadResponse? {
        val doc = app.get(url, headers = defaultHeaders).document
        val title = doc.selectFirst("h1")?.text()?.clean()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.clean()
            ?: return null

        val poster = fixUrlNull(
            doc.selectFirst("meta[property=og:image]")?.attr("content")?.clean()
                ?: doc.selectFirst("link[rel=image_src]")?.attr("href")?.clean()
        )

        val plot = doc.selectFirst("[itemprop=description]")?.text()?.clean()
            ?: doc.selectFirst("meta[property=og:description], meta[name=description]")?.attr("content")?.clean()

        val tags = doc.select(".video-tags-wrap a").map { it.text().trim() }
            .filter { it.isNotEmpty() }
            .distinct()

        val year = Regex("\\b(19|20)\\d{2}\\b")
            .find(title + " " + (plot ?: ""))
            ?.value?.toIntOrNull()

        val recommendations = doc.select("#pm-related div.thumbnail").mapNotNull { it.toSearchResult() }
        val episodes = mutableListOf<Episode>()
        val seasonContainers = doc.select(".SeasonsEpisodes")

        if (seasonContainers.isNotEmpty()) {
            seasonContainers.forEach { container ->
                val seasonNum = container.attr("data-serie").toIntOrNull() ?: 1
                container.select("a[href]").forEach { epLink ->
                    val epHref = fixUrlNull(epLink.attr("href")) ?: return@forEach
                    val epText = epLink.select("em").text().trim()
                    val epNum = epText.toIntOrNull()
                        ?: Regex("\\d+").find(epLink.attr("title"))?.value?.toIntOrNull()

                    episodes.add(
                        newEpisode(epHref) {
                            this.name = epLink.attr("title").clean() ?: "الحلقة $epNum"
                            this.season = seasonNum
                            this.episode = epNum
                            this.posterUrl = poster // تعيين بوستر المسلسل للحلقة
                        }
                    )
                }
            }
        } else {
            doc.select("select.episodeoption").forEach { select ->
                val seasonNum = Regex("\\d+").find(select.id())?.value?.toIntOrNull() ?: 1
                select.select("option").forEach { opt ->
                    val epVal = opt.attr("value")
                    if (epVal.isNotBlank() && epVal != "select-ep") {
                        val epHref = fixUrlNull(epVal) ?: return@forEach
                        val epNum = Regex("\\d+").find(opt.text())?.value?.toIntOrNull()
                        episodes.add(
                            newEpisode(epHref) {
                                this.name = opt.text().clean()
                                this.season = seasonNum
                                this.episode = epNum
                                this.posterUrl = poster // تعيين بوستر المسلسل للحلقة
                            }
                        )
                    }
                }
            }
        }

        val distinctEpisodes = episodes.distinctBy { it.data }

        return if (distinctEpisodes.isNotEmpty()) {
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, distinctEpisodes) {
                this.posterUrl = poster
                this.plot = plot
                this.tags = tags
                this.year = year
                this.recommendations = recommendations
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = plot
                this.tags = tags
                this.year = year
                this.recommendations = recommendations
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            val larozaReferer = "$mainUrl/"
            val doc = app.get(data, headers = defaultHeaders).document

            val allSeenLinks = java.util.Collections.synchronizedSet(mutableSetOf<String>())
            val rawCandidates = mutableListOf<Pair<String, String?>>()

            fun addCandidate(raw: String?, name: String?) {
                if (raw.isNullOrBlank()) return
                val cleanLink = raw.trim().replace("&amp;", "&")
                val normalized = fixUrlNull(cleanLink)?.trimEnd('/') ?: return
                if (normalized.startsWith("http") && allSeenLinks.add(normalized)) {
                    rawCandidates.add(Pair(normalized, name))
                }
            }
            doc.select(".WatchList li[data-embed-url]").forEach { li ->
                val serverName = li.selectFirst("strong, a, span")?.text()?.trim()
                    ?: "سيرفر ${li.attr("data-embed-id")}"
                addCandidate(li.attr("data-embed-url"), serverName)
            }
            val playLink = doc.selectFirst("a.xtgo[href], a[href*=play.php]")?.attr("href")
            if (!playLink.isNullOrBlank()) {
                fixUrlNull(playLink)?.let { fullPlayUrl ->
                    try {
                        val playDoc = app.get(fullPlayUrl, referer = larozaReferer, headers = defaultHeaders).document
                        playDoc.select(".WatchList li[data-embed-url]").forEach { li ->
                            val serverName = li.selectFirst("strong, a, span")?.text()?.trim()
                                ?: "سيرفر ${li.attr("data-embed-id")}"
                            addCandidate(li.attr("data-embed-url"), serverName)
                        }
                        playDoc.select("iframe[src]").forEach { frame ->
                            addCandidate(frame.attr("src"), "Iframe Play")
                        }
                    } catch (e: Exception) {}
                }
            }
            doc.select("#video-wrapper iframe[src], #Playerholder iframe[src], iframe[src]").forEach { frame ->
                val src = frame.attr("data-src").ifBlank { frame.attr("src") }
                addCandidate(src, "Iframe Main")
            }
            Regex("""embed_url\s*:\s*["']([^"']+)["']""").find(doc.html())?.let {
                val u = it.groupValues[1].replace("\\/", "/")
                addCandidate(u, "Embed JS")
            }

            val candidates = rawCandidates.toList()
            val semaphore = Semaphore(8)

            suspend fun prepareAndSendParallel(linkRaw: String, serverName: String?): Boolean {
                var targetUrl = linkRaw
                var linkEmitted = false

                val interceptedCallback: (ExtractorLink) -> Unit = { l ->
                    linkEmitted = true
                    callback(l)
                }
                try {
                    UniversalExtractor.extract(
                        url = targetUrl,
                        referer = larozaReferer,
                        subtitleCallback = subtitleCallback,
                        callback = interceptedCallback,
                        serverName = serverName
                    )
                } catch (e: Exception) {}
                if (!linkEmitted) {
                    val finalUrl = try {
                        app.get(
                            targetUrl,
                            headers = mapOf(
                                "Referer" to larozaReferer,
                                "User-Agent" to defaultHeaders["User-Agent"]!!
                            ),
                            timeout = 8,
                            allowRedirects = true
                        ).url
                    } catch (e: Exception) { targetUrl }

                    if (finalUrl != targetUrl) {
                        try {
                            UniversalExtractor.extract(
                                url = finalUrl,
                                referer = larozaReferer,
                                subtitleCallback = subtitleCallback,
                                callback = interceptedCallback,
                                serverName = serverName
                            )
                        } catch (e: Exception) {}
                        targetUrl = finalUrl
                    }
                }
                if (!linkEmitted) {
                    try {
                        loadExtractor(targetUrl, larozaReferer, subtitleCallback, interceptedCallback)
                    } catch (e: Exception) {}
                }
                if (!linkEmitted) {
                    try {
                        extractDirect(targetUrl, larozaReferer, interceptedCallback)
                    } catch (e: Exception) {}
                }

                return linkEmitted
            }
            coroutineScope {
                candidates.map { pair ->
                    async(Dispatchers.IO) {
                        semaphore.withPermit {
                            prepareAndSendParallel(pair.first, pair.second)
                        }
                    }
                }.awaitAll()
            }

            candidates.isNotEmpty()
        } catch (e: Exception) {
            false
        }
    }

    private suspend fun extractDirect(
        pageUrl: String,
        referer: String,
        callback: (ExtractorLink) -> Unit,
        preloaded: String? = null
    ): Boolean {
        val requestHeaders = mapOf(
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
            "Referer" to referer,
            "Origin" to referer.removeSuffix("/")
        )

        val html = preloaded
            ?: runCatching {
                app.get(pageUrl, headers = requestHeaders).text
            }.getOrNull() ?: return false
        val nestedIframes = Regex("""<iframe[^>]+src=["']([^"']+)["']""").findAll(html)
            .map { it.groupValues[1] }
            .filter { it.startsWith("http") && !it.contains("google") }
            .toList()

        for (innerUrl in nestedIframes) {
            if (loadExtractor(innerUrl, referer, {}, callback)) return true
        }
        val links = STREAM_REGEX.findAll(html)
            .map { it.groupValues[1].replace("\\/", "/") }
            .filter { it.startsWith("http") }
            .distinct()
            .toList()

        links.forEach { link ->
            val isM3u8 = link.contains(".m3u8")
            val host = getDomain(pageUrl)
            callback(
                newExtractorLink(
                    source = host,
                    name = "$host " + if (isM3u8) "HLS" else "MP4",
                    url = link,
                    type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.referer = referer
                    this.quality = getQualityFromName(link)
                    this.headers = mapOf(
                        "Referer" to referer,
                        "Origin" to referer.removeSuffix("/"),
                        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
                    )
                }
            )
        }
        return links.isNotEmpty()
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val linkElem = if (this.tagName() == "a") this else this.selectFirst("a[href]")
        val href = fixUrlNull(linkElem?.attr("href") ?: this.attr("href")) ?: return null

        val title = selectFirst("h3")?.text()?.clean()
            ?: attr("title").clean()
            ?: selectFirst(".caption h3 a")?.text()?.clean()
            ?: selectFirst("img[alt]")?.attr("alt")?.clean()
            ?: return null

        val poster = selectFirst("img")?.let { img ->
            img.attr("data-src").ifBlank { img.attr("src") }.substringBefore(" ")
        }

        val isSeries = href.contains("serie", true) ||
                href.contains("moslslat", true) ||
                title.contains("مسلسل")

        val type = if (isSeries) TvType.TvSeries else TvType.Movie

        return if (isSeries) {
            newTvSeriesSearchResponse(title, href, type) { this.posterUrl = fixUrlNull(poster) }
        } else {
            newMovieSearchResponse(title, href, type) { this.posterUrl = fixUrlNull(poster) }
        }
    }

    private fun getDomain(url: String): String {
        return Regex("""https?://(?:www\.)?([^/]+)""").find(url)?.groupValues?.get(1) ?: name
    }

    private fun String?.clean(): String? = this?.trim()?.takeIf { it.isNotBlank() }
    private fun String.enc(): String = URLEncoder.encode(this, "UTF-8")
    private fun originOf(url: String): String = Regex("^(https?://[^/]+)").find(url)?.value ?: url

    companion object {
        private val STREAM_REGEX =
            Regex("""["'](https?:\\?/\\?/[^"'\\s]+?\.(?:m3u8|mp4|mkv|mpd)[^"'\\s]*)["']""")
    }
}
