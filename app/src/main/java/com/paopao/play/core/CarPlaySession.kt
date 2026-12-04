package com.paopao.play.core

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.MotionEvent
import android.view.Surface
import androidx.core.content.ContextCompat
import com.paopao.play.R
import com.paopao.play.cluster.ClusterOutput
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayViewArea
import com.shilapi.xcertplay.airplay.AirPlayIcon
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlaySession
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.CarPlayClusterDisplay
import com.shilapi.xcertplay.airplay.CarPlayMediaEngine
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.media.CarPlayTouchMapper
import com.shilapi.xcertplay.media.CarPlayVideoLayout
import com.shilapi.xcertplay.media.OpusEncoderSupport
import com.shilapi.xcertplay.network.P2pStaleGroupException
import com.shilapi.xcertplay.orchestration.CarPlayController
import com.shilapi.xcertplay.orchestration.CarPlayRuntimeConfig
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.orchestration.MfiTarget
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * 一条 CarPlay 连接：iPhone 链路、解码器、画面输出。
 *
 * 画面只往外部交来的 Surface 上解码（PaoPlay 自己的全屏页，或跑跑分区交过来的），
 * 不经过任何 GL 合成；仪表那一路由 [ClusterOutput] 开自己的窗口。全部状态只在主线程改。
 */
object CarPlaySession {
    const val MAIN = 110
    const val ALT = 111
    private const val TAG = "PaoPlay"
    private const val CLOSE_TIMEOUT_MILLIS = 4_000L
    private const val SINK_RELEASE_MILLIS = 2_000L
    /**
     * 无线重连前，旧会话收完尾后再多等一会儿：iPhone 那头要一点时间才认定旧会话结束，
     * 马上再连它会接上又秒断（日志 1132：拖分区后连上 1.5 秒就被断开，循环到退避 30 秒）。
     */
    private const val WIRELESS_SETTLE_MILLIS = 1_500L
    /** 前几次重试不退避：秒断多半是旧会话的余波，很快就能连上。 */
    private const val QUICK_RETRIES = 3
    /**
     * 系统留着上次的 Wi-Fi 直连组、怎么删都回「忙」（日志 1177），连续这么多次就停下来，
     * 请用户关开车机 Wi-Fi；再重试只会一直转圈。
     */
    private const val STALE_GROUP_LIMIT = 3

    enum class Stage { IDLE, PREPARING, FINDING_PHONE, WAITING_TRUST, LINKING, OPENING, STREAMING, FAILED }

    data class State(
        val stage: Stage = Stage.IDLE,
        val message: String = "",
        val canvasWidth: Int = 0,
        val canvasHeight: Int = 0,
        val clusterStreaming: Boolean = false,
        /**
         * 声明了多个画面区域时，整块画布在分区里铺开的像素尺寸（贴左上角，超出分区的部分看不见）；
         * 0 表示只有一个区域，画布按比例缩进分区。
         */
        val frameWidth: Int = 0,
        val frameHeight: Int = 0,
        /** 失败且不会自动重试（比如安装包本身缺文件），提示里不能说「会自动重试」。 */
        val final: Boolean = false,
        /** 在 CarPlay 里点了 PaoPlay 图标：连接保持着，分区里先显示 PaoPlay 的页面。 */
        val parked: Boolean = false,
        /** 车机 Wi-Fi 要用户关开一次才能再连；停止自动重试，Wi-Fi 重新打开后自动连。 */
        val wifiReset: Boolean = false,
    )

    private val main = Handler(Looper.getMainLooper())
    private val teardown = Executors.newSingleThreadExecutor()
    private val commands = Executors.newSingleThreadExecutor()
    private val listeners = LinkedHashSet<(State) -> Unit>()

    var state = State()
        private set

    private lateinit var app: Context
    private var controller: CarPlayController? = null
    private var sink: AndroidMediaSink? = null
    private var activeSession: AirPlaySession? = null
    private var generation = 0
    private var wanted = false
    private var retries = 0
    private var staleGroupFailures = 0
    /** 等用户把车机 Wi-Fi 关掉再打开，打开后自动重连。 */
    private var wifiResetWatch: BroadcastReceiver? = null
    private var requestedWidth = 0
    private var requestedHeight = 0
    private var startedSignature: String? = null
    /** 旧连接还在收尾，收完会自己接着连；这期间不要另起一条。 */
    private var relaunchPending = false
    /** 本次连接声明的画面区域；null 表示只有一个区域，改尺寸就得重连。 */
    private var areaPlan: ViewAreaPlan.Plan? = null

    private var mainSurface: Surface? = null
    private var clusterSurface: Surface? = null

    /** 当前协商的画布；触摸按它换算。 */
    val canvasWidth get() = state.canvasWidth
    val canvasHeight get() = state.canvasHeight

    fun observe(listener: (State) -> Unit): () -> Unit {
        listeners += listener
        listener(state)
        return { listeners -= listener }
    }

    val running: Boolean get() = controller != null

    /** 连接期间设置被改过，需要重新连接才生效。 */
    fun needsReconnect(context: Context): Boolean =
        controller != null && startedSignature != PaoPrefs(context).connectionSignature()

    /**
     * 按 [width]×[height]（画面所在区域的像素尺寸）开始连接。已经在连且尺寸相同则什么也不做。
     */
    fun start(context: Context, width: Int, height: Int) {
        app = context.applicationContext
        if (width <= 0 || height <= 0) return
        wanted = true
        if (controller != null && width == requestedWidth && height == requestedHeight) return
        val plan = areaPlan
        val area = if (controller != null && plan != null) ViewAreaPlan.match(plan.areas, width, height) else -1
        requestedWidth = width
        requestedHeight = height
        if (area >= 0 && plan != null) {
            // 分区换了一档：让 iPhone 换到声明过的那块区域，不重连。还没连上发不出去时，才走下面的重连。
            if (area == plan.current) return
            if (controller?.showViewArea(area) == true) {
                areaPlan = plan.copy(current = area)
                Log.i(TAG, "view area -> $area ${plan.areas[area]}")
                return
            }
        }
        if (relaunchPending) return
        if (controller != null) {
            // 用户拖分区引起的重连，不该继承之前失败攒下的退避。
            retries = 0
            restart("尺寸变成 ${width}x$height ${resizeMode(context)}")
        } else {
            retries = 0
            launch()
        }
    }

    /** 用户主动断开：不再自动重连。 */
    fun stop() {
        if (!::app.isInitialized) return
        wanted = false
        relaunchPending = false
        main.removeCallbacksAndMessages(null)
        shutdown()
        update(State())
        app.stopService(Intent(app, SessionService::class.java))
    }

    fun reconnect() {
        if (!wanted) return
        retries = 0
        staleGroupFailures = 0
        restart("用户要求重新连接")
    }

    fun attachMain(surface: Surface) {
        mainSurface = surface
        sink?.setSurface(MAIN, surface)
        sink?.refreshPicture(MAIN)
    }

    /** SurfaceHolder 的销毁回调里调用：返回前保证解码器已经离开这块 Surface。 */
    fun detachMain(surface: Surface) {
        if (mainSurface === surface) mainSurface = null
        sink?.beginSurfaceDetach(surface, parkMain = false)?.await()
    }

    fun attachCluster(surface: Surface) {
        clusterSurface = surface
        sink?.setSurface(ALT, surface)
        sink?.refreshPicture(ALT)
    }

    fun detachCluster(surface: Surface) {
        if (clusterSurface === surface) clusterSurface = null
        sink?.beginSurfaceDetach(surface, parkMain = false)?.await()
    }

    /** [event] 的坐标相对于宽 [viewWidth]、高 [viewHeight] 的画面区域。 */
    fun touch(event: MotionEvent, viewWidth: Int, viewHeight: Int) {
        val c = controller ?: return
        // 多区域时画布按 1:1 贴在左上角，触摸坐标照画布外接框换算。
        val frameWidth = if (state.frameWidth > 0) state.frameWidth else viewWidth
        val frameHeight = if (state.frameHeight > 0) state.frameHeight else viewHeight
        val layout = CarPlayVideoLayout.fit(state.canvasWidth, state.canvasHeight, frameWidth, frameHeight)
        c.sendTouch(CarPlayTouchMapper.contacts(event, layout))
    }

    /** 从 CarPlay 回到 PaoPlay 页面，连接不断。 */
    fun park() {
        if (state.stage != Stage.STREAMING || state.parked) return
        releaseTouches()
        update(state.copy(parked = true))
    }

    /** PaoPlay 页面上的「回到 CarPlay」。 */
    fun unpark() {
        if (state.parked) update(state.copy(parked = false))
    }

    fun releaseTouches() {
        controller?.sendTouch(emptyList())
    }

    /** 日夜模式即时下发，不用重连。 */
    fun applyNightMode() {
        val session = activeSession ?: return
        val night = isNight(app)
        commands.execute { runCatching { session.setNightMode(night) } }
    }

    private fun isNight(context: Context): Boolean = when (PaoPrefs(context).nightMode) {
        NightMode.DAY -> false
        NightMode.NIGHT -> true
        NightMode.FOLLOW -> (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
    }

    private fun launch() {
        val context = app
        val prefs = PaoPrefs(context)
        if (!PairingVault.installAuthentication(context)) {
            update(State(Stage.FAILED, "这个安装包缺少 CarPlay 认证文件", final = true))
            wanted = false
            return
        }
        val identity = PairingVault.identity(context)
        val runtime = runtimeConfig(context, prefs, identity)
        val config = airPlayConfig(context, prefs, identity)
        val gen = ++generation
        val newSink = AndroidMediaSink(
            surface = null,
            videoWidth = config.main.widthPixels,
            videoHeight = config.main.heightPixels,
            context = context,
            mediaBufferMillis = prefs.musicBufferMillis,
            onScreenStreamActiveChanged = { type, active -> main.post { onStream(gen, type, active) } },
            mainVideoFrameRate = prefs.fps,
            vendorLowLatencyDecoder = prefs.lowLatency,
            onMediaAudioChanged = { playing -> NowPlayingBridge.onAudio(playing) },
            microphoneGainPercent = { PaoPrefs(context).micGainPercent },
        )
        sink = newSink
        mainSurface?.let { newSink.setSurface(MAIN, it) }
        clusterSurface?.let { newSink.setSurface(ALT, it) }
        val microphone = carMicrophone(context, prefs)
        val next = CarPlayController(
            context = context,
            config = runtime,
            airPlayConfig = config,
            identity = identity,
            pairings = PairingVault.pairings(context),
            listener = sessionListener(gen),
            media = CarPlayMediaEngine(sink = newSink, microphoneEnabled = microphone),
            reportStatus = { status -> if (gen == generation) onStatus(status) },
            loadPairRecord = { PairingVault.lockdownRecord(context) },
            savePairRecord = { PairingVault.saveLockdownRecord(context, it) },
            clearPairRecord = { PairingVault.clearLockdownRecord(context) },
        )
        next.hostUiHandler = { main.post { if (gen == generation) park() } }
        controller = next
        startedSignature = prefs.connectionSignature()
        // 没报麦克风（选了手机蓝牙，或跑跑关着容器录音拿不到权限）iPhone 的声音就全走原车蓝牙。
        NowPlayingBridge.attach(context, next, newSink, soundOverBluetooth = !microphone)
        val plan = areaPlan
        update(state.copy(stage = Stage.PREPARING, message = "正在准备", canvasWidth = config.main.widthPixels,
            canvasHeight = config.main.heightPixels, clusterStreaming = false,
            frameWidth = plan?.frameWidth ?: 0, frameHeight = plan?.frameHeight ?: 0))
        Log.i(TAG, "start ${runtime.transport} canvas=${config.main.widthPixels}x${config.main.heightPixels} " +
            "cluster=${config.cluster?.widthPixels}x${config.cluster?.heightPixels} " +
            "areas=${plan?.areas} current=${plan?.current} ${resizeMode(context)}")
        try {
            ContextCompat.startForegroundService(context, Intent(context, SessionService::class.java))
            next.start()
        } catch (error: RuntimeException) {
            Log.w(TAG, "start failed", error)
            shutdown()
            update(State(Stage.FAILED, "无法启动连接，请检查 PaoPlay 的权限"))
        }
    }

    private fun restart(reason: String) {
        Log.i(TAG, "restart: $reason")
        relaunchPending = false
        val closing = shutdown()
        if (!wanted) return
        if (!closing) {
            launch()
            return
        }
        // 等旧连接把端口、Wi-Fi 组、iPhone 端会话都放掉再连，否则新会话会和旧会话的余波撞上。
        val gen = generation
        val settle = if (PaoPrefs(app).linkMode.wireless) WIRELESS_SETTLE_MILLIS else 0L
        relaunchPending = true
        teardown.execute {
            main.postDelayed({
                if (gen != generation || !relaunchPending) return@postDelayed
                relaunchPending = false
                if (wanted) launch()
            }, settle)
        }
    }

    private fun resizeMode(context: Context): String {
        val prefs = PaoPrefs(context)
        val mode = if (prefs.seamlessResize) "不重连" else "自动重连"
        return "resizeMode=$mode container=${HostEnvironment.inContainer(context)} paneSizes=${prefs.paneSizes.size}"
    }

    private fun watchWifiReset() {
        if (wifiResetWatch != null) return
        val receiver = object : BroadcastReceiver() {
            private var sawOff = false
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, WifiManager.WIFI_STATE_UNKNOWN)) {
                    WifiManager.WIFI_STATE_DISABLED, WifiManager.WIFI_STATE_DISABLING -> sawOff = true
                    // 粘性广播一注册就会报一次「已打开」，要先见过关掉才算用户重置过。
                    WifiManager.WIFI_STATE_ENABLED -> if (sawOff && wifiResetWatch === this) {
                        unwatchWifiReset()
                        staleGroupFailures = 0
                        retries = 0
                        if (wanted) restart("车机 Wi-Fi 已重新打开")
                    }
                }
            }
        }
        wifiResetWatch = receiver
        try {
            app.registerReceiver(receiver, IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION))
        } catch (error: RuntimeException) {
            wifiResetWatch = null
            Log.w(TAG, "wifi reset watch failed", error)
        }
    }

    private fun unwatchWifiReset() {
        val receiver = wifiResetWatch ?: return
        wifiResetWatch = null
        runCatching { app.unregisterReceiver(receiver) }
    }

    private fun scheduleRetry(reason: String) {
        if (!wanted) return
        val gen = generation
        val delay = if (retries < QUICK_RETRIES) 2_000L
        else (2_000L shl (retries - QUICK_RETRIES + 1).coerceAtMost(4)).coerceAtMost(30_000L)
        retries += 1
        Log.i(TAG, "$reason; retry in ${delay}ms")
        main.postDelayed({ if (wanted && gen == generation) restart(reason) }, delay)
    }

    /** 返回 true 表示有旧连接正在后台收尾。 */
    private fun shutdown(): Boolean {
        generation++
        unwatchWifiReset()
        areaPlan = null
        val oldController = controller
        val oldSink = sink
        controller = null
        sink = null
        activeSession = null
        startedSignature = null
        NowPlayingBridge.detach()
        if (oldController == null && oldSink == null) return false
        teardown.execute {
            oldController?.close()
            oldController?.awaitClosed(CLOSE_TIMEOUT_MILLIS)
            oldSink?.close()
            oldSink?.awaitVideoReleased(SINK_RELEASE_MILLIS)
        }
        return true
    }

    private fun sessionListener(gen: Int) = object : AirPlaySessionListener {
        override fun onSessionActive(session: AirPlaySession) {
            main.post {
                if (gen != generation) return@post
                activeSession = session
                retries = 0
                applyNightMode()
                update(state.copy(stage = Stage.OPENING, message = "正在打开画面"))
            }
        }

        override fun onVideoFrameRendered(session: AirPlaySession) {
            main.post {
                if (gen == generation && state.stage != Stage.STREAMING) {
                    update(state.copy(stage = Stage.STREAMING, message = ""))
                }
            }
        }

        override fun onSessionEnded(session: AirPlaySession) {
            main.post {
                if (gen != generation) return@post
                val active = activeSession
                if (active != null && active !== session) return@post
                activeSession = null
                update(state.copy(stage = Stage.LINKING, message = "连接断开，正在重新连接", clusterStreaming = false))
                scheduleRetry("session ended")
            }
        }

        override fun onTransportError(message: String) {
            main.post {
                if (gen != generation) return@post
                update(state.copy(stage = Stage.LINKING, message = "连接中断，正在重新连接", clusterStreaming = false))
                scheduleRetry("transport error: $message")
            }
        }

        override fun onDebugLog(message: String) {
            Log.d(TAG, message)
        }
    }

    private fun onStream(gen: Int, type: Int, active: Boolean) {
        if (gen != generation) return
        if (type == ALT) update(state.copy(clusterStreaming = active))
    }

    private fun onStatus(status: CarPlayStatus) {
        if (state.stage == Stage.STREAMING || state.stage == Stage.OPENING) {
            if (status !is CarPlayStatus.Failed) return
        }
        val wireless = PaoPrefs(app).linkMode.wireless
        if (status is CarPlayStatus.Failed) {
            staleGroupFailures = if (status.message.contains(P2pStaleGroupException.MESSAGE)) staleGroupFailures + 1 else 0
        } else if (status is CarPlayStatus.HotspotReady) {
            staleGroupFailures = 0
        }
        val needsWifiReset = status is CarPlayStatus.Failed &&
            (status.wifiResetRequired || staleGroupFailures >= STALE_GROUP_LIMIT)
        if (needsWifiReset) Log.i(TAG, "wifi reset needed staleGroupFailures=$staleGroupFailures: ${(status as CarPlayStatus.Failed).message}")
        val next = when (status) {
            CarPlayStatus.DiscoveringMfi, CarPlayStatus.WaitingForMfi, CarPlayStatus.RequestingMfiPermission,
            CarPlayStatus.MfiReady -> Stage.PREPARING to "正在准备"
            CarPlayStatus.StartingHotspot -> Stage.PREPARING to "正在开启车机 Wi-Fi"
            is CarPlayStatus.HotspotReady -> Stage.FINDING_PHONE to "车机 Wi-Fi 已就绪，正在找 iPhone"
            CarPlayStatus.WaitingForPairedIphone -> Stage.FINDING_PHONE to "请打开 iPhone 的蓝牙和 Wi-Fi"
            CarPlayStatus.ConnectingBluetooth -> Stage.FINDING_PHONE to "正在通过蓝牙连接 iPhone"
            CarPlayStatus.DiscoveringIphone, CarPlayStatus.WaitingForIphone ->
                Stage.FINDING_PHONE to "请用数据线把 iPhone 接到车机 USB 口"
            CarPlayStatus.RequestingIphonePermission -> Stage.LINKING to "请在车机弹窗里允许访问 iPhone"
            CarPlayStatus.WaitingForReenumeration, CarPlayStatus.SelectingConfiguration,
            CarPlayStatus.OpeningDataPaths -> Stage.LINKING to "正在建立连接"
            CarPlayStatus.Pairing -> Stage.WAITING_TRUST to "请在 iPhone 上点「信任」"
            CarPlayStatus.ConnectingControl, CarPlayStatus.AttachingNetwork, CarPlayStatus.RunningControl,
            CarPlayStatus.RunningWireless -> Stage.LINKING to
                if (wireless) "请在 iPhone 上点「使用 CarPlay」" else "正在建立连接"
            CarPlayStatus.WirelessActive, CarPlayStatus.WirelessActiveFallback -> Stage.OPENING to "正在打开画面"
            CarPlayStatus.ControlEnded -> Stage.LINKING to "正在重新连接"
            is CarPlayStatus.Failed -> Stage.FAILED to friendlyFailure(status, needsWifiReset)
        }
        update(state.copy(stage = next.first, message = next.second, wifiReset = needsWifiReset))
        if (needsWifiReset) watchWifiReset()
        else if (status is CarPlayStatus.Failed) scheduleRetry(status.message)
    }

    private fun friendlyFailure(status: CarPlayStatus.Failed, needsWifiReset: Boolean): String {
        val m = status.message
        return when {
            needsWifiReset -> "车机 Wi-Fi 需要重置：请关掉再打开车机 Wi-Fi，打开后会自动重新连接"
            m.contains(P2pStaleGroupException.MESSAGE) -> "车机 Wi-Fi 还被上次的连接占着，正在重试"
            m.contains("Turn on Wi-Fi", true) -> "请先在车机设置里打开 Wi-Fi"
            m.contains("Location", true) -> "请允许 PaoPlay 使用位置权限（无线连接需要）"
            m.contains("Nearby", true) -> "请允许 PaoPlay 使用附近设备权限"
            m.contains("createGroup", true) -> "车机开不了 CarPlay 的 Wi-Fi，试试「车机热点」方式"
            m.contains("socket", true) || m.contains("RFCOMM", true) -> "找不到 iPhone：请解锁手机并打开蓝牙"
            m.contains("VPN", true) -> "需要允许 PaoPlay 的连接请求"
            // iPhone 不接入纯 WPA3 的车机热点：握手全过，就是不连过来。
            m.contains("No AirPlay TCP", true) && PaoPrefs(app).linkMode == LinkMode.CAR_HOTSPOT ->
                "iPhone 没接入车机热点：请在车机热点设置里把加密方式改成 WPA2-Personal 或 WPA2/WPA3-Personal"
            else -> "连接中断，正在重试"
        }
    }

    private fun update(requested: State) {
        // 连接一断就不再算「停在 PaoPlay 页面」，重连上来直接回到 CarPlay 画面。
        val next = if (requested.parked && requested.stage != Stage.STREAMING) requested.copy(parked = false) else requested
        if (next == state) return
        state = next
        listeners.toList().forEach { it(next) }
    }

    private fun microphoneGranted(context: Context) =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /**
     * 向 iPhone 报车机能收音：要有录音权限，且没选「手机蓝牙」。
     * 报没有麦克风时 iPhone 不在 CarPlay 里建通话声音，整个电话交给它连着的原车蓝牙。
     */
    private fun carMicrophone(context: Context, prefs: PaoPrefs) = !prefs.usePhoneMic && microphoneGranted(context)

    private fun runtimeConfig(context: Context, prefs: PaoPrefs, identity: AirPlayIdentity): CarPlayRuntimeConfig {
        val deviceId = PairingVault.deviceId(identity)
        val mode = prefs.linkMode
        return CarPlayRuntimeConfig(
            mfiTarget = MfiTarget.LOCAL,
            identification = Iap2IdentificationConfig(
                name = "PaoPlay",
                modelIdentifier = "PaoPlay",
                manufacturer = "PaoPao",
                serialNumber = "PAOPLAY-" + deviceId.replace(":", ""),
                firmwareVersion = "1.0.0",
                hardwareVersion = "1.0",
                carPlayUsbInterfaceNumber = 3,
            ),
            label = "PaoPlay",
            hostName = "paoplay-" + deviceId.replace(":", "").lowercase(),
            hostMac = deviceId.split(":").map { it.toInt(16).toByte() }.toByteArray(),
            transport = if (mode.wireless) CarPlayTransport.WIRELESS else CarPlayTransport.WIRED,
            wirelessHotspotMode = mode.hotspotMode,
            wirelessBluetoothDeviceAddress = prefs.phoneAddress,
            manualHotspotSsid = prefs.hotspotSsid.ifBlank { null },
            manualHotspotPassphrase = prefs.hotspotPassphrase,
            existingWifiSsid = prefs.sameWifiSsid,
            existingWifiPassphrase = prefs.sameWifiPassphrase,
        )
    }

    private fun airPlayConfig(context: Context, prefs: PaoPrefs, identity: AirPlayIdentity): AirPlayConfig {
        // 在跑跑容器里，displayMetrics 是分区自己的宽度，不是整块屏；跑跑报来的分区尺寸里最宽的那个是全屏。
        // 拿分区宽当屏宽会让 1/3 分区按全屏的物理宽度上报，图标文字设置在小分区里就不起作用。
        val screenWidth = (prefs.paneSizes.maxOfOrNull { it.first } ?: 0)
            .coerceAtLeast(context.resources.displayMetrics.widthPixels)
            .coerceAtLeast(requestedWidth).coerceAtLeast(1)
        val scale = prefs.scalePercent / 100.0
        // 在跑跑分区里且选了「不重连」：把分区可能出现的几种尺寸都声明成区域，画布取它们的外接框。
        val plan = if (HostEnvironment.inContainer(context) && prefs.seamlessResize) {
            ViewAreaPlan.build(prefs.paneSizes, requestedWidth, requestedHeight)
        } else null
        areaPlan = plan
        val frameWidth = plan?.frameWidth ?: requestedWidth
        val frameHeight = plan?.frameHeight ?: requestedHeight
        val width = even(frameWidth * scale)
        val height = even(frameHeight * scale)
        // 物理尺寸按占屏比例给：同一档图标在 1/3 分区和全屏里看起来一样大。
        val widthMm = (prefs.iconReferenceMm * frameWidth.toDouble() / screenWidth.coerceAtLeast(frameWidth))
            .roundToInt().coerceAtLeast(40)
        val heightMm = (widthMm * height.toDouble() / width).roundToInt().coerceAtLeast(20)
        val mainDisplay = AirPlayDisplayConfig(
            widthPixels = width,
            heightPixels = height,
            widthPhysicalMm = widthMm,
            heightPhysicalMm = heightMm,
            fps = prefs.fps,
            viewAreas = plan?.areas?.map { (w, h) ->
                AirPlayViewArea(even(w * scale).coerceAtMost(width), even(h * scale).coerceAtMost(height))
            },
            initialViewArea = plan?.current ?: 0,
        )
        // 容器里仪表屏开不开由跑跑的投屏卡/分区菜单决定，这里先要上仪表流，到时候直接能上；
        // 只有跑跑把仪表设成镜像（复制分区画面）时不要，省得 iPhone 多编码一路。
        val wantCluster = if (HostEnvironment.inContainer(context)) prefs.hostClusterStream
            else prefs.clusterEnabled
        val cluster = if (wantCluster) ClusterOutput.viewport(context)?.let { (w, h) ->
            CarPlayClusterDisplay.config(
                widthPixels = w,
                heightPixels = h,
                scalePercent = prefs.clusterScalePercent,
                content = if (prefs.clusterTurnCard) CarPlayClusterDisplay.Content.TURN_CARD
                    else CarPlayClusterDisplay.Content.MAP,
                baseSafeArea = CarPlayClusterDisplay.VIRTUAL_SAFE_AREA_PERCENT,
            )
        } else null
        val deviceId = PairingVault.deviceId(identity)
        return AirPlayConfig(
            deviceName = "PaoPlay",
            deviceId = deviceId,
            btMac = localBluetoothAddress(context) ?: deviceId,
            sourceVersion = "950.7.1",
            main = mainDisplay,
            cluster = cluster,
            hevc = prefs.hevc,
            microphone = carMicrophone(context, prefs),
            microphoneOpus = OpusEncoderSupport.isAvailable(),
            manufacturer = "PaoPao",
            model = "PaoPlay",
            oemLabel = context.getString(R.string.oem_label),
            icons = listOfNotNull(carHomeIcon(context)),
        )
    }

    private fun even(value: Double): Int = ((value / 2).roundToInt() * 2).coerceAtLeast(2)

    @Suppress("MissingPermission")
    private fun localBluetoothAddress(context: Context): String? = runCatching {
        context.getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter?.address
            ?.takeIf { it != "02:00:00:00:00:00" }
    }.getOrNull()

    private fun carHomeIcon(context: Context): AirPlayIcon? = runCatching {
        val bytes = context.resources.openRawResource(R.raw.ic_car_home).use { it.readBytes() }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        AirPlayIcon(bounds.outWidth, bounds.outHeight, bytes)
    }.getOrNull()
}
