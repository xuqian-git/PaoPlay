package com.paopao.play.ui

import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.paopao.play.core.MicProbe
import com.paopao.play.core.PaoPrefs
import com.shilapi.xcertplay.media.MicrophoneChoice
import com.shilapi.xcertplay.media.MicrophoneChoiceStore

/**
 * 麦克风调试：逐个试车机上的录音组合，显示有没有声音，能试听，选中的那个给通话和 Siri 用。
 * 检测和试听都在后台线程跑，离开页面就停。
 */
internal class MicTestPage(
    private val ui: Ui,
    private val hasPermission: () -> Boolean,
    private val onRequestPermission: () -> Unit,
    private val onBack: () -> Unit,
) {
    private val wide = ui.tier == Tier.WIDE
    private val main = Handler(Looper.getMainLooper())
    private val context = ui.context
    /** 每次开始/停止加一；后台线程拿着自己那一代，代数变了就收手。 */
    @Volatile private var generation = 0
    @Volatile private var worker: Thread? = null
    /** 刚停掉、可能还在收尾的线程；新一轮先等它放开麦克风。 */
    @Volatile private var lastWorker: Thread? = null
    private var results = mutableListOf<MicProbe.Result>()
    private var choice: MicrophoneChoice? = MicrophoneChoiceStore.load(context)

    private lateinit var currentText: TextView
    private lateinit var resetButton: View
    private lateinit var startButton: TextView
    private lateinit var statusText: TextView
    private lateinit var list: LinearLayout
    private lateinit var prompt: TextView
    val view: View = build()

    private fun build(): View {
        val t = ui.tier
        val root = ui.vertical().apply { setBackgroundColor(Palette.BG); isClickable = true }
        val header = ui.horizontal(20).apply { setPadding(ui.dp(t.pad), ui.dp(t.pad * 5 / 8), ui.dp(t.pad), ui.dp(20)) }
        header.addView(ui.roundIconButton(Icon.BACK, "返回") { close() })
        header.addView(ui.text("麦克风调试", t.title - 8, Palette.TEXT, true))
        root.addView(header, ui.matchWidth())

        val body = ui.vertical(28).apply { setPadding(ui.dp(t.pad), ui.dp(8), ui.dp(t.pad), ui.dp(t.pad)) }
        body.addView(ui.text("不同车机能用的麦克风不一样。点「开始检测」后请一直正常说话，PaoPlay 会逐个试一遍，" +
            "大约一分钟。有声音的可以点「试听」，听着清楚就点「用这个」。", t.body - 2, Palette.TEXT_3), ui.matchWidth())

        val current = ui.horizontal(16).apply {
            background = ui.rounded(Palette.SURFACE, t.radius - 2)
            setPadding(ui.dp(if (wide) 36 else 30), ui.dp(20), ui.dp(if (wide) 36 else 30), ui.dp(20))
            minimumHeight = ui.dp(t.row)
        }
        val texts = ui.vertical(4)
        texts.addView(ui.text("通话和 Siri 现在用", t.body - 4, Palette.TEXT_3))
        currentText = ui.text("", t.body + 2, Palette.TEXT)
        texts.addView(currentText)
        current.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
        resetButton = ui.secondaryButton("恢复自动") { pick(null) }
        current.addView(resetButton)
        body.addView(current, ui.matchWidth())

        val actions = ui.horizontal(20)
        startButton = ui.primaryButton("开始检测") { if (worker == null) startProbe() else stopWork() }
        actions.addView(startButton)
        statusText = ui.text("", t.body - 2, Palette.TEXT_3)
        actions.addView(statusText, LinearLayout.LayoutParams(0, -2, 1f))
        body.addView(actions, ui.matchWidth())
        prompt = ui.text("", t.cardTitle, Palette.WARN_TEXT, true).apply {
            gravity = Gravity.CENTER
            setPadding(ui.dp(24), ui.dp(26), ui.dp(24), ui.dp(26))
            visibility = View.GONE
        }
        body.addView(prompt, ui.matchWidth())

        list = ui.vertical().apply {
            background = ui.rounded(Palette.SURFACE, t.radius - 2)
            clipToOutline = true
            visibility = View.GONE
        }
        body.addView(list, ui.matchWidth())

        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(body, LinearLayout.LayoutParams(if (wide) ui.dp(1180) else -1, -2))
        }
        root.addView(ScrollView(context).apply { isVerticalScrollBarEnabled = false; addView(column) },
            ui.weight(1f, horizontal = false))
        renderChoice()
        return root
    }

    fun close() {
        stopWork()
        onBack()
    }

    /** 页面被移走时调用：停掉后台录音/放音。 */
    fun dispose() = stopWork()

    private fun stopWork() {
        generation++
        lastWorker = worker
        worker = null
        if (::prompt.isInitialized) {
            hidePrompt()
            renderResults()
        }
        startButton.text = "开始检测"
    }

    private fun renderChoice() {
        currentText.text = choice?.let { MicProbe.label(it) } ?: "自动（默认）"
        resetButton.visibility = if (choice == null) View.GONE else View.VISIBLE
    }

    private fun pick(next: MicrophoneChoice?) {
        choice = next
        MicrophoneChoiceStore.save(context, next)
        MicProbe.logChoice(next)
        renderChoice()
        renderResults()
        statusText.text = if (next == null) "已恢复自动，下一通电话生效" else "已选好，下一通电话或 Siri 生效"
    }

    private fun startProbe() {
        if (!hasPermission()) {
            statusText.text = "需要麦克风权限"
            onRequestPermission()
            return
        }
        if (MicProbe.busy(context)) {
            statusText.text = "麦克风正被通话或 Siri 占着，挂断后再测"
            return
        }
        val devices = MicProbe.devices(context)
        val combos = devices.flatMap { device -> MicProbe.sources.map { device to it } }
        results = mutableListOf()
        renderResults()
        val gen = ++generation
        val stopped = { gen != generation }
        startButton.text = "停止"
        statusText.text = "请一直说话…"
        val previous = lastWorker
        worker = Thread({
            previous?.join(PROBE_JOIN_MILLIS)
            combos.forEachIndexed { index, (device, source) ->
                if (stopped()) return@Thread
                main.post { if (!stopped()) statusText.text = "请一直说话… ${index + 1}/${combos.size}  ${source.label} · ${device.label}" }
                val result = MicProbe.probe(device, source, stopped)
                if (stopped()) return@Thread
                main.post {
                    if (stopped()) return@post
                    results.add(result)
                    renderResults()
                }
            }
            main.post {
                if (stopped()) return@post
                worker = null
                startButton.text = "重新检测"
                // 有声音的排前面，越响越靠前。
                results.sortWith(compareBy<MicProbe.Result>({ it.status.ordinal }, { -it.peak }))
                renderResults()
                val usable = results.count { it.status == MicProbe.Status.SOUND }
                statusText.text = if (usable == 0) "一种都没录到声音" else "有 $usable 种能录到声音，点「试听」听听"
            }
        }, "paoplay-mic-probe").apply { isDaemon = true; start() }
    }

    private fun listen(result: MicProbe.Result, button: TextView) {
        if (worker != null) return
        if (MicProbe.busy(context)) {
            statusText.text = "麦克风正被通话或 Siri 占着，挂断后再试"
            return
        }
        val gen = ++generation
        val stopped = { gen != generation }
        val seconds = MicProbe.LISTEN_MILLIS / 1000
        val recording = { left: Int ->
            val text = "● 正在录音，请说话  $left"
            showPrompt(text, Palette.WARN_BG, Palette.WARN_TEXT)
            button.text = "说话 $left"
            button.setTextColor(Palette.WARN)
        }
        startButton.text = "停止"
        statusText.text = ""
        recording(seconds)
        worker = Thread({
            val (recorded, pcm) = MicProbe.record(result.device, result.source, result.channels, MicProbe.LISTEN_MILLIS,
                stopped, callEffects = true) { elapsed ->
                if (elapsed in 1 until seconds) main.post { if (!stopped()) recording(seconds - elapsed) }
            }
            if (stopped()) return@Thread
            val heard = recorded.status == MicProbe.Status.SOUND
            main.post {
                if (stopped()) return@post
                if (heard) {
                    showPrompt("▶ 正在播放（已按通话时一样降噪、放大）", Palette.ACCENT_BG, Palette.ACCENT_TEXT)
                    button.text = "播放中"
                    button.setTextColor(Palette.ACCENT_TEXT)
                } else {
                    showPrompt("这次没录到声音", Palette.WARN_BG, Palette.WARN_TEXT)
                }
            }
            if (heard) MicProbe.play(pcm, result.source, micGainPercent(), stopped)
            main.post {
                if (stopped()) return@post
                worker = null
                startButton.text = "重新检测"
                hidePrompt()
                button.text = "试听"
                button.setTextColor(Palette.TEXT)
                statusText.text = if (heard) "听着清楚就点「用这个」" else "这次没录到声音"
            }
        }, "paoplay-mic-listen").apply { isDaemon = true; start() }
    }

    private fun micGainPercent() = PaoPrefs(context).micGainPercent

    private fun showPrompt(text: String, background: Int, color: Int) {
        prompt.text = text
        prompt.setTextColor(color)
        prompt.background = ui.rounded(background, ui.tier.radius - 2)
        prompt.visibility = View.VISIBLE
    }

    private fun hidePrompt() {
        prompt.visibility = View.GONE
    }

    private fun renderResults() {
        list.removeAllViews()
        list.visibility = if (results.isEmpty()) View.GONE else View.VISIBLE
        results.forEachIndexed { index, result ->
            if (index > 0) list.addView(View(context).apply { setBackgroundColor(Palette.DIVIDER) }, ui.matchWidth(1))
            list.addView(resultRow(result), ui.matchWidth())
        }
    }

    private fun resultRow(result: MicProbe.Result): View {
        val t = ui.tier
        val selected = result.choice == choice
        val row = (if (wide) ui.horizontal(16) else ui.vertical(14)).apply {
            minimumHeight = ui.dp(t.row)
            setPadding(ui.dp(if (wide) 36 else 30), ui.dp(16), ui.dp(if (wide) 36 else 30), ui.dp(16))
            if (selected) setBackgroundColor(Palette.ACCENT_BG)
        }
        val texts = ui.vertical(6)
        texts.addView(ui.text("${result.source.label} · ${if (result.channels >= 2) "双声道" else "单声道"}",
            t.body + 2, Palette.TEXT))
        val routed = if (result.routed.isNotBlank() && result.routed != result.device.label) "（实际：${result.routed}）" else ""
        texts.addView(ui.text(result.device.label + routed, t.body - 4, Palette.TEXT_3))
        if (result.status == MicProbe.Status.SOUND) texts.addView(levelBar(result.peakDb), LinearLayout.LayoutParams(ui.dp(260), ui.dp(10)))
        row.addView(texts, if (wide) LinearLayout.LayoutParams(0, -2, 1f) else ui.matchWidth())

        val tail = ui.horizontal(14).apply { gravity = Gravity.CENTER_VERTICAL }
        when (result.status) {
            MicProbe.Status.SOUND -> {
                tail.addView(ui.chip("有声音 ${result.peakDb} dB", true))
                lateinit var listenButton: TextView
                listenButton = ui.secondaryButton("试听") { listen(result, listenButton) }
                tail.addView(listenButton)
                if (selected) {
                    tail.addView(ui.chip("正在用", true))
                } else {
                    tail.addView(ui.primaryButton("用这个") { pick(result.choice) })
                }
            }
            MicProbe.Status.SILENT -> tail.addView(ui.chip("静音", false))
            MicProbe.Status.NO_DATA -> tail.addView(ui.chip("没有数据", false))
            MicProbe.Status.OPEN_FAILED -> tail.addView(ui.chip("打不开", false))
        }
        row.addView(tail)
        return row
    }

    /** 峰值 -60 dB 到 0 dB 画成一条。 */
    private fun levelBar(peakDb: Int): View {
        val fraction = ((peakDb + 60).coerceIn(2, 60)) / 60f
        return LinearLayout(context).apply {
            background = ui.pill(Palette.SURFACE_HI)
            clipToOutline = true
            addView(View(context).apply { background = ui.pill(Palette.ACCENT) }, LinearLayout.LayoutParams(0, -1, fraction))
            addView(View(context), LinearLayout.LayoutParams(0, -1, 1f - fraction))
        }
    }

    private companion object {
        const val PROBE_JOIN_MILLIS = 3_000L
    }
}
