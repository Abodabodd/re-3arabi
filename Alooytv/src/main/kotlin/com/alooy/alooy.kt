package com.alooy

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Element
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import java.net.URI

class AlooyTvProvider : MainAPI() {
    override var mainUrl = "https://fitnur.com/alooytv"
    override var name = "AlooyTv"
    override val hasMainPage = true
    override var lang = "ar"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.TvSeries, TvType.Movie, TvType.Anime)
    private var actualDomain: String? = null

    private val homepageSections = listOf(
        "/tv-series.html" to "أحدث الحلقات",
        "/genre/ramadan-kleeji-2026.html" to "رمضان خليجي",
        "/genre/ramadan-arabi-2026.html" to "رمضان عربي",
        "/genre/turki.html" to "مسلسلات تركية",
        "/genre/farisi.html" to "مسلسلات فارسية"
    )

    private fun getDocumentHeaders(
        secFetchSite: String = "cross-site"
    ): Map<String, String> = mapOf(
        "sec-ch-ua" to "\"Google Chrome\";v=\"159\", \"Not/A)Brand\";v=\"8\", \"Chromium\";v=\"159\"",
        "sec-ch-ua-mobile" to "?1",
        "sec-ch-ua-platform" to "\"Android\"",
        "upgrade-insecure-requests" to "1",
        "user-agent" to "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.0.0 Mobile Safari/537.36",
        "accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/jxl,image/avif,image/webp,image/apng,*/*;q=0.8,application/signed-exchange;v=b3;q=0.7",
        "sec-fetch-site" to secFetchSite,
        "sec-fetch-mode" to "navigate",
        "sec-fetch-user" to "?1",
        "sec-fetch-dest" to "document",
        "accept-language" to "ar-IQ,ar;q=0.9,en-US;q=0.8,en;q=0.7",
        "priority" to "u=0, i"
    )

    private fun getPosterHeaders(): Map<String, String> =
        getDocumentHeaders(secFetchSite = "none")

    private suspend fun getActualDomain(): String {
        actualDomain?.let { return it }

        return try {
            val doc = app.get(
                mainUrl,
                headers = getDocumentHeaders(secFetchSite = "none")
            ).document

            val targetLink = doc.select("a").firstOrNull {
                val href = it.attr("href")
                it.text().contains("أحدث الحلقات") || href.contains("alooy") || href.contains("ilooy")
            }?.attr("abs:href")

            if (!targetLink.isNullOrBlank()) {
                val uri = URI(targetLink)
                val domain = "${uri.scheme}://${uri.host}"
                actualDomain = domain
                domain
            } else {
                "https://af.ilooytv.cc"
            }
        } catch (e: Exception) {
            "https://af.ilooytv.cc"
        }
    }

    private fun Element.toSearchResult(domain: String): SearchResponse? {
        val a = this.selectFirst(".movie-title h3 a") ?: return null
        val title = a.text().trim()
        val href = a.attr("href")
        val url = if (href.startsWith("http")) href else "$domain/${href.trimStart('/')}"

        val rawPoster = this.selectFirst("img.lazy")?.let {
            it.attr("data-src").ifBlank { it.attr("src") }
        }?.trim()

        val posterUrl = rawPoster?.takeIf { it.isNotBlank() }?.let {
            if (it.startsWith("http")) it else "$domain/${it.trimStart('/')}"
        }

        return newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
            this.posterUrl = posterUrl
            this.posterHeaders = getPosterHeaders()
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1) throw ErrorLoadingException("لا يوجد صفحات إضافية")
        val domain = getActualDomain()
        val items = ArrayList<HomePageList>()
        val parallelResults = kotlinx.coroutines.coroutineScope {
            homepageSections.map { (path, title) ->
                async {
                    try {
                        val fullUrl = "$domain/${path.trimStart('/')}"
                        val doc = app.get(
                            fullUrl,
                            headers = getDocumentHeaders(secFetchSite = "cross-site"),
                            referer = "https://fitnur.com/"
                        ).document
                        val list = doc.select(".movie-container > div").mapNotNull { it.toSearchResult(domain) }
                        if (list.isNotEmpty()) HomePageList(title, list) else null
                    } catch (_: Exception) {
                        null
                    }
                }
            }.awaitAll().filterNotNull()
        }

        items.addAll(parallelResults)
        return newHomePageResponse(items)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val domain = getActualDomain()
        val url = "$domain/search?q=$query"
        return app.get(
            url,
            headers = getDocumentHeaders(secFetchSite = "same-origin"),
            referer = "${domain.trimEnd('/')}/"
        ).document.select(".movie-container > div").mapNotNull {
            it.toSearchResult(domain)
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val domain = getActualDomain()
        val document = app.get(
            url,
            headers = getDocumentHeaders(secFetchSite = "same-origin"),
            referer = "${domain.trimEnd('/')}/"
        ).document

        val title = document.selectFirst("h1")?.text()?.trim() ?: return null
        val poster = document.selectFirst(".tab-content .col-md-3 img")?.attr("abs:src")
        val description = document.selectFirst(".tab-content .col-md-9 p")?.text()?.trim()

        val epElements = document.select(".season a.btn-ep")
        val epUrls = epElements.map { it.attr("abs:href") }.filter { it.isNotBlank() }

        val episodes = epElements.mapNotNull { element ->
            val epName = element.text()
            val epUrl = element.attr("abs:href")
            if (epUrl.isBlank()) return@mapNotNull null

            val otherEpUrl = epUrls.firstOrNull { it != epUrl }
                ?: if (url != epUrl) url else "${domain.trimEnd('/')}/"

            newEpisode("$epUrl|$otherEpUrl") {
                this.name = epName
                this.episode = epName.replace(Regex("[^0-9]"), "").toIntOrNull()
                this.posterUrl = poster
            }
        }.ifEmpty {
            listOf(newEpisode("$url|${domain.trimEnd('/')}/") { name = "مشاهدة الفيلم" })
        }

        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            this.posterUrl = poster
            this.posterHeaders = getPosterHeaders()
            this.plot = description
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val domain = getActualDomain()
        val parts = data.split("|", limit = 2)
        val epUrl = parts[0]
        val epReferer = parts.getOrNull(1)?.takeIf { it.isNotBlank() } ?: "${domain.trimEnd('/')}/"
        val document = app.get(
            epUrl,
            headers = getDocumentHeaders(secFetchSite = "same-origin"),
            referer = epReferer
        ).document

        val currentReferer = try {
            val dataUri = URI(epUrl)
            if (!dataUri.scheme.isNullOrBlank() && !dataUri.host.isNullOrBlank()) {
                "${dataUri.scheme}://${dataUri.host}/"
            } else {
                "${domain.trimEnd('/')}/"
            }
        } catch (_: Exception) {
            "${domain.trimEnd('/')}/"
        }

        var found = false
        document.select("video source").forEach { source ->
            val videoUrl = source.attr("abs:src").ifBlank { source.attr("src") }
            if (videoUrl.isNotBlank()) {
                val videoHost = try {
                    URI(videoUrl).host.orEmpty()
                } catch (_: Exception) {
                    ""
                }

                val requestHeaders = mutableMapOf(
                    "user-agent" to "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.0.0 Mobile Safari/537.36",
                    "sec-ch-ua-platform" to "\"Android\"",
                    "sec-ch-ua" to "\"Google Chrome\";v=\"159\", \"Not/A)Brand\";v=\"8\", \"Chromium\";v=\"159\"",
                    "sec-ch-ua-mobile" to "?1",
                    "accept" to "*/*",
                    "sec-fetch-site" to "cross-site",
                    "sec-fetch-mode" to "no-cors",
                    "sec-fetch-dest" to "video",
                    "sec-fetch-storage-access" to "none",
                    "accept-encoding" to "identity",
                    "accept-language" to "ar-IQ,ar;q=0.9,en-US;q=0.8,en;q=0.7"
                )

                if (videoHost.isNotBlank()) {
                    requestHeaders["host"] = videoHost
                }

                callback.invoke(
                    newExtractorLink(this.name, "AlooyTv Server", videoUrl) {
                        this.referer = currentReferer
                        this.quality = Qualities.Unknown.value
                        this.headers = requestHeaders
                    }
                )
                found = true
            }
        }
        return found
    }
}
