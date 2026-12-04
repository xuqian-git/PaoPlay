package com.paopao.play.cluster

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import com.paopao.play.core.CarPlaySession
import com.paopao.play.core.HostEnvironment
import com.paopao.play.core.PaoPrefs
import com.paopao.play.ui.ClusterWaitingView

/**
 * 仪表屏输出：在跑跑给的投屏区域（老版跑跑=右上角）开一个窗口，里面一块 SurfaceView，CarPlay 的仪表流直接解码上去。
 * 跑跑不参与绘制。
 *
 * 两种环境：
 * - 在跑跑容器里（正常情况）：仪表屏归谁由跑跑决定（和地图投屏、歌词投屏互斥），跑跑用
 *   [ACTION_INSTRUMENT_PROJECTION] 通知开关；窗口按普通应用窗口加到仪表屏，跑跑把它挂到自己在仪表屏上的页面下面。
 * - 单独安装（调试用）：用悬浮窗，仪表投屏开着就挂。
 */
object ClusterOutput {
    private const val TAG = "PaoPlay-Cluster"
    private const val ACTION_INSTRUMENT_PROJECTION = "com.carhome.action.INSTRUMENT_PROJECTION"
    private const val ACTION_PANE_SIZES = "com.carhome.action.PANE_SIZES"
    /** 看不见仪表屏时的兜底边长（AmapInstrumentProjectionPolicy.INSTRUMENT_VIEWPORT_SIZE_PX）。 */
    private const val HOST_VIEWPORT = 720
    /** 宽≥1920、高 480 的长条仪表，跑跑只露右侧 640 宽（AmapInstrumentProjectionPolicy.STRIP_CLUSTER_WIDTH_PX）。 */
    private const val STRIP_CLUSTER_WIDTH = 640
    private const val DEFAULT_INSTRUMENT_DISPLAY = 2

    private var app: Context? = null
    private var window: View? = null
    private var windowManager: WindowManager? = null
    private var waiting: View? = null
    private var unobserve: (() -> Unit)? = null

    /** 跑跑那边仪表投屏开着没有，以及投到哪块屏。只在容器里有意义。 */
    private var hostGranted = false
    private var hostDisplayId = DEFAULT_INSTRUMENT_DISPLAY
    /** 跑跑在广播里给的投屏区域宽高；老版跑跑不带，为 null。 */
    private var hostViewport: Pair<Int, Int>? = null
    /**
     * 跑跑给的投屏区域左上角（仪表屏像素）。2026-11-25 起用户能在跑跑里自己框区域、不一定贴右，
     * 跑跑会带上 viewport_left/top；老版跑跑不带，为 null，照旧贴右上。
     */
    private var hostOrigin: Pair<Int, Int>? = null

    /** 仪表屏是否让给了别人（单独安装时用）。 */
    var yielded = false
        set(value) {
            field = value
            app?.let { refresh(it, CarPlaySession.state) }
        }

    /** 只在 Debug 包里用：不连 iPhone 也把仪表屏窗口挂出来，看位置和尺寸。 */
    var debugForce = false
        set(value) {
            field = value
            app?.let { refresh(it, CarPlaySession.state) }
        }

    private val hostReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == ACTION_PANE_SIZES) {
                // 跑跑的分区尺寸提示：下次连接时声明成画面区域，之后改分区大小不用重连。
                val sizes = intent.getIntArrayExtra("sizes") ?: return
                val pairs = (0 until sizes.size / 2).map { sizes[it * 2] to sizes[it * 2 + 1] }
                HostEnvironment.markContainer()
                val prefs = PaoPrefs(context)
                prefs.paneSizes = pairs
                Log.i(TAG, "pane sizes from host: $pairs")
                if (intent.hasExtra("cluster_stream")) {
                    val wanted = intent.getBooleanExtra("cluster_stream", true)
                    val before = prefs.hostClusterStream
                    prefs.hostClusterStream = wanted
                    Log.i(TAG, "cluster stream from host: $wanted (was $before)")
                    // 从镜像切回仪表画面：这一路得重连才要得到。反过来不急，下次连接自然不要了。
                    if (wanted && !before && CarPlaySession.running) CarPlaySession.reconnect()
                }
                return
            }
            HostEnvironment.markContainer()
            hostGranted = intent.getBooleanExtra("enabled", false)
            hostDisplayId = intent.getIntExtra("display_id", DEFAULT_INSTRUMENT_DISPLAY)
            val w = intent.getIntExtra("viewport_width", 0)
            val h = intent.getIntExtra("viewport_height", 0)
            if (w > 0 && h > 0) hostViewport = w to h
            hostOrigin = if (intent.hasExtra("viewport_left") && intent.hasExtra("viewport_top")) {
                intent.getIntExtra("viewport_left", 0).coerceAtLeast(0) to intent.getIntExtra("viewport_top", 0).coerceAtLeast(0)
            } else null
            Log.i(TAG, "host instrument projection enabled=$hostGranted display=$hostDisplayId viewport=$hostViewport origin=$hostOrigin")
            hide()
            refresh(context.applicationContext, CarPlaySession.state)
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    fun install(context: Context) {
        if (unobserve != null) return
        val appContext = context.applicationContext
        app = appContext
        val filter = IntentFilter(ACTION_INSTRUMENT_PROJECTION).apply { addAction(ACTION_PANE_SIZES) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appContext.registerReceiver(hostReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            appContext.registerReceiver(hostReceiver, filter)
        }
        unobserve = CarPlaySession.observe { state -> refresh(appContext, state) }
    }

    /** 设置或悬浮窗权限变了之后重新判断要不要挂窗。 */
    fun recheck() {
        app?.let { refresh(it, CarPlaySession.state) }
    }

    /** 仪表屏上给 CarPlay 用的那块方形区域（宽, 高）。单独安装又找不到仪表屏时为 null。 */
    fun viewport(context: Context): Pair<Int, Int>? {
        if (HostEnvironment.inContainer(context)) {
            // 跑跑说了多大就多大；老版跑跑不带，就按它仪表页同一套规则自己算。
            hostViewport?.let { return it }
            val display = findDisplay(context) ?: return HOST_VIEWPORT to HOST_VIEWPORT
            val size = android.graphics.Point().also { display.getRealSize(it) }
            return hostRuleViewport(size.x, size.y)
        }
        val display = findDisplay(context) ?: return null
        val mode = display.mode
        val width = maxOf(mode.physicalWidth, mode.physicalHeight)
        val height = minOf(mode.physicalWidth, mode.physicalHeight)
        return if (height >= 720) {
            height to height
        } else {
            minOf(width, height * 4 / 3) to height
        }
    }

    /** 和跑跑 AmapInstrumentProjectionPolicy.hostViewportWidth/Height 同一套：长条仪表右侧 640×480，其他屏取屏高见方。 */
    private fun hostRuleViewport(displayWidth: Int, displayHeight: Int): Pair<Int, Int> {
        val height = if (displayHeight > 0) displayHeight else HOST_VIEWPORT
        val width = if (displayWidth >= 1920 && height == 480) {
            minOf(displayWidth, STRIP_CLUSTER_WIDTH)
        } else {
            minOf(displayWidth, height).takeIf { it > 0 } ?: HOST_VIEWPORT
        }
        return width to height
    }

    fun findDisplay(context: Context): Display? {
        val manager = context.getSystemService(DisplayManager::class.java) ?: return null
        if (HostEnvironment.inContainer(context)) return manager.getDisplay(hostDisplayId)
        val displays = manager.displays.filter { it.displayId != Display.DEFAULT_DISPLAY }
        val chosen = PaoPrefs(context).clusterDisplayId
        if (chosen >= 0) return displays.firstOrNull { it.displayId == chosen }
        displays.firstOrNull { it.displayId == 2 }?.let { return it }
        return displays.firstOrNull { display ->
            val mode = display.mode
            minOf(mode.physicalWidth, mode.physicalHeight) in 400..800
        }
    }

    private fun refresh(context: Context, state: CarPlaySession.State) {
        val inContainer = HostEnvironment.inContainer(context)
        val wanted = if (inContainer) {
            // 跑跑把仪表屏给了我们就一直挂着：没连上时显示等待画面，别让仪表屏黑着。
            hostGranted
        } else {
            CarPlaySession.running && state.stage != CarPlaySession.Stage.IDLE &&
                PaoPrefs(context).clusterEnabled && !yielded
        }
        Log.i(TAG, "refresh wanted=$wanted container=$inContainer granted=$hostGranted shown=${window != null}")
        if (debugForce || wanted) show(context) else hide()
        waiting?.visibility = if (state.clusterStreaming) View.GONE else View.VISIBLE
    }

    private fun show(context: Context) {
        if (window != null) return
        val inContainer = HostEnvironment.inContainer(context)
        if (!inContainer && !Settings.canDrawOverlays(context)) {
            Log.w(TAG, "no overlay permission; cluster output skipped")
            return
        }
        val display = findDisplay(context)
        if (display == null) {
            Log.w(TAG, "instrument display not found (container=$inContainer display=$hostDisplayId)")
            return
        }
        val (width, height) = viewport(context) ?: return
        val displayContext = context.createDisplayContext(display)
        val manager = displayContext.getSystemService(WindowManager::class.java)
        if (manager == null) {
            Log.w(TAG, "no window manager for display ${display.displayId}")
            return
        }
        val root = FrameLayout(displayContext).apply { setBackgroundColor(Color.BLACK) }
        val surfaceView = SurfaceView(displayContext)
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) = CarPlaySession.attachCluster(holder.surface)
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) = Unit
            override fun surfaceDestroyed(holder: SurfaceHolder) = CarPlaySession.detachCluster(holder.surface)
        })
        root.addView(surfaceView, FrameLayout.LayoutParams(-1, -1))
        val wait = ClusterWaitingView(displayContext)
        root.addView(wait, FrameLayout.LayoutParams(-1, -1))
        // 容器里加一个不带 token 的普通应用窗口，跑跑会把它挂到自己在仪表屏上那个页面的 token 下。
        val type = if (inContainer) {
            WindowManager.LayoutParams.TYPE_APPLICATION
        } else {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        }
        val params = WindowManager.LayoutParams(
            width, height, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.OPAQUE,
        ).apply {
            val origin = hostOrigin
            if (origin != null) {
                gravity = Gravity.TOP or Gravity.START
                x = origin.first
                y = origin.second
            } else {
                gravity = Gravity.TOP or Gravity.END
            }
            title = "PaoPlay-Cluster"
        }
        runCatching { manager.addView(root, params) }
            .onSuccess {
                window = root
                windowManager = manager
                waiting = wait
                Log.i(TAG, "cluster window on display ${display.displayId} ${width}x$height at=${hostOrigin ?: "top-end"} container=$inContainer")
            }
            .onFailure { Log.w(TAG, "cluster window failed", it) }
    }

    private fun hide() {
        val root = window ?: return
        runCatching { windowManager?.removeViewImmediate(root) }
        window = null
        windowManager = null
        waiting = null
    }
}
