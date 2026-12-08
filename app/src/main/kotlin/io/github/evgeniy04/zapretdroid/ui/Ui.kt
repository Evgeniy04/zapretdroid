package io.github.evgeniy04.zapretdroid.ui

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView

/** Colours of the app, for the light and the dark system theme. */
class Palette(night: Boolean) {
    val bg = if (night) 0xFF0B1220.toInt() else 0xFFF3F5F9.toInt()
    val surface = if (night) 0xFF151E2E.toInt() else 0xFFFFFFFF.toInt()
    val outline = if (night) 0xFF243044.toInt() else 0xFFE4E8EF.toInt()
    val text = if (night) 0xFFF1F5F9.toInt() else 0xFF0F172A.toInt()
    val dim = if (night) 0xFF94A3B8.toInt() else 0xFF64748B.toInt()
    val accent = if (night) 0xFF60A5FA.toInt() else 0xFF2563EB.toInt()
    val onAccent = if (night) 0xFF0B1220.toInt() else 0xFFFFFFFF.toInt()
    val green = if (night) 0xFF34D399.toInt() else 0xFF16A34A.toInt()
    val amber = if (night) 0xFFFBBF24.toInt() else 0xFFD97706.toInt()
    val red = if (night) 0xFFF87171.toInt() else 0xFFDC2626.toInt()
    val grey = if (night) 0xFF64748B.toInt() else 0xFF94A3B8.toInt()

    /** [color] at [alpha] (0..1) over nothing: for tinted backgrounds. */
    fun tint(color: Int, alpha: Float) = (color and 0x00FFFFFF) or ((alpha * 255).toInt().coerceIn(0, 255) shl 24)
}

/** Small helpers for building screens in code (no XML layouts, no AndroidX). */
object Ui {
    fun dp(ctx: Context, v: Int) = (v * ctx.resources.displayMetrics.density + 0.5f).toInt()

    fun isNight(ctx: Context) =
        (ctx.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES

    fun palette(ctx: Context) = Palette(isNight(ctx))

    private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

    private fun rounded(color: Int, radiusPx: Float, stroke: Int? = null, strokePx: Int = 0) = GradientDrawable().apply {
        cornerRadius = radiusPx
        setColor(color)
        if (stroke != null) setStroke(strokePx, stroke)
    }

    /** [content] that shows a ripple when pressed. */
    private fun pressable(ctx: Context, content: Drawable, radiusPx: Float, ripple: Int): Drawable =
        RippleDrawable(ColorStateList.valueOf(ripple), content, rounded(0xFFFFFFFF.toInt(), radiusPx))

    /**
     * Sets up the window and returns the column to fill. [title] adds a header with a back arrow;
     * [footer] stays visible under the scrolling content (e.g. a Save button).
     */
    /** Window colours for a screen built by hand (see [screen] for the usual case). */
    @Suppress("DEPRECATION")
    fun window(a: Activity): Palette {
        val pal = palette(a)
        a.window.statusBarColor = pal.bg
        a.window.navigationBarColor = pal.bg
        a.window.decorView.systemUiVisibility = if (isNight(a)) 0 else
            View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        return pal
    }

    /** Header with a back arrow and the screen's name. */
    fun header(a: Activity, title: String): View {
        val pal = palette(a)
        val bar = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(a, 8), dp(a, 8), dp(a, 20), dp(a, 4))
            layoutParams = LinearLayout.LayoutParams(MATCH, WRAP)
        }
        bar.addView(TextView(a).apply {
            text = "‹"
            textSize = 30f
            setTextColor(pal.text)
            gravity = Gravity.CENTER
            contentDescription = "Назад"
            background = pressable(a, rounded(0, dp(a, 22).toFloat()), dp(a, 22).toFloat(), pal.tint(pal.text, 0.12f))
            setOnClickListener { a.finish() }
        }, LinearLayout.LayoutParams(dp(a, 44), dp(a, 44)))
        bar.addView(TextView(a).apply {
            text = title
            textSize = 21f
            setTextColor(pal.text)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(a, 4), 0, 0, 0)
        })
        return bar
    }

    fun screen(a: Activity, title: String? = null, footer: View? = null): LinearLayout {
        val pal = window(a)
        val root = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(pal.bg)
            fitsSystemWindows = true
        }
        val side = dp(a, 20)
        if (title != null) root.addView(header(a, title))
        val sv = ScrollView(a).apply { isFillViewport = true; isVerticalScrollBarEnabled = false }
        val col = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(side, dp(a, 12), side, dp(a, 20))
        }
        sv.addView(col, ViewGroup.LayoutParams(MATCH, WRAP))
        root.addView(sv, LinearLayout.LayoutParams(MATCH, 0, 1f))
        if (footer != null) {
            val box = LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(side, dp(a, 8), side, dp(a, 12))
                setBackgroundColor(pal.bg)
            }
            box.addView(footer)
            root.addView(box, LinearLayout.LayoutParams(MATCH, WRAP))
        }
        a.setContentView(root)
        return col
    }

    /** Rounded panel. [tintColor] gives a tinted "attention" panel instead of the plain one. */
    fun card(ctx: Context, tintColor: Int? = null): LinearLayout = LinearLayout(ctx).apply {
        val pal = palette(ctx)
        orientation = LinearLayout.VERTICAL
        val p = dp(ctx, 18)
        setPadding(p, dp(ctx, 16), p, dp(ctx, 16))
        background = if (tintColor != null) rounded(pal.tint(tintColor, 0.13f), dp(ctx, 22).toFloat(), pal.tint(tintColor, 0.35f), dp(ctx, 1))
        else rounded(pal.surface, dp(ctx, 22).toFloat(), pal.outline, dp(ctx, 1))
        layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(ctx, 14) }
    }

    fun title(ctx: Context, s: String, size: Float = 18f) = TextView(ctx).apply {
        text = s
        textSize = size
        setTextColor(palette(ctx).text)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setPadding(0, 0, 0, dp(ctx, 6))
    }

    fun text(ctx: Context, s: String = "", size: Float = 15f, dim: Boolean = false) = TextView(ctx).apply {
        text = s
        textSize = size
        val pal = palette(ctx)
        setTextColor(if (dim) pal.dim else pal.text)
        setLineSpacing(0f, 1.15f)
        setPadding(0, dp(ctx, 2), 0, dp(ctx, 2))
    }

    /** Small grey caption (explanations under a setting). */
    fun hint(ctx: Context, s: String) = text(ctx, s, 13f, dim = true)

    /** Label over a group of cards. */
    fun section(ctx: Context, s: String) = TextView(ctx).apply {
        text = s.uppercase()
        textSize = 12f
        letterSpacing = 0.08f
        setTextColor(palette(ctx).dim)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setPadding(dp(ctx, 6), dp(ctx, 10), 0, dp(ctx, 8))
    }

    /** Filled main button. */
    fun button(ctx: Context, s: String, onClick: (View) -> Unit) = TextView(ctx).apply {
        val pal = palette(ctx)
        text = s
        textSize = 16f
        gravity = Gravity.CENTER
        setTextColor(pal.onAccent)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        val r = dp(ctx, 16).toFloat()
        background = pressable(ctx, rounded(pal.accent, r), r, pal.tint(pal.onAccent, 0.25f))
        minHeight = dp(ctx, 52)
        setPadding(dp(ctx, 16), dp(ctx, 10), dp(ctx, 16), dp(ctx, 10))
        isClickable = true
        isFocusable = true
        setOnClickListener(onClick)
        layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(ctx, 8) }
    }

    /** Quiet button: tinted background, coloured text. */
    fun softButton(ctx: Context, s: String, color: Int? = null, onClick: (View) -> Unit) = TextView(ctx).apply {
        val pal = palette(ctx)
        val c = color ?: pal.accent
        text = s
        textSize = 15f
        gravity = Gravity.CENTER
        setTextColor(c)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        val r = dp(ctx, 14).toFloat()
        background = pressable(ctx, rounded(pal.tint(c, 0.14f), r), r, pal.tint(c, 0.25f))
        minHeight = dp(ctx, 46)
        setPadding(dp(ctx, 16), dp(ctx, 8), dp(ctx, 16), dp(ctx, 8))
        isClickable = true
        isFocusable = true
        setOnClickListener(onClick)
        layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(ctx, 8) }
    }

    /** A row that opens another screen: title, optional caption, chevron. */
    fun navRow(ctx: Context, title: String, caption: String? = null, onClick: (View) -> Unit): View {
        val pal = palette(ctx)
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val r = dp(ctx, 12).toFloat()
            background = pressable(ctx, rounded(0, r), r, pal.tint(pal.text, 0.10f))
            setPadding(dp(ctx, 4), dp(ctx, 10), dp(ctx, 4), dp(ctx, 10))
            minimumHeight = dp(ctx, 48)
            isClickable = true
            isFocusable = true
            setOnClickListener(onClick)
        }
        val texts = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(text(ctx, title, 16f))
        if (caption != null) texts.addView(hint(ctx, caption))
        row.addView(texts, LinearLayout.LayoutParams(0, WRAP, 1f))
        row.addView(TextView(ctx).apply { text = "›"; textSize = 22f; setTextColor(pal.dim) })
        return row
    }

    class Toggle(val view: View, private val sw: Switch) {
        var isChecked: Boolean
            get() = sw.isChecked
            set(v) { sw.isChecked = v }
        fun onChange(f: (Boolean) -> Unit) = sw.setOnCheckedChangeListener { _, c -> f(c) }
    }

    /** A switch with a title and an optional explanation; the whole row is clickable. */
    fun toggle(ctx: Context, title: String, caption: String?, value: Boolean): Toggle {
        val pal = palette(ctx)
        val sw = Switch(ctx).apply { isChecked = value; contentDescription = title }
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val r = dp(ctx, 12).toFloat()
            background = pressable(ctx, rounded(0, r), r, pal.tint(pal.text, 0.10f))
            setPadding(dp(ctx, 4), dp(ctx, 8), dp(ctx, 4), dp(ctx, 8))
            minimumHeight = dp(ctx, 48)
            setOnClickListener { sw.toggle() }
        }
        val texts = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, dp(ctx, 12), 0) }
        texts.addView(text(ctx, title, 16f))
        if (caption != null) texts.addView(hint(ctx, caption))
        row.addView(texts, LinearLayout.LayoutParams(0, WRAP, 1f))
        row.addView(sw)
        return Toggle(row, sw)
    }

    fun check(ctx: Context, s: String, value: Boolean) = CheckBox(ctx).apply {
        text = s
        textSize = 15f
        setTextColor(palette(ctx).text)
        isChecked = value
    }

    fun edit(ctx: Context, value: String, hint: String = "", multiline: Boolean = false, number: Boolean = false) = EditText(ctx).apply {
        val pal = palette(ctx)
        setText(value)
        this.hint = hint
        textSize = 15f
        setTextColor(pal.text)
        setHintTextColor(pal.grey)
        background = rounded(pal.bg, dp(ctx, 12).toFloat(), pal.outline, dp(ctx, 1))
        setPadding(dp(ctx, 12), dp(ctx, 10), dp(ctx, 12), dp(ctx, 10))
        inputType = when {
            number -> InputType.TYPE_CLASS_NUMBER
            multiline -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        if (multiline) { minLines = 3; gravity = Gravity.TOP or Gravity.START }
        layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(ctx, 4); bottomMargin = dp(ctx, 8) }
    }

    /** Thin line between rows inside a card. */
    fun divider(ctx: Context) = View(ctx).apply {
        setBackgroundColor(palette(ctx).outline)
        layoutParams = LinearLayout.LayoutParams(MATCH, dp(ctx, 1)).apply { topMargin = dp(ctx, 6); bottomMargin = dp(ctx, 6) }
    }

    fun spacer(ctx: Context, h: Int = 8) = View(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(ctx, h))
    }

    /** Block of monospaced selectable text (reports, logs). */
    fun mono(ctx: Context) = text(ctx, "", 12f).apply {
        typeface = Typeface.MONOSPACE
        setTextIsSelectable(true)
    }
}
