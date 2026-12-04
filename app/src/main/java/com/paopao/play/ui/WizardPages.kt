package com.paopao.play.ui

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.paopao.play.core.LinkMode
import com.paopao.play.core.PaoPrefs

private val STEP_NAMES = listOf("选连接方式", "配对 iPhone", "开始使用")

/** 页头：左边 Logo 或返回键，右边步骤条（宽屏）和设置键。 */
internal fun wizardHeader(ui: Ui, step: Int, title: String?, onBack: (() -> Unit)?, onSettings: (() -> Unit)?): View {
    val row = ui.horizontal(18)
    if (onBack != null) {
        row.addView(ui.roundIconButton(Icon.BACK, "返回", onBack))
        row.addView(ui.text(title ?: "", ui.tier.cardTitle - 4, Palette.TEXT, bold = true))
    } else {
        row.addView(logo(ui, if (ui.tier == Tier.TINY) 46 else 58))
        row.addView(ui.text("PaoPlay", ui.tier.cardTitle - 2, Palette.TEXT, bold = true))
    }
    row.addView(ui.space())
    if (ui.tier == Tier.WIDE) row.addView(stepper(ui, step))
    if (onSettings != null) {
        row.addView(ui.roundIconButton(Icon.GEAR, "设置", onSettings).also {
            (it.layoutParams as LinearLayout.LayoutParams).leftMargin = ui.dp(28)
        })
    }
    return row
}

internal fun logo(ui: Ui, sizeDp: Int): View = FrameLayout(ui.context).apply {
    background = android.graphics.drawable.GradientDrawable(
        android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(Palette.ACCENT_TOP, Palette.ACCENT_BOTTOM),
    ).apply { cornerRadius = ui.dp(sizeDp * 0.3f).toFloat() }
    addView(IconView(ui.context, Icon.PLAY, Color.WHITE),
        FrameLayout.LayoutParams(ui.dp(sizeDp * 0.46f), ui.dp(sizeDp * 0.46f), Gravity.CENTER))
    layoutParams = LinearLayout.LayoutParams(ui.dp(sizeDp), ui.dp(sizeDp))
}

private fun stepper(ui: Ui, step: Int): View {
    val row = ui.horizontal(10)
    STEP_NAMES.forEachIndexed { index, name ->
        if (index > 0) {
            row.addView(View(ui.context).apply {
                setBackgroundColor(if (index <= step) Palette.ACCENT else 0xFF2A2F39.toInt())
                layoutParams = LinearLayout.LayoutParams(ui.dp(48), ui.dp(2))
            })
        }
        val done = index < step
        val current = index == step
        val badge = FrameLayout(ui.context).apply {
            background = ui.pill(when {
                current -> Palette.ACCENT
                done -> Palette.ACCENT_SOFT
                else -> Palette.SURFACE_HI
            })
            if (done) {
                addView(IconView(ui.context, Icon.CHECK, Palette.ACCENT_ICON, 1.5f),
                    FrameLayout.LayoutParams(ui.dp(22), ui.dp(22), Gravity.CENTER))
            } else {
                addView(ui.number("${index + 1}", 20f, if (current) Color.WHITE else Palette.TEXT_3).apply {
                    gravity = Gravity.CENTER
                }, FrameLayout.LayoutParams(-1, -1))
            }
            layoutParams = LinearLayout.LayoutParams(ui.dp(44), ui.dp(44))
        }
        row.addView(badge)
        row.addView(ui.text(name, 22f, if (current) Palette.TEXT else Palette.TEXT_3, bold = current))
    }
    return row
}

private fun stepBars(ui: Ui, step: Int): View {
    val row = ui.horizontal(8)
    for (index in 0 until 3) {
        row.addView(View(ui.context).apply {
            background = ui.pill(if (index <= step) Palette.ACCENT else Palette.CHIP)
            layoutParams = LinearLayout.LayoutParams(ui.dp(56), ui.dp(8))
        })
    }
    row.addView(ui.text("第 ${step + 1} 步，共 3 步", ui.tier.body - 2, Palette.TEXT_3).apply {
        setPadding(ui.dp(12), 0, 0, 0)
    })
    return row
}

private data class ModeCard(val mode: LinkMode, val icon: Icon, val title: String, val body: String, val tag: String)

private val MODE_CARDS = listOf(
    ModeCard(LinkMode.USB, Icon.USB, "有线 USB", "用数据线连接车机 USB 口，在 iPhone 上点「信任」即可", "最稳定 · 推荐"),
    ModeCard(LinkMode.WIFI_DIRECT, Icon.WIFI, "无线 · Wi-Fi 直连", "车机自己开一个 Wi-Fi，iPhone 蓝牙配对后会自动加入", "不用插线"),
    ModeCard(LinkMode.CAR_HOTSPOT, Icon.HOTSPOT, "无线 · 车机热点", "使用车机自带的热点，需要填一次热点名称和密码", "直连不稳时用"),
    ModeCard(LinkMode.SAME_WIFI, Icon.LAN, "无线 · 同一 Wi-Fi", "车机和 iPhone 连在同一个路由器上", "需要外部路由器"),
)

/** 第一步：选连接方式（设计稿 A1/A2/A3）。 */
internal class ChoosePage(
    private val ui: Ui,
    initial: LinkMode,
    private val onSettings: (() -> Unit)?,
    private val onBack: (() -> Unit)?,
    private val onNext: (LinkMode) -> Unit,
) {
    private var selected = initial
    private val holder = FrameLayout(ui.context)
    val view: View = build()

    private fun build(): View {
        val t = ui.tier
        val root = ui.vertical(t.gap).apply { setPadding(ui.dp(t.pad), ui.dp(t.pad * 3 / 4), ui.dp(t.pad), ui.dp(t.pad * 3 / 4)) }
        root.addView(wizardHeader(ui, 0, "连接方式", onBack, onSettings), ui.matchWidth())
        val heading = ui.vertical(12)
        if (t != Tier.WIDE) heading.addView(stepBars(ui, 0))
        heading.addView(ui.text(if (t == Tier.TINY) "选择连接方式" else "用哪种方式连接 iPhone？", t.title, Palette.TEXT, true))
        if (t != Tier.TINY) heading.addView(ui.text("只需设置一次，以后上车会自动连接", t.subtitle, Palette.TEXT_3))
        root.addView(heading, ui.matchWidth())
        root.addView(holder, ui.weight(1f, horizontal = false))
        renderCards()
        val footer = ui.horizontal(16)
        val next = ui.primaryButton("下一步") { onNext(selected) }
        if (t == Tier.WIDE) {
            footer.addView(ui.space())
            footer.addView(next)
            root.addView(footer, ui.matchWidth())
        } else {
            root.addView(next, ui.matchWidth())
        }
        return root
    }

    private fun pick(mode: LinkMode) {
        selected = mode
        renderCards()
    }

    private fun renderCards() {
        holder.removeAllViews()
        val cards = MODE_CARDS
        val t = ui.tier
        if (t == Tier.WIDE) {
            val grid = ui.horizontal(28).apply { gravity = Gravity.FILL_VERTICAL }
            cards.forEach { grid.addView(columnCard(it), ui.weight()) }
            holder.addView(grid, FrameLayout.LayoutParams(-1, -1))
        } else {
            val list = ui.vertical(if (t == Tier.TINY) 14 else 20)
            cards.forEach { list.addView(rowCard(it), ui.matchWidth()) }
            holder.addView(ScrollView(ui.context).apply { isVerticalScrollBarEnabled = false; addView(list) },
                FrameLayout.LayoutParams(-1, -1))
        }
    }

    private fun columnCard(card: ModeCard): View {
        val on = card.mode == selected
        val box = ui.selectableCard(on).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(40), ui.dp(44), ui.dp(40), ui.dp(44))
            setOnClickListener { pick(card.mode) }
        }
        val top = ui.horizontal()
        top.addView(ui.iconTile(card.icon, on))
        top.addView(ui.space())
        if (on) top.addView(ui.check(48).apply { (layoutParams as LinearLayout.LayoutParams).gravity = Gravity.TOP })
        box.addView(top, ui.matchWidth())
        box.addView(ui.text(card.title, ui.tier.cardTitle, Palette.TEXT, true).apply { setPadding(0, ui.dp(22), 0, 0) })
        box.addView(ui.text(card.body, ui.tier.body, Palette.TEXT_2).apply {
            setLineSpacing(0f, 1.45f)
            setPadding(0, ui.dp(18), 0, 0)
        })
        box.addView(ui.space().apply { layoutParams = LinearLayout.LayoutParams(0, 0, 1f) })
        box.addView(ui.chip(card.tag, on), ui.wrap())
        return box
    }

    private fun rowCard(card: ModeCard): View {
        val on = card.mode == selected
        val tiny = ui.tier == Tier.TINY
        val box = ui.selectableCard(on).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val pad = ui.dp(if (tiny) 20 else 30)
            setPadding(pad, pad, pad, pad)
            setOnClickListener { pick(card.mode) }
        }
        box.addView(ui.iconTile(card.icon, on))
        val texts = ui.vertical(if (tiny) 6 else 10).apply { setPadding(ui.dp(if (tiny) 20 else 26), 0, ui.dp(12), 0) }
        texts.addView(ui.text(card.title, ui.tier.cardTitle, Palette.TEXT, true))
        texts.addView(ui.text(if (tiny) card.tag else card.body, ui.tier.body, Palette.TEXT_2))
        box.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (on) box.addView(ui.check(44))
        return box
    }
}

/** 第二步：配对（无线是设计稿 A4 选手机；有线是插线说明）。 */
internal class PairPage(
    private val ui: Ui,
    private val mode: LinkMode,
    private val prefs: PaoPrefs,
    private var phones: List<BluetoothDevice>?,
    private val onOpenBluetooth: () -> Unit,
    private val onBack: () -> Unit,
    private val onStart: () -> Unit,
) {
    private var selectedAddress: String? = prefs.phoneAddress?.takeIf { address -> phones?.any { it.address == address } == true }
        ?: phones?.firstOrNull { name(it).contains("iPhone", true) }?.address
    private val listHolder = ui.vertical(if (ui.tier == Tier.TINY) 14 else 22)
    private lateinit var startButton: TextView
    val view: View = build()

    @SuppressLint("MissingPermission")
    private fun name(device: BluetoothDevice): String = runCatching { device.name }.getOrNull() ?: device.address

    private fun build(): View {
        val t = ui.tier
        val root = ui.vertical(t.gap).apply { setPadding(ui.dp(t.pad), ui.dp(t.pad * 3 / 4), ui.dp(t.pad), ui.dp(t.pad * 3 / 4)) }
        val title = when (mode) {
            LinkMode.USB -> "有线 USB"
            LinkMode.WIFI_DIRECT -> "无线 · Wi-Fi 直连"
            LinkMode.CAR_HOTSPOT -> "无线 · 车机热点"
            LinkMode.SAME_WIFI -> "无线 · 同一 Wi-Fi"
        }
        root.addView(wizardHeader(ui, 1, title, onBack, null), ui.matchWidth())
        if (t != Tier.WIDE) root.addView(stepBars(ui, 1))

        val guide = guideCard()
        val choices = choicesPanel()
        if (t == Tier.WIDE) {
            val columns = ui.horizontal(40).apply { gravity = Gravity.FILL_VERTICAL }
            columns.addView(guide, LinearLayout.LayoutParams(ui.dp(560), LinearLayout.LayoutParams.MATCH_PARENT))
            columns.addView(ScrollView(ui.context).apply { isVerticalScrollBarEnabled = false; addView(choices) },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
            root.addView(columns, ui.weight(1f, horizontal = false))
        } else {
            val stack = ui.vertical(t.gap)
            stack.addView(guide, ui.matchWidth())
            stack.addView(choices, ui.matchWidth())
            root.addView(ScrollView(ui.context).apply { isVerticalScrollBarEnabled = false; addView(stack) },
                ui.weight(1f, horizontal = false))
        }

        val footer = ui.horizontal(16)
        startButton = ui.primaryButton("开始连接") { if (valid()) save().also { onStart() } }
        if (t == Tier.WIDE) {
            footer.addView(ui.secondaryButton("上一步", onBack))
            footer.addView(ui.space())
            footer.addView(startButton)
        } else {
            footer.addView(startButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        root.addView(footer, ui.matchWidth())
        refreshStart()
        return root
    }

    private fun guideCard(): View {
        val t = ui.tier
        val card = ui.vertical(if (t == Tier.TINY) 18 else 28).apply {
            background = ui.rounded(Palette.SURFACE, t.radius)
            val pad = ui.dp(if (t == Tier.TINY) 24 else 40)
            setPadding(pad, pad, pad, pad)
        }
        val wired = mode == LinkMode.USB
        if (t == Tier.WIDE) card.addView(ui.iconTile(if (wired) Icon.USB else Icon.BLUETOOTH, true, 120))
        card.addView(ui.text(if (wired) "插上数据线就能用" else "先在车机蓝牙里配对 iPhone",
            t.cardTitle, Palette.TEXT, true))
        val steps = if (wired) listOf(
            "用数据线把 iPhone 接到车机 USB 口",
            "iPhone 问「要信任此电脑吗」时点「信任」",
            "车机弹出「连接请求」时点「确定」（只有第一次）",
        ) else listOf(
            "点下方按钮，在车机蓝牙设置里配对 iPhone",
            "回到这里，选中它",
            "iPhone 弹出「使用 CarPlay」时点允许",
        )
        val list = ui.vertical(if (t == Tier.TINY) 14 else 22)
        steps.forEachIndexed { index, line ->
            val row = ui.horizontal(16).apply { gravity = Gravity.TOP }
            row.addView(ui.number("${index + 1}", 20f).apply {
                gravity = Gravity.CENTER
                background = ui.pill(Palette.CHIP)
                layoutParams = LinearLayout.LayoutParams(ui.dp(38), ui.dp(38))
            })
            row.addView(ui.text(line, t.body, Palette.TEXT_2).apply { setLineSpacing(0f, 1.4f) },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            list.addView(row, ui.matchWidth())
        }
        card.addView(list, ui.matchWidth())
        if (!wired) {
            if (t == Tier.WIDE) card.addView(ui.space().apply { layoutParams = LinearLayout.LayoutParams(0, 0, 1f) })
            card.addView(ui.secondaryButton("打开车机蓝牙设置 ↗", onOpenBluetooth).apply {
                background = ui.pressable(ui.pill(Palette.CHIP), 999)
            }, ui.matchWidth())
        }
        return card
    }

    private fun choicesPanel(): View {
        val t = ui.tier
        val panel = ui.vertical(t.gap)
        if (mode == LinkMode.USB) {
            panel.addView(ui.text("准备好了就点「开始连接」", t.cardTitle, Palette.TEXT, true))
            panel.addView(ui.text("以后上车插上线，CarPlay 会自动打开。", t.body, Palette.TEXT_3))
            return panel
        }
        val head = ui.horizontal()
        head.addView(ui.text("选择你的 iPhone", t.cardTitle, Palette.TEXT, true))
        head.addView(ui.space())
        if (t != Tier.TINY) head.addView(ui.text("已配对的设备", t.body - 2, Palette.TEXT_3))
        panel.addView(head, ui.matchWidth())
        panel.addView(listHolder, ui.matchWidth())
        renderPhones()
        when (mode) {
            LinkMode.CAR_HOTSPOT -> {
                panel.addView(ui.text("车机热点", t.cardTitle - 4, Palette.TEXT, true).apply { setPadding(0, ui.dp(12), 0, 0) })
                panel.addView(ui.field("热点名称", prefs.hotspotSsid, false) { prefs.hotspotSsid = it.trim(); refreshStart() }, ui.matchWidth())
                panel.addView(ui.field("热点密码（8 位以上）", prefs.hotspotPassphrase, true) { prefs.hotspotPassphrase = it; refreshStart() }, ui.matchWidth())
                panel.addView(ui.text("在车机设置里能看到热点名称和密码，请先把热点打开。加密方式要选 WPA2-Personal 或 WPA2/WPA3-Personal，纯 WPA3 iPhone 连不上。", t.body - 2, Palette.TEXT_3))
            }
            LinkMode.SAME_WIFI -> {
                panel.addView(ui.text("路由器 Wi-Fi", t.cardTitle - 4, Palette.TEXT, true).apply { setPadding(0, ui.dp(12), 0, 0) })
                panel.addView(ui.field("Wi-Fi 名称", prefs.sameWifiSsid, false) { prefs.sameWifiSsid = it.trim(); refreshStart() }, ui.matchWidth())
                panel.addView(ui.field("Wi-Fi 密码", prefs.sameWifiPassphrase, true) { prefs.sameWifiPassphrase = it; refreshStart() }, ui.matchWidth())
            }
            else -> Unit
        }
        return panel
    }

    private fun renderPhones() {
        listHolder.removeAllViews()
        val t = ui.tier
        val devices = phones.orEmpty().sortedByDescending { name(it).contains("iPhone", true) }
        devices.forEach { device ->
            val on = device.address == selectedAddress
            val row = ui.selectableCard(on).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = ui.dp(if (t == Tier.TINY) 112 else 136)
                setPadding(ui.dp(if (t == Tier.TINY) 22 else 36), ui.dp(12), ui.dp(if (t == Tier.TINY) 22 else 36), ui.dp(12))
                setOnClickListener {
                    selectedAddress = device.address
                    renderPhones()
                    refreshStart()
                }
            }
            row.addView(ui.iconTile(Icon.PHONE, on, if (t == Tier.TINY) 64 else 80))
            val texts = ui.vertical(6).apply { setPadding(ui.dp(24), 0, ui.dp(12), 0) }
            texts.addView(ui.text(name(device), t.cardTitle - 4, Palette.TEXT, true))
            texts.addView(ui.text(if (on) "已选中" else "已配对", t.body - 2, if (on) Palette.ACCENT_TEXT else Palette.TEXT_3))
            row.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            if (on) row.addView(ui.check(52))
            listHolder.addView(row, ui.matchWidth())
        }
        listHolder.addView(ui.text(
            when {
                phones == null -> "需要蓝牙权限才能列出已配对的 iPhone。"
                devices.isEmpty() -> "还没有配对过的手机。先打开蓝牙设置完成配对，回来后这里会自动刷新。"
                else -> "没看到你的 iPhone？先打开蓝牙设置完成配对，回来后这里会自动刷新。"
            },
            t.body - 2, Palette.TEXT_3,
        ).apply {
            background = DashedBorder(ui, 0xFF2A2F39.toInt(), t.radius)
            val pad = ui.dp(if (t == Tier.TINY) 22 else 32)
            setPadding(pad, pad, pad, pad)
            setLineSpacing(0f, 1.45f)
        }, ui.matchWidth())
    }

    /**
     * 从蓝牙设置回来时只刷新手机列表。不能整页重建：容器里一点输入框，跑跑的输入法页面会短暂盖上来，
     * 这边跟着走一遍暂停/恢复，整页重建会把正在输入的框换掉，键盘就断了。
     */
    fun updatePhones(latest: List<BluetoothDevice>?) {
        if (latest?.map { it.address } == phones?.map { it.address }) return
        phones = latest
        if (selectedAddress == null || latest?.none { it.address == selectedAddress } != false) {
            selectedAddress = latest?.firstOrNull { name(it).contains("iPhone", true) }?.address
        }
        if (mode.wireless) renderPhones()
        refreshStart()
    }

    private fun valid(): Boolean = when (mode) {
        LinkMode.USB -> true
        LinkMode.WIFI_DIRECT -> selectedAddress != null
        LinkMode.CAR_HOTSPOT -> selectedAddress != null && prefs.hotspotSsid.isNotBlank() &&
            (prefs.hotspotPassphrase.isEmpty() || prefs.hotspotPassphrase.length in 8..63)
        LinkMode.SAME_WIFI -> selectedAddress != null && prefs.sameWifiSsid.isNotBlank()
    }

    private fun refreshStart() {
        if (!::startButton.isInitialized) return
        startButton.alpha = if (valid()) 1f else 0.4f
    }

    private fun save() {
        prefs.linkMode = mode
        if (mode.wireless) {
            val device = phones?.firstOrNull { it.address == selectedAddress }
            prefs.phoneAddress = selectedAddress
            prefs.phoneName = device?.let(::name)
        }
    }
}

/** 虚线圆角框：设计稿里「没看到你的 iPhone？」那块。 */
private class DashedBorder(ui: Ui, color: Int, radiusDp: Int) : android.graphics.drawable.Drawable() {
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.STROKE
        strokeWidth = ui.dp(2).toFloat()
        this.color = color
        pathEffect = android.graphics.DashPathEffect(floatArrayOf(ui.dp(8).toFloat(), ui.dp(6).toFloat()), 0f)
    }
    private val radius = ui.dp(radiusDp).toFloat()
    private val rect = android.graphics.RectF()

    override fun draw(canvas: android.graphics.Canvas) {
        val inset = paint.strokeWidth / 2
        rect.set(bounds.left + inset, bounds.top + inset, bounds.right - inset, bounds.bottom - inset)
        canvas.drawRoundRect(rect, radius, radius, paint)
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) = Unit
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}
