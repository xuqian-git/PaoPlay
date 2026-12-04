package com.paopao.play.ui

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.hardware.usb.UsbManager
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import com.paopao.play.cluster.ClusterOutput
import com.paopao.play.core.CarPlaySession
import com.paopao.play.core.HostEnvironment
import com.paopao.play.core.LinkMode
import com.paopao.play.core.PaoPrefs

/**
 * PaoPlay 的唯一页面：向导（选方式 → 配对 → 连接）、全屏 CarPlay、设置都在这里换着显示。
 * CarPlay 画面层一旦建立就一直留着，连接页和设置页只是盖在上面，第一帧到达后连接页整个移除。
 */
class MainActivity : Activity() {
    private enum class Page { CHOOSE, PAIR, LIVE }

    private lateinit var prefs: PaoPrefs
    private lateinit var root: FrameLayout
    private var page = Page.CHOOSE
    private var draftMode = LinkMode.USB
    private var editingFromSettings = false
    private var projection: ProjectionLayer? = null
    private var pairPage: PairPage? = null
    private var connecting: ConnectingPage? = null
    private var settings: SettingsPage? = null
    private var micTest: MicTestPage? = null
    private var unobserve: (() -> Unit)? = null
    private var permissionsReady = false
    private var settledWidth = 0
    private var settledHeight = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = PaoPrefs(this)
        draftMode = prefs.linkMode
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        root = FrameLayout(this).apply { setBackgroundColor(Palette.BG) }
        setContentView(root)
        ClusterOutput.install(this)
        handleDebugCluster(intent)
        unobserve = CarPlaySession.observe(::onState)
        when {
            handleUsbAttach(intent) -> Unit
            handleAutoConnect(intent) -> Unit
            CarPlaySession.running -> showLive()
            prefs.setupDone && prefs.autoConnect -> showLive()
            else -> showChoose()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleDebugCluster(intent)
        if (!handleUsbAttach(intent)) handleAutoConnect(intent)
    }

    private fun handleDebugCluster(intent: Intent?) {
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) return
        if (intent?.hasExtra("debug_cluster") == true) {
            ClusterOutput.debugForce = intent.getBooleanExtra("debug_cluster", false)
        }
    }

    override fun onResume() {
        super.onResume()
        if (page == Page.PAIR && draftMode.wireless) pairPage?.updatePhones(bondedPhones())
        ClusterOutput.recheck()
    }

    override fun onDestroy() {
        unobserve?.invoke()
        micTest?.dispose()
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 分区大小一变就换一档排版；CarPlay 画面层不重建，只等尺寸稳定后按需重连。
        when (page) {
            Page.CHOOSE -> showChoose()
            Page.PAIR -> showPair(draftMode)
            Page.LIVE -> {
                if (connecting != null) showConnectingOverlay()
                if (settings != null) openSettings()
            }
        }
        if (prefs.nightMode == com.paopao.play.core.NightMode.FOLLOW) CarPlaySession.applyNightMode()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            micTest != null -> micTest?.close()
            settings != null -> closeSettings()
            page == Page.PAIR -> showChoose()
            page == Page.CHOOSE && editingFromSettings -> showLive().also { openSettings() }
            else -> moveTaskToBack(true)
        }
    }

    private fun ui() = Ui(this, Tier.of(resources.configuration.screenWidthDp, resources.configuration.screenHeightDp))

    private fun clearPages() {
        root.removeAllViews()
        projection = null
        pairPage = null
        connecting = null
        settings = null
        micTest?.dispose()
        micTest = null
    }

    // ---------- 向导 ----------

    private fun showChoose() {
        page = Page.CHOOSE
        clearPages()
        val view = ChoosePage(
            ui(), draftMode,
            onSettings = if (editingFromSettings || !prefs.setupDone) null else ({ showLive(); openSettings() }),
            onBack = if (editingFromSettings) ({ editingFromSettings = false; showLive(); openSettings() }) else null,
        ) { mode ->
            draftMode = mode
            showPair(mode)
        }.view
        root.addView(view, FrameLayout.LayoutParams(-1, -1))
    }

    private fun showPair(mode: LinkMode) {
        if (mode.wireless && Build.VERSION.SDK_INT >= 31 &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), REQUEST_BLUETOOTH)
        }
        page = Page.PAIR
        clearPages()
        val pair = PairPage(
            ui(), mode, prefs, if (mode.wireless) bondedPhones() else emptyList(),
            onOpenBluetooth = { openBluetoothSettings() },
            onBack = { showChoose() },
            onStart = {
                prefs.setupDone = true
                if (editingFromSettings || CarPlaySession.running) CarPlaySession.stop()
                editingFromSettings = false
                showLive()
            },
        )
        pairPage = pair
        root.addView(pair.view, FrameLayout.LayoutParams(-1, -1))
    }

    @Suppress("MissingPermission")
    private fun bondedPhones(): List<BluetoothDevice>? {
        if (Build.VERSION.SDK_INT >= 31 &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) return null
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter ?: return emptyList()
        return runCatching { adapter.bondedDevices.toList() }.getOrDefault(emptyList())
    }

    private fun openBluetoothSettings() {
        // 没有蓝牙的设备上系统蓝牙设置页会直接崩掉，先拦下来。
        if (getSystemService(BluetoothManager::class.java)?.adapter == null) {
            Toast.makeText(this, "这台车机没有蓝牙，无线连接用不了，请改用有线 USB", Toast.LENGTH_LONG).show()
            return
        }
        runCatching { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
            .onFailure { Toast.makeText(this, "打不开蓝牙设置，请在车机设置里手动配对", Toast.LENGTH_LONG).show() }
    }

    // ---------- 连接与画面 ----------

    private fun showLive() {
        page = Page.LIVE
        clearPages()
        projection = ProjectionLayer(this, onSizeSettled = { w, h ->
            settledWidth = w
            settledHeight = h
            settings?.updateCanvas(w, h)
            maybeStart()
        }, onSettingsGesture = { openSettings() })
        root.addView(projection, FrameLayout.LayoutParams(-1, -1))
        val state = CarPlaySession.state
        if (state.stage != CarPlaySession.Stage.STREAMING || state.parked) showConnectingOverlay()
        projection?.visibility = if (state.parked) View.INVISIBLE else View.VISIBLE
        permissionsReady = false
        requestNextPermission()
    }

    private fun showConnectingOverlay() {
        connecting?.view?.let(root::removeView)
        val page = ConnectingPage(ui(),
            onCancel = { CarPlaySession.stop(); showChoose() },
            onSettings = { openSettings() },
            onRetry = { if (permissionsReady) CarPlaySession.reconnect() else requestNextPermission() },
            onBackToCarPlay = { CarPlaySession.unpark() })
        connecting = page
        val index = if (settings != null) root.childCount - 1 else root.childCount
        root.addView(page.view, index, FrameLayout.LayoutParams(-1, -1))
        page.render(CarPlaySession.state)
    }

    private fun maybeStart() {
        if (page != Page.LIVE || !permissionsReady || settledWidth <= 0) return
        CarPlaySession.start(this, settledWidth, settledHeight)
    }

    private fun onState(state: CarPlaySession.State) {
        if (page != Page.LIVE) return
        projection?.relayoutVideo()
        val streaming = state.stage == CarPlaySession.Stage.STREAMING
        // 停在 PaoPlay 页面时把画面层藏起来：Surface 跟着释放，解码器不再往看不见的地方画。
        projection?.visibility = if (state.parked) View.INVISIBLE else View.VISIBLE
        if (streaming && !state.parked) {
            connecting?.view?.let(root::removeView)
            connecting = null
        } else if (state.stage != CarPlaySession.Stage.IDLE) {
            if (connecting == null) showConnectingOverlay() else connecting?.render(state)
        }
        settings?.refreshBanner()
    }

    // ---------- 设置 ----------

    private fun openSettings() {
        settings?.view?.let(root::removeView)
        CarPlaySession.releaseTouches()
        val page = SettingsPage(
            ui(), prefs, settledWidth.takeIf { it > 0 } ?: root.width, settledHeight.takeIf { it > 0 } ?: root.height,
            packageManager.getPackageInfo(packageName, 0).versionName ?: "",
            onBack = { closeSettings() },
            onChangeLink = {
                editingFromSettings = true
                draftMode = prefs.linkMode
                showChoose()
            },
            onReconnect = { CarPlaySession.reconnect() },
            onOpenMicTest = { openMicTest() },
            onSettingChanged = { ClusterOutput.recheck() },
        )
        settings = page
        root.addView(page.view, FrameLayout.LayoutParams(-1, -1))
    }

    private fun openMicTest() {
        micTest?.dispose()
        micTest?.view?.let(root::removeView)
        val page = MicTestPage(ui(),
            hasPermission = { granted(Manifest.permission.RECORD_AUDIO) },
            onRequestPermission = { requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MIC_TEST) },
            onBack = { closeMicTest() })
        micTest = page
        root.addView(page.view, FrameLayout.LayoutParams(-1, -1))
    }

    private fun closeMicTest() {
        micTest?.dispose()
        micTest?.view?.let(root::removeView)
        micTest = null
        settings?.refreshMicChoice()
    }

    private fun closeSettings() {
        closeMicTest()
        settings?.view?.let(root::removeView)
        settings = null
        if (page != Page.LIVE) showLive()
    }

    // ---------- 权限 ----------

    /** 依次要：麦克风（Siri，可拒绝）→ 无线权限或有线的连接请求 → 仪表屏悬浮窗（可跳过）。 */
    private fun requestNextPermission() {
        val mode = prefs.linkMode
        if (!askedOnce(KEY_ASKED_MIC) && !granted(Manifest.permission.RECORD_AUDIO)) {
            markAsked(KEY_ASKED_MIC)
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MIC)
            return
        }
        if (mode.wireless) {
            val missing = wirelessPermissions(mode).filterNot(::granted)
            if (missing.isNotEmpty()) {
                requestPermissions(missing.toTypedArray(), REQUEST_WIRELESS)
                return
            }
        } else {
            VpnService.prepare(this)?.let { intent ->
                @Suppress("DEPRECATION")
                startActivityForResult(intent, REQUEST_VPN)
                return
            }
        }
        if (!HostEnvironment.inContainer(this) &&
            prefs.clusterEnabled && !Settings.canDrawOverlays(this) && !askedOnce(KEY_ASKED_OVERLAY) &&
            ClusterOutput.findDisplay(this) != null) {
            markAsked(KEY_ASKED_OVERLAY)
            Toast.makeText(this, "投仪表屏需要打开「显示在其他应用上层」，打开后返回即可", Toast.LENGTH_LONG).show()
            runCatching {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            }
        }
        permissionsReady = true
        maybeStart()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            REQUEST_MIC -> requestNextPermission()
            REQUEST_WIRELESS -> if (grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
                requestNextPermission()
            } else {
                connecting?.render(CarPlaySession.State(CarPlaySession.Stage.FAILED,
                    "无线连接需要位置和附近设备权限，请点「重试」后允许"))
            }
            REQUEST_BLUETOOTH -> if (page == Page.PAIR) showPair(draftMode)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_VPN) return
        if (resultCode == RESULT_OK) {
            requestNextPermission()
        } else {
            connecting?.render(CarPlaySession.State(CarPlaySession.Stage.FAILED,
                "有线连接需要允许「连接请求」，请点「重试」"))
        }
    }

    private fun wirelessPermissions(mode: LinkMode): List<String> = when {
        mode == LinkMode.SAME_WIFI -> if (Build.VERSION.SDK_INT >= 31) listOf(Manifest.permission.BLUETOOTH_CONNECT) else emptyList()
        Build.VERSION.SDK_INT >= 33 -> listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.NEARBY_WIFI_DEVICES)
        Build.VERSION.SDK_INT >= 31 -> listOf(Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
        else -> listOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
    }

    private fun granted(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun askedOnce(key: String) = getSharedPreferences("paoplay_ui", MODE_PRIVATE).getBoolean(key, false)

    private fun markAsked(key: String) = getSharedPreferences("paoplay_ui", MODE_PRIVATE).edit().putBoolean(key, true).apply()

    /** 插上 iPhone 时系统会拉起这里：设置过的用户直接走有线连接。 */
    private fun handleUsbAttach(intent: Intent?): Boolean {
        if (intent?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED || !prefs.setupDone || !prefs.autoConnect) return false
        if (prefs.linkMode != LinkMode.USB) {
            prefs.linkMode = LinkMode.USB
            if (CarPlaySession.running) CarPlaySession.stop()
        }
        if (page != Page.LIVE) showLive()
        return true
    }

    /** 蓝牙自动连接拉起来的：直接进连接页。 */
    private fun handleAutoConnect(intent: Intent?): Boolean {
        if (intent?.getBooleanExtra(EXTRA_AUTO_CONNECT, false) != true || !prefs.setupDone) return false
        if (page != Page.LIVE) showLive()
        return true
    }

    companion object {
        const val EXTRA_AUTO_CONNECT = "auto_connect"
        private const val REQUEST_MIC = 1
        private const val REQUEST_WIRELESS = 2
        private const val REQUEST_VPN = 3
        private const val REQUEST_BLUETOOTH = 4
        private const val REQUEST_MIC_TEST = 5
        private const val KEY_ASKED_MIC = "asked_mic"
        private const val KEY_ASKED_OVERLAY = "asked_overlay"
    }
}
