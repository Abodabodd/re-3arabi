package com.anime4up

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import org.jsoup.nodes.Element
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.net.URI

@Serializable
data class WatchMediaResponse(
    @SerialName("play") val play: String? = null
)

class Anime4up : MainAPI() {
    override var mainUrl = "https://w1.anime4up.rest"
    override var name = "Anime4Up"
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)
    override var lang = "ar"
    override val hasMainPage = true
    private var savedCookies: String? = null
    private val cfMutex = Mutex()
    private val userAgent = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Mobile Safari/537.36"
    private val megaRegex = Regex("""mega\.(?:nz|co\.nz)/""", RegexOption.IGNORE_CASE)

    private fun log(tag: String, msg: String) {
        println("Anime4upDebug | [$tag] -> $msg")
    }

    private fun buildHeaders(referer: String? = null, customHeaders: Map<String, String>? = null): Map<String, String> {
        val headers = mutableMapOf(
            "User-Agent" to userAgent,
            "Accept-Language" to "ar,en-US;q=0.9",
            "Upgrade-Insecure-Requests" to "1"
        )
        referer?.let { headers["Referer"] = it }
        savedCookies?.let { headers["Cookie"] = it }
        customHeaders?.let { headers.putAll(it) }
        return headers
    }

    private suspend fun safeGet(
        url: String,
        referer: String? = null,
        customHeaders: Map<String, String>? = null
    ): com.lagradost.nicehttp.NiceResponse {
        var currentRequestUrl = url
        var headers = buildHeaders(referer, customHeaders)

        var res = app.get(currentRequestUrl, headers = headers, timeout = 30)
        if (res.code in listOf(403, 503, 429)) {
            cfMutex.withLock {
                val currentCookies = android.webkit.CookieManager.getInstance().getCookie(currentRequestUrl)
                if (currentCookies != null && currentCookies != savedCookies && currentCookies.contains("cf_clearance")) {
                    log("SAFE-GET", "تم حل كلاودفلير مسبقاً، استخدام الكوكيز الجاهزة.")
                    savedCookies = currentCookies
                } else {
                    log("SAFE-GET", "تم اكتشاف حماية (Code: ${res.code}). تشغيل صياد الكوكيز...")
                    val activity = CommonActivity.activity ?: com.lagradost.cloudstream3.CommonActivity.activity

                    if (activity != null) {
                        val solverResult = CloudflareSolver.solve(activity, currentRequestUrl, userAgent)

                        if (solverResult != null) {
                            if (!solverResult.cookies.isNullOrEmpty()) {
                                savedCookies = solverResult.cookies
                                log("SAFE-GET", "تم حفظ الكوكيز بنجاح.")
                            }
                            if (solverResult.finalUrl != currentRequestUrl) {
                                log("DOMAIN-UPDATE", "تم التوجيه إلى: ${solverResult.finalUrl}")
                                try {
                                    val newHost = java.net.URL(solverResult.finalUrl).host
                                    mainUrl = "https://$newHost"
                                } catch (e: Exception) {}
                                currentRequestUrl = solverResult.finalUrl
                            }
                        }
                    }
                }
            }
            headers = buildHeaders(referer, customHeaders)
            res = app.get(currentRequestUrl, headers = headers, timeout = 30)
        }

        return res
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val doc = safeGet(mainUrl).document
        val homePageList = ArrayList<HomePageList>()

        fun getImageUrl(element: Element): String? {
            val img = element.selectFirst("img")
            if (img != null) {
                val src = img.attr("data-image").ifBlank { img.attr("data-src") }.ifBlank { img.attr("src") }
                if (src.isNotBlank()) return src
            }

            val imageContainer = element.selectFirst(".image")
            if (imageContainer != null) {
                val dataSrc = imageContainer.attr("data-src")
                if (dataSrc.isNotBlank()) return dataSrc

                val style = imageContainer.attr("style")
                if (style.contains("url")) {
                    return style.substringAfter("url(").substringBefore(")")
                        .replace("\"", "")
                        .replace("'", "")
                        .replace("&quot;", "")
                }
            }
            return null
        }

        doc.select(".main-widget").forEach { widget ->
            val sectionName = widget.selectFirst(".main-didget-head h3")?.text() ?: "القسم"

            val items = widget.select(".themexblock, .anime-card-container").mapNotNull { element ->
                val title = element.selectFirst("h3")?.text() ?: return@mapNotNull null
                val link = element.selectFirst("a")?.attr("href") ?: return@mapNotNull null

                newAnimeSearchResponse(title, link) {
                    this.posterUrl = getImageUrl(element)
                    this.posterHeaders = buildHeaders()
                }
            }

            if (items.isNotEmpty()) {
                homePageList.add(HomePageList(sectionName, items))
            }
        }

        return newHomePageResponse(homePageList)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/?s=$query"
        val doc = safeGet(url).document

        return doc.select("div.anime-grid div.anime-card-themex").mapNotNull { element ->
            val titleElement = element.selectFirst(".anime-card-title h3 a") ?: return@mapNotNull null
            val title = titleElement.text()
            val href = titleElement.attr("href")

            val img = element.selectFirst("img")
            val posterUrl = img?.attr("data-image")?.ifBlank { img.attr("src") }

            val typeText = element.selectFirst(".anime-card-type")?.text() ?: ""
            val type = if (typeText.contains("Movie", true)) TvType.AnimeMovie else TvType.Anime

            newAnimeSearchResponse(title, href, type) {
                this.posterUrl = posterUrl
                this.posterHeaders = buildHeaders()
            }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        var animeUrl = url
        var animeDoc = safeGet(url).document

        if (url.contains("/episode/")) {
            val parentAnimeLink = animeDoc.selectFirst(".anime-page-link a")?.attr("href")
            if (!parentAnimeLink.isNullOrBlank()) {
                animeUrl = parentAnimeLink
                animeDoc = safeGet(animeUrl).document
            }
        }

        val title = animeDoc.selectFirst("h1.anime-details-title")?.text() ?: "Unknown"
        val poster = animeDoc.selectFirst(".anime-thumbnail img")?.let {
            it.attr("data-image").ifBlank { it.attr("data-src") }.ifBlank { it.attr("src") }
        }
        val plot = animeDoc.selectFirst("p.anime-story")?.text()
        val tags = animeDoc.select("ul.anime-genres li a").map { it.text() }
        val year = animeDoc.select(".anime-info").firstOrNull {
            it.text().contains("بداية العرض")
        }?.text()?.filter { it.isDigit() }?.toIntOrNull()

        val typeText = animeDoc.select(".anime-info").text()
        val type = if (typeText.contains("Movie", true) || typeText.contains("فيلم")) TvType.AnimeMovie else TvType.Anime

        val episodes = mutableListOf<Episode>()

        val firstEpLink = animeDoc.selectFirst(".anime-external-links a.anime-first-ep")?.attr("href")
            ?: animeDoc.selectFirst("#episodesList .themexblock a")?.attr("href")

        if (!firstEpLink.isNullOrBlank()) {
            val epDoc = safeGet(firstEpLink).document
            val sidebarEpisodes = epDoc.select("ul.all-episodes-list li a")

            if (sidebarEpisodes.isNotEmpty()) {
                sidebarEpisodes.forEach { element ->
                    val epUrl = element.attr("href")
                    val epName = element.text().trim()
                    val epNum = epName.replace(Regex("[^0-9]"), "").toIntOrNull()
                    episodes.add(newEpisode(epUrl) {
                        name = epName
                        posterUrl = poster
                        episode = epNum
                    })
                }
            }
        }

        if (episodes.isEmpty()) {
            animeDoc.select("#episodesList .themexblock").forEach { element ->
                val epUrl = element.selectFirst("a")?.attr("href") ?: return@forEach
                val epName = element.selectFirst(".badge.light-soft span")?.text() ?: "Episode"
                val epNum = epName.replace(Regex("[^0-9]"), "").toIntOrNull()
                episodes.add(newEpisode(epUrl) {
                    name = epName
                    posterUrl = poster
                    episode = epNum
                })
            }
        }

        val finalEpisodes = episodes.distinctBy { it.data }.sortedBy { it.episode ?: 0 }

        return newTvSeriesLoadResponse(title, animeUrl, type, finalEpisodes) {
            this.posterUrl = poster
            this.posterHeaders = buildHeaders()
            this.plot = plot
            this.tags = tags
            this.year = year
        }
    }

    @Serializable
    data class Share4maxMirror(@SerialName("link") val link: String?, @SerialName("driver") val driver: String?)

    @Serializable
    data class Share4maxQuality(
        @SerialName("label") val label: String?,
        @SerialName("resolution") val resolution: String?,
        @SerialName("mirrors") val mirrors: List<Share4maxMirror>?
    )

    @Serializable
    data class Share4maxStreamsData(@SerialName("data") val data: List<Share4maxQuality>?)

    @Serializable
    data class Share4maxProps(@SerialName("streams") val streams: Share4maxStreamsData?)

    @Serializable
    data class Share4maxInertiaResponse(@SerialName("props") val props: Share4maxProps?)

    @Serializable
    data class Share4maxInitialPage(@SerialName("version") val version: String?)

    private data class MirrorInfo(val url: String, val driver: String?, val quality: Int)

    private suspend fun processMegabox(url: String, referer: String): List<MirrorInfo> {
        val out = mutableListOf<MirrorInfo>()
        try {
            val soup = safeGet(url, referer = referer).document
            val version = soup.selectFirst("script[data-page=app]")?.html()?.let {
                parseJson<Share4maxInitialPage>(it).version
            } ?: return emptyList()

            val inertiaHeaders = mapOf(
                "X-Inertia" to "true",
                "X-Inertia-Partial-Component" to "files/mirror/video",
                "X-Inertia-Partial-Data" to "streams",
                "X-Inertia-Version" to version,
                "X-Requested-With" to "XMLHttpRequest"
            )
            val json = parseJson<Share4maxInertiaResponse>(
                safeGet(url, referer = referer, customHeaders = inertiaHeaders).text
            )

            json.props?.streams?.data?.forEach { q ->
                val height = q.resolution?.substringAfter('x')?.toIntOrNull()
                    ?: Regex("""(\d{3,4})p""").find(q.label.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
                val quality = height?.let { heightToQuality(it) } ?: Qualities.Unknown.value
                q.mirrors?.forEach { m ->
                    val link = m.link ?: return@forEach
                    out.add(MirrorInfo(if (link.startsWith("//")) "https:$link" else link, m.driver, quality))
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return out
    }

    private fun heightToQuality(h: Int): Int = when {
        h >= 2160 -> Qualities.P2160.value
        h >= 1440 -> Qualities.P1440.value
        h >= 1080 -> Qualities.P1080.value
        h >= 720 -> Qualities.P720.value
        h >= 480 -> Qualities.P480.value
        h >= 360 -> Qualities.P360.value
        else -> Qualities.P240.value
    }

    /**
     * دالة مخصصة لاستخراج السيرفرات الداخلية (VnxPlayer / Anime4up-S1 / S4 / m3u8) والترجمة.
     */
    private suspend fun processVnxPlayer(
        serverUrl: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            val res = safeGet(serverUrl, referer = referer)
            val html = res.text

            val subRegex = Regex("""["']file["']\s*:\s*["']([^"']+\.vtt[^"']*)["']""")
            subRegex.findAll(html).forEach { match ->
                subtitleCallback.invoke(SubtitleFile(lang = "Arabic", url = match.groupValues[1]))
            }

            val streamRegex = Regex("""let\s+streamUrl\s*=\s*["']([^"']+)["']""")
            val streamUrl = streamRegex.find(html)?.groupValues?.get(1) ?: return false

            val playerOrigin = URI(serverUrl).let { "${it.scheme}://${it.host}" }
            val hlsHeaders = mapOf(
                "Referer" to "$playerOrigin/",
                "Origin" to playerOrigin,
                "User-Agent" to userAgent
            )

            val m3u8Text = runCatching {
                app.get(streamUrl, headers = hlsHeaders, timeout = 15).text
            }.getOrNull().orEmpty()

            var foundQualities = false
            if (m3u8Text.contains("#EXT-X-STREAM-INF")) {
                val lines = m3u8Text.lines().map { it.trim() }.filter { it.isNotEmpty() }
                for (i in lines.indices) {
                    val line = lines[i]
                    if (!line.startsWith("#EXT-X-STREAM-INF")) continue
                    val next = lines.getOrNull(i + 1)?.takeIf { !it.startsWith("#") } ?: continue

                    val height = Regex("""RESOLUTION=\d+x(\d+)""").find(line)
                        ?.groupValues?.get(1)?.toIntOrNull()
                    val qualityUrl = if (next.startsWith("http")) next
                    else URI(streamUrl).resolve(next).toString()

                    foundQualities = true
                    callback.invoke(
                        newExtractorLink(
                            source = name,
                            name = "$name (${height?.let { "${it}p" } ?: "Auto"})",
                            url = qualityUrl,
                            type = ExtractorLinkType.M3U8
                        ) {
                            this.referer = "$playerOrigin/"
                            this.quality = height?.let { heightToQuality(it) } ?: Qualities.Unknown.value
                            this.headers = hlsHeaders
                        }
                    )
                }
            }

            if (!foundQualities) {
                callback.invoke(
                    newExtractorLink(
                        source = name,
                        name = "$name (Auto)",
                        url = streamUrl,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = "$playerOrigin/"
                        this.quality = Qualities.Unknown.value
                        this.headers = hlsHeaders
                    }
                )
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val res = safeGet(data)
        val finalUrl = res.url
        val doc = res.document

        val uri = URI(finalUrl)
        val origin = "${uri.scheme}://${uri.host}"
        val endpoint = if (finalUrl.contains("?")) {
            "${finalUrl.substringBefore("?")}?a4sl_media=1"
        } else {
            "${finalUrl.trimEnd('/')}/?a4sl_media=1"
        }

        val episodeId = doc.selectFirst("#ep-comments")?.attr("data-ep")
            ?: Regex("""episodeId\s*=\s*(\d+)""").find(doc.html())?.groupValues?.get(1)

        val seenLinks = java.util.Collections.synchronizedSet(mutableSetOf<String>())
        val semaphore = Semaphore(8)
        suspend fun processSingleLink(
            targetUrl: String,
            serverName: String?,
            quality: Int = 0,
            customReferer: String? = null
        ) {
            if (targetUrl.isBlank() || !seenLinks.add(targetUrl)) return

            val effectiveReferer = customReferer ?: finalUrl

            val qCallback: (ExtractorLink) -> Unit = { link ->
                if (quality > 0 && link.quality <= 0) link.quality = quality
                if (customReferer != null && (link.referer.isNullOrBlank() || link.referer == finalUrl)) {
                    link.referer = customReferer
                }
                callback(link)
            }

            if (megaRegex.containsMatchIn(targetUrl)) {
                try {
                    ArabicMegaNzExtractor().getUrl(targetUrl, effectiveReferer, subtitleCallback, qCallback)
                } catch (e: Exception) {
                    log("MEGA", "Failed on $targetUrl: $e")
                }
                return
            }

            var linkEmitted = false
            val interceptedCallback: (ExtractorLink) -> Unit = { link ->
                linkEmitted = true
                qCallback(link)
            }

            try {
                UniversalExtractor.extract(targetUrl, effectiveReferer, subtitleCallback, interceptedCallback, serverName)
            } catch (e: Exception) {
                log("UNIVERSAL", "Failed on $targetUrl: $e")
            }

            if (!linkEmitted) {
                try {
                    val loaded = loadExtractor(targetUrl, effectiveReferer, subtitleCallback, interceptedCallback)
                    if (loaded) linkEmitted = true
                } catch (e: Exception) {}
            }

            if (!linkEmitted) {
                try {
                    processVnxPlayer(targetUrl, effectiveReferer, subtitleCallback, callback)
                } catch (e: Exception) {}
            }
        }

        supervisorScope {
            val watchTasks = doc.select("ul#episode-servers li[data-watch]").map { li ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        try {
                            val rawWatch = li.attr("data-watch").trim()
                            val serverName = li.selectFirst(".watch-server-name")?.text()?.trim()
                            var serverUrl: String? = null

                            if (rawWatch.startsWith("http://") || rawWatch.startsWith("https://")) {
                                serverUrl = rawWatch
                            } else if (rawWatch.isNotEmpty() && episodeId != null) {
                                val apiHeaders = mapOf(
                                    "Origin" to origin,
                                    "Referer" to finalUrl,
                                    "Accept" to "application/json",
                                    "Content-Type" to "application/x-www-form-urlencoded;charset=UTF-8",
                                    "X-Requested-With" to "XMLHttpRequest",
                                    "User-Agent" to userAgent
                                )

                                val apiRes = app.post(
                                    endpoint,
                                    headers = apiHeaders,
                                    data = mapOf(
                                        "ep" to episodeId,
                                        "kind" to "watch",
                                        "id" to rawWatch
                                    )
                                ).parsedSafe<WatchMediaResponse>()

                                serverUrl = apiRes?.play
                            }

                            if (!serverUrl.isNullOrBlank()) {
                                if (serverUrl.contains("share4max") || serverUrl.contains("megamax")) {
                                    processMegabox(serverUrl, finalUrl).forEach { m ->
                                        processSingleLink(
                                            targetUrl = m.url,
                                            serverName = m.driver ?: serverName,
                                            quality = m.quality,
                                            customReferer = serverUrl // <-- استخدام رابط megamax كـ Referer
                                        )
                                    }
                                } else {
                                    processSingleLink(serverUrl, serverName)
                                }
                            }
                        } catch (e: Exception) {
                            e.printStackTrace()
                        }
                    }
                }
            }

            val downloadTasks = doc.select("div.download-list table.table tbody tr").map { tr ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        try {
                            val downloadLink = tr.selectFirst("td.td-link a")?.attr("href")
                            val serverName = tr.selectFirst("td.td-server .server-name")?.text()?.trim()

                            if (!downloadLink.isNullOrBlank() && downloadLink.startsWith("http")) {
                                processSingleLink(downloadLink, serverName)
                            }
                        } catch (e: Exception) {}
                    }
                }
            }

            (watchTasks + downloadTasks).awaitAll()
        }

        return true
    }
}
