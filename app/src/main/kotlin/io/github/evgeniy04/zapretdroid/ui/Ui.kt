package io.github.evgeniy04.zapretdroid.ui

import android.app.Activity
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Tiny helpers for building screens in code (no XML layouts, no AndroidX). */
object Ui {
    fun dp(ctx: Context, v: Int) = (v * ctx.resources.displayMetrics.density + 0.5f).toInt()

    fun isNight(ctx: Context) =
        (ctx.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES

    fun screen(a: Activity): LinearLayout {
        val sv = ScrollView(a)
        sv.isFillViewport = true
        val col = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            val p = dp(a, 16)
            setPadding(p, p, p, p)
        }
        sv.addView(col, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        sv.fitsSystemWindows = true
        a.setContentView(sv)
        return col
    }

    fun card(ctx: Context, color: Int? = null): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        val p = dp(ctx, 14)
        setPadding(p, p, p, p)
        background = GradientDrawable().apply {
            cornerRadius = dp(ctx, 14).toFloat()
            setColor(color ?: if (isNight(ctx)) 0xFF262A30.toInt() else 0xFFF1F3F6.toInt())
        }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(ctx, 12)
        }
    }

    fun title(ctx: Context, s: String, size: Float = 20f) = TextView(ctx).apply {
        text = s
        textSize = size
        setTypeface(typeface, Typeface.BOLD)
        setPadding(0, 0, 0, dp(ctx, 6))
    }

    fun text(ctx: Context, s: String = "", size: Float = 14f) = TextView(ctx).apply {
        text = s
        textSize = size
        setPadding(0, dp(ctx, 2), 0, dp(ctx, 2))
        setTextIsSelectable(false)
    }

    fun button(ctx: Context, s: String, onClick: (View) -> Unit) = Button(ctx).apply {
        text = s
        isAllCaps = false
        setOnClickListener(onClick)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    fun check(ctx: Context, s: String, value: Boolean) = CheckBox(ctx).apply {
        text = s
        isChecked = value
    }

    fun edit(ctx: Context, value: String, hint: String = "", multiline: Boolean = false, number: Boolean = false) = EditText(ctx).apply {
        setText(value)
        this.hint = hint
        textSize = 14f
        inputType = when {
            number -> InputType.TYPE_CLASS_NUMBER
            multiline -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        if (multiline) { minLines = 3; gravity = Gravity.TOP or Gravity.START }
    }

    fun spacer(ctx: Context, h: Int = 8) = View(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(ctx, h))
    }
}
