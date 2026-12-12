package com.tv

import android.R
import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

data class SolverResult(val finalUrl: String, val cookies: String?)

object FiveTVSolver {
    private const val TAG = "5TV_Solver_Hidden"

    suspend fun solve(activity: Activity?, initialUrl: String, userAgent: String): SolverResult? {
        return suspendCoroutine { continuation ->
            Log.d(TAG, "🕵️ بدء صيد الكوكيز لـ 5TV في الخلفية: $initialUrl")

            if (activity == null || activity.isFinishing) {
                Log.e(TAG, "Activity غير متاح.")
                continuation.resume(null)
                return@suspendCoroutine
            }

            Handler(Looper.getMainLooper()).post {
                val rootView = activity.findViewById<ViewGroup>(R.id.content) ?: run {
                    continuation.resume(null)
                    return@post
                }

                val cookieManager = CookieManager.getInstance()
                cookieManager.setAcceptCookie(true)
                val webView = WebView(activity)
                webView.layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                webView.alpha = 0.01f
                webView.translationX = 10000f
                webView.translationY = 10000f
                webView.isFocusable = false
                webView.isFocusableInTouchMode = false
                webView.isClickable = false

                webView.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    databaseEnabled = true
                    this.userAgentString = userAgent
                    useWideViewPort = true
                    loadWithOverviewMode = true
                }

                cookieManager.setAcceptThirdPartyCookies(webView, true)

                var isSolved = false
                val pollingHandler = Handler(Looper.getMainLooper())

                fun finishSuccess(finalUrl: String, finalCookies: String?, reason: String = "غير معروف") {
                    if (!isSolved) {
                        isSolved = true
                        Log.i(TAG, "إغلاق WebView المخفي | السبب: $reason | الرابط: $finalUrl")

                        if (!finalCookies.isNullOrEmpty()) {
                            Log.w(TAG, "🍪 تم صيد الكوكيز بنجاح في الخلفية: $finalCookies")
                        } else {
                            Log.e(TAG, "⚠️ انتهت العملية ولم يتم العثور على كوكيز الحماية المطلوبة!")
                        }

                        try {
                            pollingHandler.removeCallbacksAndMessages(null)
                            rootView.removeView(webView)
                            webView.destroy()
                        } catch (e: Exception) {}

                        continuation.resume(SolverResult(finalUrl, finalCookies))
                    }
                }
                pollingHandler.postDelayed({
                    cookieManager.flush()
                    val c = cookieManager.getCookie(webView.url ?: initialUrl)
                    finishSuccess(webView.url ?: initialUrl, c, "Timeout - 45s")
                }, 45000)

                fun checkBypassSuccess() {
                    if (isSolved) return

                    val currentLiveUrl = webView.url ?: initialUrl
                    val currentCookies = cookieManager.getCookie(currentLiveUrl) ?: ""
                    val pageTitle = webView.title ?: ""
                    val hasTargetCookie = currentCookies.contains("wssplashchk") || currentCookies.contains("cf_clearance")
                    val isPastChallenge = !pageTitle.contains("لحظة واحدة") && !pageTitle.contains("التحقُّق")

                    if (hasTargetCookie && isPastChallenge) {
                        pollingHandler.postDelayed({
                            cookieManager.flush()
                            finishSuccess(currentLiveUrl, currentCookies, "تم التحقق واكتمال فحص الحماية بنجاح")
                        }, 1000)
                        return
                    }

                    pollingHandler.postDelayed({ checkBypassSuccess() }, 1000)
                }

                webView.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        checkBypassSuccess()
                    }
                }

                rootView.addView(webView)
                webView.loadUrl(initialUrl)
            }
        }
    }
}
