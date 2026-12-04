package com.paopao.play.ui

import android.Manifest
import android.content.pm.PackageManager
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.paopao.play.core.MicProbe
import com.shilapi.xcertplay.media.MicrophoneChoiceStore
import com.paopao.play.core.CarPlaySession
import com.paopao.play.core.HostEnvironment
import com.paopao.play.core.Level
import com.paopao.play.core.LinkMode
import com.paopao.play.core.NightMode
import com.paopao.play.core.PaoPrefs

/**
 * 设置（设计稿 A5 宽 / A6 窄）：一整列分组列表。宽分区里选项和标题同一行，窄分区里选项换到标题下面。
 * 只有日夜模式即时生效，其余在顶部提示「重新连接才生效」。
 */
internal class SettingsPage(
    private val ui: Ui,
    private val prefs: PaoPrefs,
    private var canvasWidth: Int,
    private var canvasHeight: Int,
    private val versionName: String,
    private val onBack: () -> Unit,
    private val onChangeLink: () -> Unit,
    private val onReconnect: () -> Unit,
    private val onSettingChanged: () -> Unit,
    private val onOpenMicTest: () -> Unit,
) {
    private val wide = ui.tier == Tier.WIDE
    private lateinit var banner: View
    private var refreshScale: () -> Unit = {}
    private var micChoiceValue: TextView? = null
    val view: View = build()

    private fun build(): View {
        val t = ui.tier
        val root = ui.vertical().apply { setBackgroundColor(Palette.BG); isClickable = true }
        val header = ui.vertical(20).apply { setPadding(ui.dp(t.pad), ui.dp(t.pad * 5 / 8), ui.dp(t.pad), ui.dp(20)) }
        val titleRow = ui.horizontal(20)
        titleRow.addView(ui.roundIconButton(Icon.BACK, "返回", onBack))
        titleRow.addView(ui.text("设置", t.title - 8, Palette.TEXT, true))
        titleRow.addView(ui.space())
        banner = reconnectBanner()
        if (wide) titleRow.addView(banner) else header.addView(banner, ui.matchWidth())
        header.addView(titleRow, 0, ui.matchWidth())
        root.addView(header, ui.matchWidth())

        val list = ui.vertical(if (wide) 36 else 30).apply {
            setPadding(ui.dp(t.pad), ui.dp(8), ui.dp(t.pad), ui.dp(t.pad))
        }
        list.addView(section("连接", listOf(
            navRow("连接方式", linkLabel(prefs.linkMode), onChangeLink),
            toggleRow("上车自动连接", "iPhone 插线或蓝牙连上后自动打开 CarPlay", prefs.autoConnect) {
                prefs.autoConnect = it
            },
        )))
        val resizeRow = if (HostEnvironment.inContainer(ui.context)) {
            choiceRow("调整分区大小时", listOf(true to "不重连", false to "自动重连"), prefs.seamlessResize,
                hint = { seamless ->
                    if (seamless) "按全屏幕渲染，性能消耗大，可能会引起卡顿"
                    else "按分区真实大小渲染，小分区性能消耗小"
                }) { prefs.seamlessResize = it; changed() }
        } else null
        list.addView(section("画面", listOfNotNull(
            scaleRow(),
            resizeRow,
            choiceRow("帧率", listOf(30 to "30", 60 to "60"), prefs.fps) { prefs.fps = it; changed() },
            choiceRow("图标和文字", listOf(Level.LOW to "小", Level.MID to "中", Level.HIGH to "大"), prefs.iconSize) {
                prefs.iconSize = it; changed()
            },
            choiceRow("日夜模式", listOf(NightMode.FOLLOW to "跟随车机", NightMode.DAY to "白天", NightMode.NIGHT to "黑夜"),
                prefs.nightMode) {
                prefs.nightMode = it
                CarPlaySession.applyNightMode()
            },
        )))
        val clusterSwitch = if (HostEnvironment.inContainer(ui.context)) {
            // 在跑跑里，仪表屏和地图、歌词投屏共用一个开关，在跑跑首屏投屏卡或分区菜单里开。
            infoRow("投到仪表屏", "在跑跑首屏的投屏卡或分区菜单里开关")
        } else {
            toggleRow("投到仪表屏", "会替换正在投屏的地图或歌词", prefs.clusterEnabled) { prefs.clusterEnabled = it; changed() }
        }
        list.addView(section("仪表屏", listOf(
            clusterSwitch,
            choiceRow("显示内容", listOf(false to "地图", true to "转向卡"), prefs.clusterTurnCard) {
                prefs.clusterTurnCard = it; changed()
            },
            choiceRow("缩放", listOf(Level.LOW to "小", Level.MID to "标准", Level.HIGH to "大"), prefs.clusterScale) {
                prefs.clusterScale = it; changed()
            },
        )))
        list.addView(section("声音", listOf(
            choiceRow("通话声音", listOf(false to "车机麦克风", true to "手机蓝牙"), prefs.usePhoneMic, hint = { bluetooth ->
                if (bluetooth) "电话、音乐、导航声音都走 iPhone 连着的原车蓝牙，通话麦克风也用原车蓝牙；手机要先连上车机蓝牙；下次连接生效"
                else if (!microphoneGranted()) noMicrophoneHint()
                else "车机麦克风用不了、对方听不见时改成手机蓝牙；下次连接生效"
            }) { prefs.usePhoneMic = it; changed() },
            navRow("麦克风调试", micChoiceLabel(), onOpenMicTest).also { micChoiceValue = (it as LinearLayout).getChildAt(1) as TextView },
            micGainRow(),
            choiceRow("音乐防断音", listOf(Level.LOW to "标准", Level.MID to "加强", Level.HIGH to "最强"), prefs.musicBuffer) {
                prefs.musicBuffer = it; changed()
            },
        )))
        list.addView(section("高级", listOf(
            toggleRow("HEVC 编码", "画面更省流量；个别车机解不了会黑屏", prefs.hevc) { prefs.hevc = it; changed() },
            toggleRow("低延迟解码", "触摸跟手更快；个别车机会花屏", prefs.lowLatency) { prefs.lowLatency = it; changed() },
        )))
        list.addView(ui.text("PaoPlay $versionName", t.body - 2, Palette.TEXT_4).apply {
            gravity = Gravity.CENTER
            setPadding(0, ui.dp(12), 0, 0)
        }, ui.matchWidth())

        val column = LinearLayout(ui.context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(list, LinearLayout.LayoutParams(if (wide) ui.dp(1180) else -1, -2))
        }
        root.addView(ScrollView(ui.context).apply { isVerticalScrollBarEnabled = false; addView(column) },
            ui.weight(1f, horizontal = false))
        refreshBanner()
        return root
    }

    private fun changed() {
        refreshBanner()
        onSettingChanged()
    }

    /** 分区尺寸稳定后更新清晰度那一行显示的像素。 */
    fun updateCanvas(width: Int, height: Int) {
        canvasWidth = width
        canvasHeight = height
        refreshScale()
    }

    fun refreshBanner() {
        if (!::banner.isInitialized) return
        banner.visibility = if (CarPlaySession.needsReconnect(ui.context)) View.VISIBLE else View.GONE
    }

    private fun reconnectBanner(): View {
        val row = ui.horizontal(16).apply {
            background = ui.pill(Palette.WARN_BG)
            setPadding(ui.dp(26), ui.dp(10), ui.dp(10), ui.dp(10))
        }
        row.addView(ui.text(if (wide) "画面改动需要重新连接才生效" else "改动需重新连接才生效", ui.tier.body - 2, Palette.WARN_TEXT),
            if (wide) ui.wrap() else LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(ui.text("立即重连", ui.tier.body - 2, 0xFF1B1405.toInt(), true).apply {
            gravity = Gravity.CENTER
            background = ui.pressable(ui.pill(Palette.WARN), 999)
            setPadding(ui.dp(28), 0, ui.dp(28), 0)
            minHeight = ui.dp(60)
            isClickable = true
            setOnClickListener {
                onReconnect()
                refreshBanner()
            }
        })
        return row
    }

    private fun section(title: String, rows: List<View>): View {
        val box = ui.vertical(14)
        box.addView(ui.text(title, ui.tier.body - 2, Palette.TEXT_3).apply { setPadding(ui.dp(8), 0, 0, 0) })
        val card = ui.vertical().apply {
            background = ui.rounded(Palette.SURFACE, ui.tier.radius - 2)
            clipToOutline = true
        }
        rows.forEachIndexed { index, row ->
            if (index > 0) card.addView(View(ui.context).apply { setBackgroundColor(Palette.DIVIDER) }, ui.matchWidth(1))
            card.addView(row, ui.matchWidth())
        }
        box.addView(card, ui.matchWidth())
        return box
    }

    private fun rowShell(): LinearLayout = ui.horizontal(16).apply {
        minimumHeight = ui.dp(ui.tier.row)
        setPadding(ui.dp(if (wide) 36 else 30), ui.dp(16), ui.dp(if (wide) 36 else 30), ui.dp(16))
    }

    private fun label(title: String, subtitle: String?): View {
        val texts = ui.vertical(4)
        texts.addView(ui.text(title, ui.tier.body + 2, Palette.TEXT))
        if (subtitle != null) texts.addView(ui.text(subtitle, ui.tier.body - 4, Palette.TEXT_3))
        return texts
    }

    private fun navRow(title: String, value: String, onClick: () -> Unit): View = rowShell().apply {
        isClickable = true
        background = ui.pressable(ui.rounded(Palette.SURFACE, 0), 0)
        setOnClickListener { onClick() }
        addView(label(title, null), LinearLayout.LayoutParams(0, -2, 1f))
        addView(ui.text(value, ui.tier.body, Palette.TEXT_3))
        addView(IconView(ui.context, Icon.CHEVRON, Palette.TEXT_4), LinearLayout.LayoutParams(ui.dp(26), ui.dp(26)))
    }

    private fun infoRow(title: String, subtitle: String): View = rowShell().apply {
        addView(label(title, subtitle), LinearLayout.LayoutParams(0, -2, 1f))
    }

    private fun toggleRow(title: String, subtitle: String?, value: Boolean, onChange: (Boolean) -> Unit): View =
        rowShell().apply {
            addView(label(title, subtitle), LinearLayout.LayoutParams(0, -2, 1f))
            addView(ToggleView(ui, value, onChange))
        }

    /** [hint] 给出当前选项的说明，跟着选项一起变。 */
    private fun <T> choiceRow(
        title: String,
        options: List<Pair<T, String>>,
        value: T,
        hint: ((T) -> String)? = null,
        onChange: (T) -> Unit,
    ): View {
        val hintView = hint?.let { ui.text(it(value), ui.tier.body - 4, Palette.TEXT_3) }
        val segmented = Segmented(ui, options, value, stretch = !wide) { picked ->
            hintView?.text = hint?.invoke(picked)
            onChange(picked)
        }
        return if (wide) {
            rowShell().apply {
                val texts = ui.vertical(4)
                texts.addView(ui.text(title, ui.tier.body + 2, Palette.TEXT))
                hintView?.let(texts::addView)
                addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
                addView(segmented.view)
            }
        } else {
            ui.vertical(16).apply {
                setPadding(ui.dp(30), ui.dp(24), ui.dp(30), ui.dp(24))
                addView(ui.text(title, ui.tier.body + 2, Palette.TEXT))
                addView(segmented.view, ui.matchWidth())
                hintView?.let { addView(it, ui.matchWidth()) }
            }
        }
    }

    private fun scaleRow(): View {
        val box = ui.vertical(18).apply { setPadding(ui.dp(if (wide) 36 else 30), ui.dp(28), ui.dp(if (wide) 36 else 30), ui.dp(24)) }
        val head = ui.horizontal()
        head.addView(ui.text("清晰度", ui.tier.body + 2, Palette.TEXT), LinearLayout.LayoutParams(0, -2, 1f))
        val value = ui.text("", ui.tier.body, Palette.TEXT_3)
        head.addView(value)
        box.addView(head, ui.matchWidth())
        fun describe(percent: Int): String {
            if (canvasWidth <= 0) return "$percent%"
            val w = (canvasWidth * percent / 100 / 2) * 2
            val h = (canvasHeight * percent / 100 / 2) * 2
            return "$percent%  ·  $w × $h"
        }
        refreshScale = { value.text = describe(prefs.scalePercent) }
        refreshScale()
        box.addView(StepSlider(ui, PaoPrefs.MIN_SCALE, PaoPrefs.MAX_SCALE, PaoPrefs.SCALE_STEP, prefs.scalePercent) {
            prefs.scalePercent = it
            value.text = describe(it)
            changed()
        })
        val ends = ui.horizontal()
        ends.addView(ui.text("更流畅", ui.tier.body - 4, Palette.TEXT_4), LinearLayout.LayoutParams(0, -2, 1f))
        ends.addView(ui.text("更清晰", ui.tier.body - 4, Palette.TEXT_4))
        box.addView(ends, ui.matchWidth())
        return box
    }

    private fun micChoiceLabel(): String =
        MicrophoneChoiceStore.load(ui.context)?.let { MicProbe.sourceLabel(it.source) + "麦克风" } ?: "自动"

    private fun microphoneGranted() =
        ContextCompat.checkSelfPermission(ui.context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** 没录音权限就不向 iPhone 报麦克风，iPhone 不在 CarPlay 里传任何声音。 */
    private fun noMicrophoneHint() =
        if (HostEnvironment.inContainer(ui.context)) {
            "跑跑没开「允许容器应用录音」，声音会全走手机蓝牙；在跑跑 设置 → 功能开关 打开后重新连接"
        } else {
            "没有录音权限，声音会全走手机蓝牙；给 PaoPlay 录音权限后重新连接"
        }

    /** 从麦克风调试页回来时刷新右侧显示的当前选择。 */
    fun refreshMicChoice() {
        micChoiceValue?.text = micChoiceLabel()
    }

    /** 不进重连指纹：每通电话开始时读取。 */
    private fun micGainRow(): View {
        val box = ui.vertical(18).apply { setPadding(ui.dp(if (wide) 36 else 30), ui.dp(28), ui.dp(if (wide) 36 else 30), ui.dp(24)) }
        val head = ui.horizontal()
        head.addView(ui.text("通话音量", ui.tier.body + 2, Palette.TEXT), LinearLayout.LayoutParams(0, -2, 1f))
        val value = ui.text("${prefs.micGainPercent}%", ui.tier.body, Palette.TEXT_3)
        head.addView(value)
        box.addView(head, ui.matchWidth())
        box.addView(ui.text("对方听你声音小就调大，下一通电话生效", ui.tier.body - 4, Palette.TEXT_4), ui.matchWidth())
        box.addView(StepSlider(ui, PaoPrefs.MIN_MIC_GAIN, PaoPrefs.MAX_MIC_GAIN, PaoPrefs.MIC_GAIN_STEP, prefs.micGainPercent) {
            prefs.micGainPercent = it
            value.text = "$it%"
        })
        return box
    }

    private fun linkLabel(mode: LinkMode): String = when (mode) {
        LinkMode.USB -> "有线 USB"
        LinkMode.WIFI_DIRECT -> "无线 · Wi-Fi 直连"
        LinkMode.CAR_HOTSPOT -> "无线 · 车机热点"
        LinkMode.SAME_WIFI -> "无线 · 同一 Wi-Fi"
    }
}
