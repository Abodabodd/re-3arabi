package com.faselhd

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.PathParser
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.Request as OkRequest
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.net.HttpURLConnection
import java.net.URL
import java.io.InputStream
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

class Settings : BottomSheetDialogFragment() {

    private fun dp(dp: Int): Int = (dp * resources.displayMetrics.density + 0.5f).toInt()
    private class PathDrawable(
        pathData: String,
        private val iconColor: Int,
        private val viewportWidth: Float = 24f,
        private val viewportHeight: Float = 24f
    ) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = iconColor
            style = Paint.Style.FILL
        }
        
        private val path: Path = try {
            PathParser.createPathFromPathData(pathData)
        } catch (e: Exception) {
            Path() // في حال حدوث أي خطأ لا ينهار التطبيق
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            val scaleX = b.width().toFloat() / viewportWidth
            val scaleY = b.height().toFloat() / viewportHeight
            val count = canvas.save()
            canvas.translate(b.left.toFloat(), b.top.toFloat())
            canvas.scale(scaleX, scaleY)
            canvas.drawPath(path, paint)
            canvas.restoreToCount(count)
        }

        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    override fun onStart() {
        super.onStart()
        val dialog = dialog as? BottomSheetDialog
        dialog?.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)?.let { sheet ->
            sheet.background = null
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val ctx = requireContext()

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(28))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#181926"))
                cornerRadii = floatArrayOf(
                    dp(24).toFloat(), dp(24).toFloat(),
                    dp(24).toFloat(), dp(24).toFloat(),
                    0f, 0f, 0f, 0f
                )
            }
        }

        val handle = View(ctx).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#45475A"))
                cornerRadius = dp(3).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(5)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(20)
            }
        }
        root.addView(handle)

        val title = TextView(ctx).apply {
            text = "مجتمع ودعم الإضافة"
            textSize = 19f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#CAD3F5"))
            gravity = Gravity.CENTER
        }
        root.addView(title)

        val subtitle = TextView(ctx).apply {
            text = "تابع التحديثات وانضم لمجتمع النقاش والمطورين"
            textSize = 12.5f
            setTextColor(Color.parseColor("#8087A2"))
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(22))
        }
        root.addView(subtitle)

        fun createPlatformCard(
            svgPath: String,
            iconTintColor: String,
            badgeBackgroundColor: String,
            titleText: String,
            descText: String,
            targetUrl: String
        ): View {
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(14), dp(16), dp(14))

                val shape = GradientDrawable().apply {
                    setColor(Color.parseColor("#24273A"))
                    cornerRadius = dp(16).toFloat()
                    setStroke(dp(1), Color.parseColor("#363A4F"))
                }
                background = RippleDrawable(
                    ColorStateList.valueOf(Color.parseColor("#3B4252")),
                    shape,
                    shape
                )

                isClickable = true
                isFocusable = true
                setOnClickListener {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl)))
                    } catch (e: Exception) { }
                }

                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(12)
                }
            }

            val iconBadge = ImageView(ctx).apply {
                setImageDrawable(PathDrawable(svgPath, Color.parseColor(iconTintColor)))
                setPadding(dp(10), dp(10), dp(10), dp(10))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(badgeBackgroundColor))
                    cornerRadius = dp(12).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                    marginEnd = dp(14)
                }
            }
            card.addView(iconBadge)

            val textContainer = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val cardTitle = TextView(ctx).apply {
                text = titleText
                textSize = 15f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#CAD3F5"))
            }
            textContainer.addView(cardTitle)

            val cardDesc = TextView(ctx).apply {
                text = descText
                textSize = 12f
                setTextColor(Color.parseColor("#A5ADCB"))
                setPadding(0, dp(2), 0, 0)
            }
            textContainer.addView(cardDesc)

            card.addView(textContainer)

            val arrow = TextView(ctx).apply {
                text = "↗"
                textSize = 17f
                setTextColor(Color.parseColor("#6E738D"))
                setTypeface(null, Typeface.BOLD)
            }
            card.addView(arrow)

            return card
        }
        val telegramSvg = "M 9.78 18.65 L 10.06 14.42 L 17.74 7.5 C 18.08 7.19 17.67 7.04 17.22 7.31 L 7.74 13.3 L 3.64 12 C 2.76 11.75 2.75 11.14 3.84 10.7 L 19.81 4.54 C 20.54 4.21 21.24 4.72 20.96 5.84 L 18.24 18.65 C 18.05 19.56 17.5 19.78 16.74 19.36 L 12.6 16.3 L 10.61 18.23 C 10.38 18.46 10.19 18.65 9.78 18.65 Z"
        
        val discordSvg = "M 19.27 5.33 C 17.94 4.71 16.5 4.26 15.0 4.0 C 14.9 4.0 14.85 4.1 14.8 4.2 C 14.6 4.55 14.4 5.0 14.25 5.3 C 12.75 5.05 11.25 5.05 9.75 5.3 C 9.6 5.0 9.4 4.55 9.2 4.2 C 9.15 4.1 9.1 4.0 9.0 4.0 C 7.5 4.26 6.06 4.71 4.73 5.33 C 2.0 9.4 1.26 13.37 1.63 17.29 C 3.43 18.61 5.16 19.41 6.87 19.94 C 7.27 19.39 7.63 18.81 7.94 18.2 C 7.37 17.98 6.83 17.72 6.3 17.42 C 6.41 17.34 6.52 17.25 6.63 17.17 C 10.07 18.74 13.78 18.74 17.18 17.17 C 17.29 17.26 17.4 17.34 17.51 17.42 C 16.99 17.73 16.44 17.98 15.86 18.2 C 16.18 18.81 16.54 19.39 16.94 19.94 C 18.66 19.41 20.39 18.61 22.19 17.29 C 22.63 12.76 21.46 8.83 19.27 5.33 Z M 8.52 14.91 C 7.49 14.91 6.63 13.96 6.63 12.79 C 6.63 11.62 7.47 10.67 8.52 10.67 C 9.58 10.67 10.42 11.63 10.41 12.79 C 10.41 13.96 9.57 14.91 8.52 14.91 Z M 15.49 14.91 C 14.46 14.91 13.6 13.96 13.6 12.79 C 13.6 11.62 14.44 10.67 15.49 10.67 C 16.55 10.67 17.39 11.63 17.38 12.79 C 17.38 13.96 16.55 14.91 15.49 14.91 Z"

        val githubSvg = "M 12.0 2.0 C 6.48 2.0 2.0 6.48 2.0 12.0 C 2.0 16.42 4.87 20.17 8.84 21.5 C 9.34 21.58 9.5 21.27 9.5 21.0 C 9.5 20.76 9.5 20.13 9.5 19.3 C 6.72 19.9 6.13 17.96 6.13 17.96 C 5.68 16.8 5.02 16.49 5.02 16.49 C 4.11 15.87 5.09 15.88 5.09 15.88 C 6.1 15.95 6.63 16.91 6.63 16.91 C 7.52 18.44 8.97 18.0 9.54 17.74 C 9.63 17.09 9.89 16.65 10.18 16.4 C 7.96 16.15 5.62 15.29 5.62 11.45 C 5.62 10.36 6.01 9.47 6.65 8.77 C 6.55 8.52 6.21 7.5 6.75 6.12 C 6.75 6.12 7.59 5.85 9.5 7.15 C 10.3 6.93 11.15 6.82 12.0 6.81 C 12.85 6.82 13.7 6.93 14.5 7.15 C 16.41 5.85 17.25 6.12 17.25 6.12 C 17.79 7.5 17.45 8.52 17.35 8.77 C 17.99 9.47 18.38 10.36 18.38 11.45 C 18.38 15.3 16.03 16.14 13.8 16.39 C 14.16 16.7 14.48 17.32 14.48 18.25 C 14.48 19.59 14.47 20.67 14.47 21.0 C 14.47 21.27 14.65 21.59 15.16 21.5 C 19.13 20.17 22.0 16.42 22.0 12.0 C 22.0 6.48 17.52 2.0 12.0 2.0 Z"

        root.addView(
            createPlatformCard(
                svgPath = telegramSvg,
                iconTintColor = "#FFFFFF",
                badgeBackgroundColor = "#229ED9",
                titleText = "قناة التليجرام",
                descText = "أحدث الإصدارات، الروابط والأخبار",
                targetUrl = "https://t.me/cs3iq"
            )
        )

        root.addView(
            createPlatformCard(
                svgPath = discordSvg,
                iconTintColor = "#FFFFFF",
                badgeBackgroundColor = "#5865F2",
                titleText = "سيرفر الديسكورد",
                descText = "نقاشات المجتمع، الدعم الفني والاقتراحات",
                targetUrl = "https://discord.gg/zfaXdKpbDH"
            )
        )

        root.addView(
            createPlatformCard(
                svgPath = githubSvg,
                iconTintColor = "#CAD3F5",
                badgeBackgroundColor = "#313244",
                titleText = "مشروع GitHub",
                descText = "المستودع المفتوح، الإبلاغ عن مشاكل والمساهمة",
                targetUrl = "https://github.com/Abodabodd/re-3arabi"
            )
        )

        return root
    }
}
class FASELHD(private val context: Context) : MainAPI() {
    override var name = "FASELHD"
    override val hasQuickSearch = true
    override var mainUrl = "https://web11118x.faselhdx.life"
    override var lang = "ar"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)
    companion object {
        private const val SAVED_BASE_KEY = "FASELHD_PERSISTENT_BASE_URL"
        var redirectUrl: String? = null
        fun savePermanentBaseUrl(url: String) {
            redirectUrl = url
            try {
                setKey(SAVED_BASE_KEY, url)
                Log.d("FASELHD", "💾 تم حفظ الرابط الدائم في الجهاز: $url")
            } catch (_: Exception) {}
        }
    }

    private fun baseUrl(): String {
        redirectUrl?.let { return it }
        val persistentUrl = try { getKey<String>(SAVED_BASE_KEY) } catch (_: Exception) { null }
        if (!persistentUrl.isNullOrBlank()) {
            redirectUrl = persistentUrl
            return persistentUrl
        }
        return mainUrl
    }

    private val cfLock = Mutex()
    private var lastValidUserAgent =
        "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"


    private fun getModernHeaders(url: String): MutableMap<String, String> {
        val cm = CookieManager.getInstance()
        val cookies = cm.getCookie(url) ?: ""
        return mutableMapOf(
            "Cookie" to cookies,
            "User-Agent" to lastValidUserAgent,
            "sec-ch-ua" to "\"Not:A-Brand\";v=\"99\", \"Google Chrome\";v=\"145\", \"Chromium\";v=\"145\"",
            "sec-ch-ua-mobile" to "?1",
            "sec-ch-ua-platform" to "\"Android\"",
            "upgrade-insecure-requests" to "1",
            "accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8,application/signed-exchange;v=b3;q=0.7",
            "sec-fetch-site" to "none",
            "sec-fetch-mode" to "navigate",
            "sec-fetch-dest" to "document",
            "accept-language" to "ar-EG,ar;q=0.9",
            "priority" to "u=0, i"
        )
    }
    private fun getProtectedHeaders(): Map<String, String> {
        return getModernHeaders(mainUrl)
    }
    private suspend fun smartGet(
        url: String,
        referer: String? = null,
        timeoutSeconds: Long? = null
    ): Document {
        val cleanUrl = if (url.endsWith("/") && url.count { it == '/' } > 3) {
            url.removeSuffix("/")
        } else {
            url
        }

        for (attempt in 1..3) {
            try {
                val headers = getModernHeaders(cleanUrl)
                if (referer != null) headers["Referer"] = referer.removeSuffix("/")

                val response = app.get(
                    cleanUrl,
                    headers = headers,
                    timeout = timeoutSeconds ?: 30L,
                    allowRedirects = true
                )

                if (response.code == 200 || response.code in 300..308) {
                    return response.document
                }

                if (response.code == 429) {
                    Log.w("FASELHD", "Got 429 on attempt $attempt for $cleanUrl. Retrying in $attempt second(s)...")
                    kotlinx.coroutines.delay(1000L * attempt)
                    continue
                }

                Log.d("FASELHD", "smartGet returned code ${response.code}. Checking for CF...")
                break

            } catch (e: Exception) {
                if (e.message?.contains("429") == true) {
                    Log.w("FASELHD", "Got 429 Exception on attempt $attempt for $cleanUrl. Retrying in $attempt second(s)...")
                    kotlinx.coroutines.delay(1000L * attempt)
                    continue
                }
                Log.d("FASELHD", "smartGet Normal request failed: ${e.message}")
                break
            }
        }

        return cfLock.withLock {
            val activity = context as? Activity
            Log.d("FASELHD", "Invoking CloudflareSolver for: $cleanUrl")
            CloudflareSolver.solve(activity, cleanUrl, lastValidUserAgent) ?: Jsoup.parse("", cleanUrl)
        }
    }






    private suspend fun executeRequestWithCloudflareRetry(requestBlock: suspend (String) -> String): String? {
        val base = baseUrl()
        var currentCookies = CookieManager.getInstance().getCookie(base) ?: ""
        try {
            val result = requestBlock(currentCookies)
            if (result.isNotBlank()) return result
        } catch (e: Exception) {
            if (e.message != "403_FORBIDDEN") return null
        }
        Log.d("FASELHD_RETRY", "403 Detected. Refreshing CF clearance...")
        try {
            cfLock.withLock {
                val activity = context as? Activity
                CloudflareSolver.solve(activity, base, lastValidUserAgent)
            }
            currentCookies = CookieManager.getInstance().getCookie(base) ?: ""
            if (!currentCookies.contains("cf_clearance")) return null
        } catch (e: Exception) { return null }
        Log.d("FASELHD_RETRY", "Retrying with fresh cookies...")
        return try {
            requestBlock(currentCookies)
        } catch (e: Exception) { null }
    }






    private fun Element.toSearchResult(): SearchResponse? {
        val href = this.selectFirst("a")?.attr("href")?.trim() ?: return null
        val title = this.selectFirst(".h1, .h4, .h5")?.text()?.trim() ?: return null
        val posterUrl = this.selectFirst("img")
            ?.let { it.attr("data-src").ifBlank { it.attr("src") } }
            ?.trim()
        if (href.isBlank() || title.isBlank()) return null

        val headers = getProtectedHeaders()

        return newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
            this.posterUrl = posterUrl
            this.posterHeaders = headers
        }
    }
    override val mainPage = mainPageOf(
        "$mainUrl/main" to "الرئيسية"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = baseUrl()
        val targetPath = if (request.data.startsWith(mainUrl)) {
            request.data.replace(mainUrl, base)
        } else if (!request.data.startsWith("http")) {
            "$base/${request.data.removePrefix("/")}"
        } else {
            request.data
        }

        val url = if (page > 1 && !targetPath.endsWith("/main")) {
            if (targetPath.contains("all_movies"))
                "${targetPath.removeSuffix("/")}/page/$page"
            else
                "${targetPath}/page/$page"
        } else {
            targetPath
        }

        val document = smartGet(url)
        val headers = getProtectedHeaders()
        if (targetPath.endsWith("/main") || targetPath == base || targetPath == mainUrl) {
            val lists = mutableListOf<HomePageList>()
            val sliderItems = document.select("#homeSlide .swiper-slide").mapNotNull {
                val slideHref = it.selectFirst("a")?.attr("href") ?: return@mapNotNull null
                val slideTitle = it.selectFirst(".h1 a")?.text()?.trim() ?: return@mapNotNull null
                val slidePoster = it.selectFirst(".poster img")?.attr("src")
                newMovieSearchResponse(slideTitle, slideHref, TvType.Movie) {
                    this.posterUrl = slidePoster
                    this.posterHeaders = headers
                }
            }
            if (sliderItems.isNotEmpty()) {
                lists.add(HomePageList("أحدث الإضافات", sliderItems, isHorizontalImages = true))
            }
            document.select("section#blockList").forEach { block ->
                val title = block.selectFirst(".blockHead .h3")?.text()?.trim() ?: return@forEach
                val items = block.select(".blockMovie, .postDiv, .epDivHome").mapNotNull { it.toSearchResult() }

                if (items.isNotEmpty()) {
                    lists.add(HomePageList(title, items))
                }
            }
            document.select("div.slider")
                .firstOrNull { it.selectFirst(".h4")?.text()?.contains("مشاهدة") == true }
                ?.let { mostWatchedBlock ->
                    val title = mostWatchedBlock.selectFirst(".h4")?.text()?.trim() ?: "الأكثر مشاهدة"
                    val items = mostWatchedBlock.select(".itemviews .postDiv").mapNotNull { it.toSearchResult() }
                    if (items.isNotEmpty()) {
                        lists.add(HomePageList(title, items, isHorizontalImages = true))
                    }
                }
            return newHomePageResponse(lists.filter { it.list.isNotEmpty() }, hasNext = false)
        } else {
            val items = document.select(".postDiv, .blockMovie").mapNotNull { it.toSearchResult() }
            val hasNext = document.select("ul.pagination a[href*='/page/${page + 1}']").isNotEmpty()
            return newHomePageResponse(request.name, items, hasNext)
        }
    }

    override suspend fun search(query: String): List<SearchResponse>? {
        return search(query, 1)?.items
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val base = baseUrl()
        val encoded = URLEncoder.encode(query, "UTF-8")
        val searchUrl = if (page == 1) {
            "$base?s=$encoded"
        } else {
            "$base/page/$page?s=$encoded"
        }

        val doc = try {
            smartGet(searchUrl, referer = base)
        } catch (e: Exception) {
            Jsoup.parse("", searchUrl)
        }
        var items = doc.select("div#postList div.postDiv, div.postDiv, article").mapNotNull { it.toSearchResult() }
        val nextPage = page + 1
        var hasNext = doc.select("ul.pagination a[href*='/page/$nextPage']").isNotEmpty() ||
                doc.select("ul.pagination a").any { it.text().contains("›") || it.text().contains("»") }
        if (items.isEmpty() && page == 1) {
            try {
                val ajaxUrl = "$base/wp-admin/admin-ajax.php"
                val formBody = FormBody.Builder()
                    .add("action", "dtc_live")
                    .add("trsearch", query)
                    .build()

                val bodyStr = executeRequestWithCloudflareRetry { cookies ->
                    makeAjaxRequest(ajaxUrl, "$base/", formBody, cookies)
                }

                if (!bodyStr.isNullOrBlank()) {
                    val ajaxDoc = Jsoup.parse(bodyStr, base)
                    items = ajaxDoc.select("div.postDiv, article, .result, .search-item, li").mapNotNull { it.toSearchResult() }
                    hasNext = ajaxDoc.select("a.dtc_more").isNotEmpty() ||
                            ajaxDoc.select("a").any { it.text().contains("المزيد", ignoreCase = true) }
                }
            } catch (e: Exception) {
                Log.d("FASELHD", "AJAX fallback failed: ${e.message}")
            }
        }

        return newSearchResponseList(items, hasNext)
    }

        /**
         * دالة مساعدة لتنفيذ أي طلب مع إعادة محاولة تلقائية عند فشل Cloudflare.
         * @param requestBlock دالة تستقبل الكوكيز وتُرجع استجابة الطلب كـ String.
         * @return String نتيجة الاستجابة الناجحة، أو null إذا فشلت المحاولتان.
         */

        private suspend fun makeAjaxRequest(
            ajaxUrl: String,
            referer: String,
            formBody: FormBody,
            cookies: String
        ): String {
            val client = app.baseClient.newBuilder()
                .cookieJar(CookieJar.NO_COOKIES)
                .followRedirects(false) // معالجة التحويلات يدوياً للحفاظ على POST
                .build()

            var currentUrl = ajaxUrl
            var redirectCount = 0

            while (redirectCount < 5) {
                val requestBuilder = OkRequest.Builder()
                    .url(currentUrl)
                    .post(formBody)
                    .header("User-Agent", lastValidUserAgent)
                    .header("Referer", referer)
                if (cookies.isNotBlank()) requestBuilder.header("Cookie", cookies)

                val response = withContext(Dispatchers.IO) { client.newCall(requestBuilder.build()).execute() }

                response.use { res ->
                    when (res.code) {
                        403 -> throw IllegalStateException("403_FORBIDDEN")
                        301, 302, 307, 308 -> {
                            val location = res.header("Location")
                            if (location != null) {
                                currentUrl = if (location.startsWith("http")) location else "${baseUrl()}$location"
                                redirectCount++
                            } else {
                                return ""
                            }
                        }
                        200 -> return res.body?.string() ?: ""
                        else -> return ""
                    }
                }
            }
            return "" // تم الوصول للحد الأقصى للتحويلات
        }
    override suspend fun load(url: String): LoadResponse? {
        val base = baseUrl()
        val rawAbsoluteUrl = if (url.startsWith("/")) "$base$url" else url
        val absoluteUrl = rawAbsoluteUrl.removeSuffix("/")
        val doc = smartGet(absoluteUrl)
        val rawTitle = doc.selectFirst(".singleInfo .title.h1")?.ownText() ?: ""
        val title = rawTitle.replace("\\n", "").replace("\n", "").trim()
        if (title.isBlank()) return null

        val plot = doc.selectFirst(".singleDesc p, .story p")?.text()?.replace("\\n", " ")?.replace("\n", " ")?.trim()

        val poster = fixUrlNull(
            doc.selectFirst("meta[itemprop=image]")?.attr("content")
                ?: doc.selectFirst(".posterImg img.poster")?.attr("src")
        )

        val backgroundPoster = doc.selectFirst("div.singlePage")?.attr("style")
            ?.let { Regex("""url\(['"]?(.*?)['"]?\)""").find(it)?.groupValues?.get(1) }
            ?.let { fixUrlNull(it) }

        val headers = getProtectedHeaders()
        val seasonCards = doc.select(".seasonDiv")
        val seasonUrlRegex = Regex("""window\.location\.href\s*=\s*['"]([^'"]+)['"]""")

        val recommendations = seasonCards.mapNotNull { seasonEl ->
            val onclickAttr = seasonEl.attr("onclick")
            val seasonPoster = seasonEl.selectFirst("img")?.attr("data-src") ?: seasonEl.selectFirst("img")?.attr("src")
            val seasonUrlRel = seasonUrlRegex.find(onclickAttr)?.groupValues?.get(1) ?: return@mapNotNull null
            val seasonTitle = seasonEl.selectFirst(".title")?.text()?.replace("\\n", "")?.trim() ?: "موسم"
            val fullSeasonUrl = if (seasonUrlRel.startsWith("http")) seasonUrlRel else "$base$seasonUrlRel"
            newTvSeriesSearchResponse(seasonTitle, fullSeasonUrl.removeSuffix("/"), TvType.TvSeries) {
                this.posterUrl = seasonPoster
                this.posterHeaders = headers
            }
        }

        val currentSeasonEpisodes = mutableListOf<Episode>()
        val otherSeasonsFakeEpisodes = mutableListOf<Episode>()
        if (seasonCards.isNotEmpty()) {
            val h1TitleText = doc.selectFirst(".singleInfo .title.h1")?.text() ?: ""
            var currentSeasonIndex = -1
            seasonCards.forEachIndexed { idx, seasonEl ->
                val onclickAttr = seasonEl.attr("onclick")
                val seasonUrlRel = seasonUrlRegex.find(onclickAttr)?.groupValues?.get(1) ?: ""
                val fullSeasonUrl = if (seasonUrlRel.startsWith("http")) seasonUrlRel else "$base$seasonUrlRel"
                if (fullSeasonUrl.removeSuffix("/") == absoluteUrl) {
                    currentSeasonIndex = idx
                }
            }
            if (currentSeasonIndex == -1) {
                seasonCards.forEachIndexed { idx, seasonEl ->
                    val seasonCardTitle = seasonEl.selectFirst(".title")?.text()?.replace("\\n", "")?.trim() ?: ""
                    if (seasonCardTitle.isNotBlank() && h1TitleText.contains(seasonCardTitle)) {
                        currentSeasonIndex = idx
                    }
                }
            }
            if (currentSeasonIndex == -1) currentSeasonIndex = 0

            var fakeSeasonCounter = 2
            for (i in 0 until seasonCards.size) {
                val actualSeasonNum = i + 1
                val seasonName = seasonCards[i].selectFirst(".title")?.text()?.replace("\\n", "")?.trim() ?: "الموسم $actualSeasonNum"

                if (i == currentSeasonIndex) {
                    doc.select("div#epAll a").forEach { el ->
                        val epUrlRaw = el.attr("href").trim()
                        if (epUrlRaw.isNotBlank()) {
                            val epTitle = el.ownText().ifBlank { el.text() }.replace("\\n", "").replace("\n", "").trim()
                            if (!epTitle.contains("باقي الحلقات") && !epTitle.contains("المزيد")) {
                                val epNum = Regex("""\d+""").find(epTitle)?.value?.toIntOrNull()
                                val fullEpUrl = if (epUrlRaw.startsWith("http")) epUrlRaw else "$base$epUrlRaw"
                                currentSeasonEpisodes.add(newEpisode(fullEpUrl.removeSuffix("/")) {
                                    this.name = "$seasonName - $epTitle"
                                    this.episode = epNum
                                    this.season = 1
                                    this.posterUrl = poster
                                })
                            }
                        }
                    }
                } else {
                    otherSeasonsFakeEpisodes.add(newEpisode("$absoluteUrl?s=$actualSeasonNum#fake") {
                        this.name = "($seasonName في الاقتراحات فوق في الزاوية اليسار)"
                        this.episode = 1
                        this.season = fakeSeasonCounter
                        this.posterUrl = "https://raw.githubusercontent.com/Abodabodd/Oldarabrepo/refs/heads/main/img/1.jpg"
                    })
                    fakeSeasonCounter++
                }
            }
        } else {
            doc.select("div#epAll a").forEach { el ->
                val epUrlRaw = el.attr("href").trim()
                if (epUrlRaw.isNotBlank()) {
                    val epTitle = el.ownText().ifBlank { el.text() }.replace("\\n", "").replace("\n", "").trim()
                    val epNum = Regex("""\d+""").find(epTitle)?.value?.toIntOrNull()
                    val fullEpUrl = if (epUrlRaw.startsWith("http")) epUrlRaw else "$base$epUrlRaw"
                    currentSeasonEpisodes.add(newEpisode(fullEpUrl.removeSuffix("/")) {
                        this.name = epTitle
                        this.episode = epNum
                        this.season = 1
                        this.posterUrl = poster
                    })
                }
            }
        }

        val allEpisodes = currentSeasonEpisodes + otherSeasonsFakeEpisodes

        return if (allEpisodes.isEmpty()) {
            newMovieLoadResponse(title, absoluteUrl, TvType.Movie, absoluteUrl) {
                this.posterUrl = poster
                this.posterHeaders = headers
                this.backgroundPosterUrl = backgroundPoster
                this.plot = plot
                this.recommendations = recommendations
            }
        } else {
            newTvSeriesLoadResponse(title, absoluteUrl, TvType.Anime, allEpisodes) {
                this.posterUrl = poster
                this.posterHeaders = headers
                this.backgroundPosterUrl = backgroundPoster
                this.plot = plot
                this.recommendations = recommendations
            }
        }
    }
    private fun extractIframeSources(doc: Document): List<String> {
        val results = mutableSetOf<String>()
        val blockedKeywords = listOf(
            "google.com/recaptcha",
            "google.com/ads",
            "googlesyndication.com",
            "googletagmanager.com",
            "?p=" // استبعاد الروابط المختصرة للصفحة نفسها
        )

        fun addResult(url: String) {
            val fixedUrl = fixUrl(url)
            if (blockedKeywords.none { fixedUrl.contains(it) }) {
                if (fixedUrl.contains("player") || fixedUrl.contains("embed") || fixedUrl.contains("video")) {
                    results.add(fixedUrl)
                }
            }
        }
        doc.select("iframe[src]").forEach { el ->
            val src = el.attr("src")
            if (src.isNotBlank()) addResult(src)
        }
        val onClickRegex = Regex("""player_iframe\.location\.href\s*=\s*['"]([^'"]+)['"]""")
        doc.select("[onclick]").forEach { el ->
            val onclick = el.attr("onclick")
            onClickRegex.find(onclick)?.let { match ->
                addResult(match.groupValues[1])
            }
        }
        val scriptRegex = Regex("""https?://[^\s"'<>]+""")
        doc.select("script").forEach { s ->
            val data = s.data()
            if (data.isNotBlank()) {
                scriptRegex.findAll(data).forEach { m ->
                    val url = m.value
                    if (url.contains("player") || url.contains("embed")) {
                        addResult(url)
                    }
                }
            }
        }

        return results.toList()
    }


    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun resolveWithWebView(
        iframeUrl: String,
        referer: String
    ): List<String> = suspendCancellableCoroutine { cont ->

        val activity = context as? Activity
        if (activity == null || activity.isFinishing) {
            cont.resume(emptyList())
            return@suspendCancellableCoroutine
        }

        val finalUrl = iframeUrl.replace("&amp;", "&").trim()
        val originalHost = try { Uri.parse(finalUrl).host?.replace("www.", "") ?: "" } catch (e: Exception) { "" }

        activity.runOnUiThread {
            val dialog = Dialog(activity)
            dialog.setCancelable(false)
            dialog.setCanceledOnTouchOutside(false)
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

            dialog.window?.apply {
                setBackgroundDrawableResource(android.R.color.transparent)
                setDimAmount(0f)
                clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                addFlags(
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                )
                attributes = attributes?.apply {
                    width = 1; height = 1; x = -10000; y = -10000
                    gravity = Gravity.START or Gravity.TOP
                }
            }

            val webView = WebView(activity).apply {
                layoutParams = ViewGroup.LayoutParams(1, 1)
                visibility = View.INVISIBLE
            }

            try {
                dialog.setContentView(webView, ViewGroup.LayoutParams(1, 1))
                dialog.show()
            } catch (e: Exception) {
                try {
                    val decor = activity.window?.decorView as? ViewGroup
                    decor?.addView(webView, FrameLayout.LayoutParams(1, 1, Gravity.START or Gravity.TOP))
                } catch (_: Exception) {}
            }

            webView.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                mediaPlaybackRequiresUserGesture = false
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                cacheMode = WebSettings.LOAD_DEFAULT
                userAgentString = lastValidUserAgent
                blockNetworkImage = true
            }

            val cookieManager = CookieManager.getInstance()
            try {
                cookieManager.setAcceptCookie(true)
                cookieManager.setAcceptThirdPartyCookies(webView, true)
            } catch (_: Exception) {}

            val foundM3u8 = linkedSetOf<String>()
            var finished = false
            val finishLock = Any()
            val handler = Handler(Looper.getMainLooper())
            var timeoutRunnable: Runnable? = null
            var autoStepRunnable: Runnable? = null

            fun cleanup() {
                try { timeoutRunnable?.let { handler.removeCallbacks(it) } } catch (_: Exception) {}
                try { autoStepRunnable?.let { handler.removeCallbacks(it) } } catch (_: Exception) {}
                try { (webView.parent as? ViewGroup)?.removeView(webView) } catch (_: Exception) {}
                try { webView.stopLoading() } catch (_: Exception) {}
                try { webView.destroy() } catch (_: Exception) {}
                try { if (dialog.isShowing) dialog.dismiss() } catch (_: Exception) {}
            }

            fun safeFinish() {
                synchronized(finishLock) {
                    if (finished) return
                    finished = true
                }
                val list = synchronized(foundM3u8) { foundM3u8.toList() }
                try { if (cont.isActive) cont.resume(list) } catch (_: Exception) {}
                cleanup()
            }

            fun clickQuality(qualityLabel: String) {
                val js = """
                (function() {
                    let clicked = false;
                    let els = document.querySelectorAll('ul.quality_ch li, .quality_ch > *, [class*="quality"] li, .jw-settings-content-item, button');
                    for (let el of els) {
                        let txt = (el.innerText || el.textContent || '').trim().toLowerCase();
                        if (txt.includes('$qualityLabel'.toLowerCase())) {
                            ['mouseover', 'mousedown', 'mouseup', 'click'].forEach(evt => {
                                el.dispatchEvent(new MouseEvent(evt, { bubbles: true, cancelable: true, view: window }));
                            });
                            if (typeof el.onclick === 'function') { el.onclick(); }
                            clicked = true;
                            break;
                        }
                    }
                    if (!clicked) {
                        let p = typeof window.jwplayer === 'function' ? window.jwplayer("player") : null;
                        if (p && typeof p.play === 'function') { p.setMute(true); p.play(); }
                    }
                })();
                """.trimIndent()
                activity.runOnUiThread { webView.evaluateJavascript(js, null) }
            }

            val qualitiesToTest = listOf("1080", "720", "360")
            var currentQualityIndex = 0

            fun scheduleNextQuality() {
                autoStepRunnable?.let { handler.removeCallbacks(it) }
                if (currentQualityIndex >= qualitiesToTest.size) {
                    safeFinish()
                    return
                }

                val currentTarget = qualitiesToTest[currentQualityIndex]
                clickQuality(currentTarget)

                autoStepRunnable = Runnable {
                    currentQualityIndex++
                    scheduleNextQuality()
                }
                handler.postDelayed(autoStepRunnable!!, 2500)
            }

            fun handleFoundLink(url: String) {
                val clean = url.substringBefore("?")
                if (!clean.endsWith(".m3u8")) return

                synchronized(foundM3u8) {
                    if (foundM3u8.contains(url)) return
                    foundM3u8.add(url)
                }

                handler.post {
                    currentQualityIndex++
                    scheduleNextQuality()
                }
            }

            val fastSnifferJs = """
            (function() {
                try {
                    window.open = function() { return null; };
                    if (!window.__NET_HOOKED__) {
                        window.__NET_HOOKED__ = true;
                        const _fetch = window.fetch;
                        if (_fetch) {
                            window.fetch = function() {
                                return _fetch.apply(this, arguments).then(function(resp) {
                                    try {
                                        const u = resp && resp.url ? resp.url : '';
                                        if (u && u.indexOf('.m3u8') !== -1) { console.log('NET_M3U8::' + u); }
                                    } catch(e){}
                                    return resp;
                                });
                            };
                        }
                        const _open = XMLHttpRequest.prototype.open;
                        XMLHttpRequest.prototype.open = function(method, u) {
                            this.addEventListener('load', function() {
                                try {
                                    if (typeof u === 'string' && u.indexOf('.m3u8') !== -1) { console.log('NET_M3U8::' + u); }
                                } catch(e){}
                            });
                            return _open.apply(this, arguments);
                        };
                    }
                } catch(err){}
            })();
            """.trimIndent()

            webView.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val url = request?.url.toString().lowercase()
                    if (!url.startsWith("http")) return true
                    if (url.contains("recaptcha") || url.contains("melbet") || url.contains("policies.google")) return true
                    val currentHost = try { Uri.parse(url).host?.replace("www.", "") ?: "" } catch (e: Exception) { "" }
                    return originalHost.isNotBlank() && currentHost.isNotBlank() && !currentHost.contains(originalHost)
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    view?.evaluateJavascript(fastSnifferJs, null)
                    handler.postDelayed({ scheduleNextQuality() }, 1200)
                }

                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                    val reqUrl = request?.url.toString()
                    val lowerUrl = reqUrl.lowercase()

                    if (lowerUrl.contains(".m3u8")) {
                        handleFoundLink(reqUrl)
                    }
                    if (lowerUrl.contains("faselhdx.life") || lowerUrl.contains("video_player")) {
                        try {
                            val url = URL(reqUrl)
                            val connection = (url.openConnection() as HttpURLConnection).apply {
                                requestMethod = "GET"
                                setRequestProperty("sec-ch-ua", "\"Not:A-Brand\";v=\"8\", \"Chromium\";v=\"156\", \"Android WebView\";v=\"156\"")
                                setRequestProperty("sec-ch-ua-mobile", "?1")
                                setRequestProperty("sec-ch-ua-platform", "\"Android\"")
                                setRequestProperty("upgrade-insecure-requests", "1")
                                setRequestProperty("user-agent", lastValidUserAgent)
                                setRequestProperty("accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8")
                                setRequestProperty("sec-fetch-mode", "navigate")
                                setRequestProperty("sec-fetch-site", "none")
                                setRequestProperty("sec-fetch-dest", "document")
                                setRequestProperty("accept-language", "ar-IQ,ar;q=0.9,en-US;q=0.8,en;q=0.7")

                                val cookies = cookieManager.getCookie(reqUrl)
                                if (!cookies.isNullOrBlank()) {
                                    setRequestProperty("Cookie", cookies)
                                }

                                connect()
                            }

                            connection.headerFields["Set-Cookie"]?.forEach { ck ->
                                cookieManager.setCookie(reqUrl, ck)
                            }

                            val mimeType = connection.contentType?.substringBefore(";") ?: "text/html"
                            val encoding = connection.contentEncoding ?: "utf-8"
                            return WebResourceResponse(mimeType, encoding, connection.inputStream)
                        } catch (_: Exception) {}
                    }

                    return super.shouldInterceptRequest(view, request)
                }

                @SuppressLint("WebViewClientOnReceivedSslError")
                override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: android.net.http.SslError?) {
                    handler?.proceed()
                }
            }

            webView.webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(cm: ConsoleMessage?): Boolean {
                    val msg = cm?.message() ?: ""
                    if (msg.startsWith("NET_M3U8::")) {
                        handleFoundLink(msg.substringAfter("::").trim())
                    }
                    return true
                }
            }

            timeoutRunnable = Runnable { safeFinish() }
            handler.postDelayed(timeoutRunnable!!, 8500L)

            webView.loadUrl(finalUrl, mapOf("Referer" to referer))

            cont.invokeOnCancellation { handler.post { safeFinish() } }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = smartGet(data)
        val iframeUrls = extractIframeSources(doc)

        if (iframeUrls.isEmpty()) return false

        var totalExtractedLinks = 0
        val cm = CookieManager.getInstance()

        for ((index, iframeUrl) in iframeUrls.distinct().withIndex()) {
            val caughtM3u8List = resolveWithWebView(iframeUrl, data)
            if (caughtM3u8List.isEmpty()) continue

            val iframeUri = try { Uri.parse(iframeUrl) } catch (e: Exception) { null }
            val iframeOrigin = if (iframeUri != null && iframeUri.host != null) "${iframeUri.scheme}://${iframeUri.host}" else iframeUrl

            caughtM3u8List.forEach { m3u8Url ->
                val streamCookies = cm.getCookie(m3u8Url) ?: cm.getCookie(iframeUrl) ?: ""
                val streamHeaders = mutableMapOf(
                    "User-Agent" to lastValidUserAgent,
                    "Referer" to iframeUrl,
                    "Origin" to iframeOrigin
                )
                if (streamCookies.isNotBlank()) {
                    streamHeaders["Cookie"] = streamCookies
                }

                val (qName, qValue) = when {
                    m3u8Url.contains("1080") -> "1080p" to Qualities.P1080.value
                    m3u8Url.contains("720") -> "720p" to Qualities.P720.value
                    m3u8Url.contains("480") -> "480p" to Qualities.P480.value
                    m3u8Url.contains("360") -> "360p" to Qualities.P360.value
                    m3u8Url.contains("master") -> "Auto" to Qualities.Unknown.value
                    else -> "Server ${index + 1}" to Qualities.Unknown.value
                }

                callback(
                    newExtractorLink(
                        source = name,
                        name = "$name - Server ${index + 1} ($qName)",
                        url = m3u8Url,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = iframeUrl
                        this.quality = qValue
                        this.headers = streamHeaders
                    }
                )
                totalExtractedLinks++
            }
        }

        return totalExtractedLinks > 0
    }
}
