package com.paopao.play.core

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import com.shilapi.xcertplay.airplay.CarPlayMediaButton
import com.shilapi.xcertplay.compat.AudioFocusRequestCompat
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.media.CarPlayNowPlaying
import com.shilapi.xcertplay.orchestration.CarPlayController
import java.util.concurrent.Executors

/**
 * 把 iPhone 正在播放的歌发布成系统媒体会话：跑跑首页音乐卡、方向盘按键都靠它。
 * 只在歌名/封面变化时重发元数据，进度走播放状态，避免每秒往 system_server 塞封面。
 */
object NowPlayingBridge {
    private const val ACTIONS = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
        PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS
    private const val ART_SIZE = 384
    private const val TAG = "PaoPlay-Focus"

    private val main = Handler(Looper.getMainLooper())
    private val decoder = Executors.newSingleThreadExecutor()
    /**
     * 申请焦点不能在主线程：这批车机走外部焦点策略，requestAudioFocus 先回「待定」再等结果，
     * 安卓 12 的等待一旦错过结果就永远不醒，主线程跟着挂死，分区触摸全送不进来。
     */
    private val focusWorker = Executors.newSingleThreadExecutor { Thread(it, "paoplay-focus") }
    private var app: Context? = null
    private var controller: CarPlayController? = null
    private var sink: AndroidMediaSink? = null
    private var session: MediaSession? = null
    private var focus: AudioFocusRequestCompat? = null
    /** 拿着焦点就不再申请；只在开始播放的那一下申请（每句歌词都是一次「正在播放」更新，不能每次都抢）。 */
    private var focusHeld = false
    private var focusPending = false
    private var info = CarPlayNowPlaying()
    private var elapsedAt = 0L
    private var audioActive = false
    private var artwork: Bitmap? = null
    private var artworkId: Int? = null
    private val artworkCache = LinkedHashMap<Int, Bitmap>()

    /**
     * [soundOverBluetooth]：没向 iPhone 报车机麦克风时（选了「手机蓝牙」或没有录音权限）iPhone 的声音全走原车蓝牙，不经 PaoPlay。
     * 这时 iPhone 报「正在播放」也不能抢媒体焦点：抢了原车蓝牙音乐就丢焦点，零跑会直接断开蓝牙媒体，声音只能从手机出。
     */
    fun attach(context: Context, next: CarPlayController, nextSink: AndroidMediaSink, soundOverBluetooth: Boolean = false) {
        detach()
        app = context.applicationContext
        controller = next
        sink = nextSink
        next.nowPlayingListener = { update -> main.post { if (controller === next) onNowPlaying(update) } }
        next.artworkListener = { id, bytes ->
            decoder.execute {
                val bitmap = decodeArtwork(bytes)
                main.post { if (controller === next && bitmap != null) onArtwork(id, bitmap) }
            }
        }
        next.playbackListener = { playing ->
            Log.i(TAG, "iPhone playing=$playing")
            if (playing && !soundOverBluetooth) main.post { if (controller === next) requestFocus() }
        }
    }

    fun detach() {
        controller?.apply {
            nowPlayingListener = null
            artworkListener = null
            playbackListener = null
        }
        controller = null
        sink = null
        session?.apply { isActive = false; release() }
        session = null
        val abandoned = focus
        val audio = app?.getSystemService(AudioManager::class.java)
        if (abandoned != null && audio != null) focusWorker.execute { runCatching { abandoned.abandon(audio) } }
        focus = null
        focusHeld = false
        focusPending = false
        info = CarPlayNowPlaying()
        audioActive = false
        artwork = null
        artworkId = null
        artworkCache.clear()
    }

    /** CarPlay 的音乐声开始或停止；任何线程都可能调用。 */
    fun onAudio(playing: Boolean) {
        main.post {
            if (controller == null) return@post
            val started = playing && !audioActive
            audioActive = playing
            if (playing) ensureSession()
            // 只在声音「开始」的那一下抢焦点；之后的持续播放不再申请，否则会把别的音乐抢回来。
            if (started) requestFocus()
            publishState()
        }
    }

    private fun ensureSession() {
        val context = app ?: return
        if (session != null) return
        session = MediaSession(context, "PaoPlay CarPlay").apply {
            setCallback(callback, main)
            setMetadata(metadata())
            isActive = true
        }
    }

    private fun requestFocus() {
        val context = app ?: return
        if (focusHeld || focusPending) return
        val audio = context.getSystemService(AudioManager::class.java) ?: return
        val request = focus ?: AudioFocusRequestCompat(
            AudioManager.AUDIOFOCUS_GAIN,
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build(),
            { change -> onFocusChange(change) },
            main,
        ).also { focus = it }
        focusPending = true
        Log.i(TAG, "focus request playing=${info.playing} audio=$audioActive")
        focusWorker.execute {
            val result = runCatching { request.request(audio) }.getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
            main.post {
                if (focus !== request) return@post
                focusPending = false
                if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                    focusHeld = true
                    sink?.onMediaAudioFocusChanged(AudioManager.AUDIOFOCUS_GAIN)
                }
            }
        }
    }

    private fun onFocusChange(change: Int) {
        Log.i(TAG, "focus change=$change playing=${info.playing} audio=$audioActive")
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> focusHeld = true
            // 暂时失去（导航播报、电话）会自己还回来；永久失去=别的音乐开始放了，让 iPhone 暂停让出，
            // 等用户在 CarPlay 里重新点播放（播放状态从停到放）才再申请。
            AudioManager.AUDIOFOCUS_LOSS -> {
                focusHeld = false
                if (info.playing || audioActive) send(CarPlayMediaButton.PAUSE)
            }
        }
        sink?.onMediaAudioFocusChanged(change)
    }

    private fun onNowPlaying(update: CarPlayNowPlaying) {
        val changed = info.copy(elapsedMillis = null, playing = false) != update.copy(elapsedMillis = null, playing = false)
        if (info.elapsedMillis != update.elapsedMillis) elapsedAt = SystemClock.elapsedRealtime()
        if (update.artworkTransferId != artworkId) {
            artworkId = update.artworkTransferId
            artworkCache[artworkId ?: -1]?.let { artwork = it }
        }
        info = update
        if (update.title != null) ensureSession()
        if (changed) session?.setMetadata(metadata())
        publishState()
    }

    private fun onArtwork(id: Int, bitmap: Bitmap) {
        artworkCache[id] = bitmap
        while (artworkCache.size > 4) artworkCache.remove(artworkCache.keys.first())
        if (artworkId == id) {
            artwork = bitmap
            session?.setMetadata(metadata())
        }
    }

    private fun publishState() {
        val playing = if (info.title != null || info.elapsedMillis != null) info.playing else audioActive
        session?.setPlaybackState(
            PlaybackState.Builder()
                .setActions(ACTIONS)
                .setState(
                    if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                    info.elapsedMillis ?: PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                    if (playing) 1f else 0f,
                    elapsedAt,
                )
                .build(),
        )
    }

    // 歌名原样透传：iPhone 车载歌词会把当前句塞进歌名，跑跑那边照常显示。
    private fun metadata(): MediaMetadata = MediaMetadata.Builder().apply {
        info.title?.let {
            putString(MediaMetadata.METADATA_KEY_TITLE, it)
            putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, it)
        }
        info.artist?.let {
            putString(MediaMetadata.METADATA_KEY_ARTIST, it)
            putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, it)
        }
        info.album?.let { putString(MediaMetadata.METADATA_KEY_ALBUM, it) }
        info.durationMillis?.let { putLong(MediaMetadata.METADATA_KEY_DURATION, it) }
        artwork?.let { putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it) }
    }.build()

    private fun send(index: Int) {
        Log.i(TAG, "media button -> iPhone $index")
        controller?.sendMediaButton(index)
    }

    private val callback = object : MediaSession.Callback() {
        override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
            @Suppress("DEPRECATION")
            val event = mediaButtonIntent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT) ?: return false
            Log.i(TAG, "media key from system ${event.keyCode} action=${event.action}")
            val index = CarPlayMediaButton.forKeyCode(event.keyCode, false) ?: return super.onMediaButtonEvent(mediaButtonIntent)
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) send(index)
            return true
        }

        override fun onPlay() { Log.i(TAG, "session onPlay from system"); send(CarPlayMediaButton.PLAY) }
        override fun onPause() { Log.i(TAG, "session onPause from system"); send(CarPlayMediaButton.PAUSE) }
        override fun onSkipToNext() = send(CarPlayMediaButton.NEXT)
        override fun onSkipToPrevious() = send(CarPlayMediaButton.PREVIOUS)
    }

    private fun decodeArtwork(bytes: ByteArray): Bitmap? {
        if (bytes.isEmpty()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth !in 1..8192 || bounds.outHeight !in 1..8192) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > ART_SIZE * 2) sample *= 2
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        val largest = maxOf(decoded.width, decoded.height)
        if (largest <= ART_SIZE) return decoded
        val scale = ART_SIZE.toFloat() / largest
        return Bitmap.createScaledBitmap(decoded, (decoded.width * scale).toInt().coerceAtLeast(1),
            (decoded.height * scale).toInt().coerceAtLeast(1), true).also { if (it !== decoded) decoded.recycle() }
    }
}
