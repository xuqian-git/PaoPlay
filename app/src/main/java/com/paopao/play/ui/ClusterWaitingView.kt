package com.paopao.play.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.LinearLayout

/** 仪表屏等待画面（设计稿 C1）：仪表流到来之前显示，到了就隐藏，不参与之后的合成。 */
class ClusterWaitingView(context: Context) : FrameLayout(context) {
    init {
        setBackgroundColor(Color.BLACK)
        val ui = Ui(context, Tier.NARROW)
        val column = ui.vertical(28).apply { gravity = Gravity.CENTER_HORIZONTAL }
        val logo = FrameLayout(context).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Palette.ACCENT_TOP, Palette.ACCENT_BOTTOM)).apply { cornerRadius = ui.dp(34).toFloat() }
            addView(IconView(context, Icon.PLAY, Color.WHITE), LayoutParams(ui.dp(56), ui.dp(56), Gravity.CENTER))
        }
        column.addView(logo, LinearLayout.LayoutParams(ui.dp(120), ui.dp(120)))
        val texts = ui.vertical(10).apply { gravity = Gravity.CENTER_HORIZONTAL }
        texts.addView(ui.text("CarPlay 导航", 34f, Palette.TEXT, bold = true).apply { gravity = Gravity.CENTER }, ui.wrap())
        texts.addView(ui.text("在 iPhone 上开始导航后显示在这里", 24f, Palette.TEXT_3).apply { gravity = Gravity.CENTER }, ui.wrap())
        column.addView(texts, ui.wrap())
        // 列宽跟着窗口走，否则会被 120dp 的图标撑成很窄的一列，字一行一个折。
        addView(column, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
    }
}
