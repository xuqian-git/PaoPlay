package com.paopao.play.core

import android.content.Context
import android.content.SharedPreferences
import com.shilapi.xcertplay.airplay.CarPlayClusterDisplay
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode

/** 连接方式：设计稿第一步的四个选项。 */
enum class LinkMode(val key: String) {
    USB("usb"),
    WIFI_DIRECT("wifi_direct"),
    CAR_HOTSPOT("car_hotspot"),
    SAME_WIFI("same_wifi");

    val wireless: Boolean get() = this != USB

    val hotspotMode: WirelessHotspotMode
        get() = when (this) {
            WIFI_DIRECT -> WirelessHotspotMode.WIFI_P2P
            SAME_WIFI -> WirelessHotspotMode.EXISTING_WIFI
            else -> WirelessHotspotMode.MANUAL
        }

    companion object {
        fun of(key: String?) = entries.firstOrNull { it.key == key } ?: USB
    }
}

/** 三档：小 / 中 / 大，分别给图标文字大小、仪表缩放、音乐缓冲用。 */
enum class Level(val key: String) {
    LOW("low"), MID("mid"), HIGH("high");

    companion object {
        fun of(key: String?, fallback: Level = MID) = entries.firstOrNull { it.key == key } ?: fallback
    }
}

enum class NightMode(val key: String) {
    FOLLOW("follow"), DAY("day"), NIGHT("night");

    companion object {
        fun of(key: String?) = entries.firstOrNull { it.key == key } ?: FOLLOW
    }
}

/**
 * PaoPlay 自己的设置。只存设计稿里列出的核心参数，改动在下次连接时生效（日夜模式除外，即时下发）。
 */
class PaoPrefs(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("paoplay", Context.MODE_PRIVATE)

    var setupDone: Boolean
        get() = prefs.getBoolean("setup_done", false)
        set(value) = prefs.edit().putBoolean("setup_done", value).apply()

    var linkMode: LinkMode
        get() = LinkMode.of(prefs.getString("link_mode", null))
        set(value) = prefs.edit().putString("link_mode", value.key).apply()

    var phoneAddress: String?
        get() = prefs.getString("phone_address", null)
        set(value) = prefs.edit().putString("phone_address", value).apply()

    var phoneName: String?
        get() = prefs.getString("phone_name", null)
        set(value) = prefs.edit().putString("phone_name", value).apply()

    var hotspotSsid: String
        get() = prefs.getString("hotspot_ssid", "").orEmpty()
        set(value) = prefs.edit().putString("hotspot_ssid", value).apply()

    var hotspotPassphrase: String
        get() = prefs.getString("hotspot_passphrase", "").orEmpty()
        set(value) = prefs.edit().putString("hotspot_passphrase", value).apply()

    var sameWifiSsid: String
        get() = prefs.getString("same_wifi_ssid", "").orEmpty()
        set(value) = prefs.edit().putString("same_wifi_ssid", value).apply()

    var sameWifiPassphrase: String
        get() = prefs.getString("same_wifi_passphrase", "").orEmpty()
        set(value) = prefs.edit().putString("same_wifi_passphrase", value).apply()

    var autoConnect: Boolean
        get() = prefs.getBoolean("auto_connect", true)
        set(value) = prefs.edit().putBoolean("auto_connect", value).apply()

    /** 清晰度百分比，50–150，步长 10。 */
    var scalePercent: Int
        get() = prefs.getInt("scale_percent", 100).coerceIn(MIN_SCALE, MAX_SCALE)
        set(value) = prefs.edit().putInt("scale_percent", value.coerceIn(MIN_SCALE, MAX_SCALE)).apply()

    var fps: Int
        get() = if (prefs.getInt("fps", 60) >= 60) 60 else 30
        set(value) = prefs.edit().putInt("fps", if (value >= 60) 60 else 30).apply()

    var iconSize: Level
        get() = Level.of(prefs.getString("icon_size", null))
        set(value) = prefs.edit().putString("icon_size", value.key).apply()

    var nightMode: NightMode
        get() = NightMode.of(prefs.getString("night_mode", null))
        set(value) = prefs.edit().putString("night_mode", value.key).apply()

    var clusterEnabled: Boolean
        get() = prefs.getBoolean("cluster_enabled", true)
        set(value) = prefs.edit().putBoolean("cluster_enabled", value).apply()

    /** 容器里跑跑说要不要仪表那路画面：跑跑把仪表设成镜像（复制分区画面）时为 false，连接时就不向 iPhone 要。 */
    var hostClusterStream: Boolean
        get() = prefs.getBoolean("host_cluster_stream", true)
        set(value) = prefs.edit().putBoolean("host_cluster_stream", value).apply()

    var clusterTurnCard: Boolean
        get() = prefs.getBoolean("cluster_turn_card", false)
        set(value) = prefs.edit().putBoolean("cluster_turn_card", value).apply()

    var clusterScale: Level
        get() = Level.of(prefs.getString("cluster_scale", null))
        set(value) = prefs.edit().putString("cluster_scale", value.key).apply()

    /** 仪表屏编号；-1 表示自动找。 */
    var clusterDisplayId: Int
        get() = prefs.getInt("cluster_display_id", -1)
        set(value) = prefs.edit().putInt("cluster_display_id", value).apply()

    /**
     * 调整分区大小时不重连：连接时把跑跑所有分区尺寸都声明成画面区域，画面按全屏尺寸解码，性能消耗大。
     * 默认开：调整分区大小时不重连。
     */
    var seamlessResize: Boolean
        get() = prefs.getBoolean("seamless_resize", true)
        set(value) = prefs.edit().putBoolean("seamless_resize", value).apply()

    /** 跑跑告诉我们的分区尺寸（像素），连接时一次声明成 CarPlay 画面区域。 */
    var paneSizes: List<Pair<Int, Int>>
        get() = prefs.getString("pane_sizes", null).orEmpty().split(',').mapNotNull { item ->
            val parts = item.split('x')
            val w = parts.getOrNull(0)?.toIntOrNull()
            val h = parts.getOrNull(1)?.toIntOrNull()
            if (w != null && h != null && w > 0 && h > 0) w to h else null
        }
        set(value) = prefs.edit().putString("pane_sizes", value.joinToString(",") { "${it.first}x${it.second}" }).apply()

    var musicBuffer: Level
        get() = Level.of(prefs.getString("music_buffer", null), Level.LOW)
        set(value) = prefs.edit().putString("music_buffer", value.key).apply()

    var hevc: Boolean
        get() = prefs.getBoolean("hevc", false)
        set(value) = prefs.edit().putBoolean("hevc", value).apply()

    var lowLatency: Boolean
        get() = prefs.getBoolean("low_latency", false)
        set(value) = prefs.edit().putBoolean("low_latency", value).apply()

    /** 屏幕全宽时报给 iPhone 的物理宽度：数字越大，图标文字越小。 */
    val iconReferenceMm: Int
        get() = when (iconSize) {
            Level.LOW -> 340
            Level.MID -> 290
            Level.HIGH -> 240
        }

    /** 仪表流相对 720 方块的大小：流越小，地图放得越大。 */
    val clusterScalePercent: Int
        get() = when (clusterScale) {
            Level.LOW -> 125
            Level.MID -> 100
            Level.HIGH -> CarPlayClusterDisplay.STREAM_SCALE_PERCENT
        }

    val musicBufferMillis: Int
        get() = when (musicBuffer) {
            Level.LOW -> 300
            Level.MID -> 500
            Level.HIGH -> 1000
        }

    /** 通话/Siri 发给 iPhone 的麦克风音量（%）；每通电话开始时读取，不用重连。 */
    var micGainPercent: Int
        get() = prefs.getInt("mic_gain_percent", DEFAULT_MIC_GAIN).coerceIn(MIN_MIC_GAIN, MAX_MIC_GAIN)
        set(value) = prefs.edit().putInt("mic_gain_percent", value.coerceIn(MIN_MIC_GAIN, MAX_MIC_GAIN)).apply()

    /** 电话交给手机蓝牙（原车蓝牙电话）：连接时不向 iPhone 报车机能收音。给车机麦克风用不了的车。
     *  不沿用 10-14 撤掉的 use_phone_mic：那时试过的车机上还留着 true。 */
    var usePhoneMic: Boolean
        get() = prefs.getBoolean("call_via_bluetooth", false)
        set(value) = prefs.edit().putBoolean("call_via_bluetooth", value).apply()

    /** 下次连接才生效的参数的指纹，用来提示「需要重新连接」。 */
    fun connectionSignature(): String = listOf(
        linkMode.key, phoneAddress, hotspotSsid, hotspotPassphrase, sameWifiSsid, sameWifiPassphrase,
        scalePercent, fps, iconSize.key, clusterEnabled, clusterTurnCard, clusterScale.key, clusterDisplayId,
        musicBuffer.key, hevc, lowLatency, seamlessResize, usePhoneMic,
    ).joinToString("|")

    companion object {
        const val MIN_SCALE = 50
        const val MAX_SCALE = 150
        const val SCALE_STEP = 10
        const val MIN_MIC_GAIN = 80
        const val MAX_MIC_GAIN = 200
        const val DEFAULT_MIC_GAIN = 100
        const val MIC_GAIN_STEP = 10
    }
}
