package com.dung

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*

class DonghuaArabic : MainAPI() {
    override var mainUrl = "https://www.donghuarabic.com"
    override var name = "DonghuaArabic"
    override val hasMainPage = true
    override var lang = "ar"
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    private val userAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"

    private var cachedSbUrl: String? = null
    private var cachedSbKey: String? = null

    private suspend fun getSupabaseConfig(): Pair<String, String> {
        if (cachedSbUrl != null && cachedSbKey != null) {
            return cachedSbUrl!! to cachedSbKey!!
        }

        val homeHtml = app.get(mainUrl, headers = mapOf("User-Agent" to userAgent)).text
        val jsPathMatch = Regex("""/assets/(index-[^"']+\.js)""").find(homeHtml)
        val jsPath = jsPathMatch?.let { "/assets/${it.groupValues[1]}" } ?: "/assets/index-BN7-H01_.js"

        val jsText = app.get("$mainUrl$jsPath", headers = mapOf("User-Agent" to userAgent)).text
        val sbUrl = Regex("""https://[a-zA-Z0-9-]+\.supabase\.co""").find(jsText)?.value
            ?: throw ErrorLoadingException("لم يتم العثور على رابط Supabase")
        val sbKey = Regex("""eyJ[a-zA-Z0-9_-]+\.[a-zA-Z0-9_-]+\.[a-zA-Z0-9_-]+""").find(jsText)?.value
            ?: throw ErrorLoadingException("لم يتم العثور على مفتاح Supabase")

        cachedSbUrl = sbUrl
        cachedSbKey = sbKey
        return sbUrl to sbKey
    }

    private suspend fun sbHeaders(): Map<String, String> {
        val (_, key) = getSupabaseConfig()
        return mapOf(
            "apikey" to key,
            "Authorization" to "Bearer $key",
            "User-Agent" to userAgent
        )
    }

    override val mainPage = mainPageOf(
        "latest" to "أحدث الأعمال",
        "popular" to "الأعمال الشائعة",
        "rating" to "الأعلى تقييماً",
        "genre:أكشن" to "أكشن",
        "genre:فنون قتالية" to "فنون قتالية",
        "genre:زراعة" to "زراعة",
        "genre:فانتازيا" to "فانتازيا",
        "genre:إيسكاي" to "إيسكاي",
        "genre:تناسخ" to "تناسخ",
        "genre:أساطير" to "أساطير",
        "genre:خيال علمي" to "خيال علمي",
        "genre:رعب" to "رعب"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val (sbUrl, _) = getSupabaseConfig()
        val limit = 20
        val offset = (page - 1) * limit

        val params = mutableMapOf(
            "is_published" to "eq.true",
            "select" to "id,title,title_en,slug,cover_image,rating,status",
            "limit" to limit.toString(),
            "offset" to offset.toString()
        )

        when {
            request.data == "latest" -> params["order"] = "created_at.desc"
            request.data == "popular" -> {
                params["is_popular"] = "eq.true"
                params["order"] = "rating.desc"
            }
            request.data == "rating" -> params["order"] = "rating.desc"
            request.data.startsWith("genre:") -> {
                val genre = request.data.removePrefix("genre:")
                params["genres"] = """cs.{"$genre"}"""
                params["order"] = "updated_at.desc"
            }
        }

        val items = app.get(
            "$sbUrl/rest/v1/anime",
            headers = sbHeaders(),
            params = params
        ).parsedSafe<Array<AnimeItem>>()?.toList() ?: emptyList()

        val searchList = items.map { it.toSearchResponse() }
        return newHomePageResponse(
            list = HomePageList(request.name, searchList),
            hasNext = items.size >= limit
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val (sbUrl, _) = getSupabaseConfig()
        val items = app.get(
            "$sbUrl/rest/v1/anime",
            headers = sbHeaders(),
            params = mapOf(
                "is_published" to "eq.true",
                "or" to "(title.ilike.*$query*,title_en.ilike.*$query*,description.ilike.*$query*)",
                "select" to "id,title,title_en,slug,cover_image,rating,status",
                "limit" to "25"
            )
        ).parsedSafe<Array<AnimeItem>>()?.toList() ?: emptyList()

        return items.map { it.toSearchResponse() }
    }

    override suspend fun load(url: String): LoadResponse {
        val (sbUrl, _) = getSupabaseConfig()
        val slugOrId = url.substringAfter("/anime/").substringBefore("/").trim()
        val isUuid = Regex("""^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$""").matches(slugOrId)

        val anime = app.get(
            "$sbUrl/rest/v1/anime",
            headers = sbHeaders(),
            params = mapOf(
                (if (isUuid) "id" else "slug") to "eq.$slugOrId",
                "select" to "id,title,title_en,description,cover_image,banner_image,genres,rating,status,year,slug"
            )
        ).parsedSafe<Array<AnimeItem>>()?.firstOrNull()
            ?: throw ErrorLoadingException("لم يتم العثور على العمل")

        val episodesRaw = app.get(
            "$sbUrl/rest/v1/episodes",
            headers = sbHeaders(),
            params = mapOf(
                "anime_id" to "eq.${anime.id}",
                "select" to "id,episode_number,episode_end,title,quality,content_type",
                "order" to "episode_number.asc.nullsfirst"
            )
        ).parsedSafe<Array<EpisodeItem>>()?.toList() ?: emptyList()

        val epList = episodesRaw
            .filter { it.contentType?.lowercase() != "trailer" }
            .map { ep ->
                val epNum = ep.episodeNumber?.toInt()
                val epNumText = ep.episodeNumber?.let {
                    if (it % 1.0 == 0.0) it.toInt().toString() else it.toString()
                }
                val epName = when {
                    !ep.title.isNullOrBlank() -> ep.title
                    ep.episodeEnd != null && ep.episodeEnd != ep.episodeNumber ->
                        "الحلقات $epNumText-${ep.episodeEnd.toInt()}"
                    epNumText != null -> "الحلقة $epNumText"
                    else -> "حلقة"
                }
                newEpisode("$mainUrl/anime/$slugOrId/ep/${ep.id}") {
                    this.name = epName + (ep.quality?.let { " [$it]" } ?: "")
                    this.episode = epNum
                }
            }

        val showStatus = when (anime.status) {
            "completed" -> ShowStatus.Completed
            else -> ShowStatus.Ongoing
        }

        val finalScore = Score.from10(anime.rating)

        return if (anime.status == "movie" && epList.size == 1) {
            newMovieLoadResponse(anime.title, url, TvType.AnimeMovie, epList.first().data) {
                this.posterUrl = anime.coverImage
                this.backgroundPosterUrl = anime.bannerImage ?: anime.coverImage
                this.plot = anime.description
                this.year = anime.year
                this.tags = anime.genres
                this.score = finalScore
            }
        } else {
            newAnimeLoadResponse(anime.title, url, TvType.Anime) {
                this.posterUrl = anime.coverImage
                this.backgroundPosterUrl = anime.bannerImage ?: anime.coverImage
                this.plot = anime.description
                this.year = anime.year
                this.tags = anime.genres
                this.showStatus = showStatus
                this.score = finalScore
                addEpisodes(DubStatus.Subbed, epList)
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val (sbUrl, _) = getSupabaseConfig()
        val epId = data.substringAfterLast("/ep/")

        val epDetails = app.get(
            "$sbUrl/rest/v1/episodes",
            headers = sbHeaders(),
            params = mapOf(
                "id" to "eq.$epId",
                "select" to "video_sources,download_sources"
            )
        ).parsedSafe<Array<EpisodeSources>>()?.firstOrNull() ?: return false

        val allSources = (epDetails.videoSources ?: emptyList()) + (epDetails.downloadSources ?: emptyList())

        for (src in allSources) {
            val rawUrl = src.url?.trim() ?: continue
            if (rawUrl.isBlank()) continue
            val serverName = src.name ?: "Server"

            val normalizedUrl = normalizeEmbedUrl(serverName, rawUrl)
            if (normalizedUrl.isBlank()) continue

            when {
                normalizedUrl.contains("rumble.com/embed/", ignoreCase = true) -> {
                    extractRumble(normalizedUrl, callback)
                }
                normalizedUrl.contains("bitchute.com/embed/", ignoreCase = true) -> {
                    extractBitChute(normalizedUrl, serverName, callback)
                }
                Regex("""\.(mp4|m3u8)(\?|#|$)""", RegexOption.IGNORE_CASE).containsMatchIn(normalizedUrl) -> {
                    callback.invoke(
                        newExtractorLink(
                            source = serverName,
                            name = serverName,
                            url = normalizedUrl,
                            type = if (normalizedUrl.contains(".m3u8", true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                        ) {
                            this.referer = "$mainUrl/"
                            this.quality = Qualities.Unknown.value
                        }
                    )
                }
                else -> {
                    loadExtractor(normalizedUrl, "$mainUrl/", subtitleCallback, callback)
                }
            }
        }
        return true
    }

    private suspend fun extractRumble(
        embedUrl: String,
        callback: (ExtractorLink) -> Unit
    ) {
        val html = app.get(
            embedUrl,
            headers = mapOf(
                "User-Agent" to userAgent,
                "Referer" to "$mainUrl/"
            )
        ).text.replace("\\/", "/")

        val hlsUrl = Regex(""""hls"\s*:\s*\{\s*"auto"\s*:\s*\{\s*"url"\s*:\s*"([^"]+)"""")
            .find(html)?.groupValues?.getOrNull(1)

        if (!hlsUrl.isNullOrBlank()) {
            M3u8Helper.generateM3u8(
                source = "Rumble",
                streamUrl = hlsUrl,
                referer = "https://rumble.com/"
            ).forEach(callback)
        }

        val mp4Block = Regex(""""mp4"\s*:\s*\{(.*?)\}\s*,\s*"(?:webm|tar|timeline|audio|hls)""")
            .find(html)?.groupValues?.getOrNull(1)
        if (!mp4Block.isNullOrBlank()) {
            Regex(""""(\d+)"\s*:\s*\{\s*"url"\s*:\s*"([^"]+)"""")
                .findAll(mp4Block).forEach { match ->
                    val q = match.groupValues[1]
                    val videoUrl = match.groupValues[2]
                    callback.invoke(
                        newExtractorLink(
                            source = "Rumble",
                            name = "Rumble ${q}p",
                            url = videoUrl,
                            type = ExtractorLinkType.VIDEO
                        ) {
                            this.referer = "https://rumble.com/"
                            this.quality = getQualityFromName(q)
                        }
                    )
                }
        }

        if (hlsUrl.isNullOrBlank()) {
            val tarBlock = Regex(""""tar"\s*:\s*\{(.*?)\}\s*,\s*"(?:timeline|audio|hls)""")
                .find(html)?.groupValues?.getOrNull(1)
            if (!tarBlock.isNullOrBlank()) {
                Regex(""""(\d+)"\s*:\s*\{\s*"url"\s*:\s*"([^"]+)"""")
                    .findAll(tarBlock).forEach { match ->
                        val q = match.groupValues[1]
                        val m3u8Url = match.groupValues[2]
                        callback.invoke(
                            newExtractorLink(
                                source = "Rumble",
                                name = "Rumble ${q}p",
                                url = m3u8Url,
                                type = ExtractorLinkType.M3U8
                            ) {
                                this.referer = "https://rumble.com/"
                                this.quality = getQualityFromName(q)
                            }
                        )
                    }
            }
        }
    }

    private suspend fun extractBitChute(
        embedUrl: String,
        serverName: String,
        callback: (ExtractorLink) -> Unit
    ) {
        val html = app.get(
            embedUrl,
            headers = mapOf(
                "User-Agent" to userAgent,
                "Referer" to "$mainUrl/"
            )
        ).text

        val mediaUrl = Regex("""var\s+media_url\s*=\s*['"]([^'"]+)['"]""")
            .find(html)?.groupValues?.getOrNull(1)
            ?: Regex("""<source[^>]+src=['"]([^'"]+\.(?:mp4|m3u8)[^'"]*)['"]""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.getOrNull(1)

        if (!mediaUrl.isNullOrBlank()) {
            callback.invoke(
                newExtractorLink(
                    source = "BitChute",
                    name = serverName.ifBlank { "BitChute" },
                    url = mediaUrl,
                    type = if (mediaUrl.contains(".m3u8", true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.referer = "https://www.bitchute.com/"
                    this.quality = Qualities.Unknown.value
                }
            )
        }
    }

    private fun extractSrcAttr(raw: String): String {
        return Regex("""src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .find(raw)?.groupValues?.getOrNull(1) ?: ""
    }

    private fun normalizeEmbedUrl(name: String, raw: String): String {
        val lower = name.lowercase()
        val src = extractSrcAttr(raw).ifBlank { raw }

        return when {
            lower.contains("rumble") -> {
                val patterns = listOf(
                    Regex("""rumble\.com/embed/(v[a-zA-Z0-9]+)""", RegexOption.IGNORE_CASE),
                    Regex("""["']video["']\s*:\s*["']((?:v)?[a-zA-Z0-9]+)["']"""),
                    Regex("""rumble_((?:v)?[a-zA-Z0-9]+)""")
                )
                val id = patterns.firstNotNullOfOrNull { it.find(raw)?.groupValues?.getOrNull(1) }
                    ?.let { if (it.startsWith("v")) it else "v$it" }
                if (!id.isNullOrBlank()) "https://rumble.com/embed/$id/" else src
            }
            lower.contains("dailymotion") -> {
                val id = Regex("""(?:dai\.ly/|video=|embed/video/|/video/)([a-zA-Z0-9]+)""").find(src)?.groupValues?.getOrNull(1)
                if (!id.isNullOrBlank()) "https://www.dailymotion.com/embed/video/$id" else src
            }
            lower.contains("ok.ru") || lower.contains("okru") -> {
                val id = Regex("""/video(?:embed)?/(\d+)""").find(src)?.groupValues?.getOrNull(1)
                    ?: src.replace(Regex("""\D"""), "")
                if (id.isNotBlank()) "https://ok.ru/videoembed/$id" else src
            }
            lower.contains("youtube") || lower.contains("يوتيوب") -> {
                val id = Regex("""(?:youtu\.be/|v=|embed/|shorts/)([a-zA-Z0-9_-]{11})""").find(src)?.groupValues?.getOrNull(1)
                if (!id.isNullOrBlank()) "https://www.youtube.com/embed/$id" else src
            }
            lower.contains("streamtape") -> {
                val id = Regex("""/(?:v|e|embed)/([a-zA-Z0-9]+)""").find(src)?.groupValues?.getOrNull(1)
                if (!id.isNullOrBlank()) "https://streamtape.com/e/$id/" else src
            }
            lower.contains("dood") -> {
                val domain = Regex("""https?://([a-zA-Z0-9.-]+)/(?:d|e)/""").find(src)?.groupValues?.getOrNull(1) ?: "dood.to"
                val id = Regex("""/(?:d|e)/([a-zA-Z0-9]+)""").find(src)?.groupValues?.getOrNull(1)
                if (!id.isNullOrBlank()) "https://$domain/e/$id" else src
            }
            lower.contains("sibnet") -> {
                val id = Regex("""/video(\d+)""").find(src)?.groupValues?.getOrNull(1)
                if (!id.isNullOrBlank()) "https://video.sibnet.ru/shell.php?videoid=$id" else src
            }
            else -> src
        }
    }

    private fun AnimeItem.toSearchResponse(): SearchResponse {
        val type = if (status == "movie") TvType.AnimeMovie else TvType.Anime
        return newAnimeSearchResponse(title, "$mainUrl/anime/${slug ?: id}", type) {
            this.posterUrl = coverImage
        }
    }

    data class AnimeItem(
        @JsonProperty("id") val id: String = "",
        @JsonProperty("title") val title: String = "",
        @JsonProperty("title_en") val titleEn: String? = null,
        @JsonProperty("description") val description: String? = null,
        @JsonProperty("cover_image") val coverImage: String? = null,
        @JsonProperty("banner_image") val bannerImage: String? = null,
        @JsonProperty("genres") val genres: List<String>? = null,
        @JsonProperty("rating") val rating: Double? = null,
        @JsonProperty("status") val status: String? = null,
        @JsonProperty("year") val year: Int? = null,
        @JsonProperty("slug") val slug: String? = null
    )

    data class EpisodeItem(
        @JsonProperty("id") val id: String = "",
        @JsonProperty("episode_number") val episodeNumber: Double? = null,
        @JsonProperty("episode_end") val episodeEnd: Double? = null,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("quality") val quality: String? = null,
        @JsonProperty("content_type") val contentType: String? = null
    )

    data class VideoSource(
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("url") val url: String? = null
    )

    data class EpisodeSources(
        @JsonProperty("video_sources") val videoSources: List<VideoSource>? = null,
        @JsonProperty("download_sources") val downloadSources: List<VideoSource>? = null
    )
}
