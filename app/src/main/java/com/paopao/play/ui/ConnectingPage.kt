package com.paopao.play.ui

import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.paopao.play.core.CarPlaySession
import com.paopao.play.core.CarPlaySession.Stage

/**
 * 第三步：连接中。画在 CarPlay 画面那块 SurfaceView 上面，第一帧到了就整个移除，
 * 之后分区里只剩视频一层。在 CarPlay 里点 PaoPlay 图标回来时也用这一页，这时连接还在，
 * 多一个「回到 CarPlay」。
 */
internal class ConnectingPage(
    private val ui: Ui,
    private val onCancel: () -> Unit,
    private val onSettings: () -> Unit,
    private val onRetry: () -> Unit,
    private val onBackToCarPlay: () -> Unit,
) {
    private val title: TextView
    private val hint: TextView
    private val bars = ArrayList<View>()
    private val labels = ArrayList<TextView>()
    private val retry: TextView
    private val backToCarPlay: TextView
    private val cancel: TextView
    val view: View

    init {
        val t = ui.tier
        val root = ui.vertical(t.gap).apply {
            setBackgroundColor(Palette.BG)
            setPadding(ui.dp(t.pad), ui.dp(t.pad * 3 / 4), ui.dp(t.pad), ui.dp(t.pad))
            isClickable = true
        }
        root.addView(wizardHeader(ui, 2, null, null, onSettings), ui.matchWidth())

        val center = ui.vertical(if (t == Tier.TINY) 24 else 40).apply { gravity = Gravity.CENTER }
        val ring = if (t == Tier.TINY) 200 else if (t == Tier.NARROW) 300 else 360
        center.addView(FrameLayout(ui.context).apply {
            background = ui.rounded(0xFF141B2A.toInt(), ring / 2, 0xFF1C2433.toInt(), 6)
            addView(IconView(ui.context, Icon.PHONE, Palette.ACCENT_ICON, 0.7f),
                FrameLayout.LayoutParams(ui.dp(ring / 2), ui.dp(ring / 2), Gravity.CENTER))
        }, LinearLayout.LayoutParams(ui.dp(ring), ui.dp(ring)))
        val texts = ui.vertical(14).apply { gravity = Gravity.CENTER_HORIZONTAL }
        title = ui.text("", t.title, Palette.TEXT, true).apply { gravity = Gravity.CENTER }
        hint = ui.text("", t.subtitle, Palette.TEXT_3).apply { gravity = Gravity.CENTER }
        texts.addView(title)
        texts.addView(hint)
        center.addView(texts, ui.matchWidth())
        root.addView(center, ui.weight(1f, horizontal = false))

        val steps = LinearLayout(ui.context).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("准备", "找到 iPhone", "建立连接", "打开画面").forEachIndexed { index, name ->
            val cell = ui.vertical(14)
            val bar = View(ui.context).apply { background = ui.pill(Palette.CHIP) }
            bars += bar
            cell.addView(bar, LinearLayout.LayoutParams(-1, ui.dp(8)))
            val label = ui.text(name, t.body, Palette.TEXT_4)
            labels += label
            cell.addView(label)
            steps.addView(cell, LinearLayout.LayoutParams(0, -2, 1f).apply { if (index > 0) leftMargin = ui.dp(16) })
        }
        root.addView(steps, ui.matchWidth())

        val buttons = ui.horizontal(20).apply { gravity = Gravity.CENTER }
        backToCarPlay = ui.primaryButton("回到 CarPlay", onBackToCarPlay).apply { visibility = View.GONE }
        buttons.addView(backToCarPlay)
        retry = ui.primaryButton("重试", onRetry).apply { visibility = View.GONE }
        buttons.addView(retry)
        cancel = ui.secondaryButton("取消", onCancel)
        buttons.addView(cancel)
        root.addView(buttons, ui.matchWidth())
        view = root
    }

    fun render(state: CarPlaySession.State) {
        val step = when (state.stage) {
            Stage.IDLE, Stage.PREPARING -> 0
            Stage.FINDING_PHONE -> 1
            Stage.WAITING_TRUST, Stage.LINKING, Stage.FAILED -> 2
            Stage.OPENING, Stage.STREAMING -> 3
        }
        val failed = state.stage == Stage.FAILED
        // 只有真正连上（画面在出）时才能回 CarPlay。
        val connected = state.stage == Stage.STREAMING
        backToCarPlay.visibility = if (connected) View.VISIBLE else View.GONE
        cancel.text = if (connected) "断开连接" else "取消"
        title.text = if (connected) "CarPlay 已连接" else state.message.ifBlank { "正在连接 iPhone" }
        title.setTextColor(if (failed) Palette.WARN_TEXT else Palette.TEXT)
        hint.text = when (state.stage) {
            Stage.WAITING_TRUST -> "第一次连接需要在 iPhone 上确认，以后会自动连上"
            Stage.FINDING_PHONE -> "请确认 iPhone 已解锁"
            Stage.FAILED -> when {
                state.final -> "请到跑跑商店重新下载 PaoPlay"
                state.wifiReset -> "在车机设置里关掉 Wi-Fi 再打开；也可以点「重试」"
                else -> "会自动重试，也可以点「重试」"
            }
            Stage.STREAMING -> "连接没有断开，点「回到 CarPlay」继续使用"
            else -> "通常需要 5–15 秒"
        }
        retry.visibility = if (failed && !state.final) View.VISIBLE else View.GONE
        bars.forEachIndexed { index, bar ->
            bar.background = ui.pill(if (index <= step) Palette.ACCENT else Palette.CHIP)
        }
        labels.forEachIndexed { index, label ->
            label.setTextColor(when {
                index == step -> Palette.TEXT
                index < step -> Palette.TEXT_2
                else -> Palette.TEXT_4
            })
            label.paint.isFakeBoldText = index == step
            label.invalidate()
        }
        if (step == 3) title.setTextColor(Color.WHITE)
    }
}
