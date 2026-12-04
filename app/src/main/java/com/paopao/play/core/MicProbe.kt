package com.paopao.play.core

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.util.Log
import com.shilapi.xcertplay.media.MicrophoneChoice
import com.shilapi.xcertplay.media.MicrophonePreview
import com.shilapi.xcertplay.media.MicrophoneUse
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * 麦克风调试：逐个试「录音方式 × 单/双声道 × 输入设备」，看哪种能录到声音，并能录一段放出来听。
 * 每种都短录一下，结果按 [MicrophoneChoice] 存，通话/Siri 就照它录。
 */
object MicProbe {
    private const val TAG = "PaoPlay"
    const val RATE = 16_000
    private const val WARMUP_MILLIS = 200
    const val PROBE_MILLIS = 1_200
    const val LISTEN_MILLIS = 3_000
    /** 和通话里判断「录音方式是死路」同一个门槛：峰值不超过它就是静音。 */
    private const val SILENT_PEAK = 32

    enum class Status { SOUND, SILENT, NO_DATA, OPEN_FAILED }

    data class Source(val id: Int, val label: String)

    val sources = listOf(
        Source(MediaRecorder.AudioSource.VOICE_COMMUNICATION, "通话"),
        Source(MediaRecorder.AudioSource.MIC, "普通"),
        Source(MediaRecorder.AudioSource.VOICE_RECOGNITION, "语音识别"),
        Source(MediaRecorder.AudioSource.CAMCORDER, "摄像"),
        Source(MediaRecorder.AudioSource.UNPROCESSED, "原始"),
    )

    /** 输入设备；type 0 表示系统默认。 */
    data class Device(val type: Int, val address: String, val label: String, val info: AudioDeviceInfo?)

    data class Result(
        val device: Device,
        val source: Source,
        val channels: Int,
        val status: Status,
        val peak: Int = 0,
        val rms: Double = 0.0,
        val routed: String = "",
    ) {
        val choice get() = MicrophoneChoice(source.id, channels, device.type, device.address)
        val peakDb: Int get() = if (peak <= 0) -96 else (20 * log10(peak / 32768.0)).toInt()
        val rmsDb: Int get() = if (rms <= 0.0) -96 else (20 * log10(rms / 32768.0)).toInt()
    }

    private val skippedTypes = setOf(
        AudioDeviceInfo.TYPE_FM_TUNER, AudioDeviceInfo.TYPE_TV_TUNER, AudioDeviceInfo.TYPE_REMOTE_SUBMIX,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_HDMI,
        AudioDeviceInfo.TYPE_HDMI_ARC, AudioDeviceInfo.TYPE_IP, TYPE_ECHO_REFERENCE,
    )

    fun devices(context: Context): List<Device> {
        val manager = context.getSystemService(AudioManager::class.java)
        val inputs = runCatching { manager.getDevices(AudioManager.GET_DEVICES_INPUTS).toList() }.getOrDefault(emptyList())
        return listOf(Device(0, "", "系统默认", null)) + inputs.filter { it.type !in skippedTypes }
            .distinctBy { it.type to it.address.orEmpty() }
            .map { Device(it.type, it.address.orEmpty(), deviceLabel(it.type, it.address.orEmpty()), it) }
    }

    fun deviceLabel(type: Int, address: String): String {
        val kind = when (type) {
            0 -> return "系统默认"
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> "车机麦克风"
            AudioDeviceInfo.TYPE_BUS -> "车机音频通道"
            AudioDeviceInfo.TYPE_TELEPHONY -> "电话线路"
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> "耳机麦克风"
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB 麦克风"
            AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_LINE_DIGITAL -> "线路输入"
            else -> "输入设备 $type"
        }
        return if (address.isBlank()) kind else "$kind $address"
    }

    fun sourceLabel(id: Int) = sources.firstOrNull { it.id == id }?.label ?: "方式 $id"

    fun label(choice: MicrophoneChoice) =
        "${sourceLabel(choice.source)} · ${if (choice.channels >= 2) "双声道" else "单声道"} · ${deviceLabel(choice.deviceType, choice.deviceAddress)}"

    /** CarPlay 通话或 Siri 正在用麦克风时不能测（会抢走它）。只看自己的录音：原车语音助手一直在录，不算。 */
    @Suppress("UNUSED_PARAMETER")
    fun busy(context: Context): Boolean = MicrophoneUse.inUse

    /** 试一种组合：单声道录不到声音再试双声道，返回更好的那次。 */
    fun probe(device: Device, source: Source, stop: () -> Boolean): Result {
        val mono = record(device, source, 1, PROBE_MILLIS, stop).first
        if (mono.status == Status.SOUND || stop()) return mono.also(::log)
        val stereo = record(device, source, 2, PROBE_MILLIS, stop).first
        val best = if (rank(stereo) > rank(mono)) stereo else mono
        log(best)
        return best
    }

    private fun rank(result: Result) = result.status.ordinal.let { -it } * 100_000 + result.peak

    private fun log(result: Result) = Log.i(TAG, "Microphone: probe device=${result.device.type}/${result.device.address} " +
        "source=${result.source.label}(${result.source.id}) channels=${result.channels} result=${result.status} " +
        "peakDb=${result.peakDb} rmsDb=${result.rmsDb} routed=${result.routed}")

    /** 录 [millis] 毫秒，返回结果和录到的单声道 PCM（双声道已合成单声道）。 */
    fun record(
        device: Device, source: Source, channels: Int, millis: Int, stop: () -> Boolean,
        callEffects: Boolean = false, onSecond: (Int) -> Unit = {},
    ): Pair<Result, ShortArray> {
        val mask = if (channels >= 2) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
        val minBuffer = AudioRecord.getMinBufferSize(RATE, mask, AudioFormat.ENCODING_PCM_16BIT)
        val failed = Result(device, source, channels, Status.OPEN_FAILED) to ShortArray(0)
        if (minBuffer <= 0) return failed
        val recorder = try {
            AudioRecord.Builder()
                .setAudioSource(source.id)
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(RATE).setChannelMask(mask).build())
                .setBufferSizeInBytes(max(minBuffer * 2, RATE / 5 * 2 * channels))
                .build()
        } catch (error: Exception) {
            return failed
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return failed
        }
        val effects = if (callEffects) MicrophonePreview.platformEffects(source.id, recorder.audioSessionId) else emptyList()
        try {
            device.info?.let { runCatching { recorder.setPreferredDevice(it) } }
            recorder.startRecording()
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) return failed
            val warmup = RATE * WARMUP_MILLIS / 1000 * channels
            val wanted = RATE * millis / 1000 * channels
            val buffer = ShortArray(RATE / 20 * channels)
            val pcm = ShortArray(wanted / channels)
            var seen = 0
            var kept = 0
            var peak = 0
            var sumSquares = 0.0
            var emptyReads = 0
            while (kept < wanted && !stop()) {
                val count = recorder.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                if (count < 0) break
                if (count == 0) {
                    if (++emptyReads > 40) break
                    Thread.sleep(25)
                    continue
                }
                var i = 0
                while (i + channels <= count && kept < wanted) {
                    val value = if (channels >= 2) (buffer[i] + buffer[i + 1]) / 2 else buffer[i].toInt()
                    i += channels
                    if (seen++ < warmup / channels) continue
                    pcm[kept / channels] = value.toShort()
                    kept += channels
                    peak = max(peak, abs(value))
                    sumSquares += value.toDouble() * value
                    if (kept / channels % RATE == 0) onSecond(kept / channels / RATE)
                }
            }
            val samples = kept / channels
            val routed = runCatching { recorder.routedDevice?.let { deviceLabel(it.type, it.address.orEmpty()) } }.getOrNull().orEmpty()
            val status = when {
                samples == 0 -> Status.NO_DATA
                peak <= SILENT_PEAK -> Status.SILENT
                else -> Status.SOUND
            }
            val rms = if (samples > 0) sqrt(sumSquares / samples) else 0.0
            return Result(device, source, channels, status, peak, rms, routed) to pcm.copyOf(samples)
        } catch (error: Exception) {
            Log.w(TAG, "Microphone: probe failed source=${source.id} channels=$channels", error)
            return failed
        } finally {
            runCatching { recorder.stop() }
            recorder.release()
            effects.forEach { runCatching { it.release() } }
        }
    }

    /**
     * 从车机喇叭放出录音。先走一遍通话时的处理（放大、降噪、自动增益、通话音量），听到的就是对方听到的；
     * 再整体放到接近满幅，车里才听得清。
     */
    fun play(pcm: ShortArray, source: Source, userGainPercent: Int, stop: () -> Boolean) {
        val processed = MicrophonePreview.process(pcm, RATE, source.id, userGainPercent)
        if (processed.isEmpty()) return
        val peak = processed.maxOf { abs(it.toInt()) }.coerceAtLeast(1)
        val factor = (PLAYBACK_PEAK / peak).coerceIn(1.0, MAX_PLAYBACK_BOOST)
        val out = ShortArray(processed.size) { (processed[it] * factor).toInt().coerceIn(-32_768, 32_767).toShort() }
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(out.size * 2)
            .build()
        try {
            track.write(out, 0, out.size)
            track.play()
            val endAt = System.currentTimeMillis() + out.size * 1000L / RATE + 300
            while (System.currentTimeMillis() < endAt && !stop()) Thread.sleep(50)
        } finally {
            runCatching { track.stop() }
            track.release()
        }
    }

    fun logChoice(choice: MicrophoneChoice?) =
        Log.i(TAG, "Microphone: driver choice=${choice?.describe() ?: "automatic"}")

    private const val TYPE_ECHO_REFERENCE = 28
    private const val PLAYBACK_PEAK = 30_000.0
    private const val MAX_PLAYBACK_BOOST = 16.0
}
