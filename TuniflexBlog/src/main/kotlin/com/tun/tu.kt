package com.tun

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URLDecoder
import java.util.regex.Pattern

class tunProvider : MainAPI() {
    override var mainUrl = "https://ttunflix.blogspot.com"
    override var name = "TUNFLIX BLOG"
    override val hasMainPage = true
    override var lang = "ar"
    override val hasQuickSearch = true
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries
    )

    private data class BloggerFeed(
        @JsonProperty("feed") val feed: Feed? = null
    )

    private data class Feed(
        @JsonProperty("entry") val entry: List<Entry>? = null
    )

    private data class Entry(
        @JsonProperty("title") val title: Title? = null,
        @JsonProperty("link") val link: List<Link>? = null,
        @JsonProperty("media\$thumbnail") val thumbnail: Thumbnail? = null,
        @JsonProperty("content") val content: Content? = null
    )

    private data class Content(
        @JsonProperty("\$t") val text: String? = null
    )

    private data class Title(
        @JsonProperty("\$t") val text: String? = null
    )

    private data class Link(
        @JsonProperty("rel") val rel: String? = null,
        @JsonProperty("href") val href: String? = null
    )

    private data class Thumbnail(
        @JsonProperty("url") val url: String? = null
    )

    private data class ParsedEpisode(
        val id: Int,
        val title: String,
        val baseURL: String
    )

    private data class SeriesSeasonsInfo(
        val title: String,
        val links: List<String>,
        val names: List<String>
    )

    private fun getPosterFromEntry(entry: Entry): String {
        val thumbUrl = entry.thumbnail?.url
        if (!thumbUrl.isNullOrEmpty()) {
            return thumbUrl.replace("/s72-c/", "/w400/")
        }

        val htmlContent = entry.content?.text ?: return ""
        val matcher = Pattern.compile("""<img[^>]+src=["']([^"']+)["']""").matcher(htmlContent)
        if (matcher.find()) {
            val extractedUrl = matcher.group(1) ?: ""
            if (!extractedUrl.contains("ytimg.com") && !extractedUrl.contains("youtube.com")) {
                return extractedUrl
            }
        }
        return ""
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val url = "$mainUrl/feeds/posts/default?alt=json&max-results=30"
        val response = app.get(url).parsed<BloggerFeed>()
        val entries = response.feed?.entry ?: return null

        val homeItems = entries.mapNotNull { entry ->
            val title = entry.title?.text ?: return@mapNotNull null
            val postUrl = entry.link?.find { it.rel == "alternate" }?.href ?: return@mapNotNull null
            val posterUrl = getPosterFromEntry(entry)

            val isSeries = isSeriesTitle(title)
            val type = if (isSeries) TvType.TvSeries else TvType.Movie

            if (isSeries) {
                newTvSeriesSearchResponse(title, postUrl, type) {
                    this.posterUrl = posterUrl
                }
            } else {
                newMovieSearchResponse(title, postUrl, type) {
                    this.posterUrl = posterUrl
                }
            }
        }

        return newHomePageResponse("آخر الإضافات", homeItems)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val searchUrl = "$mainUrl/feeds/posts/default?alt=json&q=${encodeUrl(query)}&max-results=20"
        val response = app.get(searchUrl).parsed<BloggerFeed>()
        val entries = response.feed?.entry ?: return emptyList()

        return entries.mapNotNull { entry ->
            val title = entry.title?.text ?: return@mapNotNull null
            val postUrl = entry.link?.find { it.rel == "alternate" }?.href ?: return@mapNotNull null
            val posterUrl = getPosterFromEntry(entry)

            val isSeries = isSeriesTitle(title)
            val type = if (isSeries) TvType.TvSeries else TvType.Movie

            if (isSeries) {
                newTvSeriesSearchResponse(title, postUrl, type) {
                    this.posterUrl = posterUrl
                }
            } else {
                newMovieSearchResponse(title, postUrl, type) {
                    this.posterUrl = posterUrl
                }
            }
        }
    }

    private fun isSeriesTitle(title: String): Boolean {
        return title.contains("مسلسل", ignoreCase = true) ||
                title.contains("Season", ignoreCase = true) ||
                title.contains("Saison", ignoreCase = true) ||
                title.contains(" s ", ignoreCase = true) ||
                Regex("""\bs0?\d+\b""", RegexOption.IGNORE_CASE).containsMatchIn(title)
    }

    private fun getUrlFingerprint(url: String): String {
        var u = url.lowercase()
            .replace(Regex("^https?://"), "")
            .replace("www.", "")
            .substringBefore("?")
            .substringBefore("#")
        repeat(2) {
            try {
                u = URLDecoder.decode(u, "UTF-8")
            } catch (_: Exception) {
            }
        }
        return u.replace(Regex("[^a-z0-9]"), "")
    }

    private fun extractSeriesSeasons(html: String, currentUrl: String): SeriesSeasonsInfo? {
        val currentFp = getUrlFingerprint(currentUrl)
        val arrayMatch = Regex("""const\s+allSeriesData\s*=\s*\[(.*?)\]\s*;""", RegexOption.DOT_MATCHES_ALL)
            .find(html) ?: return null

        val blockRegex = Regex("""\{[^{}]*?links\s*:\s*\[[^\]]*\][^{}]*?\}""", RegexOption.DOT_MATCHES_ALL)
        for (match in blockRegex.findAll(arrayMatch.groupValues[1])) {
            val block = match.value
            val linksText = Regex("""links\s*:\s*\[([^\]]*)\]""", RegexOption.DOT_MATCHES_ALL)
                .find(block)?.groupValues?.get(1) ?: continue
            val links = Regex("""["']([^"']+)["']""").findAll(linksText)
                .map { it.groupValues[1].trim() }
                .filter { it.startsWith("http") }
                .toList()

            if (links.any { getUrlFingerprint(it) == currentFp }) {
                val title = Regex("""title\s*:\s*["']([^"']+)["']""")
                    .find(block)?.groupValues?.get(1)?.trim() ?: ""
                val namesText = Regex("""names\s*:\s*\[([^\]]*)\]""", RegexOption.DOT_MATCHES_ALL)
                    .find(block)?.groupValues?.get(1) ?: ""
                val names = Regex("""["']([^"']+)["']""").findAll(namesText)
                    .map { it.groupValues[1].trim() }
                    .toList()
                return SeriesSeasonsInfo(title, links, names)
            }
        }
        return null
    }

    private fun extractPlot(doc: Document): String? {
        val storyEl = doc.selectFirst(".story-content")?.clone()
        if (storyEl != null) {
            storyEl.select(".story-title-inline").remove()
            val text = storyEl.text().replace(Regex("""\s+"""), " ").trim()
            if (text.isNotEmpty()) return text
        }
        val ogDesc = doc.selectFirst("meta[property=\"og:description\"]")?.attr("content")?.trim()
        return ogDesc?.takeIf { it.isNotEmpty() }
    }

    private suspend fun fetchPlayerHtml(postDoc: Document, postUrl: String): Pair<Document, String>? {
        var targetPlayerUrl = if (postUrl.contains("/p/")) {
            postUrl
        } else {
            val linkElement = postDoc.selectFirst(".post-body a[href*=\"/p/\"]")
                ?: postDoc.selectFirst("a[href*=\"/p/\"]:not([href*=\"about-us\"]):not([href*=\"dmca\"])")
            linkElement?.attr("href") ?: ""
        }

        if (targetPlayerUrl.startsWith("/")) {
            targetPlayerUrl = mainUrl + targetPlayerUrl
        }

        targetPlayerUrl = targetPlayerUrl
            .replace("playertunflix.blogspot.com", "tunflixmovie.blogspot.com")
            .replace("tunfliix.blogspot.com", "tunflixmovie.blogspot.com")

        if (targetPlayerUrl.isEmpty()) return null

        val playerDoc = app.get(targetPlayerUrl).document
        return playerDoc to playerDoc.html()
    }

    override suspend fun load(url: String): LoadResponse? {
        val doc = app.get(url).document
        val fullHtml = doc.html()
        val title = doc.selectFirst("h1.entry-title")?.text()?.trim() ?: doc.title()
        val poster = doc.selectFirst("meta[property=\"og:image\"]")?.attr("content")
        val plot = extractPlot(doc)
        val seriesSeasons = extractSeriesSeasons(fullHtml, url)
        val isSeriesCollection = seriesSeasons != null && (
                isSeriesTitle(title) ||
                seriesSeasons.title.contains("مواسم", ignoreCase = true) ||
                seriesSeasons.title.contains("مسلسل", ignoreCase = true) ||
                seriesSeasons.title.contains("أجزاء مسلسل", ignoreCase = true)
        )

        if (isSeriesCollection && seriesSeasons != null && seriesSeasons.links.size > 1) {
            val currentFp = getUrlFingerprint(url)
            val allEpisodes = mutableListOf<Episode>()

            for ((seasonIdx, seasonUrl) in seriesSeasons.links.withIndex()) {
                val seasonNum = seasonIdx + 1
                try {
                    val sDoc = if (getUrlFingerprint(seasonUrl) == currentFp) doc else app.get(seasonUrl).document
                    val sPoster = sDoc.selectFirst("meta[property=\"og:image\"]")?.attr("content") ?: poster
                    val (_, sPlayerHtml) = fetchPlayerHtml(sDoc, seasonUrl) ?: continue
                    val eps = parseEpisodesFlexible(sPlayerHtml)
                    for (ep in eps) {
                        allEpisodes.add(
                            newEpisode(ep.baseURL) {
                                this.name = ep.title
                                this.episode = ep.id
                                this.season = seasonNum
                                this.posterUrl = sPoster
                            }
                        )
                    }
                } catch (_: Exception) {
                }
            }

            if (allEpisodes.isNotEmpty()) {
                val mainSeriesTitle = seriesSeasons.title
                    .replace("جميع مواسم مسلسل", "")
                    .replace("جميع أجزاء مسلسل", "")
                    .replace("مواسم", "")
                    .trim()
                    .ifBlank { title }

                return newTvSeriesLoadResponse(mainSeriesTitle, url, TvType.TvSeries, allEpisodes) {
                    this.posterUrl = poster
                    this.plot = plot
                }
            }
        }

        val (playerDoc, htmlContent) = fetchPlayerHtml(doc, url) ?: return null
        val episodesList = parseEpisodesFlexible(htmlContent)
        val isSeries = isSeriesTitle(title) || episodesList.size > 1

        if (episodesList.isNotEmpty()) {
            if (isSeries) {
                val episodeResponses = episodesList.map { ep ->
                    newEpisode(ep.baseURL) {
                        this.name = ep.title
                        this.episode = ep.id
                        this.season = 1
                        this.posterUrl = poster
                    }
                }
                return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodeResponses) {
                    this.posterUrl = poster
                    this.plot = plot
                }
            } else {
                val firstEp = episodesList.first()
                return newMovieLoadResponse(title, url, TvType.Movie, firstEp.baseURL) {
                    this.posterUrl = poster
                    this.plot = plot
                }
            }
        }
        val workerMatch = Regex("""(?:const|let|var)\s+WORKER\s*=\s*["']([^"']+)["']""").find(htmlContent)
        if (workerMatch != null) {
            val workerUrl = workerMatch.groupValues[1].trim().trimEnd('/')
            return newMovieLoadResponse(title, url, TvType.Movie, "tfworker:$workerUrl") {
                this.posterUrl = poster
                this.plot = plot
            }
        }
        val directVideoUrl = playerDoc.selectFirst("video")?.attr("src") ?: ""
        if (directVideoUrl.isNotEmpty()) {
            return newMovieLoadResponse(title, url, TvType.Movie, directVideoUrl) {
                this.posterUrl = poster
                this.plot = plot
            }
        }

        return null
    }

    private fun parseEpisodesFlexible(htmlContent: String): List<ParsedEpisode> {
        val list = mutableListOf<ParsedEpisode>()

        val blockPattern = Pattern.compile("""\{[^{}]*?(?:"baseURL"|'baseURL'|baseURL)\s*:[^{}]*?\}""", Pattern.DOTALL)
        val blockMatcher = blockPattern.matcher(htmlContent)

        while (blockMatcher.find()) {
            val block = blockMatcher.group()
            val idMatcher = Pattern.compile("""(?:"id"|'id'|id)\s*:\s*(\d+)""").matcher(block)
            val titleMatcher = Pattern.compile("""(?:"title"|'title'|title)\s*:\s*["']([^"']+)["']""").matcher(block)
            val urlMatcher = Pattern.compile("""(?:"baseURL"|'baseURL'|baseURL)\s*:\s*["']([^"']+)["']""").matcher(block)

            if (idMatcher.find() && titleMatcher.find() && urlMatcher.find()) {
                val id = idMatcher.group(1)?.toIntOrNull() ?: continue
                val title = titleMatcher.group(1) ?: ""
                val baseURL = urlMatcher.group(1) ?: ""
                list.add(ParsedEpisode(id, title, baseURL))
            }
        }

        if (list.isEmpty()) {
            val doc = Jsoup.parse(htmlContent)
            val embedElements = doc.select("[data-embed-url]")
            for (element in embedElements) {
                val embedUrl = element.attr("data-embed-url") ?: continue
                if (embedUrl.isNotEmpty()) {
                    val id = element.attr("data-embed-id").toIntOrNull() ?: (list.size + 1)
                    var epTitle = element.text().trim()
                    if (epTitle.isEmpty()) {
                        epTitle = "الحلقة $id"
                    }
                    list.add(ParsedEpisode(id, epTitle, embedUrl))
                }
            }
        }

        if (list.isEmpty()) {
            val wixPattern = Pattern.compile("""https://video\.wixstatic\.com/video/[^\s"\'`>]+""")
            val wixMatcher = wixPattern.matcher(htmlContent)
            val wixUrls = mutableListOf<String>()

            while (wixMatcher.find()) {
                wixUrls.add(wixMatcher.group())
            }

            val uniqueUrls = wixUrls.distinctBy { it.split("?")[0] }

            uniqueUrls.forEachIndexed { index, url ->
                list.add(ParsedEpisode(index + 1, "الحلقة ${index + 1}", url))
            }
        }

        return list
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (data.startsWith("tfworker:")) {
            val workerUrl = data.removePrefix("tfworker:").trimEnd('/')
            val workerHeaders = mapOf(
                "Origin" to "https://tunflixmovie.blogspot.com",
                "Referer" to "https://tunflixmovie.blogspot.com/",
                "Cache-Control" to "no-store"
            )
            val tokenJson = app.get("$workerUrl/token", headers = workerHeaders).text
            val token = Regex(""""token"\s*:\s*"([^"]+)"""").find(tokenJson)?.groupValues?.get(1)
            val ts = Regex(""""ts"\s*:\s*"?([^",}]+)"?""").find(tokenJson)?.groupValues?.get(1)?.trim()

            if (!token.isNullOrBlank() && !ts.isNullOrBlank()) {
                val proxyUrl = "$workerUrl/play?t=${encodeUrl(token)}&ts=$ts"
                val directUrl = "$proxyUrl&direct=1"

                callback.invoke(
                    newExtractorLink(
                        source = this.name,
                        name = "${this.name} - Direct",
                        url = directUrl,
                    ) {
                        referer = ""
                        quality = getQualityFromName("720p")
                    }
                )
                callback.invoke(
                    newExtractorLink(
                        source = this.name,
                        name = "${this.name} - Proxy",
                        url = proxyUrl,
                    ) {
                        referer = "https://tunflixmovie.blogspot.com/"
                        quality = getQualityFromName("720p")
                    }
                )
                return true
            }
            return false
        }

        if (data.contains("wixstatic.com")) {
            var cleanBaseUrl = data
            val regex = "/(1080p|720p|480p|360p)/mp4/file\\.mp4\\??.*".toRegex()
            cleanBaseUrl = cleanBaseUrl.replace(regex, "/")
            if (!cleanBaseUrl.endsWith("/")) {
                cleanBaseUrl += "/"
            }
            val qualities = listOf("1080p", "720p", "480p", "360p")
            val availableLinks = coroutineScope {
                qualities.map { q ->
                    async {
                        val videoUrl = "${cleanBaseUrl}${q}/mp4/file.mp4?fileUsed=false"
                        val ok = try {
                            val res = app.head(videoUrl)
                            res.code in 200..299
                        } catch (_: Exception) {
                            false
                        }
                        if (ok) q to videoUrl else null
                    }
                }.awaitAll().filterNotNull()
            }

            if (availableLinks.isNotEmpty()) {
                for ((q, videoUrl) in availableLinks) {
                    callback.invoke(
                        newExtractorLink(
                            source = this.name,
                            name = "${this.name} - $q",
                            url = videoUrl,
                        ) {
                            referer = ""
                            quality = getQualityFromName(q)
                        }
                    )
                }
            } else {
                val q = Regex("""/(1080p|720p|480p|360p)/""").find(data)?.groupValues?.get(1) ?: "720p"
                callback.invoke(
                    newExtractorLink(
                        source = this.name,
                        name = "${this.name} - $q",
                        url = data,
                    ) {
                        referer = ""
                        quality = getQualityFromName(q)
                    }
                )
            }
        } else {
            val guessedQuality = when {
                data.contains("1080p") -> "1080p"
                data.contains("720p") -> "720p"
                data.contains("480p") -> "480p"
                data.contains("360p") -> "360p"
                else -> "720p"
            }
            callback.invoke(
                newExtractorLink(
                    source = this.name,
                    name = "${this.name} - $guessedQuality",
                    url = data,
                ) {
                    referer = ""
                    quality = getQualityFromName(guessedQuality)
                }
            )
        }
        return true
    }

    private fun encodeUrl(url: String): String {
        return java.net.URLEncoder.encode(url, "UTF-8")
    }
}
