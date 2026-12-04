package com.paopao.play.ui

import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import kotlin.math.roundToInt

/** 开关：设计稿里 92×52 的胶囊。 */
@SuppressLint("ViewConstructor")
class ToggleView(private val ui: Ui, initial: Boolean, private val onChange: (Boolean) -> Unit) : View(ui.context) {
    var checked = initial
        private set
    private val track = Paint(Paint.ANTI_ALIAS_FLAG)
    private val knob = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val rect = RectF()

    init {
        isClickable = true
        contentDescription = "开关"
        setOnClickListener {
            checked = !checked
            invalidate()
            onChange(checked)
        }
        layoutParams = LinearLayout.LayoutParams(ui.dp(92), ui.dp(52))
    }

    override fun onDraw(canvas: Canvas) {
        val h = height.toFloat()
        rect.set(0f, 0f, width.toFloat(), h)
        track.color = if (checked) Palette.ACCENT else Palette.CHIP
        canvas.drawRoundRect(rect, h / 2, h / 2, track)
        val inset = ui.dp(5).toFloat()
        val r = h / 2 - inset
        val cx = if (checked) width - inset - r else inset + r
        canvas.drawCircle(cx, h / 2, r, knob)
    }
}

/** 分段选择：底色胶囊里一排按钮，选中的那个填亮蓝。 */
class Segmented<T>(
    private val ui: Ui,
    private val options: List<Pair<T, String>>,
    initial: T,
    stretch: Boolean,
    private val onChange: (T) -> Unit,
) {
    private var selected = initial
    private val buttons = ArrayList<android.widget.TextView>()
    val view: LinearLayout = LinearLayout(ui.context).apply {
        orientation = LinearLayout.HORIZONTAL
        background = ui.pill(Palette.BG)
        val pad = ui.dp(6)
        setPadding(pad, pad, pad, pad)
        options.forEachIndexed { index, (value, label) ->
            val button = ui.text(label, ui.tier.body, Palette.TEXT_2).apply {
                gravity = Gravity.CENTER
                minWidth = ui.dp(if (label.length > 2) 150 else 120)
                isClickable = true
                setOnClickListener { select(value) }
            }
            buttons += button
            val params = if (stretch) LinearLayout.LayoutParams(0, ui.dp(64), 1f)
                else LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, ui.dp(64))
            if (index > 0) params.leftMargin = ui.dp(4)
            addView(button, params)
        }
        restyle()
    }

    private fun select(value: T) {
        if (value == selected) return
        selected = value
        restyle()
        onChange(value)
    }

    private fun restyle() {
        options.forEachIndexed { index, (value, _) ->
            val on = value == selected
            buttons[index].apply {
                background = if (on) ui.pill(Palette.ACCENT) else null
                setTextColor(if (on) Color.WHITE else Palette.TEXT_2)
                paint.isFakeBoldText = on
                invalidate()
            }
        }
    }
}

/** 清晰度滑条：拖动时只重画自己。 */
@SuppressLint("ViewConstructor")
class StepSlider(
    private val ui: Ui,
    private val min: Int,
    private val max: Int,
    private val step: Int,
    initial: Int,
    private val onChange: (Int) -> Unit,
) : View(ui.context) {
    var value = initial
        private set
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Palette.CHIP }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Palette.ACCENT }
    private val knob = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        setShadowLayer(ui.dp(4).toFloat(), 0f, ui.dp(1).toFloat(), 0x66000000)
    }
    private val rect = RectF()

    init {
        setLayerType(LAYER_TYPE_SOFTWARE, null)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ui.dp(56))
        contentDescription = "清晰度"
    }

    override fun onDraw(canvas: Canvas) {
        val r = height / 2f - ui.dp(2)
        val left = r
        val right = width - r
        val cy = height / 2f
        val half = ui.dp(5).toFloat()
        rect.set(left, cy - half, right, cy + half)
        canvas.drawRoundRect(rect, half, half, track)
        val x = left + (right - left) * (value - min) / (max - min).toFloat()
        rect.set(left, cy - half, x, cy + half)
        canvas.drawRoundRect(rect, half, half, fill)
        canvas.drawCircle(x, cy, r - ui.dp(2), knob)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val r = height / 2f
                val fraction = ((event.x - r) / (width - 2 * r)).coerceIn(0f, 1f)
                val raw = min + fraction * (max - min)
                val snapped = ((raw / step).roundToInt() * step).coerceIn(min, max)
                if (snapped != value) {
                    value = snapped
                    invalidate()
                    onChange(snapped)
                }
            }
        }
        return true
    }
}
