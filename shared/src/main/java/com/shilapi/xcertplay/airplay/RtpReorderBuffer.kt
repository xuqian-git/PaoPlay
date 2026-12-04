package com.shilapi.xcertplay.airplay

/**
 * Puts one UDP RTP stream back into sequence order before it reaches the decoder.
 *
 * Wireless CarPlay on some head units (seen on a Leapmotor 8295, log 304460) delivers about ten
 * runs of 8–16 audio packets per five seconds after newer packets. Nothing is lost, but decoding
 * in arrival order plays those runs out of place, which sounds like a stutter twice a second.
 * Packets that are ahead of the next expected one wait here; once [maxHeld] are waiting, the
 * missing ones are treated as lost and playback moves on. Packets that arrive after that point,
 * and duplicates, are dropped; a long run of them means the sender restarted its sequence.
 */
class RtpReorderBuffer<T>(private val maxHeld: Int = DEFAULT_MAX_HELD) {
    private val held = HashMap<Int, T>()
    private var expected: Int? = null
    private var lateInARow = 0

    /** Packets skipped because they never arrived within [maxHeld] later packets. */
    var skipped = 0
        private set

    /** Packets dropped because they arrived after playback had moved past them, or twice. */
    var dropped = 0
        private set

    /** Adds one packet and returns the packets that can now be played, in order. */
    fun offer(sequence: Int, item: T): List<T> {
        var next = expected ?: sequence
        var delta = (sequence - next) and 0xffff
        if (delta >= 0x8000 && ++lateInARow > maxHeld) {
            // A run this long behind is a restarted sequence, not late packets: follow it.
            held.clear()
            next = sequence
            delta = 0
        }
        if (delta >= 0x8000 || held.containsKey(sequence)) {
            dropped++
            return emptyList()
        }
        lateInARow = 0
        held[sequence] = item
        if (delta > 0 && held.size <= maxHeld) {
            expected = next
            return emptyList()
        }
        val ready = ArrayList<T>(held.size)
        var cursor = next
        while (held.isNotEmpty()) {
            val packet = held.remove(cursor)
            if (packet != null) {
                ready += packet
            } else if (held.size < maxHeld) {
                break
            } else {
                skipped++
            }
            cursor = (cursor + 1) and 0xffff
        }
        expected = cursor
        return ready
    }

    companion object {
        /** About half a second of 48 kHz AAC-LC; the longest late run seen was 17 packets. */
        const val DEFAULT_MAX_HELD = 24
    }
}
