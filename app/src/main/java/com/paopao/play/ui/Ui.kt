package com.paopao.play.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/** 设计稿 A 的配色：深空灰 × 亮蓝。 */
object Palette {
    const val BG = 0xFF0E1013.toInt()
    const val SURFACE = 0xFF171A20.toInt()
    const val SURFACE_HI = 0xFF1F232B.toInt()
    const val CHIP = 0xFF262B34.toInt()
    const val BORDER = 0xFF232832.toInt()
    const val DIVIDER = 0xFF232832.toInt()
    const val TEXT = 0xFFE8EBF0.toInt()
    const val TEXT_2 = 0xFFB4BDCC.toInt()
    const val TEXT_3 = 0xFF9AA3B2.toInt()
    const val TEXT_4 = 0xFF6B7484.toInt()
    const val ACCENT = 0xFF3D7EFF.toInt()
    const val ACCENT_TOP = 0xFF4D8AFF.toInt()
    const val ACCENT_BOTTOM = 0xFF2F6EF0.toInt()
    const val ACCENT_SOFT = 0xFF1D3263.toInt()
    const val ACCENT_BG = 0xFF13203A.toInt()
    const val ACCENT_TEXT = 0xFFA9C4FF.toInt()
    const val ACCENT_ICON = 0xFF8FB3FF.toInt()
    const val WARN_BG = 0xFF2A2414.toInt()
    const val WARN = 0xFFFFB547.toInt()
    const val WARN_TEXT = 0xFFFFD38A.toInt()
}

/**
 * 三档尺寸：2.5K 车 2/3 分区及以上（WIDE）、1/3 分区（NARROW）、1080p 车 1/3 分区（TINY）。
 * 数值来自设计稿，单位 dp（车机 160dpi 时等于像素）。
 */
enum class Tier(
    val pad: Int, val gap: Int, val title: Float, val subtitle: Float, val cardTitle: Float, val body: Float,
    val button: Int, val buttonText: Float, val row: Int, val icon: Int, val radius: Int,
) {
    WIDE(64, 32, 46f, 26f, 34f, 24f, 80, 28f, 108, 112, 28),
    NARROW(40, 24, 40f, 24f, 31f, 22f, 84, 28f, 104, 100, 26),
    TINY(28, 16, 32f, 20f, 27f, 20f, 76, 26f, 96, 76, 22);

    companion object {
        fun of(widthDp: Int, heightDp: Int): Tier = when {
            widthDp < 700 || heightDp < 1000 -> TINY
            widthDp < 1200 -> NARROW
            else -> WIDE
        }
    }
}

class Ui(val context: Context, val tier: Tier) {
    private val density = context.resources.displayMetrics.density

    fun dp(value: Int): Int = (value * density).roundToInt()
    fun dp(value: Float): Int = (value * density).roundToInt()

    fun rounded(color: Int, radiusDp: Int, strokeColor: Int = 0, strokeDp: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeDp > 0) setStroke(dp(strokeDp), strokeColor)
        }

    fun pill(color: Int) = rounded(color, 999)

    fun pressable(base: Drawable, radiusDp: Int): Drawable =
        RippleDrawable(ColorStateList.valueOf(0x22FFFFFF), base, rounded(Color.WHITE, radiusDp))

    fun text(value: CharSequence, sizeSp: Float, color: Int = Palette.TEXT, bold: Boolean = false): TextView =
        TextView(context).apply {
            text = value
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, sizeSp)
            if (bold) typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = true
            setLineSpacing(0f, 1.15f)
        }

    fun number(value: CharSequence, sizeSp: Float, color: Int = Palette.TEXT): TextView =
        text(value, sizeSp, color, bold = true).apply { typeface = Typeface.create("sans-serif-medium", Typeface.BOLD) }

    fun primaryButton(label: String, onClick: () -> Unit): TextView = text(label, tier.buttonText, Color.WHITE, true).apply {
        gravity = Gravity.CENTER
        val base = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Palette.ACCENT_TOP, Palette.ACCENT_BOTTOM)).apply { cornerRadius = dp(999).toFloat() }
        background = pressable(base, 999)
        setPadding(dp(56), 0, dp(56), 0)
        minHeight = dp(tier.button)
        isClickable = true
        setOnClickListener { onClick() }
    }

    fun secondaryButton(label: String, onClick: () -> Unit): TextView = text(label, tier.buttonText - 2, Palette.TEXT).apply {
        gravity = Gravity.CENTER
        background = pressable(pill(0xFF1A1D23.toInt()), 999)
        setPadding(dp(44), 0, dp(44), 0)
        minHeight = dp(tier.button)
        isClickable = true
        setOnClickListener { onClick() }
    }

    fun linkText(label: String, onClick: () -> Unit): TextView = text(label, tier.body, 0xFF7FA8FF.toInt()).apply {
        setPadding(dp(4), dp(18), dp(4), dp(18))
        isClickable = true
        setOnClickListener { onClick() }
    }

    fun roundIconButton(icon: Icon, description: String, onClick: () -> Unit): View {
        val size = if (tier == Tier.WIDE) 72 else if (tier == Tier.NARROW) 68 else 64
        return FrameLayout(context).apply {
            contentDescription = description
            background = pressable(pill(0xFF1A1D23.toInt()), 999)
            isClickable = true
            setOnClickListener { onClick() }
            addView(IconView(context, icon, 0xFFC9D0DB.toInt()), FrameLayout.LayoutParams(dp(size / 2), dp(size / 2), Gravity.CENTER))
            layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
        }
    }

    fun iconTile(icon: Icon, selected: Boolean, sizeDp: Int = tier.icon): View = FrameLayout(context).apply {
        background = rounded(if (selected) Palette.ACCENT_SOFT else Palette.SURFACE_HI, (sizeDp * 0.27f).roundToInt())
        addView(IconView(context, icon, if (selected) Palette.ACCENT_ICON else 0xFFC9D0DB.toInt()),
            FrameLayout.LayoutParams(dp(sizeDp * 0.54f), dp(sizeDp * 0.54f), Gravity.CENTER))
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
    }

    fun check(sizeDp: Int): View = FrameLayout(context).apply {
        background = pill(Palette.ACCENT)
        addView(IconView(context, Icon.CHECK, Color.WHITE, strokeScale = 1.4f),
            FrameLayout.LayoutParams(dp(sizeDp * 0.58f), dp(sizeDp * 0.58f), Gravity.CENTER))
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
    }

    fun chip(label: String, accent: Boolean): TextView =
        text(label, tier.body - 2, if (accent) Palette.ACCENT_TEXT else Palette.TEXT_2).apply {
            background = pill(if (accent) Palette.ACCENT_SOFT else Palette.SURFACE_HI)
            setPadding(dp(18), dp(8), dp(18), dp(8))
        }

    fun selectableCard(selected: Boolean): LinearLayout = LinearLayout(context).apply {
        background = pressable(
            rounded(if (selected) Palette.ACCENT_BG else Palette.SURFACE, tier.radius,
                if (selected) Palette.ACCENT else Palette.BORDER, 3),
            tier.radius,
        )
        isClickable = true
    }

    fun field(hint: String, value: String, password: Boolean, onChange: (String) -> Unit): EditText =
        EditText(context).apply {
            setText(value)
            this.hint = hint
            setHintTextColor(Palette.TEXT_4)
            setTextColor(Palette.TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, tier.body + 2)
            background = rounded(Palette.BG, 20, Palette.BORDER, 2)
            setPadding(dp(26), 0, dp(26), 0)
            // isSingleLine 内部会 setLines(1) 把最小高度改回一行，所以高度要放在它后面设。
            isSingleLine = true
            minHeight = dp(tier.button)
            minimumHeight = dp(tier.button)
            gravity = Gravity.CENTER_VERTICAL
            ellipsize = TextUtils.TruncateAt.END
            inputType = if (password) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            } else {
                InputType.TYPE_CLASS_TEXT
            }
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: android.text.Editable?) = onChange(s?.toString().orEmpty())
            })
        }

    fun vertical(gapDp: Int = 0): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        if (gapDp > 0) {
            showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
            dividerDrawable = spacer(gapDp)
        }
    }

    fun horizontal(gapDp: Int = 0): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        if (gapDp > 0) {
            showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
            dividerDrawable = spacer(gapDp)
        }
    }

    private fun spacer(sizeDp: Int) = GradientDrawable().apply {
        setColor(Color.TRANSPARENT)
        setSize(dp(sizeDp), dp(sizeDp))
    }

    fun space(): View = View(context).apply { layoutParams = LinearLayout.LayoutParams(0, 0, 1f) }

    fun matchWidth(height: Int = ViewGroup.LayoutParams.WRAP_CONTENT) =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height)

    fun wrap() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)

    fun weight(weight: Float = 1f, horizontal: Boolean = true) = if (horizontal) {
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight)
    } else {
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, weight)
    }
}
