package com.shahid4u

import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder
import java.util.Collections

class Shahid4u : MainAPI() {
    override var mainUrl = "https://shahheed4u.co/"
    override var name = "Shahid4u"
    override val hasMainPage = true
    override var lang = "ar"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override var sequentialMainPage = true
    override var sequentialMainPageDelay = 50L
    override var sequentialMainPageScrollDelay = 50L

    private val logTag = "Shahid4uProvider"
    private val cloudflareKiller by lazy { CloudflareKiller() }
    private val cfInterceptor: Interceptor get() = cloudflareKiller

    companion object {
        private const val TRANSPARENT_PNG_DATA_URI =
            "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR4nGMAAQAABQABDQottAAAAABJRU5ErkJggg=="
        private val BG_URL_REGEX =
            Regex("""url\(\s*['"]?([^'")\s]+)['"]?\s*\)""", RegexOption.IGNORE_CASE)
        private val STREAM_REGEX =
            Regex("""["'](https?:\\?/\\?/[^"'\s]+?\.(?:m3u8|mp4|mkv|mpd)[^"'\s]*)["']""")
    }

    private fun encodeUri(url: String): String {
        return try {
            url.trim().toCharArray().joinToString("") { char ->
                when {
                    char == ' ' -> "%20"
                    char.code <= 127 -> char.toString()
                    else -> URLEncoder.encode(char.toString(), "UTF-8")
                }
            }
        } catch (e: Exception) {
            mainUrl
        }
    }

    private fun buildBrowserHeaders(referer: String? = null): Map<String, String> {
        val safeRef = encodeUri(referer ?: mainUrl)
        return mapOf(
            "User-Agent" to "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/158.0.0.0 Mobile Safari/537.36",
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8",
            "Accept-Language" to "ar-IQ,ar;q=0.9,en-US;q=0.8,en;q=0.7",
            "Referer" to safeRef,
            "Upgrade-Insecure-Requests" to "1",
            "sec-ch-ua" to "\"Chromium\";v=\"158\", \"Not.A/Brand\";v=\"24\", \"Google Chrome\";v=\"158\"",
            "sec-ch-ua-mobile" to "?1",
            "sec-ch-ua-platform" to "\"Android\""
        )
    }

    private fun buildMergedHeaders(url: String, referer: String? = null): Map<String, String> {
        val base = buildBrowserHeaders(referer).toMutableMap()
        return try {
            val cloudHeaders = cloudflareKiller.getCookieHeaders(url).toMultimap()
                .mapValues { entry -> entry.value.joinToString("; ") }
            base.putAll(cloudHeaders)
            base
        } catch (e: Exception) {
            base
        }
    }

    private fun makeAbsoluteUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val p = url.trim()
        return when {
            p.startsWith("http://", true) || p.startsWith("https://", true) -> p
            p.startsWith("//") -> "https:$p"
            p.startsWith("/") -> mainUrl.trimEnd('/') + p
            else -> mainUrl + p
        }
    }

    private suspend fun httpGet(url: String, referer: String? = null): Document {
        val encodedUrl = encodeUri(url)
        val headers = buildMergedHeaders(encodedUrl, referer)
        val safeRef = encodeUri(referer ?: mainUrl)

        val response = app.get(
            encodedUrl,
            referer = safeRef,
            headers = headers,
            interceptor = cfInterceptor
        )

        try {
            val requestedHost = URI(encodedUrl).host
            val finalUri = URI(encodeUri(response.url))
            val mainHost = URI(mainUrl).host

            if (
                !requestedHost.isNullOrBlank() &&
                !finalUri.host.isNullOrBlank() &&
                !mainHost.isNullOrBlank() &&
                requestedHost.equals(mainHost, ignoreCase = true) &&
                !finalUri.host.equals(requestedHost, ignoreCase = true)
            ) {
                mainUrl = "${finalUri.scheme}://${finalUri.authority}/"
                Log.d(logTag, "mainUrl changed due to redirect: $mainUrl")
            }
        } catch (e: Exception) {
            Log.w(logTag, "Failed to process redirect: ${e.message}")
        }

        return response.document
    }

    private fun extractPosterFromElement(el: Element?): String? {
        if (el == null) return null
        val style = el.attr("style")
        val bgUrl = BG_URL_REGEX.find(style)?.groupValues?.get(1)
        if (!bgUrl.isNullOrBlank()) return makeAbsoluteUrl(bgUrl)

        val img = el.selectFirst("img")
        val imgSrc = img?.attr("data-src")?.ifBlank { img.attr("src") }
        return makeAbsoluteUrl(imgSrc)
    }

    
    override val mainPage = mainPageOf(
        "" to "أبرز العروض",
        "category/افلام-اجنبي" to "أفلام أجنبي",
        "category/افلام-عربي" to "أفلام عربي"
        
    )

    private fun parseCard(element: Element): SearchResponse? {
        if (isHiddenOrTrapElement(element)) return null
        val linkElement = if (element.tagName() == "a") {
            element
        } else {
            element.selectFirst("a.show-card, a.show.card, a.glide_post, a")
        } ?: return null

        if (isHiddenOrTrapElement(linkElement)) return null

        val rawHref = linkElement.attr("href").ifBlank { linkElement.absUrl("href") }
        val href = makeAbsoluteUrl(rawHref) ?: return null
        if (href.isBlank() || href.contains("/m/")) return null

        val title = element.selectFirst("p.title, h5.title, .title")?.text()?.trim()
            ?: element.selectFirst("div.card-content")?.text()?.trim()
            ?: element.selectFirst("h3")?.text()?.trim()
            ?: element.selectFirst("img[alt]")?.attr("alt")?.trim()
        if (title.isNullOrBlank()) return null

        val posterUrl = extractPosterFromElement(linkElement)
            ?: extractPosterFromElement(element)
            ?: TRANSPARENT_PNG_DATA_URI

        val isTvSeries = element.selectFirst("span.ep, .ep_num") != null ||
            href.contains("/episode/") ||
            href.contains("/series/") ||
            href.contains("/season/")

        val headers = buildBrowserHeaders()
        return if (isTvSeries) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = posterUrl
                this.posterHeaders = headers
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = posterUrl
                this.posterHeaders = headers
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = mainUrl.trimEnd('/')
        val spec = request.data.trim().trimStart('/')
        if (spec.isEmpty()) {
            val pageUrl = if (page <= 1) "$base/" else "$base/?page=$page"
            val document = httpGet(pageUrl, referer = mainUrl)

            val cards = if (page <= 1) {
                document.select("div.glide li.glide__slide:not(.glide__slide--clone) a.show-card, div.glide li.glide__slide:not(.glide__slide--clone)")
                    .ifEmpty { document.select(".shows-container a.show-card") }
            } else {
                document.select(".shows-container a.show-card, div.shows-container.row div[class*=col-]")
            }

            val items = cards.mapNotNull { parseCard(it) }.distinctBy { it.url }
            val nextTarget = "page=${page + 1}"
            val hasNext = items.isNotEmpty() && (
                document.select("ul.pagination a.page-link[href]").any { it.attr("href").contains(nextTarget) } ||
                    document.selectFirst("ul.pagination li.page-item:last-child:not(.disabled) a.page-link") != null
                )

            return newHomePageResponse(request.name, items, hasNext)
        }
        val categoryUrl = when {
            page <= 1 -> "$base/$spec"
            spec.contains("?") -> "$base/$spec&page=$page"
            else -> "$base/$spec?page=$page"
        }

        val document = httpGet(categoryUrl, referer = mainUrl)
        val cards = document.select(".shows-container a.show-card, .shows-container a.show.card")
            .ifEmpty { document.select("div.shows-container.row div[class*=col-]") }

        val items = cards.mapNotNull { parseCard(it) }.distinctBy { it.url }

        val nextTarget = "page=${page + 1}"
        val hasNext = items.isNotEmpty() && (
            document.select("ul.pagination a.page-link[href]").any { it.attr("href").contains(nextTarget) } ||
                document.selectFirst("ul.pagination li.page-item.active + li.page-item:not(.disabled) a") != null ||
                document.selectFirst("ul.pagination li.page-item:last-child:not(.disabled) a.page-link") != null
            )

        return newHomePageResponse(request.name, items, hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val searchUrl = "${mainUrl}search?s=$encoded"
        return try {
            val document = httpGet(searchUrl, referer = mainUrl)
            document.select("div.shows-container.row div[class*=col-]").mapNotNull { parseCard(it) }
        } catch (e: Exception) {
            emptyList()
        }
    }

    override suspend fun load(url: String): LoadResponse = coroutineScope {
        val document = httpGet(url)
        val headers = buildBrowserHeaders()

        var ldTitle: String? = null
        var ldDesc: String? = null
        var ldImage: String? = null
        var ldSeriesName: String? = null

        document.select("script[type=application/ld+json]").forEach { script ->
            val rawJson = script.data().trim()
            if (rawJson.startsWith("{")) {
                runCatching {
                    val obj = JSONObject(rawJson)
                    val type = obj.optString("@type")
                    if (type == "Movie" || type == "TVEpisode" || type == "TVSeries") {
                        ldTitle = obj.optString("name").takeIf { it.isNotBlank() } ?: ldTitle
                        ldDesc = obj.optString("description").takeIf { it.isNotBlank() } ?: ldDesc
                        ldImage = obj.optString("image").takeIf { it.isNotBlank() } ?: ldImage
                        ldSeriesName = obj.optJSONObject("partOfSeries")
                            ?.optString("name")?.takeIf { it.isNotBlank() } ?: ldSeriesName
                    }
                }
            }
        }

        val rawTitle = document.selectFirst(".info-side h1.title, h1.title, h1")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: ldTitle
            ?: document.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?: document.title().substringBefore(" - شاهد فور يو").trim().ifEmpty { "غير متوفر" }

        val poster = extractPosterFromElement(document.selectFirst(".poster-side .poster"))
            ?: document.selectFirst(".poster-side img")?.attr("src")?.let(::makeAbsoluteUrl)
            ?: document.selectFirst("meta[property=og:image]")?.attr("content")?.let(::makeAbsoluteUrl)
            ?: ldImage?.let(::makeAbsoluteUrl)

        val plot = document.selectFirst(".info-side .description, div.description")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: ldDesc
            ?: document.selectFirst("meta[property=og:description]")?.attr("content")?.trim()
            ?: document.selectFirst("meta[name=description]")?.attr("content")?.trim()

        val yearText = document.selectFirst("a[href*='/release-year/']")?.text()?.trim()
            ?: document.selectFirst("a[href*='/release-year/']")?.attr("href")?.substringAfter("/release-year/")
        val year = yearText?.let { Regex("""\b(19\d{2}|20\d{2})\b""").find(it)?.value?.toIntOrNull() }
            ?: Regex("""\b(19\d{2}|20\d{2})\b""").find(rawTitle)?.value?.toIntOrNull()

        val tags = linkedSetOf<String>().apply {
            document.select("a[href*='/genre/']").forEach { a ->
                a.text().trim().takeIf { it.isNotEmpty() }?.let(::add)
            }
            document.select(".info-side a[href*='/category/']").forEach { a ->
                a.text().trim().takeIf { it.isNotEmpty() }?.let(::add)
            }
            document.select(".qualities a").forEach { a ->
                a.text().trim().takeIf { it.isNotEmpty() }?.let(::add)
            }
        }.toList()

        val actors = mutableListOf<ActorData>().apply {
            val seen = hashSetOf<String>()
            fun collectRole(selector: String, role: String?) {
                document.select(selector).forEach { a ->
                    val personName = a.text().trim()
                    if (personName.isNotEmpty() && seen.add("$role:$personName")) {
                        val imgSrc = a.selectFirst("img")?.attr("src")
                            ?.takeIf { it.isNotBlank() && !it.contains("avatar.png") }
                            ?.let(::makeAbsoluteUrl)
                        add(ActorData(Actor(personName, imgSrc), roleString = role))
                    }
                }
            }
            collectRole(".stuff a[href*='/actor/']", null)
            collectRole(".stuff a[href*='/director/']", "إخراج")
            collectRole(".stuff a[href*='/writer/']", "تأليف")
        }

        val recommendations = document.select("div.glide li.glide__slide:not(.glide__slide--clone)")
            .mapNotNull { parseCard(it) }
            .distinctBy { it.url }

        fun parseEpisodesFromDoc(doc: Document, seasonNum: Int): List<Episode> {
            return doc.select("a.epss[href*='/episode/']").mapNotNull { epEl ->
                val epUrl = makeAbsoluteUrl(epEl.attr("href")) ?: return@mapNotNull null
                val spanNum = epEl.select("span").lastOrNull()?.text()?.trim()?.toIntOrNull()
                val epNum = spanNum ?: Regex("""\d+""").find(epEl.text())?.value?.toIntOrNull()
                val epTitle = if (epNum != null) "الحلقة $epNum" else epEl.text().trim()

                newEpisode(epUrl) {
                    this.name = epTitle
                    this.episode = epNum
                    this.season = seasonNum
                    this.posterUrl = poster
                }
            }
        }

        val seasons = document.select("a.epss[href*='/season/']")
        val currentInlineEpisodes = document.select("a.epss[href*='/episode/']")
        val episodes = ArrayList<Episode>()

        if (seasons.isNotEmpty()) {
            val sem = Semaphore(5)
            val perSeason = seasons.mapIndexed { idx, seasonEl ->
                val seasonUrl = makeAbsoluteUrl(seasonEl.attr("href"))
                val seasonNum = seasonEl.select("span").lastOrNull()?.text()?.trim()?.toIntOrNull()
                    ?: Regex("""\d+""").find(seasonEl.text())?.value?.toIntOrNull()
                    ?: (idx + 1)

                async(Dispatchers.IO) {
                    if (seasonEl.hasClass("active") && currentInlineEpisodes.isNotEmpty()) {
                        parseEpisodesFromDoc(document, seasonNum)
                    } else if (!seasonUrl.isNullOrBlank()) {
                        sem.withPermit {
                            runCatching {
                                val seasonDoc = httpGet(seasonUrl, referer = url)
                                parseEpisodesFromDoc(seasonDoc, seasonNum)
                            }.getOrElse { e ->
                                Log.e(logTag, "Failed to load season $seasonUrl: ${e.message}")
                                emptyList()
                            }
                        }
                    } else {
                        emptyList()
                    }
                }
            }.awaitAll()

            episodes.addAll(perSeason.flatten())
        } else if (currentInlineEpisodes.isNotEmpty()) {
            val activeSeasonNum =
                Regex("""الموسم\s*(\d+)""").find(rawTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 1
            episodes.addAll(parseEpisodesFromDoc(document, activeSeasonNum))
        }

        val sortedEpisodes = episodes
            .distinctBy { it.data }
            .sortedWith(compareBy({ it.season ?: 0 }, { it.episode ?: 0 }))

        val isSeriesPage = sortedEpisodes.isNotEmpty() ||
            url.contains("/series/") ||
            url.contains("/season/") ||
            url.contains("/episode/")

        if (isSeriesPage) {
            val seriesTitle = document.selectFirst("nav.bc a[href*='/series/']")?.text()?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: ldSeriesName
                ?: rawTitle

            newTvSeriesLoadResponse(seriesTitle, url, TvType.TvSeries, sortedEpisodes) {
                this.posterUrl = poster
                this.posterHeaders = headers
                this.plot = plot
                this.year = year
                this.tags = tags
                if (actors.isNotEmpty()) this.actors = actors
                if (recommendations.isNotEmpty()) this.recommendations = recommendations
            }
        } else {
            newMovieLoadResponse(rawTitle, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.posterHeaders = headers
                this.plot = plot
                this.year = year
                this.tags = tags
                if (actors.isNotEmpty()) this.actors = actors
                if (recommendations.isNotEmpty()) this.recommendations = recommendations
            }
        }
    }

    private fun isHiddenOrTrapElement(el: Element): Boolean {
        if (el.hasAttr("data-honeytoken") || el.hasAttr("hidden")) return true
        if (el.attr("aria-hidden").equals("true", ignoreCase = true)) return true
        if (el.attr("tabindex").trim() == "-1") return true
        val style = el.attr("style").lowercase().replace(" ", "")
        return style.contains("display:none") ||
            style.contains("visibility:hidden") ||
            style.contains("opacity:0") ||
            el.hasClass("hidden") ||
            el.hasClass("d-none")
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean = coroutineScope {
        try {
            val rawWatchUrl = data
                .replace("/film/", "/watch/")
                .replace("/episode/", "/watch/")
                .replace("/download/", "/watch/")
                .replace("/season/", "/watch/")
            val watchUrl = encodeUri(makeAbsoluteUrl(rawWatchUrl) ?: rawWatchUrl)

            val ua =
                "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/158.0.0.0 Mobile Safari/537.36"
            val watchHeaders = mapOf(
                "User-Agent" to ua,
                "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                "Accept-Language" to "ar-IQ,ar;q=0.9,en-US;q=0.8,en;q=0.7",
                "Upgrade-Insecure-Requests" to "1",
                "sec-ch-ua" to "\"Chromium\";v=\"158\", \"Not.A/Brand\";v=\"24\", \"Google Chrome\";v=\"158\"",
                "sec-ch-ua-mobile" to "?1",
                "sec-ch-ua-platform" to "\"Android\""
            )

            val allSeenLinks = Collections.synchronizedSet(mutableSetOf<String>())
            val rawCandidates = Collections.synchronizedList(mutableListOf<Pair<String, String?>>())

            fun addCandidate(raw: String?, name: String?) {
                if (raw.isNullOrBlank()) return
                val cleanLink = raw.trim().replace("&amp;", "&")
                val normalized = makeAbsoluteUrl(cleanLink)?.trimEnd('/') ?: return
                if (normalized.startsWith("http") && !normalized.contains("cdn-cgi") && allSeenLinks.add(normalized)) {
                    rawCandidates.add(Pair(normalized, name))
                }
            }

            val watchResp = app.get(watchUrl, headers = watchHeaders, interceptor = cfInterceptor)
            val cookies = watchResp.cookies.toMutableMap()
            val refererUrl = encodeUri(watchResp.url.ifBlank { watchUrl })
            val html = watchResp.text
            val doc = watchResp.document

            val csrfToken = Regex("""csrfToken\s*=\s*["']([^"']+)["']""")
                .find(html)?.groupValues?.get(1)?.trim()
                ?: doc.selectFirst("meta[name=csrf-token]")?.attr("content")?.trim().orEmpty()
            val watchKey = Regex("""watchResolveKey\s*=\s*["']([^"']+)["']""")
                .find(html)?.groupValues?.get(1)?.trim().orEmpty()
            val resolvePath = Regex("""resolveUrl\s*=\s*["']([^"']+)["']""")
                .find(html)?.groupValues?.get(1)?.replace("\\/", "/")?.trim()
                ?: "/watch/resolve"
            val resolveEndpoint = makeAbsoluteUrl(resolvePath) ?: "${mainUrl.trimEnd('/')}/watch/resolve"

            val trapTokens = doc.select("[data-honeytoken][data-token]")
                .mapNotNull { it.attr("data-token").trim().takeIf(String::isNotEmpty) }
                .toHashSet()

            val servers = doc.select("#servers .items_container button.btn-server[data-token]")
                .ifEmpty { doc.select("#servers button.btn-server[data-token]") }
                .filter { btn ->
                    val tok = btn.attr("data-token").trim()
                    tok.isNotEmpty() && !trapTokens.contains(tok) && !isHiddenOrTrapElement(btn)
                }
                .map { it.text().trim().ifBlank { "Server" } to it.attr("data-token").trim() }
                .distinctBy { it.second }

            if (csrfToken.isNotEmpty() && watchKey.isNotEmpty() && servers.isNotEmpty()) {
                val uri = runCatching { URI(refererUrl) }.getOrNull()
                val origin = if (uri != null) "${uri.scheme}://${uri.authority}" else mainUrl.trimEnd('/')
                val postHeaders = mapOf(
                    "User-Agent" to ua,
                    "Accept" to "application/json",
                    "Content-Type" to "application/json",
                    "X-CSRF-TOKEN" to csrfToken,
                    "X-Requested-With" to "XMLHttpRequest",
                    "X-FP-Event-ID" to "",
                    "Origin" to origin,
                    "Referer" to refererUrl,
                    "Sec-Fetch-Site" to "same-origin",
                    "Sec-Fetch-Mode" to "cors",
                    "Sec-Fetch-Dest" to "empty",
                    "sec-ch-ua" to "\"Chromium\";v=\"158\", \"Not.A/Brand\";v=\"24\", \"Google Chrome\";v=\"158\"",
                    "sec-ch-ua-mobile" to "?1",
                    "sec-ch-ua-platform" to "\"Android\""
                )

                val semResolve = Semaphore(4)
                servers.mapIndexed { idx, (sName, sTok) ->
                    async(Dispatchers.IO) {
                        semResolve.withPermit {
                            val elapsed = 2200 + (idx * 500)
                            val body = JSONObject().apply {
                                put("key", watchKey)
                                put("token", sTok)
                                put("human_signal", JSONObject().apply {
                                    put("version", 1)
                                    put("elapsed_ms", elapsed)
                                    put("visible_ms", elapsed)
                                    put("pointer", 3 + idx)
                                    put("click", 1 + idx)
                                    put("touch", 0)
                                    put("scroll", 1)
                                    put("key", 0)
                                })
                            }.toString()

                            val postRes = runCatching {
                                app.post(
                                    resolveEndpoint,
                                    headers = postHeaders,
                                    cookies = cookies,
                                    requestBody = body.toRequestBody("application/json; charset=utf-8".toMediaType()),
                                    interceptor = cfInterceptor
                                )
                            }.getOrNull() ?: return@withPermit

                            val json = runCatching { JSONObject(postRes.text) }.getOrNull() ?: return@withPermit
                            if (!json.optBoolean("ok", false)) return@withPermit

                            val mUrl = makeAbsoluteUrl(json.optString("url")) ?: return@withPermit
                            val mRes = runCatching {
                                app.get(
                                    mUrl,
                                    headers = watchHeaders + ("Referer" to refererUrl),
                                    cookies = cookies,
                                    allowRedirects = false,
                                    interceptor = cfInterceptor
                                )
                            }.getOrNull() ?: return@withPermit

                            if (mRes.code in 301..308) {
                                addCandidate(mRes.headers["Location"], sName)
                            } else {
                                val iframeSrc = mRes.document.select("iframe[src]")
                                    .map { it.absUrl("src").ifBlank { it.attr("src") } }
                                    .firstOrNull { it.isNotBlank() && !it.contains("cdn-cgi") }
                                addCandidate(iframeSrc ?: mUrl, sName)
                            }
                        }
                    }
                }.awaitAll()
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
                        referer = refererUrl,
                        subtitleCallback = subtitleCallback,
                        callback = interceptedCallback,
                        serverName = serverName
                    )
                } catch (e: Exception) {}

                if (!linkEmitted) {
                    val finalUrl = try {
                        app.get(
                            targetUrl,
                            headers = mapOf("Referer" to refererUrl, "User-Agent" to ua),
                            timeout = 8,
                            allowRedirects = true
                        ).url
                    } catch (e: Exception) {
                        targetUrl
                    }

                    if (finalUrl != targetUrl) {
                        try {
                            UniversalExtractor.extract(
                                url = finalUrl,
                                referer = refererUrl,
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
                        loadExtractor(targetUrl, refererUrl, subtitleCallback, interceptedCallback)
                    } catch (e: Exception) {}
                }

                if (!linkEmitted) {
                    try {
                        extractDirect(targetUrl, refererUrl, interceptedCallback)
                    } catch (e: Exception) {}
                }

                return linkEmitted
            }

            val results = candidates.map { pair ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        prepareAndSendParallel(pair.first, pair.second)
                    }
                }
            }.awaitAll()

            results.any { it }
        } catch (e: Exception) {
            Log.e(logTag, "loadLinks error: ${e.message}")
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
            "Origin" to originOf(referer)
        )

        val html = preloaded
            ?: runCatching { app.get(pageUrl, headers = requestHeaders).text }.getOrNull()
            ?: return false

        val nestedIframes = Regex("""<iframe[^>]+src=["']([^"']+)["']""").findAll(html)
            .map { it.groupValues[1] }
            .filter { it.startsWith("http") && !it.contains("google") && !it.contains("cdn-cgi") }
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
                        "Origin" to originOf(referer),
                        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
                    )
                }
            )
        }
        return links.isNotEmpty()
    }

    private fun getDomain(url: String): String =
        Regex("""https?://(?:www\.)?([^/]+)""").find(url)?.groupValues?.get(1) ?: name

    private fun originOf(url: String): String =
        Regex("^(https?://[^/]+)").find(url)?.value ?: url
}
