package com.batterylab.personal

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlin.math.roundToInt
import java.util.Locale

/**
 * Shared look for Battery Lab screens: scenery behind a scrolling column of cream cards, plus the
 * card, label, button, chip and bar helpers. Subclasses call [setUpPage] in onCreate.
 */
abstract class StyledActivity : Activity() {
    protected lateinit var body: LinearLayout
    protected lateinit var scroll: ScrollView
    protected val ink = Palette.ink
    protected val quiet = Palette.body
    protected val medium: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    protected val pageReady: Boolean get() = ::body.isInitialized

    protected fun setUpPage() {
        // The page is drawn for light mode only; One UI's forced dark mode would darken the cards
        // and text but not the painted landscape behind them.
        if (android.os.Build.VERSION.SDK_INT >= 29) window.decorView.isForceDarkAllowed = false
        body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(36), dp(16), dp(28))
        }
        val stamp = versionStamp()
        scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(body)
            // Cards are clipped at the top of the scroll, below the stamp strip, so text never
            // scrolls under the clock or the stamp.
            clipToPadding = true
        }
        // A strip with the version stamp, fixed top right on every screen, then the scrolling cards.
        // The stamp has its own row, so it never covers a card or catches its taps, at any font size.
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // Fixed scenery behind the stamp, the status bar and the scrolling cards.
            background = LandscapeDrawable(resources.displayMetrics.density)
            addView(stamp, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.END
                topMargin = dp(6)
                // Lines up with the cards' right edge.
                marginEnd = dp(16)
                marginStart = dp(16)
            })
            addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            setOnApplyWindowInsetsListener { v, insets ->
                val bars = barInsets(insets)
                // Sides too: in landscape the navigation buttons and camera cutout sit left or right.
                v.setPadding(bars.left, bars.top, bars.right, 0)
                body.setPadding(dp(16), dp(10), dp(16), bars.bottom + dp(28))
                insets
            }
        }
        setContentView(page)
        // After setContentView: the window's insets controller needs the decor view to exist.
        drawEdgeToEdge()
    }

    /** Build version and its Eastern build day and time (Jeff, Dec 5, 2026), on a small cream pill. */
    private fun versionStamp() = TextView(this).apply {
        text = BuildConfig.BUILD_STAMP
        textSize = 11f
        setTextColor(Palette.body)
        background = rounded(Palette.card, 10, Palette.cardStroke)
        setPadding(dp(8), dp(2), dp(8), dp(2))
        contentDescription = "Version ${BuildConfig.BUILD_STAMP}"
    }

    /**
     * System bars, any camera cutout and the on-screen keyboard, on every Android version
     * the app supports. The keyboard is included so a text box near the bottom can still
     * scroll above it (the old systemWindowInset values included it too).
     */
    private fun barInsets(insets: WindowInsets): android.graphics.Rect =
        if (Build.VERSION.SDK_INT >= 30) {
            val i = insets.getInsets(WindowInsets.Type.systemBars() or
                WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
            android.graphics.Rect(i.left, i.top, i.right, i.bottom)
        } else {
            val cut = insets.displayCutout
            @Suppress("DEPRECATION")
            android.graphics.Rect(
                maxOf(insets.systemWindowInsetLeft, cut?.safeInsetLeft ?: 0),
                maxOf(insets.systemWindowInsetTop, cut?.safeInsetTop ?: 0),
                maxOf(insets.systemWindowInsetRight, cut?.safeInsetRight ?: 0),
                maxOf(insets.systemWindowInsetBottom, cut?.safeInsetBottom ?: 0))
        }

    protected fun dp(value: Int): Int = (resources.displayMetrics.density * value).roundToInt()

    @Suppress("DEPRECATION")
    protected fun drawEdgeToEdge() {
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            val light = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(light, light)
        } else {
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
                View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        }
    }

    protected fun label(text: String, size: Float = 15f, color: Int = quiet, bold: Boolean = false): TextView =
        TextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(color)
            setLineSpacing(0f, 1.15f)
            setPadding(0, dp(3), 0, dp(5))
            if (bold) typeface = medium
        }

    protected fun eyebrow(text: String, color: Int = Palette.quiet) = TextView(this).apply {
        this.text = text.uppercase(Locale.getDefault())
        textSize = 11f
        letterSpacing = 0.16f
        typeface = medium
        setTextColor(color)
    }

    protected fun rounded(fill: Int, radiusDp: Int, stroke: Int? = null) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radiusDp).toFloat()
        if (stroke != null) setStroke(dp(1), stroke)
    }

    protected fun tag(text: String) = TextView(this).apply {
        this.text = text.uppercase(Locale.getDefault())
        textSize = 9.5f
        letterSpacing = 0.12f
        typeface = medium
        setTextColor(Palette.quiet)
        setPadding(dp(8), dp(4), dp(8), dp(4))
        background = rounded(Color.TRANSPARENT, 6, Color.rgb(217, 210, 196))
    }

    /** Emoji shown in a section's heading badge; pages override this to decorate their cards. */
    protected open fun iconFor(eyebrow: String): String? = null

    /** A small round badge holding one emoji, used beside section headings. */
    protected fun iconBadge(emoji: String) = TextView(this).apply {
        text = emoji; textSize = 15f; gravity = android.view.Gravity.CENTER
        background = rounded(Color.argb(170, 255, 255, 255), 15, Palette.hairline)
        includeFontPadding = false
    }

    /** Cream card: small spaced eyebrow, friendly headline, optional corner tag. */
    protected fun section(eyebrow: String, title: String? = null, description: String? = null, tag: String? = null,
                        fill: Int = Palette.card, tagView: View? = null): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(20))
            background = rounded(fill, 20, Palette.cardStroke)
            elevation = dp(2).toFloat()
            // Tap areas at the card's edges reach a little into its padding.
            clipToPadding = false
        }
        card.addView(LinearLayout(this).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            iconFor(eyebrow)?.let { addView(iconBadge(it), LinearLayout.LayoutParams(dp(30), dp(30)).apply { rightMargin = dp(10) }) }
            addView(eyebrow(eyebrow).apply {
                // Makes up for the negative margins below, so a heading that wraps in large text stays clear.
                if (tagView != null) setPadding(0, dp(8), 0, dp(8))
            }, LinearLayout.LayoutParams(0, -2, 1f))
            if (tagView != null) addView(tagView) else if (tag != null) addView(tag(tag))
        }, LinearLayout.LayoutParams(-1, -2).apply {
            // A pill you can tap has empty touch area above and below it; keep the card's spacing.
            if (tagView != null) { topMargin = -dp(8); bottomMargin = -dp(8) }
        })
        if (title != null) card.addView(TextView(this).apply {
            text = title
            textSize = 23f
            typeface = medium
            letterSpacing = -0.01f
            setTextColor(ink)
            setPadding(0, dp(6), 0, dp(2))
        })
        if (description != null) card.addView(label(description, 13f))
        body.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) })
        return card
    }

    /** Full-width soft button with a trailing arrow; primary is filled navy. */
    protected fun makeButton(text: String, primary: Boolean = false, onClick: () -> Unit): View {
        val fg = if (primary) Color.WHITE else Palette.tintInk
        return LinearLayout(this).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            // Grows past 48dp when a label wraps in large text.
            minimumHeight = dp(48)
            setPadding(dp(16), dp(10), dp(14), dp(10))
            background = android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(Color.argb(40, 36, 69, 107)),
                rounded(if (primary) Palette.navy else Palette.tint, 10), null)
            isClickable = true
            contentDescription = text
            setOnClickListener { onClick() }
            addView(TextView(this@StyledActivity).apply {
                this.text = text
                textSize = 14f
                typeface = medium
                setTextColor(fg)
                gravity = android.view.Gravity.CENTER
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(TextView(this@StyledActivity).apply { this.text = "→"; textSize = 16f; setTextColor(fg) })
        }
    }

    protected fun LinearLayout.button(text: String, primary: Boolean = false, onClick: () -> Unit): View {
        val button = makeButton(text, primary, onClick)
        addView(button, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(8)
        })
        return button
    }

    protected fun toast(message: String) {
        if (message.length > 90) {
            if (!isFinishing && !isDestroyed)
                AlertDialog.Builder(this).setMessage(message).setPositiveButton("OK", null).show()
        } else Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    protected fun launchSafely(message: String = SETTINGS_SCREEN_UNAVAILABLE, launch: () -> Unit): Boolean {
        try {
            launch()
            return true
        } catch (_: ActivityNotFoundException) {
            // The phone has no activity for this intent.
        } catch (_: SecurityException) {
            // The phone has the activity but does not allow Battery Lab to open it.
        }
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        return false
    }

    protected fun chip(text: String, dot: Int) = TextView(this).apply {
        this.text = "●  $text"
        textSize = 12.5f
        typeface = medium
        setTextColor(ink)
        setPadding(dp(11), dp(6), dp(12), dp(6))
        background = rounded(Color.WHITE, 8, Color.rgb(226, 220, 207))
        val s = android.text.SpannableString(this.text)
        s.setSpan(android.text.style.ForegroundColorSpan(dot), 0, 1, 0)
        this.text = s
    }

    /**
     * Makes a small pill easy to tap: the touch area is at least 48dp tall, while [pill] is drawn
     * 8dp in from its top and bottom so it still looks small. Set the side padding first.
     */
    protected fun TextView.tapPill(pill: android.graphics.drawable.Drawable) {
        val left = paddingLeft
        val right = paddingRight
        minHeight = dp(48)
        gravity = android.view.Gravity.CENTER_VERTICAL
        // Setting an inset background replaces the padding, so the padding is set after it.
        background = android.graphics.drawable.InsetDrawable(pill, 0, dp(8), 0, dp(8))
        setPadding(left, dp(12), right, dp(12))
    }

    /** The "Back" pill at the top of a screen. */
    protected fun addBackPill() = body.addView(TextView(this).apply {
        text = "←  Back"
        textSize = 14f; typeface = medium; setTextColor(ink)
        setPadding(dp(14), 0, dp(16), 0)
        tapPill(rounded(Color.argb(215, 255, 253, 248), 14, Palette.cardStroke))
        setOnClickListener { finish() }
    }, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(4) })

    /** Full-width device heading: a band in the device's color with a tiny icon and white name. */
    protected fun deviceBanner(name: String, color: Int) = LinearLayout(this).apply {
        gravity = android.view.Gravity.CENTER_VERTICAL
        setPadding(dp(10), dp(6), dp(12), dp(6))
        // Darkened so white text reads at about 4.5:1 even on the lightest band (the Ring's amber).
        val deep = android.graphics.Color.rgb(
            (Color.red(color) * 0.66).toInt(), (Color.green(color) * 0.66).toInt(), (Color.blue(color) * 0.66).toInt())
        background = rounded(deep, 9)
        addView(DeviceIcon(this@StyledActivity, name, Color.WHITE), LinearLayout.LayoutParams(dp(18), dp(18)))
        addView(TextView(this@StyledActivity).apply {
            text = name; textSize = 13.5f; typeface = medium; setTextColor(Color.WHITE)
            letterSpacing = 0.01f; setPadding(dp(8), 0, 0, 0)
        })
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12); bottomMargin = dp(2) }
    }

    protected fun chipRow(vararg chips: View): View {
        // Chips you can tap already have 8dp of empty touch area above and below.
        val tappable = chips.any { it.isClickable }
        return ChipRow(this, chipGap = dp(8), lineGap = if (tappable) 0 else dp(8)).apply {
            if (tappable) setPadding(0, dp(2), 0, 0) else setPadding(0, dp(10), 0, dp(6))
            chips.forEach { addView(it) }
        }
    }

    /** One stat tile: a big value, its label, an optional caption and an optional emoji on top. */
    protected data class Tile(val value: String, val label: String, val caption: String? = null, val icon: String? = null)

    protected fun LinearLayout.addTiles(tiles: List<Triple<String, String, String?>>) =
        addTileList(tiles.map { (v, l, c) -> Tile(v, l, c) })

    protected fun LinearLayout.addTileList(tiles: List<Tile>) {
        tiles.chunked(2).forEach { row ->
            addView(LinearLayout(this@StyledActivity).apply {
                row.forEachIndexed { i, (value, labelText, caption, icon) ->
                    addView(LinearLayout(this@StyledActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(12), dp(9), dp(10), dp(9))
                        background = rounded(Color.argb(150, 255, 255, 255), 14, Palette.hairline)
                        if (icon != null) addView(TextView(this@StyledActivity).apply {
                            text = icon; textSize = 19f; includeFontPadding = false; setPadding(0, 0, 0, dp(4))
                        })
                        // Value and label share a baseline: "76%  used by apps on screen".
                        // One TextView with two sizes, so a long label wraps cleanly instead of clipping.
                        addView(TextView(this@StyledActivity).apply {
                            val s = android.text.SpannableStringBuilder(value)
                            s.setSpan(android.text.style.AbsoluteSizeSpan(20, true), 0, value.length, 0)
                            s.setSpan(android.text.style.ForegroundColorSpan(ink), 0, value.length, 0)
                            s.setSpan(android.text.style.TypefaceSpan(medium), 0, value.length, 0)
                            s.append("  ").append(labelText)
                            text = s; textSize = 12.5f; setTextColor(Palette.body)
                            setLineSpacing(0f, 0.95f)
                        })
                        if (caption != null) addView(TextView(this@StyledActivity).apply {
                            text = caption; textSize = 11f; setTextColor(Palette.quiet)
                        })
                    }, LinearLayout.LayoutParams(0, if (row.size == 1) -2 else -1, 1f).apply { if (i == 0) rightMargin = dp(8) })
                }
                if (row.size == 1) addView(View(this@StyledActivity), LinearLayout.LayoutParams(0, 0, 1f))
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        }
    }

    /**
     * Evidence inspector: a small link at the end of a card that explains where its numbers come
     * from, the formula, and what was included or left out.
     */
    protected fun LinearLayout.evidence(source: String, formula: String, coverage: String) {
        addView(TextView(this@StyledActivity).apply {
            text = "\u24d8  How this is worked out"
            textSize = 12f; typeface = medium; setTextColor(Palette.tintInk)
            minHeight = dp(48)
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(10))
            setOnClickListener {
                android.app.AlertDialog.Builder(this@StyledActivity).setTitle("How this is worked out")
                    .setMessage("SOURCE\n$source\n\nFORMULA\n$formula\n\nCOVERAGE\n$coverage")
                    .setPositiveButton("OK", null).show()
            }
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = -dp(10) })
    }

    protected fun hairline() = View(this).apply { setBackgroundColor(Palette.hairline) }

    protected fun f1(number: Double): String = String.format(Locale.US, "%.1f", number)

    /** Horizontal bar: monospace label, proportional fill, bold value, optional caption below. */
    protected fun barRow(left: String, fraction: Double, value: String, color: Int, caption: String? = null) =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(6), 0, dp(4))
            addView(LinearLayout(this@StyledActivity).apply {
                gravity = android.view.Gravity.CENTER_VERTICAL
                addView(TextView(this@StyledActivity).apply {
                    text = left; textSize = 11.5f; typeface = Typeface.MONOSPACE; setTextColor(Palette.body)
                    maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(dp(78), -2))
                val fill = fraction.coerceIn(0.03, 1.0).toFloat()
                addView(LinearLayout(this@StyledActivity).apply {
                    background = rounded(Palette.track, 4)
                    addView(View(this@StyledActivity).apply { background = rounded(color, 4) },
                        LinearLayout.LayoutParams(0, -1, fill))
                    addView(View(this@StyledActivity), LinearLayout.LayoutParams(0, -1, 1f - fill))
                }, LinearLayout.LayoutParams(0, dp(12), 1f))
                addView(TextView(this@StyledActivity).apply {
                    text = value; textSize = 14f; typeface = medium; setTextColor(ink)
                    gravity = android.view.Gravity.END
                }, LinearLayout.LayoutParams(dp(62), -2))
            })
            if (caption != null) addView(TextView(this@StyledActivity).apply {
                text = caption; textSize = 11.5f; setTextColor(Palette.quiet)
                setPadding(dp(78), dp(2), 0, 0)
            })
        }
}
