package com.oscartv

import android.content.Intent
import android.content.res.ColorStateList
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
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.PathParser
import androidx.fragment.app.FragmentContainerView
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.SwitchPreferenceCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment

class OscarTvSettings : BottomSheetDialogFragment() {

    private var currentPage = 0
    private lateinit var menuContainer: LinearLayout
    private lateinit var channelsContainer: LinearLayout
    private lateinit var categoriesContainer: LinearLayout
    private var prefsContainerId: Int = View.NO_ID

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
        } catch (_: Exception) {
            Path()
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

    class PrefsFragment : PreferenceFragmentCompat() {
        private val TAG = "OscarTvSettings"

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            val context = requireContext()
            val screen = preferenceManager.createPreferenceScreen(context)
            preferenceScreen = screen

            fun createSwitch(title: String, key: String, default: Boolean): SwitchPreferenceCompat {
                val pref = SwitchPreferenceCompat(context)
                pref.key = key
                pref.title = title
                pref.setDefaultValue(default)
                pref.setOnPreferenceChangeListener { _, newValue ->
                    Log.d(TAG, "Setting CHANGED: $key -> $newValue")
                    true
                }
                return pref
            }

            val generalCat = PreferenceCategory(context).apply { title = "عام" }
            screen.addPreference(generalCat)
            generalCat.addPreference(createSwitch("الصفحة الرئيسية (فئات متغيرة تلقائياً)", "oscar_dynamic_home", true))

            val fixedCat = PreferenceCategory(context).apply { title = "الفئات الثابتة الأساسية" }
            screen.addPreference(fixedCat)
            fixedCat.addPreference(createSwitch("مباريات اليوم 🔴", "oscar_tab_matches", true))
            fixedCat.addPreference(createSwitch("القنوات المباشرة 📺", "oscar_tab_channels", true))
            fixedCat.addPreference(createSwitch("الأفلام", "oscar_tab_movies", true))
            fixedCat.addPreference(createSwitch("المسلسلات", "oscar_tab_series", true))
            fixedCat.addPreference(createSwitch("الأنمي", "oscar_tab_anime", true))
            fixedCat.addPreference(createSwitch("المصارعة", "oscar_tab_wrestling", true))
        }
    }

    private fun showPage(page: Int) {
        currentPage = page
        menuContainer.visibility = if (page == 0) View.VISIBLE else View.GONE
        channelsContainer.visibility = if (page == 1) View.VISIBLE else View.GONE
        categoriesContainer.visibility = if (page == 2) View.VISIBLE else View.GONE
    }

    override fun onStart() {
        super.onStart()
        val dialog = dialog as? BottomSheetDialog
        dialog?.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)?.let { sheet ->
            sheet.background = null
        }
        dialog?.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP && currentPage != 0) {
                showPage(0)
                true
            } else {
                false
            }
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

        fun createCard(
            svgPath: String,
            iconTintColor: String,
            badgeBackgroundColor: String,
            titleText: String,
            descText: String,
            trailingSymbol: String = "↗",
            onClick: () -> Unit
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
                setOnClickListener { onClick() }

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

            textContainer.addView(TextView(ctx).apply {
                text = titleText
                textSize = 15f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#CAD3F5"))
            })

            textContainer.addView(TextView(ctx).apply {
                text = descText
                textSize = 12f
                setTextColor(Color.parseColor("#A5ADCB"))
                setPadding(0, dp(2), 0, 0)
            })

            card.addView(textContainer)

            card.addView(TextView(ctx).apply {
                text = trailingSymbol
                textSize = 17f
                setTextColor(Color.parseColor("#6E738D"))
                setTypeface(null, Typeface.BOLD)
            })

            return card
        }

        fun createBackHeader(headerTitle: String): View {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(14)
                }
            }

            val backBtn = TextView(ctx).apply {
                text = "← رجوع"
                textSize = 13.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#CAD3F5"))
                setPadding(dp(12), dp(6), dp(12), dp(6))
                val shape = GradientDrawable().apply {
                    setColor(Color.parseColor("#24273A"))
                    cornerRadius = dp(10).toFloat()
                    setStroke(dp(1), Color.parseColor("#363A4F"))
                }
                background = RippleDrawable(
                    ColorStateList.valueOf(Color.parseColor("#3B4252")),
                    shape,
                    shape
                )
                isClickable = true
                isFocusable = true
                setOnClickListener { showPage(0) }
            }
            row.addView(backBtn)

            row.addView(TextView(ctx).apply {
                text = headerTitle
                textSize = 17f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#CAD3F5"))
                gravity = Gravity.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })

            return row
        }
        menuContainer = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
        }

        menuContainer.addView(TextView(ctx).apply {
            text = "إعدادات Oscar TV"
            textSize = 19f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#CAD3F5"))
            gravity = Gravity.CENTER
        })

        menuContainer.addView(TextView(ctx).apply {
            text = "اختر القسم الذي تريد فتحه"
            textSize = 12.5f
            setTextColor(Color.parseColor("#8087A2"))
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(22))
        })

        val channelsMenuSvg = "M 20 2 L 4 2 C 2.9 2 2 2.9 2 4 L 2 22 L 6 18 L 20 18 C 21.1 18 22 17.1 22 16 L 22 4 C 22 2.9 21.1 2 20 2 Z"
        val categoriesMenuSvg = "M 3 3 L 11 3 L 11 11 L 3 11 Z M 13 3 L 21 3 L 21 11 L 13 11 Z M 3 13 L 11 13 L 11 21 L 3 21 Z M 13 13 L 21 13 L 21 21 L 13 21 Z"

        menuContainer.addView(
            createCard(
                svgPath = channelsMenuSvg,
                iconTintColor = "#FFFFFF",
                badgeBackgroundColor = "#229ED9",
                titleText = "القنوات",
                descText = "قنوات التليجرام، الديسكورد ومستودع GitHub",
                trailingSymbol = "‹"
            ) { showPage(1) }
        )

        menuContainer.addView(
            createCard(
                svgPath = categoriesMenuSvg,
                iconTintColor = "#CAD3F5",
                badgeBackgroundColor = "#363A4F",
                titleText = "الفئات",
                descText = "التحكم في إظهار وإخفاء أقسام الصفحة الرئيسية",
                trailingSymbol = "‹"
            ) { showPage(2) }
        )

        root.addView(menuContainer)
        channelsContainer = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }

        channelsContainer.addView(createBackHeader("القنوات"))

        channelsContainer.addView(TextView(ctx).apply {
            text = "مجتمع ودعم الإضافة"
            textSize = 19f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#CAD3F5"))
            gravity = Gravity.CENTER
        })

        channelsContainer.addView(TextView(ctx).apply {
            text = "تابع التحديثات وانضم لمجتمع النقاش والمطورين"
            textSize = 12.5f
            setTextColor(Color.parseColor("#8087A2"))
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(22))
        })

        val telegramSvg = "M 9.78 18.65 L 10.06 14.42 L 17.74 7.5 C 18.08 7.19 17.67 7.04 17.22 7.31 L 7.74 13.3 L 3.64 12 C 2.76 11.75 2.75 11.14 3.84 10.7 L 19.81 4.54 C 20.54 4.21 21.24 4.72 20.96 5.84 L 18.24 18.65 C 18.05 19.56 17.5 19.78 16.74 19.36 L 12.6 16.3 L 10.61 18.23 C 10.38 18.46 10.19 18.65 9.78 18.65 Z"
        val discordSvg = "M 19.27 5.33 C 17.94 4.71 16.5 4.26 15.0 4.0 C 14.9 4.0 14.85 4.1 14.8 4.2 C 14.6 4.55 14.4 5.0 14.25 5.3 C 12.75 5.05 11.25 5.05 9.75 5.3 C 9.6 5.0 9.4 4.55 9.2 4.2 C 9.15 4.1 9.1 4.0 9.0 4.0 C 7.5 4.26 6.06 4.71 4.73 5.33 C 2.0 9.4 1.26 13.37 1.63 17.29 C 3.43 18.61 5.16 19.41 6.87 19.94 C 7.27 19.39 7.63 18.81 7.94 18.2 C 7.37 17.98 6.83 17.72 6.3 17.42 C 6.41 17.34 6.52 17.25 6.63 17.17 C 10.07 18.74 13.78 18.74 17.18 17.17 C 17.29 17.26 17.4 17.34 17.51 17.42 C 16.99 17.73 16.44 17.98 15.86 18.2 C 16.18 18.81 16.54 19.39 16.94 19.94 C 18.66 19.41 20.39 18.61 22.19 17.29 C 22.63 12.76 21.46 8.83 19.27 5.33 Z M 8.52 14.91 C 7.49 14.91 6.63 13.96 6.63 12.79 C 6.63 11.62 7.47 10.67 8.52 10.67 C 9.58 10.67 10.42 11.63 10.41 12.79 C 10.41 13.96 9.57 14.91 8.52 14.91 Z M 15.49 14.91 C 14.46 14.91 13.6 13.96 13.6 12.79 C 13.6 11.62 14.44 10.67 15.49 10.67 C 16.55 10.67 17.39 11.63 17.38 12.79 C 17.38 13.96 16.55 14.91 15.49 14.91 Z"
        val githubSvg = "M 12.0 2.0 C 6.48 2.0 2.0 6.48 2.0 12.0 C 2.0 16.42 4.87 20.17 8.84 21.5 C 9.34 21.58 9.5 21.27 9.5 21.0 C 9.5 20.76 9.5 20.13 9.5 19.3 C 6.72 19.9 6.13 17.96 6.13 17.96 C 5.68 16.8 5.02 16.49 5.02 16.49 C 4.11 15.87 5.09 15.88 5.09 15.88 C 6.1 15.95 6.63 16.91 6.63 16.91 C 7.52 18.44 8.97 18.0 9.54 17.74 C 9.63 17.09 9.89 16.65 10.18 16.4 C 7.96 16.15 5.62 15.29 5.62 11.45 C 5.62 10.36 6.01 9.47 6.65 8.77 C 6.55 8.52 6.21 7.5 6.75 6.12 C 6.75 6.12 7.59 5.85 9.5 7.15 C 10.3 6.93 11.15 6.82 12.0 6.81 C 12.85 6.82 13.7 6.93 14.5 7.15 C 16.41 5.85 17.25 6.12 17.25 6.12 C 17.79 7.5 17.45 8.52 17.35 8.77 C 17.99 9.47 18.38 10.36 18.38 11.45 C 18.38 15.3 16.03 16.14 13.8 16.39 C 14.16 16.7 14.48 17.32 14.48 18.25 C 14.48 19.59 14.47 20.67 14.47 21.0 C 14.47 21.27 14.65 21.59 15.16 21.5 C 19.13 20.17 22.0 16.42 22.0 12.0 C 22.0 6.48 17.52 2.0 12.0 2.0 Z"

        fun openUrl(url: String) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (_: Exception) {}
        }

        channelsContainer.addView(
            createCard(
                svgPath = telegramSvg,
                iconTintColor = "#FFFFFF",
                badgeBackgroundColor = "#229ED9",
                titleText = "قناة التليجرام",
                descText = "أحدث الإصدارات، الروابط والأخبار"
            ) { openUrl("https://t.me/cs3iq") }
        )

        channelsContainer.addView(
            createCard(
                svgPath = discordSvg,
                iconTintColor = "#FFFFFF",
                badgeBackgroundColor = "#5865F2",
                titleText = "سيرفر الديسكورد",
                descText = "نقاشات المجتمع، الدعم الفني والاقتراحات"
            ) { openUrl("https://discord.gg/zfaXdKpbDH") }
        )

        channelsContainer.addView(
            createCard(
                svgPath = githubSvg,
                iconTintColor = "#CAD3F5",
                badgeBackgroundColor = "#313244",
                titleText = "مشروع GitHub",
                descText = "المستودع المفتوح، الإبلاغ عن مشاكل والمساهمة"
            ) { openUrl("https://github.com/Abodabodd/re-3arabi") }
        )

        root.addView(channelsContainer)
        categoriesContainer = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }

        categoriesContainer.addView(createBackHeader("الفئات"))

        prefsContainerId = View.generateViewId()
        val fragmentContainer = FragmentContainerView(ctx).apply {
            id = prefsContainerId
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(420)
            )
        }
        categoriesContainer.addView(fragmentContainer)

        root.addView(categoriesContainer)

        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        if (prefsContainerId != View.NO_ID && childFragmentManager.findFragmentById(prefsContainerId) == null) {
            childFragmentManager.beginTransaction()
                .replace(prefsContainerId, PrefsFragment())
                .commit()
        }
    }
}
