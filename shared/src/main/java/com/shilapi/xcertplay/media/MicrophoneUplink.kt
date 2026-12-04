package com.shilapi.xcertplay.media

import android.media.AudioFormat as AndroidAudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.MicrophoneConfig
import com.shilapi.xcertplay.airplay.MicrophoneCounters
import com.shilapi.xcertplay.airplay.MicrophonePacketizer
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean
import com.shilapi.xcertplay.telecom.PhoneAudioRoute

/**
 * Captures one PCM microphone stream and sends it back to the phone as sealed CarPlay RTP.
 *
 * The recorder runs only while the matching audio stream is active, so callers start this after
 * the first downlink audio packet and close it on stream teardown.
 */
internal class MicrophoneUplink(
    private val config: MicrophoneConfig,
    private val onDiagnostic: (String) -> Unit = {},
    private val speakerphoneCall: Boolean = false,
    /** The call's far-end audio; when set, telephony capture runs DiPlay's own echo canceller. */
    private val echoReference: EchoReference? = null,
    /**
     * The call's far-end audio for the raw-MIC fallback only. Head units whose voice sources deliver
     * digital silence give no platform echo cancellation on MIC, so the fallback runs Speex on this.
     */
    private val rawMicEchoReference: EchoReference? = null,
    /** This head unit's voice sources were found dead before: capture plain MIC from the start. */
    private val preferRawMic: Boolean = false,
    /** Called once when a voice source is found dead, so the caller can remember it for this car. */
    private val onVoiceSourceDead: () -> Unit = {},
    /** The microphone the driver picked in the microphone test; it replaces the automatic choice. */
    private val choice: MicrophoneChoice? = null,
    /** [choice]'s input device, resolved by the caller; null records from the system default. */
    private val choiceDevice: android.media.AudioDeviceInfo? = null,
    /** The driver's uplink volume, applied last so the far end hears it whatever path captured it. */
    userGainPercent: Int = 100,
    private val echoCancellerFactory: (Int, Int, Int) -> CallEchoCanceller? = { frame, rate, tail ->
        SpeexEchoCanceller.create(frame, rate, tail)
    },
    private val opusEncoderFactory: (Int) -> MicrophoneOpusEncoder? = { bitrate ->
        MicrophoneOpusEncoders.create(
            bitrate = bitrate,
            software = { value ->
                SoftwareOpusEncoder(value, onError = { message, error -> Log.w(TAG, message, error) })
            },
        )
    },
    private val noAudioRestartMillis: Long = NO_AUDIO_RESTART_MILLIS,
) : Closeable {
    private val running = AtomicBoolean(false)
    private val stats = MicrophoneCaptureStats(config, report = { message ->
        Log.i(TAG, message)
        onDiagnostic(message)
    })
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var socket: DatagramSocket? = null
    @Volatile private var opusEncoder: MicrophoneOpusEncoder? = null
    @Volatile private var effects: List<AudioEffect> = emptyList()
    @Volatile private var echoCanceller: CallEchoCanceller? = null
    /** The far end the active canceller works against. */
    private val userGain = userGainPercent.coerceIn(MIN_USER_GAIN_PERCENT, MAX_USER_GAIN_PERCENT) / 100.0
    @Volatile private var activeEchoReference: EchoReference? = echoReference
    /** Channels the recorder delivers; a mono stream captured as stereo is downmixed before framing. */
    @Volatile private var captureChannels = config.channels
    /** Capturing plain MIC because the voice source was silent: no platform processing, so gain is ours. */
    @Volatile private var rawMic = false
    /** Capturing with the driver's [choice]: never second-guessed by the dead-source probe. */
    @Volatile private var chosenMic = false
    /** Counted in [MicrophoneUse] from a successful start until release. */
    private val counted = AtomicBoolean(false)
    private var gain: MicrophoneGain? = null
    private var thread: Thread? = null

    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return true

        val minBuffer = AudioRecord.getMinBufferSize(
            config.sampleRate,
            channelMask(config.channels),
            AndroidAudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) {
            Log.w(TAG, "microphone unavailable rate=${config.sampleRate} channels=${config.channels}")
            stats.failure(MicrophoneFailureStage.MIN_BUFFER, code = minBuffer)
            running.set(false)
            return false
        }

        val source = when {
            config.audioType == "telephony" && speakerphoneCall -> MediaRecorder.AudioSource.MIC
            config.audioType == "telephony" -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
            // The Geely/Lynk head unit only opens the microphone for the voice-communication
            // source; its voice-recognition source records silence, so Siri never hears.
            config.audioType == "speechrecognition" ->
                if (com.shilapi.xcertplay.network.GeelyHeadUnit.detected) {
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION
                } else {
                    MediaRecorder.AudioSource.VOICE_RECOGNITION
                }
            else -> MediaRecorder.AudioSource.MIC
        }
        val nextEncoder = if (config.codec == AudioCodecKind.OPUS) {
            opusEncoderFactory(config.bitrate ?: 48_000)
        } else {
            null
        }
        if (config.codec == AudioCodecKind.OPUS && nextEncoder == null) {
            Log.w(TAG, "microphone Opus encoder is unavailable")
            stats.failure(MicrophoneFailureStage.ENCODER)
            running.set(false)
            return false
        }
        if (nextEncoder != null) {
            val message = "Microphone: encoder type=${config.audioType} codec=OPUS " +
                "implementation=${nextEncoder.implementation}"
            Log.i(TAG, message)
            runCatching { onDiagnostic(message) }
        }
        // Some head units throw on VOICE_RECOGNITION at build(); VOICE_COMMUNICATION works there.
        val chosen = if (choice != null && !speakerphoneCall) openChosen(minBuffer) else null
        val remembered = if (chosen == null && preferRawMic && config.audioType in VOICE_TYPES && !speakerphoneCall) {
            openRawMic(minBuffer)
        } else {
            null
        }
        val nextRecorder = chosen
            ?: remembered
            ?: openRecorder(source, minBuffer)
            ?: if (source == MediaRecorder.AudioSource.VOICE_RECOGNITION) {
                stats.useVoiceCommunicationSource()
                openRecorder(MediaRecorder.AudioSource.VOICE_COMMUNICATION, minBuffer)
            } else {
                null
            }
        if (nextRecorder == null) {
            nextEncoder?.close()
            running.set(false)
            return false
        }

        val nextSocket = try {
            DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(InetAddress.getByName("::"), 0))
            }
        } catch (error: Exception) {
            Log.e(TAG, "microphone socket creation failed", error)
            stats.failure(MicrophoneFailureStage.SOCKET_CREATION, error)
            nextRecorder.release()
            nextEncoder?.close()
            running.set(false)
            return false
        }

        recorder = nextRecorder
        socket = nextSocket
        opusEncoder = nextEncoder
        return try {
            if (config.audioType == "telephony" && !rawMic) {
                echoCanceller = createEchoCanceller()
                if (!speakerphoneCall) effects = voiceEffects(nextRecorder.audioSessionId)
                if (echoReference != null) {
                    Log.i(TAG, "microphone echo canceller enabled=${echoCanceller != null} tail=${ECHO_TAIL_MILLIS}ms")
                }
            } else if (rawMic) {
                prepareRawMicProcessing()
            }
            nextRecorder.startRecording()
            stats.started(routeType(nextRecorder))
            if (counted.compareAndSet(false, true)) MicrophoneUse.active.incrementAndGet()
            thread = Thread({ capture(nextRecorder, nextSocket, minBuffer) }, "carplay-mic").apply {
                isDaemon = true
                start()
            }
            true
        } catch (error: Exception) {
            Log.e(TAG, "microphone recording failed", error)
            stats.failure(MicrophoneFailureStage.RECORDING, error)
            release()
            false
        }
    }

    /**
     * Opens [source] with the stream's channel count, or MIC as stereo for a mono stream: some head
     * units only open their cabin microphone as a pair and refuse a mono MIC recorder outright.
     */
    private fun openRecorder(source: Int, minBuffer: Int): AudioRecord? {
        createRecorder(source, config.channels, minBuffer)?.let {
            captureChannels = config.channels
            return it
        }
        if (config.channels != 1 || source != MediaRecorder.AudioSource.MIC) return null
        return createRecorder(source, 2, minBuffer)?.also {
            captureChannels = 2
            report("Microphone: source=${sourceName(source)} opened as stereo, downmixing to mono")
        }
    }

    /** Opens the driver's [choice]; null falls back to the automatic choice. */
    private fun openChosen(minBuffer: Int): AudioRecord? {
        val choice = choice ?: return null
        val channels = if (config.channels == 1) choice.channels else config.channels
        val recorder = createRecorder(choice.source, channels, minBuffer)
        if (recorder == null) {
            report("Microphone: chosen ${choice.describe()} did not open; using the automatic choice")
            return null
        }
        if (choiceDevice != null && !runCatching { recorder.setPreferredDevice(choiceDevice) }.getOrDefault(false)) {
            report("Microphone: chosen device ${choiceDevice.type}/${choiceDevice.address} not accepted")
        }
        captureChannels = channels
        chosenMic = true
        rawMic = choice.needsOwnProcessing
        stats.useSource(sourceName(choice.source))
        report("Microphone: chosen type=${config.audioType} ${choice.describe()} deviceFound=${choiceDevice != null}")
        return recorder
    }

    private fun openRawMic(minBuffer: Int): AudioRecord? =
        openRecorder(MediaRecorder.AudioSource.MIC, minBuffer)?.also {
            rawMic = true
            stats.useSource("MIC")
            report("Microphone: fallback type=${config.audioType} source=MIC channels=$captureChannels " +
                "remembered=$preferRawMic")
        }

    /** Plain MIC has no platform echo cancellation or level control; Speex and [MicrophoneGain] stand in. */
    private fun prepareRawMicProcessing() {
        effects.forEach(::releaseEffect)
        effects = emptyList()
        echoCanceller?.close()
        echoCanceller = null
        activeEchoReference = null
        if (config.audioType == "telephony") {
            val reference = rawMicEchoReference ?: echoReference
            activeEchoReference = reference
            echoCanceller = createEchoCanceller(reference)
            Log.i(TAG, "microphone raw MIC echo canceller enabled=${echoCanceller != null}")
        }
        gain = MicrophoneGain()
    }

    private fun createRecorder(source: Int, channels: Int, minBuffer: Int): AudioRecord? {
        val channelMask = channelMask(channels)
        val bufferSize = maxOf(minBuffer * 2 * channels / config.channels.coerceAtLeast(1),
            config.frameBytes * 4 * channels / config.channels.coerceAtLeast(1))
        val recorder = try {
            AudioRecord.Builder()
                .setAudioSource(source)
                .setAudioFormat(
                    AndroidAudioFormat.Builder()
                        .setEncoding(AndroidAudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(config.sampleRate)
                        .setChannelMask(channelMask)
                        .build(),
                )
                .setBufferSizeInBytes(bufferSize)
                .build()
        } catch (error: Exception) {
            Log.e(TAG, "microphone recorder creation failed source=$source", error)
            stats.failure(MicrophoneFailureStage.RECORDER_CREATION, error)
            return null
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            Log.w(TAG, "microphone recorder failed to initialize source=$source")
            stats.failure(MicrophoneFailureStage.RECORDER_INITIALIZATION, code = recorder.state)
            recorder.release()
            return null
        }
        return recorder
    }

    private fun createEchoCanceller(reference: EchoReference? = echoReference): CallEchoCanceller? {
        if (reference == null) return null
        if (config.channels != 1 || config.sampleRate != reference.sampleRate) {
            Log.i(TAG, "microphone echo canceller skipped rate=${config.sampleRate} channels=${config.channels}")
            return null
        }
        return echoCancellerFactory(config.frameBytes / 2, config.sampleRate, ECHO_TAIL_MILLIS)
    }

    private fun voiceEffects(sessionId: Int): List<AudioEffect> {
        if (PhoneAudioRoute.carPlayCallsUseCarAudio()) {
            // In the car's phone audio state its own processing handles echo and noise, and was only measured
            // with the platform effects off.
            Log.i(TAG, "microphone effects left to the car's phone audio state")
            return emptyList()
        }
        var aec: AudioEffect? = null
        if (echoCanceller != null) {
            // VOICE_COMMUNICATION can enable AEC by default. Keep its controller alive and
            // explicitly disable it while Speex runs, rather than stacking two cancellers.
            val platformAvailable = runCatching { AcousticEchoCanceler.isAvailable() }.getOrDefault(true)
            if (platformAvailable) {
                aec = configuredEffect("AEC", false) { AcousticEchoCanceler.create(sessionId) }
                if (aec == null) {
                    echoCanceller?.close()
                    echoCanceller = null
                    Log.w(TAG, "microphone native echo canceller skipped: platform AEC could not be disabled")
                }
            }
        }
        if (echoCanceller == null) {
            aec = enabledEffect("AEC") {
                if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(sessionId) else null
            }
        }
        val ns = if (echoCanceller != null) {
            // Noise suppression before the canceller distorts the echo it has to model; Speex
            // denoises after cancelling instead. Keep the controller so a fallback can re-enable it.
            configuredEffect("NS", false) {
                if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(sessionId) else null
            }
        } else {
            enabledEffect("NS") {
                if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(sessionId) else null
            }
        }
        return listOfNotNull(aec, ns)
    }

    // Advertised effects may still fail to initialize on a vendor ROM. Keep recording without them.
    private fun enabledEffect(name: String, create: () -> AudioEffect?): AudioEffect? =
        configuredEffect(name, true, create)

    private fun configuredEffect(name: String, enabled: Boolean, create: () -> AudioEffect?): AudioEffect? {
        var effect: AudioEffect? = null
        try {
            effect = create()
            if (effect != null) {
                val status = effect.setEnabled(enabled)
                if (status == AudioEffect.SUCCESS && effect.enabled == enabled) {
                    Log.i(TAG, "microphone effect=$name enabled=$enabled")
                    return effect
                }
                Log.w(TAG, "microphone effect=$name could not be ${if (enabled) "enabled" else "disabled"} status=$status")
            } else {
                Log.i(TAG, "microphone effect=$name unavailable")
            }
        } catch (error: RuntimeException) {
            Log.w(TAG, "microphone effect=$name unavailable; continuing without it", error)
        }
        effect?.let(::releaseEffect)
        return null
    }

    private fun releaseEffect(effect: AudioEffect) {
        try {
            effect.release()
        } catch (error: RuntimeException) {
            Log.w(TAG, "microphone effect release failed", error)
        }
    }

    private fun capture(initialRecorder: AudioRecord, socket: DatagramSocket, minBuffer: Int) {
        val frame = ByteArray(config.frameBytes)
        // Room for a stereo read of a mono stream; downmixing halves it in place.
        val readBuffer = ByteArray(maxOf(frame.size, MIN_READ_BYTES) * 2)
        val counters = MicrophoneCounters()
        var recorder = initialRecorder
        val routeInfo = { routeType(recorder) }
        var canceller = echoCanceller
        var clock = canceller?.let { CaptureClock(config.sampleRate) }
        var reference = canceller?.let { ShortArray(it.frameSamples) }
        // A voice source that only ever yields exact zeros is a dead path, not a quiet cabin.
        val silenceProbe = if (!rawMic && !chosenMic && !speakerphoneCall && config.audioType in VOICE_TYPES) {
            DeadSourceProbe(config.sampleRate * SILENCE_PROBE_MILLIS / 1000)
        } else {
            null
        }
        var filled = 0
        val level = MicrophoneLevel(config.sampleRate * LEVEL_REPORT_MILLIS / 1000)
        var readRestarts = 0
        var noAudioRestarts = 0
        var lastAudioNs = System.nanoTime()
        try {
            while (running.get()) {
                stats.reading()
                val channels = captureChannels
                val readBytes = if (channels == config.channels) readBuffer.size / 2 else readBuffer.size
                var count = recorder.read(readBuffer, 0, readBytes - readBytes % (2 * channels), AudioRecord.READ_BLOCKING)
                stats.read(count)
                if (count > 0 && channels == 2 && config.channels == 1) count = downmixToMono(readBuffer, count)
                if (count > 0) clock?.read(recorder, count / 2)
                if (count > 0 && rawMic) level.offer(readBuffer, count)
                if (count > 0 && silenceProbe != null && !rawMic && silenceProbe.offer(readBuffer, count)) {
                    runCatching(onVoiceSourceDead)
                    val next = switchToRawMic(recorder, minBuffer, silenceProbe.peak)
                    if (next != null) {
                        recorder = next
                        canceller = echoCanceller
                        clock = canceller?.let { CaptureClock(config.sampleRate) }
                        reference = canceller?.let { ShortArray(it.frameSamples) }
                        filled = 0
                        continue
                    }
                }
                if (count < 0) {
                    if (running.get()) {
                        Log.e(TAG, "microphone read failed code=$count")
                        stats.failure(MicrophoneFailureStage.READ, code = count)
                    }
                    // The first read after a head unit enters call mode can fail with
                    // ERROR_INVALID_OPERATION, and capture used to end there for the whole call
                    // (#647). Restart recording a few times before giving up.
                    if (running.get() && count != AudioRecord.ERROR_DEAD_OBJECT &&
                        readRestarts < MAX_READ_RESTARTS && restartRecording(recorder)
                    ) {
                        readRestarts++
                        stats.restarted(readRestarts, "read-error", routeType(recorder))
                        continue
                    }
                    return
                }
                if (count == 0) {
                    stats.flush(routeType = routeInfo)
                    // A recorder that starts with no input device routed returns 0 bytes at once, for
                    // as long as it runs: a Leapmotor T03 (Android 7.1) did this for minutes of Siri and
                    // call capture (#566). Restart it, and pause between empty reads instead of spinning.
                    val now = System.nanoTime()
                    if (running.get() && noAudioRestarts < MAX_NO_AUDIO_RESTARTS &&
                        now - lastAudioNs >= noAudioRestartMillis * 1_000_000L
                    ) {
                        noAudioRestarts++
                        lastAudioNs = now
                        if (restartRecording(recorder)) {
                            stats.restarted(noAudioRestarts, "no-audio", routeType(recorder))
                        } else {
                            stats.failure(MicrophoneFailureStage.RECORDING, code = recorder.recordingState)
                        }
                    } else {
                        Thread.sleep(EMPTY_READ_PAUSE_MILLIS)
                    }
                    continue
                }
                lastAudioNs = System.nanoTime()
                var offset = 0
                while (offset < count && running.get()) {
                    val copied = minOf(frame.size - filled, count - offset)
                    readBuffer.copyInto(frame, filled, offset, offset + copied)
                    filled += copied
                    offset += copied
                    if (filled == frame.size) {
                        gain?.preamplify(frame)
                        if (canceller != null && clock != null && reference != null) {
                            // Ask slightly ahead of the frame so speaker latency the clock misses stays inside the tail.
                            activeEchoReference?.read(reference, clock.frameEndNs(offset / 2) + ECHO_REFERENCE_LEAD_NS)
                            val processed = try {
                                canceller.process(frame, reference)
                            } catch (error: RuntimeException) {
                                Log.w(TAG, "microphone native echo processing failed; restoring platform AEC", error)
                                false
                            } catch (error: LinkageError) {
                                Log.w(TAG, "microphone native echo processing unavailable; restoring platform AEC", error)
                                false
                            }
                            if (!processed) {
                                restorePlatformEchoCancellation()
                                canceller = null
                            }
                        }
                        gain?.process(frame)
                        if (userGain != 1.0) scalePcm16(frame, userGain)
                        stats.level(frame)
                        sendFrame(socket, counters, frame)
                        filled = 0
                    }
                }
                if (rawMic) level.report(gain)?.let(::report)
                stats.flush(routeType = routeInfo)
            }
        } catch (error: Exception) {
            if (running.get()) {
                Log.e(TAG, "microphone capture failed", error)
                stats.failure(MicrophoneFailureStage.CAPTURE, error)
            }
        } finally {
            stats.flush(ended = true, routeType = routeInfo)
            running.set(false)
            release()
        }
    }

    /** Replaces a digitally silent voice recorder with plain MIC; null keeps the current one. */
    private fun switchToRawMic(current: AudioRecord, minBuffer: Int, peak: Int): AudioRecord? {
        report("Microphone: source=${sourceName(current.audioSource)} peak=$peak " +
            "for ${SILENCE_PROBE_MILLIS}ms; dead path, switching to MIC")
        val next = openRawMic(minBuffer)
        if (next == null) {
            captureChannels = config.channels
            return null
        }
        synchronized(this) {
            if (!running.get()) {
                next.release()
                return null
            }
            try {
                current.stop()
            } catch (_: Exception) {
                // Best effort; release below is authoritative.
            }
            current.release()
            recorder = next
            prepareRawMicProcessing()
        }
        return try {
            next.startRecording()
            stats.started(routeType(next))
            next
        } catch (error: Exception) {
            Log.e(TAG, "microphone MIC fallback failed", error)
            stats.failure(MicrophoneFailureStage.RECORDING, error)
            running.set(false)
            null
        }
    }

    private fun report(message: String) {
        Log.i(TAG, message)
        runCatching { onDiagnostic(message) }
    }

    private fun restartRecording(recorder: AudioRecord): Boolean = try {
        runCatching { recorder.stop() }
        Thread.sleep(READ_RESTART_PAUSE_MILLIS)
        recorder.startRecording()
        recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING
    } catch (error: IllegalStateException) {
        false
    }

    private fun sendFrame(socket: DatagramSocket, counters: MicrophoneCounters, frame: ByteArray) {
        val bodies = if (config.codec == AudioCodecKind.OPUS) {
            opusEncoder?.encode(frame).orEmpty()
        } else {
            listOf(MicrophonePacketizer.toWirePcm(frame))
        }
        stats.encoded(bodies.size, if (bodies.isEmpty()) 1 else bodies.count { it.isEmpty() })
        bodies.forEach { body ->
            sendPacket(
                socket = socket,
                counters = counters,
                body = body,
                samples = config.rtpSamplesPerPacket,
            )
        }
    }

    private fun sendPacket(
        socket: DatagramSocket,
        counters: MicrophoneCounters,
        body: ByteArray,
        samples: Int,
    ) {
        val packet = MicrophonePacketizer.sealPacket(
            key = config.key,
            payloadType = config.payloadType,
            counters = counters,
            body = body,
            samples = samples,
        )
        try {
            socket.send(DatagramPacket(packet, packet.size, config.host, config.port))
            stats.sent()
        } catch (error: Exception) {
            stats.sendFailed()
            if (running.get()) throw error
        }
    }

    private fun routeType(recorder: AudioRecord): Int? = runCatching { recorder.routedDevice?.type }.getOrNull()

    /** Capture can continue with the same recorder if the optional native processor stops working. */
    @Synchronized
    private fun restorePlatformEchoCancellation() {
        val current = echoCanceller ?: return
        echoCanceller = null
        current.close()
        if (!running.get()) return // close/release already owns all recorder effects.
        effects.filterIsInstance<NoiseSuppressor>().forEach { ns ->
            runCatching { ns.setEnabled(true) }
                .onFailure { Log.w(TAG, "microphone platform NS could not be restored", it) }
        }
        val aec = effects.filterIsInstance<AcousticEchoCanceler>().firstOrNull()
        if (aec != null) {
            val enabled = runCatching { aec.setEnabled(true) == AudioEffect.SUCCESS && aec.enabled }.getOrDefault(false)
            if (enabled) {
                Log.i(TAG, "microphone native echo processing stopped; platform AEC restored")
                return
            }
            effects = effects - aec
            releaseEffect(aec)
        }
        enabledEffect("AEC") {
            if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(recorder!!.audioSessionId) else null
        }?.let { effects = effects + it }
        Log.i(TAG, "microphone native echo processing stopped; using platform effects")
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) {
            release()
            return
        }
        try {
            recorder?.stop()
        } catch (_: Exception) {
            // Best effort; release below is authoritative.
        }
        try {
            socket?.close()
        } catch (_: Exception) {
            // Best effort.
        }
        thread?.let { worker ->
            try {
                worker.join(CLOSE_JOIN_MILLIS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            if (worker.isAlive) worker.interrupt()
        }
        release()
    }

    @Synchronized
    private fun release() {
        running.set(false)
        if (counted.compareAndSet(true, false)) MicrophoneUse.active.decrementAndGet()
        val currentEffects = effects
        effects = emptyList()
        currentEffects.forEach(::releaseEffect)
        echoCanceller?.close()
        echoCanceller = null
        val currentRecorder = recorder
        recorder = null
        try {
            currentRecorder?.release()
        } catch (_: Exception) {
            // Best effort.
        }
        val currentSocket = socket
        socket = null
        try {
            currentSocket?.close()
        } catch (_: Exception) {
            // Best effort.
        }
        val currentEncoder = opusEncoder
        opusEncoder = null
        currentEncoder?.close()
    }

    private companion object {
        const val TAG = "xcertplay-usb"
        const val MIN_READ_BYTES = 2_048
        const val CLOSE_JOIN_MILLIS = 500L
        const val ECHO_TAIL_MILLIS = 250
        const val ECHO_REFERENCE_LEAD_NS = 30_000_000L
        const val MAX_READ_RESTARTS = 3
        const val READ_RESTART_PAUSE_MILLIS = 50L
        const val NO_AUDIO_RESTART_MILLIS = 1_000L
        const val MAX_NO_AUDIO_RESTARTS = 3
        const val EMPTY_READ_PAUSE_MILLIS = 5L
        const val SILENCE_PROBE_MILLIS = 1_000
        const val MIN_USER_GAIN_PERCENT = 80
        const val MAX_USER_GAIN_PERCENT = 200
        const val LEVEL_REPORT_MILLIS = 5_000
        val VOICE_TYPES = setOf("telephony", "speechrecognition")

        fun channelMask(channels: Int) = if (channels >= 2) {
            AndroidAudioFormat.CHANNEL_IN_STEREO
        } else {
            AndroidAudioFormat.CHANNEL_IN_MONO
        }

        fun sourceName(source: Int) = when (source) {
            MediaRecorder.AudioSource.MIC -> "MIC"
            MediaRecorder.AudioSource.VOICE_COMMUNICATION -> "VOICE_COMMUNICATION"
            MediaRecorder.AudioSource.VOICE_RECOGNITION -> "VOICE_RECOGNITION"
            MediaRecorder.AudioSource.CAMCORDER -> "CAMCORDER"
            MediaRecorder.AudioSource.UNPROCESSED -> "UNPROCESSED"
            else -> source.toString()
        }
    }
}

/** Multiplies PCM16LE [pcm] in place by [factor], clamping at full scale. */
internal fun scalePcm16(pcm: ByteArray, factor: Double) {
    for (i in 0 until pcm.size / 2) {
        val v = (pcm[2 * i + 1].toInt() shl 8) or (pcm[2 * i].toInt() and 0xff)
        val out = (v * factor).toInt().coerceIn(-32_768, 32_767)
        pcm[2 * i] = out.toByte()
        pcm[2 * i + 1] = (out shr 8).toByte()
    }
}

/** Averages interleaved stereo PCM16LE in [pcm] into mono at its start; returns the mono byte count. */
internal fun downmixToMono(pcm: ByteArray, stereoBytes: Int): Int {
    val frames = stereoBytes / 4
    for (i in 0 until frames) {
        val left = (pcm[4 * i + 1].toInt() shl 8) or (pcm[4 * i].toInt() and 0xff)
        val right = (pcm[4 * i + 3].toInt() shl 8) or (pcm[4 * i + 2].toInt() and 0xff)
        val mixed = (left + right) shr 1
        pcm[2 * i] = mixed.toByte()
        pcm[2 * i + 1] = (mixed shr 8).toByte()
    }
    return frames * 2
}

/**
 * True once [limitSamples] mono samples never rose above [deadPeak]. A live cabin microphone idles
 * hundreds above zero even through platform noise suppression; a dead voice path stays within a few
 * counts of it. Any louder sample ends the probe.
 */
internal class DeadSourceProbe(private val limitSamples: Int, private val deadPeak: Int = DEAD_PEAK) {
    private var samples = 0
    private var done = false
    var peak = 0
        private set

    fun offer(pcm: ByteArray, bytes: Int): Boolean {
        if (done) return false
        for (i in 0 until bytes / 2) {
            val v = kotlin.math.abs((pcm[2 * i + 1].toInt() shl 8) or (pcm[2 * i].toInt() and 0xff))
            if (v > peak) peak = v
            if (v > deadPeak) {
                done = true
                return false
            }
        }
        samples += bytes / 2
        if (samples < limitSamples) return false
        done = true
        return true
    }

    private companion object {
        const val DEAD_PEAK = 32
    }
}

/** Peak and RMS of raw MIC capture before gain, reported every [windowSamples]. Counters only. */
internal class MicrophoneLevel(private val windowSamples: Int) {
    private var samples = 0
    private var peak = 0
    private var sumSq = 0.0

    fun offer(pcm: ByteArray, bytes: Int) {
        for (i in 0 until bytes / 2) {
            val v = (pcm[2 * i + 1].toInt() shl 8) or (pcm[2 * i].toInt() and 0xff)
            peak = maxOf(peak, kotlin.math.abs(v))
            sumSq += v.toDouble() * v
        }
        samples += bytes / 2
    }

    fun report(gain: MicrophoneGain?): String? {
        if (samples < windowSamples) return null
        val message = "Microphone: level source=MIC peak=$peak rms=${kotlin.math.sqrt(sumSq / samples).toInt()} " +
            "gain=${gain?.let { String.format(java.util.Locale.ROOT, "%.1f", it.totalGain) } ?: "none"}"
        samples = 0
        peak = 0
        sumSq = 0.0
        return message
    }
}

/**
 * Gain for an unprocessed cabin microphone, whose speech arrives tens of dB below a phone's.
 * [preamplify] lifts the raw capture by a fixed [preGain] before echo cancellation and denoising,
 * which misjudge speech that sits near the bottom of the 16-bit range. [process] then levels speech
 * toward [targetRms] with up to [maxGain] more. Frames near the tracked noise floor keep the current
 * gain, so pauses do not pump the cabin noise up.
 */
internal class MicrophoneGain(
    private val preGain: Double = 8.0,
    private val targetRms: Double = 3_000.0,
    private val maxGain: Double = 8.0,
) {
    var gain = 1.0
        private set
    val totalGain: Double get() = preGain * gain
    private var noiseFloor = -1.0

    fun preamplify(frame: ByteArray) = scale(frame, preGain)

    fun process(frame: ByteArray) {
        val samples = frame.size / 2
        if (samples == 0) return
        var sumSq = 0.0
        var peak = 0
        for (i in 0 until samples) {
            val v = (frame[2 * i + 1].toInt() shl 8) or (frame[2 * i].toInt() and 0xff)
            sumSq += v.toDouble() * v
            peak = maxOf(peak, kotlin.math.abs(v))
        }
        val rms = kotlin.math.sqrt(sumSq / samples)
        // Follow the floor down at once, up by about 10% a second.
        noiseFloor = if (noiseFloor < 0 || rms < noiseFloor) rms else noiseFloor * NOISE_RISE
        if (rms >= maxOf(MIN_SPEECH_RMS, noiseFloor * SPEECH_OVER_NOISE)) {
            val desired = (targetRms / rms).coerceIn(1.0, maxGain)
            // Fall fast on loud speech, rise slowly so one quiet word does not blow up the next.
            gain += (desired - gain) * if (desired < gain) 0.5 else 0.05
        }
        scale(frame, if (peak > 0) minOf(gain, LIMIT / peak) else gain)
    }

    private fun scale(frame: ByteArray, factor: Double) {
        if (factor == 1.0) return
        for (i in 0 until frame.size / 2) {
            val v = (frame[2 * i + 1].toInt() shl 8) or (frame[2 * i].toInt() and 0xff)
            val out = (v * factor).toInt().coerceIn(-32_768, 32_767)
            frame[2 * i] = out.toByte()
            frame[2 * i + 1] = (out shr 8).toByte()
        }
    }

    private companion object {
        const val LIMIT = 30_000.0
        const val MIN_SPEECH_RMS = 200.0
        const val SPEECH_OVER_NOISE = 2.0
        const val NOISE_RISE = 1.002
    }
}

/**
 * When each captured microphone sample was heard, on System.nanoTime's clock. Uses the recorder's
 * timestamp when the platform has one, otherwise assumes the newest sample arrived [FALLBACK_LATENCY_NS] ago.
 */
internal class CaptureClock(private val sampleRate: Int) {
    private val timestamp = android.media.AudioTimestamp()
    private var samplesRead = 0L
    private var lastReadSamples = 0
    private var lastReadEndNs = 0L

    fun read(recorder: AudioRecord, samples: Int) {
        samplesRead += samples
        lastReadSamples = samples
        val now = System.nanoTime()
        val stamped = runCatching {
            recorder.getTimestamp(timestamp, android.media.AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS
        }.getOrDefault(false)
        lastReadEndNs = if (stamped && timestamp.nanoTime > 0) {
            timestamp.nanoTime + (samplesRead - timestamp.framePosition) * 1_000_000_000L / sampleRate
        } else {
            now - FALLBACK_LATENCY_NS
        }
    }

    /** The capture time of the end of the first [samplesIntoRead] samples of the latest read. */
    fun frameEndNs(samplesIntoRead: Int): Long =
        lastReadEndNs - (lastReadSamples - samplesIntoRead).coerceAtLeast(0) * 1_000_000_000L / sampleRate

    private companion object {
        const val FALLBACK_LATENCY_NS = 20_000_000L
    }
}
