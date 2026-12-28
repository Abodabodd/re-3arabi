package com.oscartv

import android.content.Context
import android.util.Log
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayInputStream
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.zip.GZIPInputStream
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class OscarTvProvider(val context: Context) : MainAPI() {

    override var name = "Oscar TV"
    override var mainUrl = "https://brightpebblenorthfield.shop"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime, TvType.Live)

    companion object {
        private const val PLAY_UA = "TDMuaHLS990"
        private const val LIVE_UA = "OSCARTV2021"
        private const val DEFAULT_COOKIE = "ot=itpud5t.OUQB-Kb-taxmpyChVBpTjE94NpU"
    }

    private val attestationHash = "6e2fcda8631eb49ebcba4ca8ef4c597abe84654c7d3e8096db32bdd21ecf763f"
    private val pkgName = "com.drama.mp4"
    private var authToken = "196886a6e022e0c8fa5f592e441f6cb6ecb166ef0ec997c490fc00b6f24f1351"
    private var deviceId = UUID.randomUUID().toString()

    private var cachedMainPage: List<MainPageData>? = null
    private var v3PrivateKey: PrivateKey? = null
    private var v3KeyId: String? = null
    private var v3DeviceSecret: String? = null
    private var v3AuthToken: String? = null
    @Volatile
    private var useV3AsPrimary = false

    @Volatile
    private var isV3Initializing = false

    init {
        try {
            PreferenceManager.getDefaultSharedPreferences(context)
                .registerOnSharedPreferenceChangeListener { _, _ ->
                    Log.d(name, "⚙️ Settings changed! Refreshing mainPage.")
                    cachedMainPage = null
                }
        } catch (_: Exception) {}
    }

    private fun isCalledFromSearch(): Boolean {
        return Thread.currentThread().stackTrace.any {
            it.className.contains("SearchViewModel") ||
            it.className.contains("SearchFragment") ||
            it.className.contains("SearchHelper")
        }
    }

    private fun injectUrlToHomePageList(hp: HomePageList, url: String, title: String) {
        val candidateFieldNames = listOf("data", "requestData", "request", "pageUrl", "url", "extra", "nextPage", "params", "metadata")
        for (fName in candidateFieldNames) {
            try {
                val f = hp.javaClass.getDeclaredField(fName)
                f.isAccessible = true
                f.set(hp, url)
                return
            } catch (_: Exception) {}
        }
    }
    private fun decodeResponseBody(bytes: ByteArray): String {
        if (bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) {
            return try {
                GZIPInputStream(ByteArrayInputStream(bytes)).bufferedReader(Charsets.UTF_8).use { it.readText() }
            } catch (e: Exception) {
                String(bytes, Charsets.UTF_8)
            }
        }
        return String(bytes, Charsets.UTF_8)
    }

    private fun xorBytes(data: ByteArray, key: ByteArray): ByteArray {
        val out = ByteArray(data.size)
        for (i in data.indices) {
            out[i] = (data[i].toInt() xor key[i % key.size].toInt()).toByte()
        }
        return out
    }

    private fun generateSignature(path: String, ts: String, nonce: String): String {
        val part1 = "$attestationHash|$pkgName".toByteArray(Charsets.UTF_8)
        val xor1 = xorBytes(part1, "OscarTV".toByteArray(Charsets.UTF_8))
        val rev1 = xor1.reversedArray()
        val xor2 = xorBytes(rev1, "IronGuard".toByteArray(Charsets.UTF_8))

        var h = MessageDigest.getInstance("SHA-256").digest(xor2)
        h = MessageDigest.getInstance("SHA-256").digest(h)
        h = MessageDigest.getInstance("SHA-256").digest(h)

        val payload = "$path|$ts|$nonce".toByteArray(Charsets.UTF_8)
        val ipad = ByteArray(64) { 0x36 }
        val opad = ByteArray(64) { 0x5c }
        for (i in h.indices) {
            ipad[i] = (h[i].toInt() xor 0x36).toByte()
            opad[i] = (h[i].toInt() xor 0x5c).toByte()
        }

        val inner = MessageDigest.getInstance("SHA-256").digest(ipad + payload)
        val finalHash = MessageDigest.getInstance("SHA-256").digest(opad + inner)
        return finalHash.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun ratingToScore(s: Any?): Score? {
        val ratingFloat = s?.toString()?.toFloatOrNull() ?: return null
        return if (ratingFloat > 0f) Score.from10(ratingFloat) else null
    }

    private fun pickPoster(vararg candidates: String?): String? =
        candidates.firstOrNull { !it.isNullOrBlank() }?.let { imgUrl(it) }

    private fun imgUrl(path: String?): String? {
        if (path.isNullOrBlank()) return null
        val p = if (path.startsWith("http")) path else if (path.startsWith("/")) "$mainUrl$path" else "$mainUrl/$path"
        return fixUrlNull(p)
    }

    private fun hexToBytes(hex: String): ByteArray {
        val len = hex.length
        val data = ByteArray(len / 2)
        var i = 0
        while (i < len) {
            data[i / 2] = ((Character.digit(hex[i], 16) shl 4) + Character.digit(hex[i + 1], 16)).toByte()
            i += 2
        }
        return data
    }
    private fun preInitV3InBackground() {
        if (v3KeyId != null || isV3Initializing) return
        CoroutineScope(Dispatchers.IO).launch {
            try { ensureV3Initialized() } catch (_: Exception) {}
        }
    }
    private suspend fun ensureV3Initialized() {
        if (v3KeyId != null && v3DeviceSecret != null && v3PrivateKey != null) return
        if (isV3Initializing) {
            var waitCount = 0
            while (isV3Initializing && waitCount < 20) {
                kotlinx.coroutines.delay(150)
                waitCount++
            }
            if (v3KeyId != null) return
        }
        isV3Initializing = true
        try {
            Log.d(name, "Initializing V3 Auth...")
            try {
                val anonPath = "/api/auth/anonymous.php"
                val tsA = (System.currentTimeMillis() / 1000).toString()
                val nonceA = UUID.randomUUID().toString().replace("-", "").take(8)
                val anonBody = """{"device_id":"$deviceId","platform":"phone","app_version":"1.1.7"}"""
                val headersA = mapOf(
                    "x-device-id" to deviceId,
                    "x-iron-sig" to generateSignature(anonPath, tsA, nonceA),
                    "x-iron-ts" to tsA,
                    "x-iron-nonce" to nonceA,
                    "content-type" to "application/json; charset=UTF-8",
                    "user-agent" to "okhttp/4.12.0"
                )
                val anonBytes = app.post("$mainUrl$anonPath", headers = headersA, requestBody = anonBody.toRequestBody("application/json; charset=UTF-8".toMediaType())).body.bytes()
                val anonParsed = parseJson<AnonRoot>(decodeResponseBody(anonBytes))
                anonParsed.data?.token?.let { authToken = it }
            } catch (_: Exception) {}

            val kpg = KeyPairGenerator.getInstance("EC")
            kpg.initialize(ECGenParameterSpec("secp256r1"))
            val keyPair = kpg.generateKeyPair()
            v3PrivateKey = keyPair.private

            val pubEncoded = keyPair.public.encoded
            val b64 = android.util.Base64.encodeToString(pubEncoded, android.util.Base64.NO_WRAP)
            val formattedPubKey = "-----BEGIN PUBLIC KEY-----\n" + b64.chunked(64).joinToString("\n") + "\n-----END PUBLIC KEY-----\n"

            val challengePath = "/api/v3/devices/challenge.php"
            val ts1 = (System.currentTimeMillis() / 1000).toString()
            val nonce1 = UUID.randomUUID().toString().replace("-", "").take(8)
            val headers1 = mapOf(
                "authorization" to "Bearer $authToken",
                "x-device-id" to deviceId,
                "x-iron-sig" to generateSignature(challengePath, ts1, nonce1),
                "x-iron-ts" to ts1,
                "x-iron-nonce" to nonce1,
                "content-type" to "application/json; charset=UTF-8",
                "user-agent" to "okhttp/4.12.0"
            )
            val chalBody = """{"device_id":"$deviceId"}"""
            val chalBytes = app.post("$mainUrl$challengePath", headers = headers1, requestBody = chalBody.toRequestBody("application/json; charset=UTF-8".toMediaType())).body.bytes()
            val challenge = parseJson<ChallengeResponse>(decodeResponseBody(chalBytes)).challenge ?: throw ErrorLoadingException("Failed to get challenge")

            val registerPath = "/api/v3/devices/register.php"
            val ts2 = (System.currentTimeMillis() / 1000).toString()
            val nonce2 = UUID.randomUUID().toString().replace("-", "").take(8)
            val attestJson = """{"file":"$attestationHash","raw":"$attestationHash","pm":"$attestationHash","hook":0,"acf":"ok"}"""
            val escapedAttest = attestJson.replace("\"", "\\\"")
            val escapedPubKey = formattedPubKey.replace("\n", "\\n")
            val regBody = """{"app_version":"1.1.7","attest":"$escapedAttest","attest_chain":[],"challenge":"$challenge","device_id":"$deviceId","platform":"android","public_key":"$escapedPubKey"}"""

            val headers2 = mapOf(
                "authorization" to "Bearer $authToken",
                "x-device-id" to deviceId,
                "x-iron-sig" to generateSignature(registerPath, ts2, nonce2),
                "x-iron-ts" to ts2,
                "x-iron-nonce" to nonce2,
                "content-type" to "application/json; charset=UTF-8",
                "user-agent" to "okhttp/4.12.0"
            )

            val regBytes = app.post("$mainUrl$registerPath", headers = headers2, requestBody = regBody.toRequestBody("application/json; charset=UTF-8".toMediaType())).body.bytes()
            val regData = parseJson<RegisterResponse>(decodeResponseBody(regBytes))
            v3KeyId = regData.key_id
            v3DeviceSecret = regData.device_secret
            v3AuthToken = regData.hot_token ?: regData.token ?: regData.access_token ?: authToken
            Log.d(name, "V3 Auth Initialized: KeyId=${v3KeyId?.take(10)}...")
        } finally {
            isV3Initializing = false
        }
    }
    private suspend fun appGetV3(path: String, queryParams: Map<String, String>? = null): String {
        ensureV3Initialized()

        val basePath = path.substringBefore("?")
        val signPath = if (basePath.startsWith("/")) basePath else "/$basePath"
        val existingQuery = path.substringAfter("?", "").takeIf { it.isNotBlank() }

        val rawQueryParts = mutableListOf<String>()
        val encodedQueryParts = mutableListOf<String>()
        existingQuery?.let {
            rawQueryParts.add(it)
            encodedQueryParts.add(it)
        }
        queryParams?.forEach { (k, v) ->
            rawQueryParts.add("$k=$v")
            encodedQueryParts.add("${enc(k)}=${enc(v)}")
        }
        val rawQueryString = rawQueryParts.joinToString("&")
        val encodedQueryString = encodedQueryParts.joinToString("&")

        val ts = (System.currentTimeMillis() / 1000).toString()
        val nonceBytes = ByteArray(32)
        java.security.SecureRandom().nextBytes(nonceBytes)
        val nonce = android.util.Base64.encodeToString(nonceBytes, android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP)

        val queryHash = MessageDigest.getInstance("SHA-256").digest(rawQueryString.toByteArray()).joinToString("") { "%02x".format(it) }
        val bodyHash = MessageDigest.getInstance("SHA-256").digest(ByteArray(0)).joinToString("") { "%02x".format(it) }

        val messageToSign = "GET\n$signPath\n$queryHash\n$ts\n$nonce\n$bodyHash"

        val sigInstance = Signature.getInstance("SHA256withECDSA")
        sigInstance.initSign(v3PrivateKey)
        sigInstance.update(messageToSign.toByteArray())
        val v3Sig = "ecdsa=" + android.util.Base64.encodeToString(sigInstance.sign(), android.util.Base64.NO_WRAP)

        val nonceIron = UUID.randomUUID().toString().replace("-", "").take(8)
        val ironSig = generateSignature(signPath, ts, nonceIron)

        val headers = mapOf(
            "authorization" to "Bearer $authToken",
            "x-device-id" to deviceId,
            "x-key-id" to (v3KeyId ?: ""),
            "x-sig-v3" to v3Sig,
            "x-v3-ts" to ts,
            "x-v3-nonce" to nonce,
            "x-encrypt-response" to "1",
            "x-iron-sig" to ironSig,
            "x-iron-ts" to ts,
            "x-iron-nonce" to nonceIron,
            "user-agent" to "okhttp/4.12.0",
            "accept-encoding" to "gzip"
        )

        val url = if (path.startsWith("http")) path else "$mainUrl$signPath" + (if (encodedQueryString.isNotBlank()) "?$encodedQueryString" else "")
        val rawBytes = app.get(url, headers = headers).body.bytes()
        val res = decodeResponseBody(rawBytes)
        if (res.contains("\"ciphertext\"") && res.contains("\"iv\"")) {
            return decryptV3Response(res, ts, nonce, v3KeyId!!)
        }
        return res
    }

    private suspend fun appPostV3(path: String, rawJsonBody: String): String {
        ensureV3Initialized()

        val signPath = if (path.startsWith("/")) path else "/$path"
        val ts = (System.currentTimeMillis() / 1000).toString()
        val nonceBytes = ByteArray(32)
        java.security.SecureRandom().nextBytes(nonceBytes)
        val nonce = android.util.Base64.encodeToString(nonceBytes, android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP)

        val bodyBytes = rawJsonBody.toByteArray(Charsets.UTF_8)
        val queryHash = MessageDigest.getInstance("SHA-256").digest(ByteArray(0)).joinToString("") { "%02x".format(it) }
        val bodyHash = MessageDigest.getInstance("SHA-256").digest(bodyBytes).joinToString("") { "%02x".format(it) }

        val messageToSign = "POST\n$signPath\n$queryHash\n$ts\n$nonce\n$bodyHash"

        val sigInstance = Signature.getInstance("SHA256withECDSA")
        sigInstance.initSign(v3PrivateKey)
        sigInstance.update(messageToSign.toByteArray())
        val v3Sig = "ecdsa=" + android.util.Base64.encodeToString(sigInstance.sign(), android.util.Base64.NO_WRAP)

        val nonceIron = UUID.randomUUID().toString().replace("-", "").take(8)
        val ironSig = generateSignature(signPath, ts, nonceIron)

        val headers = mapOf(
            "authorization" to "Bearer $authToken",
            "x-device-id" to deviceId,
            "x-key-id" to (v3KeyId ?: ""),
            "x-sig-v3" to v3Sig,
            "x-v3-ts" to ts,
            "x-v3-nonce" to nonce,
            "x-encrypt-response" to "1",
            "x-iron-sig" to ironSig,
            "x-iron-ts" to ts,
            "x-iron-nonce" to nonceIron,
            "content-type" to "application/json; charset=UTF-8",
            "user-agent" to "okhttp/4.12.0",
            "accept-encoding" to "gzip"
        )

        val rawBytes = app.post(
            "$mainUrl$signPath",
            headers = headers,
            requestBody = rawJsonBody.toRequestBody("application/json; charset=UTF-8".toMediaType())
        ).body.bytes()
        val res = decodeResponseBody(rawBytes)

        if (res.contains("\"ciphertext\"") && res.contains("\"iv\"")) {
            return decryptV3Response(res, ts, nonce, v3KeyId!!)
        }
        return res
    }

    private fun decryptV3Response(encryptedJson: String, ts: String, nonce: String, keyId: String): String {
        val json = parseJson<EncryptedResponse>(encryptedJson)
        val hMsg = "oscar-resp-v1|$keyId|$nonce|$ts"
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(hexToBytes(v3DeviceSecret!!), "HmacSHA256"))
        val aesKey = mac.doFinal(hMsg.toByteArray())

        val iv = android.util.Base64.decode(json.iv, android.util.Base64.NO_WRAP)
        val tag = android.util.Base64.decode(json.tag, android.util.Base64.NO_WRAP)
        val aad = android.util.Base64.decode(json.aad, android.util.Base64.NO_WRAP)
        val ciphertext = android.util.Base64.decode(json.ciphertext, android.util.Base64.NO_WRAP)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val gcmSpec = GCMParameterSpec(128, iv)
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), gcmSpec)
        cipher.updateAAD(aad)

        val decrypted = cipher.doFinal(ciphertext + tag)
        return String(decrypted, Charsets.UTF_8)
    }

    private suspend fun appGetV1(path: String, queryParams: Map<String, String>? = null): String {
        val ts = (System.currentTimeMillis() / 1000).toString()
        val nonce = UUID.randomUUID().toString().replace("-", "").take(8)
        val basePath = path.substringBefore("?")
        val signPath = if (basePath.startsWith("/")) basePath else "/$basePath"
        val sig = generateSignature(signPath, ts, nonce)

        val existingQuery = path.substringAfter("?", "").takeIf { it.isNotBlank() }
        val queryParts = mutableListOf<String>()
        existingQuery?.let { queryParts.add(it) }
        queryParams?.forEach { (k, v) -> queryParts.add("${enc(k)}=${enc(v)}") }
        val queryString = if (queryParts.isEmpty()) "" else "?" + queryParts.joinToString("&")

        val url = if (path.startsWith("http")) path else "$mainUrl$signPath$queryString"
        val headers = mapOf(
            "authorization" to "Bearer $authToken",
            "x-device-id" to deviceId,
            "x-iron-sig" to sig,
            "x-iron-ts" to ts,
            "x-iron-nonce" to nonce,
            "user-agent" to "okhttp/4.12.0",
            "accept-encoding" to "gzip"
        )
        val rawBytes = app.get(url, headers = headers).body.bytes()
        return decodeResponseBody(rawBytes)
    }
    private suspend fun appGetSmart(path: String, queryParams: Map<String, String>? = null, allowSwitch: Boolean = true): String {
        val v1Path = path.replace("/api/v3/", "/api/")
        val hasV3Version = path.contains("movies/show.php") ||
                           path.contains("episodes/show.php") ||
                           path.contains("anime/show.php") ||
                           path.contains("anime/episodes/show.php") ||
                           path.contains("channels/show.php") ||
                           path.contains("matches/show.php") ||
                           path.contains("wrestling/show.php") ||
                           path.contains("resolve.php")
        if (!hasV3Version) {
            return appGetV1(v1Path, queryParams)
        }

        val v3Path = if (path.contains("/api/v3/")) path else path.replace("/api/", "/api/v3/")
        if (useV3AsPrimary) {
            return try {
                val res = appGetV3(v3Path, queryParams)
                if ((res.contains("\"status\":\"error\"") || res.contains("\"message\":\"Forbidden\"")) && allowSwitch) {
                    appGetV1(v1Path, queryParams)
                } else {
                    res
                }
            } catch (_: Exception) {
                if (allowSwitch) appGetV1(v1Path, queryParams) else ""
            }
        }
        return try {
            val res = appGetV1(v1Path, queryParams)
            if ((res.contains("\"status\":\"error\"") || res.contains("\"message\":\"Forbidden\"")) && allowSwitch) {
                Log.d(name, "V1 returned Forbidden/Error -> Switching to V3")
                useV3AsPrimary = true
                appGetV3(v3Path, queryParams)
            } else {
                res
            }
        } catch (_: Exception) {
            if (allowSwitch) {
                useV3AsPrimary = true
                appGetV3(v3Path, queryParams)
            } else ""
        }
    }

    private suspend fun appGetUrlSmart(fullUrl: String, forceV3: Boolean = false): String {
        if (!fullUrl.startsWith(mainUrl)) {
            return decodeResponseBody(app.get(fullUrl).body.bytes())
        }
        val rel = fullUrl.removePrefix(mainUrl)
        val path = rel.substringBefore("?")
        val queryPart = rel.substringAfter("?", "").takeIf { it.isNotBlank() }
        val params = queryPart
            ?.split("&")
            ?.filter { it.isNotBlank() }
            ?.associate {
                val k = it.substringBefore("=")
                val v = it.substringAfter("=", "")
                k to URLDecoder.decode(v, "UTF-8")
            }
        return if (forceV3) appGetV3(if (path.contains("/api/v3/")) path else path.replace("/api/", "/api/v3/"), params)
        else appGetSmart(path, params)
    }
    override val mainPage: List<MainPageData>
        get() {
            cachedMainPage?.let { return it }

            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            val generatedPages = mutableListOf<MainPageData>()

            if (prefs.getBoolean("oscar_tab_matches", true)) {
                generatedPages.add(mainPageOf("/api/matches/" to "مباريات اليوم 🔴").first())
            }
            if (prefs.getBoolean("oscar_tab_channels", true)) {
                generatedPages.add(mainPageOf("/api/channels/?page=" to "القنوات المباشرة 📺").first())
            }
            if (prefs.getBoolean("oscar_tab_movies", true)) {
                generatedPages.add(mainPageOf("/api/movies/?page=" to "الأفلام").first())
            }
            if (prefs.getBoolean("oscar_tab_series", true)) {
                generatedPages.add(mainPageOf("/api/series/?page=" to "المسلسلات").first())
            }
            if (prefs.getBoolean("oscar_tab_anime", true)) {
                generatedPages.add(mainPageOf("/api/anime/?page=" to "الأنمي").first())
            }
            if (prefs.getBoolean("oscar_tab_wrestling", true)) {
                generatedPages.add(mainPageOf("/api/wrestling/?page=" to "المصارعة").first())
            }
            if (prefs.getBoolean("oscar_dynamic_home", true)) {
                generatedPages.add(mainPageOf("/api/v2/home.php" to "الرئيسية").first())
            }
            

            if (!isCalledFromSearch()) {
                cachedMainPage = generatedPages
            }
            return generatedPages
        }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        preInitV3InBackground()

        val requestData = request.data ?: ""
        val requestName = request.name ?: "القسم"
        if (requestData == "/api/matches/") {
            if (page > 1) return newHomePageResponse(emptyList(), hasNext = false)
            val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
            val resp = try { appGetSmart("/api/matches/", mapOf("date" to today)) } catch (_: Exception) { return newHomePageResponse(emptyList(), hasNext = false) }
            val parsed = try { parseJson<MatchesRoot>(resp) } catch (_: Exception) { null }

            val liveStatuses = setOf("1H", "2H", "HT", "ET", "P", "LIVE", "BT")
            val liveList = mutableListOf<SearchResponse>()
            val upcomingList = mutableListOf<SearchResponse>()

            parsed?.data?.leagues?.forEach { league ->
                val leagueName = league.leagueName ?: ""
                league.matches?.forEach { m ->
                    val status = m.status?.uppercase() ?: ""
                    val id = m.id ?: return@forEach
                    val home = m.homeTeam?.name ?: "فريق 1"
                    val away = m.awayTeam?.name ?: "فريق 2"
                    val poster = imgUrl(m.homeTeam?.logo ?: league.leagueLogo)

                    if (status in liveStatuses) {
                        val scoreStr = "${m.homeGoals ?: 0}-${m.awayGoals ?: 0}"
                        val title = "  مباشر 🔴: $home ($scoreStr) $away | $leagueName"
                        liveList.add(
                            newLiveSearchResponse(title, "$mainUrl/api/matches/show.php?id=$id", TvType.Live) {
                                this.posterUrl = poster
                            }
                        )
                    } else if (status == "NS" && !m.channels.isNullOrEmpty()) {
                        val timeStr = m.matchTime ?: ""
                        val title = "⏰ $timeStr | $home 🆚 $away ($leagueName)"
                        upcomingList.add(
                            newLiveSearchResponse(title, "$mainUrl/api/matches/show.php?id=$id", TvType.Live) {
                                this.posterUrl = poster
                            }
                        )
                    }
                }
            }
            val finalMatches = if (liveList.isNotEmpty()) liveList else upcomingList
            val sectionTitle = if (liveList.isNotEmpty()) "مباريات مباشرة الآن 🔴" else "مباريات اليوم القادمة ⚽"

            return newHomePageResponse(sectionTitle, finalMatches, hasNext = false)
        }
        if (requestData.startsWith("/api/channels/")) {
            val fullUrl = "/api/channels/?page=$page&limit=30"
            val resp = try { appGetSmart(fullUrl) } catch (_: Exception) { return newHomePageResponse(emptyList(), hasNext = false) }
            val parsed = try { parseJson<GenericListRoot>(resp) } catch (_: Exception) { null }

            val results = parsed?.data?.mapNotNull { ch ->
                val id = ch.id ?: return@mapNotNull null
                val chName = ch.name ?: ch.titleAr ?: "قناة"
                val poster = pickPoster(ch.logo, ch.cover, ch.poster)
                newLiveSearchResponse(chName, "$mainUrl/api/channels/show.php?id=$id", TvType.Live) {
                    this.posterUrl = poster
                }
            } ?: emptyList()

            val hasMore = (parsed?.pagination?.totalPages?.let { page < it }) ?: (results.size >= 30)
            return newHomePageResponse(requestName, results, hasNext = hasMore)
        }
        if (requestData == "/api/v2/home.php") {
            if (page > 1) return newHomePageResponse(emptyList(), hasNext = false)

            val homePageLists = mutableListOf<HomePageList>()
            val responseString = appGetSmart(requestData, mapOf("app_version" to "19"))
            val homeRoot = try { parseJson<HomeRoot>(responseString) } catch (_: Exception) { null }

            homeRoot?.data?.sections?.forEach { sec ->
                val sectionTitle = sec.titleAr?.takeIf { it.isNotBlank() } ?: sec.titleEn ?: return@forEach
                val secType = sec.sectionType ?: ""
                if (secType == "today_matches" || secType == "promo_banner_section" || secType == "promo_cards_row") {
                    return@forEach
                }

                val sectionItems = sec.items?.mapNotNull { item ->
                    mapMediaItemToSearchResponse(item, secType)
                } ?: emptyList()

                if (sectionItems.isNotEmpty()) {
                    val isHorizontal = secType == "latest_episodes" || secType.contains("spotlight")
                    val hpList = HomePageList(sectionTitle, sectionItems, isHorizontalImages = isHorizontal)
                    val paginationUrl = when {
                        secType == "latest_episodes" -> "/api/episodes/?page="
                        secType.contains("movies") -> "/api/movies/?page="
                        secType.contains("wrestling") -> "/api/wrestling/?page="
                        else -> "/api/series/?page="
                    }
                    injectUrlToHomePageList(hpList, paginationUrl, sectionTitle)
                    homePageLists.add(hpList)
                }
            }

            return newHomePageResponse(homePageLists, hasNext = false)
        }
        val fullUrl = if (requestData.contains("page=")) "$requestData$page&limit=20" else "$requestData$page"
        val responseString = try { appGetSmart(fullUrl) } catch (_: Exception) { return newHomePageResponse(emptyList(), hasNext = false) }
        val parsed = try { parseJson<GenericListRoot>(responseString) } catch (_: Exception) { null }

        val forcedType = when {
            requestData.contains("wrestling") || requestData.contains("movies") -> TvType.Movie
            requestData.contains("anime") -> TvType.Anime
            else -> TvType.TvSeries
        }

        val results = parsed?.data?.mapNotNull { item ->
            val id = item.itemId ?: item.id ?: return@mapNotNull null
            val isWrestling = requestData.contains("wrestling")
            val isEpisode = requestData.contains("episodes") || item.episodeNumber != null

            if (isEpisode) {
                val epNum = item.episodeNumber ?: 1
                val sTitle = item.seriesTitle ?: "حلقة"
                val title = "$sTitle - ح$epNum"
                val poster = pickPoster(item.thumbnail, item.seriesPoster, item.poster, item.seriesBanner)
                newMovieSearchResponse(title, "$mainUrl/api/episodes/show.php?id=$id", TvType.TvSeries) {
                    this.posterUrl = poster
                    this.score = ratingToScore(item.rating)
                }
            } else {
                val title = item.titleAr ?: item.titleEn ?: item.seriesTitle ?: "مجهول"
                val poster = pickPoster(item.poster, item.seriesPoster, item.thumbnail, item.banner, item.seriesBanner)
                val detailUrl = when {
                    isWrestling -> "$mainUrl/api/wrestling/show.php?id=$id"
                    forcedType == TvType.Movie -> "$mainUrl/api/movies/show.php?id=$id"
                    forcedType == TvType.Anime -> "$mainUrl/api/anime/show.php?id=$id"
                    else -> "$mainUrl/api/series/show.php?id=$id"
                }

                when (forcedType) {
                    TvType.Movie -> newMovieSearchResponse(title, detailUrl, TvType.Movie) {
                        this.posterUrl = poster
                        this.year = item.releaseYear?.toString()?.toIntOrNull()
                        this.score = ratingToScore(item.rating)
                    }
                    TvType.Anime -> newAnimeSearchResponse(title, detailUrl, TvType.Anime) {
                        this.posterUrl = poster
                        this.year = item.releaseYear?.toString()?.toIntOrNull()
                        this.score = ratingToScore(item.rating)
                    }
                    else -> newTvSeriesSearchResponse(title, detailUrl, TvType.TvSeries) {
                        this.posterUrl = poster
                        this.year = item.releaseYear?.toString()?.toIntOrNull()
                        this.score = ratingToScore(item.rating)
                    }
                }
            }
        } ?: emptyList()

        val hasMore = (parsed?.pagination?.totalPages?.let { page < it }) ?: (results.size >= 20)
        return newHomePageResponse(requestName, results, hasNext = hasMore)
    }

    private fun mapMediaItemToSearchResponse(item: HomeMediaItem, secType: String): SearchResponse? {
        if (item.itemType == "content_list") return null
        val id = item.itemId ?: item.id ?: return null
        val isEpisode = secType == "latest_episodes" || item.episodeNumber != null
        val isWrestling = secType.contains("wrestling") || item.itemType == "wrestling"

        return if (isEpisode) {
            val epNum = item.episodeNumber ?: 1
            val sNum = item.seasonNumber ?: 1
            val sTitle = item.seriesTitle ?: "حلقة"
            val title = "$sTitle - م$sNum ح$epNum"
            val poster = pickPoster(item.thumbnail, item.seriesPoster, item.poster, item.seriesBanner)
            newMovieSearchResponse(title, "$mainUrl/api/episodes/show.php?id=$id", TvType.TvSeries) {
                this.posterUrl = poster
                this.score = ratingToScore(item.rating)
            }
        } else if (isWrestling) {
            val title = item.titleAr ?: item.titleEn ?: "عرض مصارعة"
            val poster = pickPoster(item.poster, item.thumbnail, item.banner)
            newMovieSearchResponse(title, "$mainUrl/api/wrestling/show.php?id=$id", TvType.Movie) {
                this.posterUrl = poster
                this.year = item.releaseYear?.toString()?.toIntOrNull()
                this.score = ratingToScore(item.rating)
            }
        } else {
            val isMovie = secType.contains("movies") || item.itemType == "movie"
            val isAnime = secType.contains("anime") || item.itemType == "anime" || item.itemType == "anime_movie"
            val type = when {
                isMovie -> TvType.Movie
                isAnime -> TvType.Anime
                else -> TvType.TvSeries
            }
            val title = item.titleAr ?: item.titleEn ?: item.seriesTitle ?: "مجهول"
            val poster = pickPoster(item.poster, item.seriesPoster, item.thumbnail, item.bgImage, item.banner)
            val detailUrl = when (type) {
                TvType.Movie -> "$mainUrl/api/movies/show.php?id=$id"
                TvType.Anime -> "$mainUrl/api/anime/show.php?id=$id"
                else -> "$mainUrl/api/series/show.php?id=$id"
            }

            when (type) {
                TvType.Movie -> newMovieSearchResponse(title, detailUrl, TvType.Movie) {
                    this.posterUrl = poster
                    this.year = item.releaseYear?.toString()?.toIntOrNull()
                    this.score = ratingToScore(item.rating)
                }
                TvType.Anime -> newAnimeSearchResponse(title, detailUrl, TvType.Anime) {
                    this.posterUrl = poster
                    this.year = item.releaseYear?.toString()?.toIntOrNull()
                    this.score = ratingToScore(item.rating)
                }
                else -> newTvSeriesSearchResponse(title, detailUrl, TvType.TvSeries) {
                    this.posterUrl = poster
                    this.year = item.releaseYear?.toString()?.toIntOrNull()
                    this.score = ratingToScore(item.rating)
                }
            }
        }
    }
    override suspend fun search(query: String): List<SearchResponse>? {
        return search(query, 1)?.items
    }

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        preInitV3InBackground()

        val allResults = mutableListOf<SearchResponse>()
        var anyHasMore = false
        val sections = listOf(
            Triple("/api/movies/", TvType.Movie, "movies"),
            Triple("/api/series/", TvType.TvSeries, "series"),
            Triple("/api/anime/", TvType.Anime, "anime"),
            Triple("/api/wrestling/", TvType.Movie, "wrestling"),
            Triple("/api/channels/", TvType.Live, "channels")
        )

        for ((path, type, _) in sections) {
            val (items, hasMore) = searchSection(path, query, page, type)
            allResults.addAll(items)
            if (hasMore) anyHasMore = true
        }

        return newSearchResponseList(allResults, anyHasMore)
    }

    private suspend fun searchSection(
        path: String,
        query: String,
        page: Int,
        type: TvType
    ): Pair<List<SearchResponse>, Boolean> {
        val responseString = try {
            appGetSmart(path, mapOf("search" to query, "page" to page.toString(), "limit" to "20"))
        } catch (e: Exception) {
            return Pair(emptyList(), false)
        }

        val parsed = try { parseJson<SectionListRoot>(responseString) } catch (e: Exception) { return Pair(emptyList(), false) }
        val data = parsed.data ?: return Pair(emptyList(), false)
        val results = mutableListOf<SearchResponse>()

        for (item in data) {
            val id = item.id ?: continue
            val title = item.name ?: item.titleAr ?: item.titleEn ?: "مجهول"
            val poster = pickPoster(item.logo, item.poster, item.seriesPoster, item.thumbnail, item.banner)
            val detailUrl = when {
                path.contains("channels") -> "$mainUrl/api/channels/show.php?id=$id"
                path.contains("wrestling") -> "$mainUrl/api/wrestling/show.php?id=$id"
                type == TvType.Movie -> "$mainUrl/api/movies/show.php?id=$id"
                type == TvType.Anime -> "$mainUrl/api/anime/show.php?id=$id"
                else -> "$mainUrl/api/series/show.php?id=$id"
            }
            val scoreObj = ratingToScore(item.rating)

            val searchResponse = when (type) {
                TvType.Live -> newLiveSearchResponse(title, detailUrl, TvType.Live) {
                    this.posterUrl = poster
                }
                TvType.Movie -> newMovieSearchResponse(title, detailUrl, TvType.Movie) {
                    this.posterUrl = poster
                    this.year = item.releaseYear?.toString()?.toIntOrNull()
                    this.score = scoreObj
                }
                TvType.Anime -> newAnimeSearchResponse(title, detailUrl, TvType.Anime) {
                    this.posterUrl = poster
                    this.year = item.releaseYear?.toString()?.toIntOrNull()
                    this.score = scoreObj
                }
                else -> newTvSeriesSearchResponse(title, detailUrl, TvType.TvSeries) {
                    this.posterUrl = poster
                    this.year = item.releaseYear?.toString()?.toIntOrNull()
                    this.score = scoreObj
                }
            }
            results.add(searchResponse)
        }

        val totalPages = parsed.pagination?.totalPages
        val hasMore = when {
            totalPages != null -> page < totalPages
            else -> data.size >= 20
        }
        return Pair(results, hasMore)
    }
    override suspend fun load(url: String): LoadResponse {
        preInitV3InBackground()
        if (url.contains("/channels/show.php")) {
            val resp = appGetUrlSmart(url)
            val parsed = parseJson<ChannelDetailRoot>(resp)
            val ch = parsed.data ?: throw ErrorLoadingException("Invalid Channel Data")
            val title = ch.name ?: "قناة مباشرة"
            val poster = pickPoster(ch.logo, ch.cover)
            return newLiveStreamLoadResponse(title, url, url) {
                this.posterUrl = poster
                this.plot = ch.frequency
            }
        }
        if (url.contains("/matches/show.php")) {
            val resp = appGetUrlSmart(url)
            val parsed = parseJson<MatchDetailRoot>(resp)
            val m = parsed.data ?: throw ErrorLoadingException("Invalid Match Data")
            val title = "${m.homeTeam?.name ?: "فريق 1"} 🆚 ${m.awayTeam?.name ?: "فريق 2"}"
            val poster = imgUrl(m.homeTeam?.logo ?: m.league?.logo)
            return newLiveStreamLoadResponse(title, url, url) {
                this.posterUrl = poster
                this.plot = "${m.league?.name ?: ""} | ${m.matchTime ?: ""}"
            }
        }
        if (url.contains("/wrestling/show.php")) {
            val resp = appGetUrlSmart(url)
            val parsed = parseJson<WrestlingDetailRoot>(resp)
            val data = parsed.data ?: throw ErrorLoadingException("Invalid Wrestling Data")

            val title = data.titleAr ?: data.titleEn ?: "عرض مصارعة"
            val poster = pickPoster(data.poster, data.banner)
            val desc = data.description
            val ratingScore = ratingToScore(data.rating)

            val tags = mutableListOf<String>()
            data.category?.name?.let { tags.add(it) }
            data.releaseYear?.toString()?.let { tags.add(it) }
            data.contentType?.let { tags.add(it) }

            val superstars: List<ActorData>? = data.superstars?.mapNotNull { s ->
                val name = s.nameAr ?: s.nameEn ?: return@mapNotNull null
                val img = imgUrl(s.photo) ?: "defaultImages/not_available.jpg"
                ActorData(Actor(name = name, image = img), roleString = "مصارع")
            }

            return newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = desc
                this.year = data.releaseYear?.toString()?.toIntOrNull()
                this.tags = tags
                this.score = ratingScore
                this.actors = superstars
            }
        }
        if (url.contains("/episodes/show.php")) {
            val resp = appGetUrlSmart(url)
            val epDetail = try { parseJson<EpisodeDetailRoot>(resp) } catch (_: Exception) { null }
            val title = epDetail?.data?.title?.takeIf { it.isNotBlank() } ?: "الحلقة"
            val poster = imgUrl(epDetail?.data?.thumbnail) ?: imgUrl(epDetail?.data?.seriesPoster)
            val epType = if (url.contains("anime")) TvType.Anime else TvType.TvSeries
            return newMovieLoadResponse(title, url, epType, url) {
                this.posterUrl = poster
                this.plot = epDetail?.data?.description
            }
        }

        val responseString = appGetUrlSmart(url)
        val parsed = parseJson<DetailRoot>(responseString)
        val data = parsed.data ?: throw ErrorLoadingException("Invalid Data")

        val title = data.titleAr ?: data.titleEn ?: "مجهول"
        val poster = pickPoster(data.poster, data.banner)
        val description = data.story
        val isAnime = url.contains("anime")
        val isMovie = url.contains("movies")
        val ratingScore = ratingToScore(data.rating)

        val tags = mutableListOf<String>()
        fun addGenre(item: Any?) {
            when (item) {
                is String -> {
                    item.split(",").forEach { g ->
                        val clean = g.trim()
                        if (clean.isNotBlank() && !tags.contains(clean)) tags.add(clean)
                    }
                }
                is Map<*, *> -> {
                    val name = (item["name"] ?: item["title"] ?: item["name_ar"] ?: item["name_en"])?.toString()?.trim()
                    if (!name.isNullOrBlank() && !tags.contains(name)) tags.add(name)
                }
                is List<*> -> {
                    item.forEach { addGenre(it) }
                }
            }
        }
        addGenre(data.genres)
        addGenre(data.genreList)
        data.releaseYear?.toString()?.let { if (it.isNotBlank() && !tags.contains(it)) tags.add(it) }
        data.ageRating?.let { if (it.isNotBlank() && !tags.contains(it)) tags.add(it) }
        data.countryName?.let { if (it.isNotBlank() && !tags.contains(it)) tags.add(it) }

        val actors: List<ActorData>? = data.actors?.mapNotNull { a ->
            val n = a.name?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val img = imgUrl(a.photo) ?: "defaultImages/not_available.jpg"
            ActorData(Actor(name = n, image = img), roleString = a.roleName)
        }

        val yearInt = data.releaseYear?.toString()?.toIntOrNull()
        val hasDirectLinks = !data.watchLinks.isNullOrEmpty()
        val animeTypeLower = data.animeType?.trim()?.lowercase()
        val isAnimeMovie = isAnime && (
            animeTypeLower in setOf("movie", "special", "ova") ||
            (data.seasons.isNullOrEmpty() && hasDirectLinks)
        )

        if (isMovie || isAnimeMovie) {
            val mediaType = if (isAnime) TvType.Anime else TvType.Movie
            return newMovieLoadResponse(title, url, mediaType, url) {
                this.posterUrl = poster
                this.plot = description
                this.year = yearInt
                this.tags = tags
                this.score = ratingScore
                this.actors = actors
            }
        }

        val episodes = mutableListOf<Episode>()
        if (isAnime) {
            val seasons: List<SeasonItem> = data.seasons ?: emptyList()
            for (season in seasons) {
                val seasonId = season.id ?: continue
                val seasonNum = season.seasonNumber ?: 1
                val epsResponse = appGetSmart("/api/anime/episodes/", mapOf("season_id" to seasonId.toString(), "per_page" to "1000", "sort" to "desc"))
                val epsParsed = parseJson<EpisodesRoot>(epsResponse)
                val epsList: List<EpisodeItem> = epsParsed.data ?: emptyList()
                val seasonFallbackPoster = imgUrl(season.poster) ?: poster

                for (ep in epsList) {
                    val epId = ep.id ?: continue
                    val epNum = ep.episodeNumber ?: 1
                    val epPoster = imgUrl(ep.thumbnail) ?: imgUrl(ep.seriesPoster) ?: seasonFallbackPoster
                    episodes.add(
                        newEpisode("$mainUrl/api/v3/anime/episodes/show.php?id=$epId") {
                            this.name = ep.title?.takeIf { it.isNotBlank() } ?: "الحلقة $epNum"
                            this.season = seasonNum
                            this.episode = epNum
                            this.posterUrl = epPoster
                            this.description = ep.description
                        }
                    )
                }
            }
        } else {
            val seriesId = data.id ?: 0
            val seasonsResp = appGetSmart("/api/seasons/", mapOf("series_id" to seriesId.toString()))
            val seasonsParsed = parseJson<SeasonsRoot>(seasonsResp)
            val seasons: List<SeasonItem> = seasonsParsed.data ?: emptyList()

            for (season in seasons) {
                val seasonId = season.id ?: continue
                val seasonNum = season.seasonNumber ?: 1
                val epsResp = appGetSmart("/api/episodes/", mapOf("season_id" to seasonId.toString(), "per_page" to "1000"))
                val epsParsed = parseJson<EpisodesRoot>(epsResp)
                val epsList: List<EpisodeItem> = epsParsed.data ?: emptyList()
                val seasonFallbackPoster = imgUrl(season.poster) ?: poster

                for (ep in epsList) {
                    val epId = ep.id ?: continue
                    val epNum = ep.episodeNumber ?: 1
                    val epPoster = imgUrl(ep.thumbnail) ?: imgUrl(ep.seriesPoster) ?: seasonFallbackPoster
                    episodes.add(
                        newEpisode("$mainUrl/api/episodes/show.php?id=$epId") {
                            this.name = ep.title?.takeIf { it.isNotBlank() } ?: "الحلقة $epNum"
                            this.season = seasonNum
                            this.episode = epNum
                            this.posterUrl = epPoster
                            this.description = ep.description
                        }
                    )
                }
            }
        }

        val tvType = if (isAnime) TvType.Anime else TvType.TvSeries

        return newTvSeriesLoadResponse(title, url, tvType, episodes) {
            this.posterUrl = poster
            this.plot = description
            this.year = yearInt
            this.tags = tags
            this.score = ratingScore
            this.actors = actors
        }
    }
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var gotLinks = false
        var hasSwitchedInThisCall = false

        suspend fun emitResolvedLink(rawUrl: String?, deepLink: String?, serverName: String, qualityStr: String, isLive: Boolean) {
            if (rawUrl.isNullOrBlank()) return

            val extractedCookie = deepLink?.substringAfter("cookies=", "")
                ?.takeIf { it.isNotBlank() }
                ?.substringBefore("&")
                ?.let { try { URLDecoder.decode(it, "UTF-8") } catch (_: Exception) { null } }

            val extractedUa = deepLink?.substringAfter("ua=", "")
                ?.takeIf { it.isNotBlank() }
                ?.substringBefore("&")
                ?.let { try { URLDecoder.decode(it, "UTF-8") } catch (_: Exception) { null } }

            val finalCookie = if (!extractedCookie.isNullOrBlank()) extractedCookie else DEFAULT_COOKIE
            val finalUa = if (!extractedUa.isNullOrBlank()) extractedUa else if (isLive) LIVE_UA else PLAY_UA

            val finalUrl = if (rawUrl.endsWith("/index.css")) {
                rawUrl.removeSuffix("/index.css") + "/index.m3u"
            } else {
                rawUrl
            }

            val linkType = when {
                finalUrl.contains(".mp4") -> ExtractorLinkType.VIDEO
                else -> ExtractorLinkType.M3U8
            }

            val linkHeaders = mapOf(
                "User-Agent" to finalUa,
                "Cookie" to finalCookie,
                "Connection" to "Keep-Alive",
                "Accept-Encoding" to "gzip"
            )

            val extractor = newExtractorLink(
                source = this.name,
                name = listOfNotNull(serverName, qualityStr.takeIf { it.isNotBlank() && it != "متعدد" }).joinToString(" "),
                url = finalUrl,
                type = linkType
            ) {
                this.headers = linkHeaders
                this.quality = qualityStr.replace("p", "").toIntOrNull()
                    ?.let { q -> Qualities.entries.firstOrNull { it.value == q }?.value }
                    ?: Qualities.Unknown.value
            }
            callback(extractor)
            gotLinks = true
        }
        if (data.contains("/channels/show.php")) {
            var resp = appGetUrlSmart(data, forceV3 = useV3AsPrimary)
            var ch = try { parseJson<ChannelDetailRoot>(resp).data } catch (_: Exception) { null }
            val hasCssTrap = ch?.streams?.any { it.streamUrl?.contains(".css") == true } == true

            if ((ch == null || hasCssTrap) && !hasSwitchedInThisCall) {
                hasSwitchedInThisCall = true
                useV3AsPrimary = !useV3AsPrimary
                resp = appGetUrlSmart(data, forceV3 = useV3AsPrimary)
                ch = try { parseJson<ChannelDetailRoot>(resp).data } catch (_: Exception) { null }
            }

            if (ch == null) return false
            val cid = ch.id?.toString()?.toIntOrNull() ?: return false
            val streams = ch.streams ?: return false

            for (st in streams) {
                val lid = st.id?.toString()?.toIntOrNull()
                if (!st.streamUrl.isNullOrBlank() && !st.streamUrl.contains(".css")) {
                    emitResolvedLink(st.streamUrl, null, ch.name ?: "Live", st.quality ?: "", true)
                } else if (lid != null) {
                    val resolveBody = """{"cid":$cid,"k":"watch","lid":$lid,"t":"channel"}"""
                    val resText = appPostV3("/api/v3/resolve.php", resolveBody)
                    val resParsed = try { parseJson<ResolveRoot>(resText) } catch (_: Exception) { null }
                    resParsed?.data?.let { d ->
                        emitResolvedLink(d.url, d.deepLink, d.server ?: ch.name ?: "Live", d.quality ?: st.quality ?: "", true)
                    }
                }
            }
            return gotLinks
        }
        if (data.contains("/matches/show.php")) {
            var resp = appGetUrlSmart(data, forceV3 = useV3AsPrimary)
            var m = try { parseJson<MatchDetailRoot>(resp).data } catch (_: Exception) { null }

            if (m == null && !hasSwitchedInThisCall) {
                hasSwitchedInThisCall = true
                useV3AsPrimary = !useV3AsPrimary
                resp = appGetUrlSmart(data, forceV3 = useV3AsPrimary)
                m = try { parseJson<MatchDetailRoot>(resp).data } catch (_: Exception) { null }
            }

            if (m == null) return false
            val cid = m.id?.toString()?.toIntOrNull() ?: return false
            val channels = m.channels ?: return false
            for (ch in channels) {
                val chName = ch.channelName ?: "بث مباشر"
                val streams = ch.streams ?: continue
                for (st in streams) {
                    val lid = st.id?.toString()?.toIntOrNull() ?: continue
                    val resolveBody = """{"cid":$cid,"k":"watch","lid":$lid,"t":"match"}"""
                    val resText = appPostV3("/api/v3/resolve.php", resolveBody)
                    val resParsed = try { parseJson<ResolveRoot>(resText) } catch (_: Exception) { null }
                    resParsed?.data?.let { d ->
                        emitResolvedLink(d.url, d.deepLink, chName, d.quality ?: st.quality ?: "", true)
                    }
                }
            }
            return gotLinks
        }
        var resp = appGetUrlSmart(data, forceV3 = useV3AsPrimary)
        var detailData = try { parseJson<EpisodeDetailRoot>(resp).data } catch (_: Exception) { null }
        val hasCssLinks = detailData?.watchLinks?.any { it.url?.contains(".css") == true } == true
        val needsResolveOnly = detailData?.watchLinks?.all { it.url.isNullOrBlank() } == true

        if ((detailData == null || hasCssLinks) && !hasSwitchedInThisCall) {
            hasSwitchedInThisCall = true
            useV3AsPrimary = !useV3AsPrimary // تبديل الـ API الأساسي للمرات القادمة
            Log.d(name, "Detected .css trap or failure! Switching useV3AsPrimary to $useV3AsPrimary (1-time retry)")
            resp = appGetUrlSmart(data, forceV3 = useV3AsPrimary)
            detailData = try { parseJson<EpisodeDetailRoot>(resp).data } catch (_: Exception) { null }
        }

        val watchLinks = detailData?.watchLinks ?: return false
        val cid = detailData.id?.toString()?.toIntOrNull() ?: data.substringAfter("id=").substringBefore("&").toIntOrNull() ?: 0
        val typeKey = when {
            data.contains("movies") -> "movie"
            data.contains("anime/episodes") -> "anime"
            data.contains("anime") -> "anime_movie"
            data.contains("episodes") -> "episode"
            data.contains("wrestling") -> "wrestling"
            else -> "movie"
        }

        for (link in watchLinks) {
            val label = link.serverName ?: "Server"
            val qualityStr = link.quality ?: ""

            if (!link.url.isNullOrBlank() && !link.url.contains(".css")) {
                emitResolvedLink(link.url, link.deepLink, label, qualityStr, false)
            } else {
                val lid = link.id?.toString()?.toIntOrNull() ?: link.episodeId?.toString()?.toIntOrNull() ?: continue
                val resolveBody = """{"cid":$cid,"k":"watch","lid":$lid,"t":"$typeKey"}"""
                val resText = try { appPostV3("/api/v3/resolve.php", resolveBody) } catch (_: Exception) { "" }
                val resParsed = try { parseJson<ResolveRoot>(resText) } catch (_: Exception) { null }
                resParsed?.data?.let { d ->
                    if (d.url?.contains(".css") == true && !hasSwitchedInThisCall) {
                        useV3AsPrimary = !useV3AsPrimary
                    }
                    emitResolvedLink(d.url, d.deepLink, d.server ?: label, d.quality ?: qualityStr, false)
                }
            }
        }
        return gotLinks
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class AnonRoot(@JsonProperty("data") val data: AnonData? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class AnonData(@JsonProperty("token") val token: String? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class ChallengeResponse(@JsonProperty("challenge") val challenge: String? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class RegisterResponse(
        @JsonProperty("key_id") val key_id: String? = null,
        @JsonProperty("device_secret") val device_secret: String? = null,
        @JsonProperty("hot_token") val hot_token: String? = null,
        @JsonProperty("token") val token: String? = null,
        @JsonProperty("access_token") val access_token: String? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class EncryptedResponse(
        @JsonProperty("iv") val iv: String,
        @JsonProperty("tag") val tag: String,
        @JsonProperty("aad") val aad: String,
        @JsonProperty("ciphertext") val ciphertext: String
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class ResolveRoot(@JsonProperty("data") val data: ResolveData? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class ResolveData(
        @JsonProperty("url") val url: String? = null,
        @JsonProperty("deep_link") val deepLink: String? = null,
        @JsonProperty("quality") val quality: String? = null,
        @JsonProperty("server") val server: String? = null
    )
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class MatchesRoot(@JsonProperty("data") val data: MatchesData? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class MatchesData(@JsonProperty("leagues") val leagues: List<LeagueItem>? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class LeagueItem(
        @JsonProperty("league_name") val leagueName: String? = null,
        @JsonProperty("league_logo") val leagueLogo: String? = null,
        @JsonProperty("matches") val matches: List<MatchItem>? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class MatchItem(
        @JsonProperty("id") val id: Any? = null,
        @JsonProperty("status") val status: String? = null,
        @JsonProperty("match_time") val matchTime: String? = null,
        @JsonProperty("home_goals") val homeGoals: Int? = null,
        @JsonProperty("away_goals") val awayGoals: Int? = null,
        @JsonProperty("home_team") val homeTeam: TeamInfo? = null,
        @JsonProperty("away_team") val awayTeam: TeamInfo? = null,
        @JsonProperty("channels") val channels: List<Any>? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class TeamInfo(
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("logo") val logo: String? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class MatchDetailRoot(@JsonProperty("data") val data: MatchDetailData? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class MatchDetailData(
        @JsonProperty("id") val id: Any? = null,
        @JsonProperty("match_time") val matchTime: String? = null,
        @JsonProperty("home_team") val homeTeam: TeamInfo? = null,
        @JsonProperty("away_team") val awayTeam: TeamInfo? = null,
        @JsonProperty("league") val league: TeamInfo? = null,
        @JsonProperty("channels") val channels: List<MatchChannel>? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class MatchChannel(
        @JsonProperty("channel_name") val channelName: String? = null,
        @JsonProperty("commentator") val commentator: String? = null,
        @JsonProperty("streams") val streams: List<StreamItem>? = null
    )
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class ChannelDetailRoot(@JsonProperty("data") val data: ChannelDetailData? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class ChannelDetailData(
        @JsonProperty("id") val id: Any? = null,
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("logo") val logo: String? = null,
        @JsonProperty("cover") val cover: String? = null,
        @JsonProperty("frequency") val frequency: String? = null,
        @JsonProperty("streams") val streams: List<StreamItem>? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class StreamItem(
        @JsonProperty("id") val id: Any? = null,
        @JsonProperty("stream_url") val streamUrl: String? = null,
        @JsonProperty("quality") val quality: String? = null
    )
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class HomeRoot(
        @JsonProperty("status") val status: String? = null,
        @JsonProperty("data") val data: HomeData? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class HomeData(
        @JsonProperty("sections") val sections: List<HomeSectionItem>? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class HomeSectionItem(
        @JsonProperty("id") val id: Any? = null,
        @JsonProperty("section_type") val sectionType: String? = null,
        @JsonProperty("title_ar") val titleAr: String? = null,
        @JsonProperty("title_en") val titleEn: String? = null,
        @JsonProperty("items") val items: List<HomeMediaItem>? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class HomeMediaItem(
        @JsonProperty("id") val id: Any? = null,
        @JsonProperty("item_id") val itemId: Any? = null,
        @JsonProperty("item_type") val itemType: String? = null,
        @JsonProperty("title_ar") val titleAr: String? = null,
        @JsonProperty("title_en") val titleEn: String? = null,
        @JsonProperty("series_title") val seriesTitle: String? = null,
        @JsonProperty("poster") val poster: String? = null,
        @JsonProperty("series_poster") val seriesPoster: String? = null,
        @JsonProperty("thumbnail") val thumbnail: String? = null,
        @JsonProperty("banner") val banner: String? = null,
        @JsonProperty("series_banner") val seriesBanner: String? = null,
        @JsonProperty("bg_image") val bgImage: String? = null,
        @JsonProperty("rating") val rating: Any? = null,
        @JsonProperty("release_year") val releaseYear: Any? = null,
        @JsonProperty("season_number") val seasonNumber: Any? = null,
        @JsonProperty("episode_number") val episodeNumber: Any? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class GenericListRoot(
        @JsonProperty("data") val data: List<MediaItem>? = null,
        @JsonProperty("pagination") val pagination: PaginationRoot? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class SectionListRoot(
        @JsonProperty("data") val data: List<MediaItem>? = null,
        @JsonProperty("pagination") val pagination: PaginationRoot? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class PaginationRoot(
        @JsonProperty("total_pages") val totalPages: Int? = null
    )
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class MediaItem(
        @JsonProperty("id") val id: Any? = null,
        @JsonProperty("item_id") val itemId: Any? = null,
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("logo") val logo: String? = null,
        @JsonProperty("cover") val cover: String? = null,
        @JsonProperty("item_type") val itemType: String? = null,
        @JsonProperty("title_ar") val titleAr: String? = null,
        @JsonProperty("title_en") val titleEn: String? = null,
        @JsonProperty("series_title") val seriesTitle: String? = null,
        @JsonProperty("poster") val poster: String? = null,
        @JsonProperty("series_poster") val seriesPoster: String? = null,
        @JsonProperty("thumbnail") val thumbnail: String? = null,
        @JsonProperty("banner") val banner: String? = null,
        @JsonProperty("series_banner") val seriesBanner: String? = null,
        @JsonProperty("release_year") val releaseYear: Any? = null,
        @JsonProperty("rating") val rating: Any? = null,
        @JsonProperty("episode_number") val episodeNumber: Any? = null
    )
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class WrestlingDetailRoot(@JsonProperty("data") val data: WrestlingDetailData? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class WrestlingDetailData(
        @JsonProperty("id") val id: Any? = null,
        @JsonProperty("title_ar") val titleAr: String? = null,
        @JsonProperty("title_en") val titleEn: String? = null,
        @JsonProperty("description") val description: String? = null,
        @JsonProperty("poster") val poster: String? = null,
        @JsonProperty("banner") val banner: String? = null,
        @JsonProperty("rating") val rating: Any? = null,
        @JsonProperty("release_year") val releaseYear: Any? = null,
        @JsonProperty("content_type") val contentType: String? = null,
        @JsonProperty("category") val category: WrestlingCategory? = null,
        @JsonProperty("superstars") val superstars: List<WrestlingSuperstar>? = null,
        @JsonProperty("watch_links") val watchLinks: List<WatchLink>? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class WrestlingCategory(
        @JsonProperty("id") val id: Any? = null,
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("logo") val logo: String? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class WrestlingSuperstar(
        @JsonProperty("id") val id: Any? = null,
        @JsonProperty("name_ar") val nameAr: String? = null,
        @JsonProperty("name_en") val nameEn: String? = null,
        @JsonProperty("photo") val photo: String? = null
    )
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class DetailRoot(@JsonProperty("data") val data: MediaDetail? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class MediaDetail(
        @JsonProperty("id") val id: Any? = null,
        @JsonProperty("title_ar") val titleAr: String? = null,
        @JsonProperty("title_en") val titleEn: String? = null,
        @JsonProperty("story") val story: String? = null,
        @JsonProperty("poster") val poster: String? = null,
        @JsonProperty("banner") val banner: String? = null,
        @JsonProperty("rating") val rating: Any? = null,
        @JsonProperty("release_year") val releaseYear: Any? = null,
        @JsonProperty("age_rating") val ageRating: String? = null,
        @JsonProperty("country_name") val countryName: String? = null,
        @JsonProperty("anime_type") val animeType: String? = null,
        @JsonProperty("genres") val genres: Any? = null,
        @JsonProperty("genre_list") val genreList: Any? = null,
        @JsonProperty("actors") val actors: List<ActorItem>? = null,
        @JsonProperty("seasons") val seasons: List<SeasonItem>? = null,
        @JsonProperty("watch_links") val watchLinks: List<WatchLink>? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class ActorItem(
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("photo") val photo: String? = null,
        @JsonProperty("role_name") val roleName: String? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class SeasonsRoot(@JsonProperty("data") val data: List<SeasonItem>? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class SeasonItem(
        @JsonProperty("id") val id: Any? = null,
        @JsonProperty("season_number") val seasonNumber: Int? = 1,
        @JsonProperty("poster") val poster: String? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class EpisodesRoot(@JsonProperty("data") val data: List<EpisodeItem>? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class EpisodeItem(
        @JsonProperty("id") val id: Any? = null,
        @JsonProperty("episode_number") val episodeNumber: Int? = null,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("thumbnail") val thumbnail: String? = null,
        @JsonProperty("series_poster") val seriesPoster: String? = null,
        @JsonProperty("description") val description: String? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class EpisodeDetailRoot(@JsonProperty("data") val data: EpisodeDetailData? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class EpisodeDetailData(
        @JsonProperty("id") val id: Any? = null,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("description") val description: String? = null,
        @JsonProperty("thumbnail") val thumbnail: String? = null,
        @JsonProperty("series_poster") val seriesPoster: String? = null,
        @JsonProperty("watch_links") val watchLinks: List<WatchLink>? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class WatchLink(
        @JsonProperty("id") val id: Any? = null,
        @JsonProperty("episode_id") val episodeId: Any? = null,
        @JsonProperty("url") val url: String? = null,
        @JsonProperty("server_name") val serverName: String? = null,
        @JsonProperty("quality") val quality: String? = null,
        @JsonProperty("deep_link") val deepLink: String? = null
    )
}
