package com.shilapi.xcertplay.media

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRecorder

/**
 * A microphone the driver picked in the microphone test: recording source, channel count and input
 * device. Calls, Siri and voice messages all capture with it instead of the automatic choice.
 * [deviceType] 0 means the system's default input.
 */
data class MicrophoneChoice(
    val source: Int,
    val channels: Int,
    val deviceType: Int = 0,
    val deviceAddress: String = "",
) {
    /** Plain sources have no platform echo cancellation or level control; the uplink adds its own. */
    val needsOwnProcessing: Boolean get() = source != MediaRecorder.AudioSource.VOICE_COMMUNICATION

    /** The input device this choice names, or null for the system default or a device that is gone. */
    fun device(context: Context): AudioDeviceInfo? {
        if (deviceType == 0) return null
        val manager = context.getSystemService(AudioManager::class.java) ?: return null
        val inputs = runCatching { manager.getDevices(AudioManager.GET_DEVICES_INPUTS).toList() }.getOrDefault(emptyList())
        return inputs.firstOrNull { it.type == deviceType && it.address.orEmpty() == deviceAddress }
            ?: inputs.firstOrNull { it.type == deviceType }
    }

    fun describe(): String = "source=${sourceName(source)} channels=$channels " +
        "device=${if (deviceType == 0) "default" else "$deviceType/$deviceAddress"}"
}

private fun sourceName(source: Int) = when (source) {
    MediaRecorder.AudioSource.MIC -> "MIC"
    MediaRecorder.AudioSource.VOICE_COMMUNICATION -> "VOICE_COMMUNICATION"
    MediaRecorder.AudioSource.VOICE_RECOGNITION -> "VOICE_RECOGNITION"
    MediaRecorder.AudioSource.CAMCORDER -> "CAMCORDER"
    MediaRecorder.AudioSource.UNPROCESSED -> "UNPROCESSED"
    else -> source.toString()
}

/** Stores the driver's [MicrophoneChoice] for this car, beside the automatic route memory. */
object MicrophoneChoiceStore {
    private const val PREFS = "microphone_route"
    private const val SOURCE = "choice_source"
    private const val CHANNELS = "choice_channels"
    private const val DEVICE_TYPE = "choice_device_type"
    private const val DEVICE_ADDRESS = "choice_device_address"

    fun load(context: Context?): MicrophoneChoice? {
        val prefs = context?.let(::prefs) ?: return null
        return runCatching {
            if (!prefs.contains(SOURCE)) return null
            MicrophoneChoice(
                source = prefs.getInt(SOURCE, MediaRecorder.AudioSource.MIC),
                channels = if (prefs.getInt(CHANNELS, 1) >= 2) 2 else 1,
                deviceType = prefs.getInt(DEVICE_TYPE, 0),
                deviceAddress = prefs.getString(DEVICE_ADDRESS, "").orEmpty(),
            )
        }.getOrNull()
    }

    fun save(context: Context, choice: MicrophoneChoice?) {
        val editor = prefs(context).edit()
        if (choice == null) {
            editor.remove(SOURCE).remove(CHANNELS).remove(DEVICE_TYPE).remove(DEVICE_ADDRESS)
        } else {
            editor.putInt(SOURCE, choice.source).putInt(CHANNELS, choice.channels)
                .putInt(DEVICE_TYPE, choice.deviceType).putString(DEVICE_ADDRESS, choice.deviceAddress)
        }
        editor.apply()
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

/**
 * CarPlay microphone streams recording in this process. The microphone test checks it rather than the
 * system's recording list, which also shows the car's own always-on voice assistant.
 */
object MicrophoneUse {
    internal val active = java.util.concurrent.atomic.AtomicInteger(0)

    val inUse: Boolean get() = active.get() > 0
}

/**
 * What a call does to the microphone, for the microphone test's playback: plain sources get the
 * uplink's own boost, Speex noise suppression and automatic gain; the voice-communication source keeps
 * the platform's echo cancellation and noise suppression on its recorder. The driver's call volume comes last.
 */
object MicrophonePreview {
    private const val FRAME_MILLIS = 20
    private const val TAIL_MILLIS = 250

    fun process(pcm: ShortArray, sampleRate: Int, source: Int, userGainPercent: Int): ShortArray {
        val choice = MicrophoneChoice(source, 1)
        val frameSamples = sampleRate * FRAME_MILLIS / 1000
        val out = pcm.copyOf()
        val gain = if (choice.needsOwnProcessing) MicrophoneGain() else null
        val denoiser = if (choice.needsOwnProcessing) {
            runCatching { SpeexEchoCanceller.create(frameSamples, sampleRate, TAIL_MILLIS) }.getOrNull()
        } else {
            null
        }
        val silence = ShortArray(frameSamples)
        val frame = ByteArray(frameSamples * 2)
        val user = userGainPercent.coerceIn(50, 300) / 100.0
        try {
            var start = 0
            while (start + frameSamples <= out.size) {
                for (i in 0 until frameSamples) {
                    val v = out[start + i].toInt()
                    frame[2 * i] = v.toByte()
                    frame[2 * i + 1] = (v shr 8).toByte()
                }
                gain?.preamplify(frame)
                denoiser?.let { runCatching { it.process(frame, silence) } }
                gain?.process(frame)
                if (user != 1.0) scalePcm16(frame, user)
                for (i in 0 until frameSamples) {
                    out[start + i] = ((frame[2 * i + 1].toInt() shl 8) or (frame[2 * i].toInt() and 0xff)).toShort()
                }
                start += frameSamples
            }
            return out.copyOf(start)
        } finally {
            denoiser?.close()
        }
    }

    /** Turns on the platform echo canceller and noise suppressor a call would use; release them after recording. */
    fun platformEffects(source: Int, sessionId: Int): List<android.media.audiofx.AudioEffect> {
        if (MicrophoneChoice(source, 1).needsOwnProcessing) return emptyList()
        return listOfNotNull(
            runCatching {
                if (android.media.audiofx.AcousticEchoCanceler.isAvailable()) {
                    android.media.audiofx.AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
                } else null
            }.getOrNull(),
            runCatching {
                if (android.media.audiofx.NoiseSuppressor.isAvailable()) {
                    android.media.audiofx.NoiseSuppressor.create(sessionId)?.apply { enabled = true }
                } else null
            }.getOrNull(),
        )
    }
}
