package com.paopao.play.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View

enum class Icon { USB, WIFI, HOTSPOT, PHONE, BLUETOOTH, GEAR, BACK, CHECK, CHEVRON, PLAY, EXTERNAL, GAUGE, LAN }

/** 设计稿里的线性图标，24×24 网格上画路径；只在尺寸变化时重建一次。 */
class IconView(
    context: Context,
    private val icon: Icon,
    color: Int,
    private val strokeScale: Float = 1f,
) : View(context) {
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        this.color = color
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        this.color = color
    }
    private val strokePath = Path()
    private val fillPath = Path()

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val unit = minOf(w, h) / 24f
        stroke.strokeWidth = 1.7f * unit * strokeScale
        strokePath.reset()
        fillPath.reset()
        build(unit)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawPath(strokePath, stroke)
        canvas.drawPath(fillPath, fill)
    }

    private fun build(u: Float) {
        val p = strokePath
        fun m(x: Float, y: Float) = p.moveTo(x * u, y * u)
        fun l(x: Float, y: Float) = p.lineTo(x * u, y * u)
        fun rect(l: Float, t: Float, r: Float, b: Float, radius: Float) =
            p.addRoundRect(RectF(l * u, t * u, r * u, b * u), radius * u, radius * u, Path.Direction.CW)
        fun arc(cx: Float, cy: Float, r: Float, start: Float, sweep: Float) {
            p.arcTo(RectF((cx - r) * u, (cy - r) * u, (cx + r) * u, (cy + r) * u), start, sweep, true)
        }
        fun dot(cx: Float, cy: Float, r: Float) = fillPath.addCircle(cx * u, cy * u, r * u, Path.Direction.CW)
        when (icon) {
            Icon.USB -> {
                m(9f, 2f); l(9f, 6f); m(15f, 2f); l(15f, 6f)
                rect(6.5f, 6f, 17.5f, 13f, 1.5f)
                m(12f, 13f); l(12f, 17f); p.quadTo(12f * u, 20f * u, 9f * u, 20f * u); l(7f, 20f)
            }
            Icon.WIFI -> {
                arc(12f, 21f, 14f, -135f, 90f)
                arc(12f, 21f, 9.6f, -135f, 90f)
                arc(12f, 21f, 5.2f, -135f, 90f)
                dot(12f, 19.3f, 1.1f)
            }
            Icon.HOTSPOT -> {
                p.addCircle(12f * u, 12f * u, 2.2f * u, Path.Direction.CW)
                arc(12f, 12f, 6f, 135f, 90f); arc(12f, 12f, 6f, -45f, 90f)
                arc(12f, 12f, 10f, 135f, 90f); arc(12f, 12f, 10f, -45f, 90f)
            }
            Icon.LAN -> {
                rect(3f, 4f, 21f, 15f, 2f)
                m(8f, 20f); l(16f, 20f); m(12f, 15f); l(12f, 20f)
            }
            Icon.PHONE -> {
                rect(6f, 2f, 18f, 22f, 3f)
                m(11f, 18.5f); l(13f, 18.5f)
            }
            Icon.BLUETOOTH -> {
                m(7f, 7f); l(17f, 17f); l(12f, 22f); l(12f, 2f); l(17f, 7f); l(7f, 17f)
            }
            Icon.GEAR -> {
                // 8 齿齿轮：齿顶平、齿根沿圆走，中间一个孔；只画放射线会像太阳。
                val root = 7.3f
                val tip = 10f
                fun at(r: Float, deg: Double) = floatArrayOf(
                    12f + r * Math.cos(Math.toRadians(deg)).toFloat(),
                    12f + r * Math.sin(Math.toRadians(deg)).toFloat(),
                )
                for (i in 0 until 8) {
                    val c = i * 45.0
                    val a = at(root, c - 13.0)
                    val b = at(tip, c - 9.0)
                    val d = at(tip, c + 9.0)
                    val e = at(root, c + 13.0)
                    if (i == 0) m(a[0], a[1]) else l(a[0], a[1])
                    l(b[0], b[1]); l(d[0], d[1]); l(e[0], e[1])
                    // 齿根到下一个齿之间走一段圆弧
                    for (k in 1..3) {
                        val g = at(root, c + 13.0 + k * 19.0 / 4)
                        l(g[0], g[1])
                    }
                }
                p.close()
                p.addCircle(12f * u, 12f * u, 3.2f * u, Path.Direction.CW)
            }
            Icon.BACK -> { m(15f, 5f); l(8f, 12f); l(15f, 19f) }
            Icon.CHEVRON -> { m(9f, 5f); l(16f, 12f); l(9f, 19f) }
            Icon.CHECK -> { m(5f, 12.5f); l(9.5f, 17f); l(19f, 7.5f) }
            Icon.EXTERNAL -> { m(7f, 17f); l(17f, 7f); m(9f, 7f); l(17f, 7f); l(17f, 15f) }
            Icon.PLAY -> {
                fillPath.moveTo(8f * u, 5.5f * u); fillPath.lineTo(8f * u, 18.5f * u)
                fillPath.lineTo(18.5f * u, 12f * u); fillPath.close()
            }
            Icon.GAUGE -> {
                arc(12f, 16f, 8f, 180f, 180f)
                m(12f, 16f); l(16f, 11f)
                dot(12f, 16f, 1.4f)
            }
        }
    }
}
