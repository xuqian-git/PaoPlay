package com.shilapi.xcertplay.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MicrophoneRawFallbackTest {
    private fun pcm(vararg samples: Int) = ByteArray(samples.size * 2).also { out ->
        samples.forEachIndexed { i, v ->
            out[2 * i] = v.toByte()
            out[2 * i + 1] = (v shr 8).toByte()
        }
    }

    private fun sample(pcm: ByteArray, i: Int) = (pcm[2 * i + 1].toInt() shl 8) or (pcm[2 * i].toInt() and 0xff)

    @Test
    fun stereoIsAveragedIntoMonoInPlace() {
        val buffer = pcm(100, 300, -200, -400, 32_767, 32_767)
        assertEquals(6, downmixToMono(buffer, buffer.size))
        assertEquals(200, sample(buffer, 0))
        assertEquals(-300, sample(buffer, 1))
        assertEquals(32_767, sample(buffer, 2))
    }

    @Test
    fun onlyANearSilentSourceIsTreatedAsDead() {
        val probe = DeadSourceProbe(limitSamples = 4)
        assertFalse(probe.offer(pcm(0, 12), 4))
        assertTrue(probe.offer(pcm(-20, 0), 4))
        assertEquals(20, probe.peak)
        assertFalse(probe.offer(pcm(0, 0), 4))

        val live = DeadSourceProbe(limitSamples = 4)
        assertFalse(live.offer(pcm(0, 400), 4))
        assertFalse(live.offer(pcm(0, 0, 0, 0), 8))
    }

    private fun tone(amplitude: Int) = pcm(*IntArray(960) { if (it % 2 == 0) amplitude else -amplitude })

    @Test
    fun quietSpeechIsRaisedButNotClipped() {
        val gain = MicrophoneGain()
        // Speech bursts over cabin noise, as a call delivers them.
        repeat(20) {
            repeat(10) { tone(15).also(gain::preamplify).also(gain::process) }
            repeat(20) { tone(60).also(gain::preamplify).also(gain::process) }
        }
        val out = tone(60).also(gain::preamplify).also(gain::process)
        assertTrue(gain.totalGain > 40.0)
        assertTrue(sample(out, 0) in 2_400..3_300)

        val loud = tone(3_000).also(gain::preamplify).also(gain::process)
        assertTrue(sample(loud, 0) <= 30_000)
    }

    @Test
    fun steadyCabinNoiseDoesNotRaiseTheGain() {
        val gain = MicrophoneGain()
        repeat(300) { tone(20).also(gain::preamplify).also(gain::process) }
        assertEquals(1.0, gain.gain, 0.0)
    }

    @Test
    fun userGainScalesAndClamps() {
        val buffer = pcm(1_000, -1_000, 30_000)
        scalePcm16(buffer, 1.5)
        assertEquals(1_500, sample(buffer, 0))
        assertEquals(-1_500, sample(buffer, 1))
        assertEquals(32_767, sample(buffer, 2))
    }
}
