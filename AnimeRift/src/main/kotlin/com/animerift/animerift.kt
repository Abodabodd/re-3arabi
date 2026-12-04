package com.animerift

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

class AnimeRift : MainAPI() {

    override var mainUrl = "https://gateway.kindlewick.xyz/api/v5"
    override var name = "AnimeRift"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Anime,
        TvType.AnimeMovie,
        TvType.OVA,
        TvType.TvSeries,
        TvType.Movie
    )

    companion object {
        private const val API_VERSION = "v5"
        private const val APP_VERSION = "3.16.1"
        private const val CLIENT_UA = "Dart/3.13 (dart:io)"
        private const val INSTALL_SOURCE = "IS_INSTALLED_FROM_OTHER_SOURCE"
        private const val DEVICE_OS_ID = "U05.004"
        private const val BASE_URL = "https://gateway.kindlewick.xyz/api/v5"

        private var fid: String? = null
        private var deviceId: String? = null
        private var syntheticDeviceInfoJson: String? = null
        private var isRegistered: Boolean = false
        private var lastRequestAt: Long = 0L

        private val paceMutex = Mutex()
        private val initMutex = Mutex()
        private val mapper = ObjectMapper()

        private fun getCacheFile(): File {
            val tmp = System.getProperty("java.io.tmpdir") ?: "."
            return File(tmp, "anime_rift_session_store.json")
        }

        private fun saveToDisk() {
            try {
                val data = mapOf(
                    "apiVersion" to API_VERSION,
                    "registered" to isRegistered.toString(),
                    "fid" to (fid ?: ""),
                    "deviceId" to (deviceId ?: ""),
                    "syntheticDeviceInfoJson" to (syntheticDeviceInfoJson ?: "")
                )
                getCacheFile().writeText(mapper.writeValueAsString(data))
            } catch (_: Exception) {}
        }

        private fun loadFromDisk() {
            try {
                val file = getCacheFile()
                if (!file.exists()) return
                val text = file.readText()
                if (text.isBlank()) return
                val node = mapper.readTree(text)
                if (node.get("apiVersion")?.asText() != API_VERSION) return

                fid = node.get("fid")?.asText()?.ifBlank { null }
                deviceId = node.get("deviceId")?.asText()?.ifBlank { null }
                syntheticDeviceInfoJson = node.get("syntheticDeviceInfoJson")?.asText()?.ifBlank { null }
                isRegistered = node.get("registered")?.asText() == "true"
            } catch (_: Exception) {}
        }
    }

    private fun generateSyntheticDeviceJson(): String {
        val deviceInfo = mapOf(
            "androidVersion" to "14",
            "sdkInt" to 34,
            "isPhysicalDevice" to true,
            "supportedAbis" to listOf("arm64-v8a", "armeabi-v7a"),
            "tags" to "release-keys",
            "type" to "user",
            "buildId" to DEVICE_OS_ID,
            "host" to "android-build",
            "securityPatch" to "2024-02-05"
        )
        return mapper.writeValueAsString(deviceInfo)
    }

    private fun generateToken(length: Int): String {
        val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
        return (1..length).map { chars.random() }.joinToString("")
    }

    private fun generateDeviceTimezone(): String {
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSSSS", Locale.US)
        return format.format(Date())
    }

    private fun scopeFor(url: String): String? {
        val endpoint = url.substringBefore('?').substringBefore('#')
            .removePrefix(BASE_URL)
            .removePrefix("/api/$API_VERSION")
        return when {
            endpoint == "/auth/register/device" -> "USER.AUTH.DEVICE.REGISTER"
            endpoint.startsWith("/library/home_content") -> "ANIME.LIBRARY.HOME_CONTENT"
            endpoint.startsWith("/library/search") -> "ANIME.LIBRARY.SEARCH"
            endpoint.startsWith("/library/details/") -> "ANIME.LIBRARY.DETAILS"
            endpoint.startsWith("/library/episodes/") -> "ANIME.LIBRARY.EPISODES.ALL"
            endpoint.startsWith("/library/episode/sources") -> "ANIME.LIBRARY.EPISODES.SOURCES.ALL"
            endpoint.startsWith("/library/episode/source/can_play") ->
                "ANIME.LIBRARY.EPISODES.SOURCES.CHECK_AVAILABILITY"
            endpoint.startsWith("/library/episode/source/direct_link") ->
                "ANIME.LIBRARY.EPISODES.SOURCES.DIRECT_LINK"
            else -> null
        }
    }

    private fun buildHeaders(url: String): Map<String, String> = buildMap {
        put("user-agent", CLIENT_UA)
        put("accept", "application/json")
        put("content-type", "application/json; charset=UTF-8")
        put("authorization", "Bearer null")
        put("x-os", "android")
        put("x-platform", "Mobile")
        put("x-device-language", "ar")
        put("x-installation-source", INSTALL_SOURCE)
        put("x-device-release-version", APP_VERSION)
        put("x-device-os-id", DEVICE_OS_ID)
        put("x-device-timezone", generateDeviceTimezone())
        put("x-firebase-app-check", "null")
        put("x-firebase-id", fid ?: "")
        put("x-device-id", deviceId ?: "")
        scopeFor(url)?.let { put("x-scope", it) }
    }

    private suspend fun paceRequest() {
        paceMutex.withLock {
            val now = System.currentTimeMillis()
            val wait = (lastRequestAt + 1200L) - now
            if (wait > 0) delay(wait)
            lastRequestAt = System.currentTimeMillis()
        }
    }

    private suspend fun ensureInitialized() {
        if (isRegistered && !fid.isNullOrEmpty() && !deviceId.isNullOrEmpty()) return

        initMutex.withLock {
            if (isRegistered && !fid.isNullOrEmpty() && !deviceId.isNullOrEmpty()) return

            loadFromDisk()
            if (fid.isNullOrEmpty()) fid = generateToken(22)
            if (deviceId.isNullOrEmpty()) deviceId = "$fid:APA91b${generateToken(40)}"
            if (syntheticDeviceInfoJson.isNullOrEmpty()) {
                syntheticDeviceInfoJson = generateSyntheticDeviceJson()
            }

            if (!isRegistered) {
                registerDevice()
            }
        }
    }

    private suspend fun registerDevice(): Boolean {
        val url = "$BASE_URL/auth/register/device?restore_session=1"
        val payload = mapOf(
            "deviceId" to deviceId,
            "current_app_version" to APP_VERSION,
            "device_os" to "android",
            "device_environment" to "production",
            "device_info" to (syntheticDeviceInfoJson ?: generateSyntheticDeviceJson()),
            "install_source" to INSTALL_SOURCE,
            "deviceOsId" to DEVICE_OS_ID,
            "firebaseInstallationId" to fid,
            "apn_token" to null,
            "install_mode" to 2
        )

        return try {
            paceRequest()
            val response = withContext(Dispatchers.IO) {
                app.post(url, headers = buildHeaders(url), json = payload)
            }
            if (response.code in 200..299) {
                isRegistered = true
                saveToDisk()
                true
            } else {
                false
            }
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun apiCall(
        url: String,
        method: String = "GET",
        body: Map<String, Any?>? = null,
        isRetry: Boolean = false
    ): JsonNode {
        ensureInitialized()
        paceRequest()

        val headers = buildHeaders(url)
        val response = withContext(Dispatchers.IO) {
            when (method.uppercase()) {
                "POST" -> app.post(url, headers = headers, json = body ?: emptyMap<String, Any?>())
                "PUT" -> app.put(url, headers = headers, json = body ?: emptyMap<String, Any?>())
                else -> app.get(url, headers = headers)
            }
        }

        val statusCode = response.code
        val rawBody = response.text

        if (statusCode == 429 && !isRetry) {
            val retryAfterSec = response.headers["Retry-After"]?.trim()?.toLongOrNull() ?: 5L
            delay((retryAfterSec * 1000L).coerceIn(2000L, 30000L))
            return apiCall(url, method, body, isRetry = true)
        }

        if (statusCode == 403 && rawBody.contains("ACCESS_DENIED")) {
            throw Exception("HTTP 403 ACCESS_DENIED: تم حظر الطلب مؤقتاً من البوابة")
        }

        if ((statusCode == 403 || statusCode == 401) && !isRetry) {
            isRegistered = false
            if (registerDevice()) {
                return apiCall(url, method, body, isRetry = true)
            }
        }

        if (statusCode !in 200..299) {
            throw Exception("HTTP $statusCode: $rawBody")
        }

        return mapper.readTree(rawBody)
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1) {
            return newHomePageResponse(emptyList(), hasNext = false)
        }

        val url = "$BASE_URL/library/home_content?with_genres=true"
        val json = apiCall(url)

        val homeLists = mutableListOf<HomePageList>()
        val sections = json.get("sections") ?: return newHomePageResponse(emptyList(), hasNext = false)

        sections.forEach { section ->
            val title = section.get("sectionTitle")?.asText() ?: ""
            val items = section.get("items")
            val list = mutableListOf<SearchResponse>()

            items?.forEach { item ->
                val id = item.get("_id")?.asText() ?: ""
                val animeTitle = item.get("title_translations")?.get("ar")?.asText()?.ifBlank { null }
                    ?: item.get("title")?.asText() ?: ""
                val ratingFloat = item.get("myAnimeList_rating")?.asDouble()?.toFloat()

                if (id.isNotEmpty() && animeTitle.isNotEmpty()) {
                    list.add(
                        newAnimeSearchResponse(
                            name = animeTitle,
                            url = "$BASE_URL/library/details/$id"
                        ) {
                            this.posterUrl = item.get("main_picture")?.asText()
                                ?: item.get("medium_picture")?.asText()
                            this.year = item.get("release_year")?.asInt()
                            this.score = ratingFloat?.let { Score.from10(it) }
                        }
                    )
                }
            }

            if (list.isNotEmpty()) {
                homeLists.add(HomePageList(title, list, isHorizontalImages = true))
            }
        }

        return newHomePageResponse(homeLists, hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse>? {
        return search(query, 1)?.items
    }

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        val apiPage = (page - 1).coerceAtLeast(0)
        val url = "$BASE_URL/library/search?page=$apiPage&sort_by=release_year&sort_direction=1&text_direction=jp"

        return try {
            val json = apiCall(url, method = "POST", body = mapOf("query" to query))
            val items = json.get("items") ?: return null

            val results = mutableListOf<SearchResponse>()
            items.forEach { item ->
                val id = item.get("_id")?.asText() ?: return@forEach
                val animeTitle = item.get("title_translations")?.get("ar")?.asText()?.ifBlank { null }
                    ?: item.get("title")?.asText() ?: ""
                val ratingFloat = item.get("myAnimeList_rating")?.asDouble()?.toFloat()

                results.add(
                    newAnimeSearchResponse(
                        name = animeTitle,
                        url = "$BASE_URL/library/details/$id"
                    ) {
                        this.posterUrl = item.get("main_picture")?.asText()
                            ?: item.get("medium_picture")?.asText()
                        this.year = item.get("release_year")?.asInt()
                        this.score = ratingFloat?.let { Score.from10(it) }
                    }
                )
            }

            val hasNext = json.get("hasNext")?.asBoolean() ?: false
            newSearchResponseList(results, hasNext)
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val animeId = url.substringAfterLast("/").substringBefore("?")
        val detailUrl = "$BASE_URL/library/details/$animeId?with_reviewed=1"
        val json = apiCall(detailUrl)
        val item = json.get("item") ?: throw ErrorLoadingException("Failed to load anime details")

        val allRelated = mutableListOf<AnimeSearchResponse>()
        json.get("others")?.get("recommendations")?.forEach { rec ->
            val recId = rec.get("_id")?.asText() ?: return@forEach
            val recRating = rec.get("myAnimeList_rating")?.asDouble()?.toFloat()
            allRelated.add(
                newAnimeSearchResponse(
                    name = rec.get("title")?.asText() ?: "",
                    url = "$BASE_URL/library/details/$recId"
                ) {
                    this.posterUrl = rec.get("main_picture")?.asText()
                    this.score = recRating?.let { Score.from10(it) }
                } as AnimeSearchResponse
            )
        }

        val episodesList = mutableListOf<Episode>()
        try {
            val episodeUrl = "$BASE_URL/library/episodes/$animeId?sort_by_latest=1&with_arcs=true&with_favorites=true"
            val epJson = apiCall(episodeUrl)
            epJson.get("items")?.forEach { ep ->
                val epNumber = ep.get("episode_number")?.asInt() ?: 1
                val epId = ep.get("_id")?.asText() ?: ""
                if (epId.isNotEmpty()) {
                    val arName = ep.get("title_translations")?.get("ar")?.asText()?.ifBlank { null }
                    episodesList.add(
                        newEpisode(data = "$animeId|$epId|$epNumber") {
                            this.name = arName ?: "الحلقة $epNumber"
                            this.episode = epNumber
                            this.season = 1
                            this.posterUrl = ep.get("thumbnail")?.asText()
                        }
                    )
                }
            }
        } catch (_: Exception) {}

        val title = item.get("title_translations")?.get("ar")?.asText()?.ifBlank { null }
            ?: item.get("title")?.asText() ?: ""
        val ratingFloat = item.get("myAnimeList_rating")?.asDouble()?.toFloat()

        return newAnimeLoadResponse(
            name = title,
            url = url,
            type = TvType.Anime
        ) {
            this.posterUrl = item.get("main_picture")?.asText()
                ?: item.get("large_picture")?.asText()
                ?: item.get("medium_picture")?.asText()
            this.plot = item.get("synopsis")?.asText()
            this.year = item.get("release_year")?.asInt()
            this.score = ratingFloat?.let { Score.from10(it) }
            this.tags = item.get("genreLabels")?.mapNotNull { it.get("label")?.asText() }
            this.showStatus = when (item.get("release_status")?.asText()) {
                "on_going" -> ShowStatus.Ongoing
                "finished" -> ShowStatus.Completed
                else -> null
            }
            this.recommendations = allRelated
            addEpisodes(DubStatus.Subbed, episodesList)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val parts = data.split('|')
            if (parts.size < 2) return@withContext false
            val animeId = parts[0]
            val episodeId = parts[1]
            val episodeNumber = parts.getOrNull(2)?.toIntOrNull() ?: 1

            val sourcesUrl = "$BASE_URL/library/episode/sources"
            val sourcesBody = mapOf(
                "animeId" to animeId,
                "episodeId" to episodeId,
                "episode_number" to episodeNumber
            )
            val sourcesJson = apiCall(sourcesUrl, method = "POST", body = sourcesBody)
            val items = sourcesJson.get("items") ?: return@withContext false

            val priorityProviders = listOf("cr2", "rift-streamer", "streamtape")
            val filteredItems = items.filter { src ->
                val subTitle = src.get("sub_title")?.asText() ?: ""
                subTitle.startsWith("ar_") || subTitle.isEmpty()
            }.ifEmpty { items.toList() }

            val sortedItems = filteredItems.sortedBy { src ->
                val provider = src.get("provider")?.asText() ?: ""
                val index = priorityProviders.indexOf(provider)
                if (index != -1) index else 99
            }.take(6)

            var foundAny = false

            sortedItems.forEach { src ->
                val hostId = src.get("_id")?.asText() ?: return@forEach
                val serverName = src.get("server_name")?.asText() ?: "Server"
                val subTitle = src.get("sub_title")?.asText() ?: ""
                val qualitiesNode = src.get("qualities")
                val qualitiesList = if (qualitiesNode != null && qualitiesNode.isArray && qualitiesNode.size() > 0) {
                    qualitiesNode.mapNotNull { it.asText()?.ifBlank { null } }
                        .sortedByDescending { it.filter { c -> c.isDigit() }.toIntOrNull() ?: 0 }
                        .take(2)
                        .ifEmpty { listOf("") }
                } else {
                    listOf("")
                }

                for (quality in qualitiesList) {
                    try {
                        val canPlayUrl = "$BASE_URL/library/episode/source/can_play"
                        val canPlayBody = mapOf(
                            "episodeId" to episodeId,
                            "hostId" to hostId,
                            "is_download" to false,
                            "event_name" to "play_episode_unlocked"
                        )
                        val canPlayJson = apiCall(canPlayUrl, method = "POST", body = canPlayBody)
                        val sessionId = canPlayJson.get("sessionId")?.asText() ?: ""

                        val directLinkUrl = "$BASE_URL/library/episode/source/direct_link"
                        val directLinkBody = HashMap<String, Any?>().apply {
                            put("id", hostId)
                            put("with_internal_player", "1")
                            put("sessionId", sessionId)
                            if (quality.isNotBlank()) put("quality", quality)
                        }
                        val directLinkJson = apiCall(directLinkUrl, method = "POST", body = directLinkBody)

                        directLinkJson.get("tracks")?.forEach { track ->
                            val trackUrl = track.get("file")?.asText() ?: track.get("url")?.asText()
                            val trackLang = track.get("label")?.asText() ?: track.get("language")?.asText() ?: "Arabic"
                            if (!trackUrl.isNullOrEmpty()) {
                                subtitleCallback(SubtitleFile(trackLang, trackUrl))
                            }
                        }

                        val videoUrl = directLinkJson.get("videoUrl")?.asText()
                        if (!videoUrl.isNullOrEmpty()) {
                            val isHls = videoUrl.contains(".m3u8")
                            val customHeaders = mutableMapOf(
                                "User-Agent" to "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
                            )
                            directLinkJson.get("http_headers")?.fields()?.forEach { (k, v) ->
                                val value = v.asText()
                                if (value.isNotBlank()) customHeaders[k] = value
                            }

                            val qualityLabel = if (quality.isNotBlank()) " - $quality" else ""
                            callback.invoke(
                                newExtractorLink(
                                    source = name,
                                    name = "$serverName [$subTitle]$qualityLabel",
                                    url = videoUrl,
                                    type = if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                                ) {
                                    this.quality = extractQuality(quality, videoUrl)
                                    this.headers = customHeaders
                                }
                            )
                            foundAny = true
                        } else if (directLinkJson.get("ticket_response")?.asBoolean() == true) {
                            val fileId = directLinkJson.get("fileId")?.asText() ?: ""
                            val ticket = directLinkJson.get("ticket")?.asText() ?: ""
                            val waitTimeSeconds = directLinkJson.get("wait_time")?.asLong() ?: 5L

                            if (fileId.isNotEmpty() && ticket.isNotEmpty()) {
                                delay((waitTimeSeconds * 1000L) + 500L)

                                val tapeApiUrl = "https://api.streamtape.com/file/dl?file=$fileId&ticket=$ticket"
                                val tapeHeaders = mapOf("User-Agent" to CLIENT_UA, "Accept" to "application/json")
                                var tapeRes = mapper.readTree(app.get(tapeApiUrl, headers = tapeHeaders).text)

                                if (tapeRes.get("status")?.asInt() != 200) {
                                    delay(2000L)
                                    tapeRes = mapper.readTree(app.get(tapeApiUrl, headers = tapeHeaders).text)
                                }

                                val tapeDirectUrl = tapeRes.get("result")?.get("url")?.asText()
                                if (!tapeDirectUrl.isNullOrEmpty()) {
                                    val qualityLabel = if (quality.isNotBlank()) " - $quality" else ""
                                    callback.invoke(
                                        newExtractorLink(
                                            source = name,
                                            name = "$serverName [$subTitle]$qualityLabel",
                                            url = tapeDirectUrl,
                                            type = ExtractorLinkType.VIDEO
                                        ) {
                                            this.quality = extractQuality(quality, tapeDirectUrl)
                                            this.headers = mapOf(
                                                "User-Agent" to "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36",
                                                "Accept" to "*/*"
                                            )
                                        }
                                    )
                                    foundAny = true
                                }
                            }
                        }
                    } catch (_: Exception) {}
                }
            }
            return@withContext foundAny
        } catch (_: Exception) {
            return@withContext false
        }
    }

    private fun extractQuality(resolution: String?, url: String = ""): Int {
        val cleanRes = ((resolution ?: "") + " " + url).lowercase().trim()
        return when {
            cleanRes.contains("2160") || cleanRes.contains("4k") -> Qualities.P2160.value
            cleanRes.contains("1440") -> Qualities.P1440.value
            cleanRes.contains("1080") -> Qualities.P1080.value
            cleanRes.contains("720") -> Qualities.P720.value
            cleanRes.contains("480") -> Qualities.P480.value
            cleanRes.contains("360") -> Qualities.P360.value
            cleanRes.contains("240") -> Qualities.P240.value
            else -> Qualities.Unknown.value
        }
    }
}
