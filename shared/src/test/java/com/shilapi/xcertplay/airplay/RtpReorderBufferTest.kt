package com.shilapi.xcertplay.airplay

import org.junit.Assert.assertEquals
import org.junit.Test

class RtpReorderBufferTest {
    private fun RtpReorderBuffer<Int>.feed(vararg sequences: Int): List<Int> =
        sequences.flatMap { offer(it, it) }

    @Test
    fun inOrderPacketsPassStraightThrough() {
        val buffer = RtpReorderBuffer<Int>()
        assertEquals(listOf(10), buffer.offer(10, 10))
        assertEquals(listOf(11), buffer.offer(11, 11))
    }

    @Test
    fun lateRunIsPlayedInItsPlace() {
        // The 304460 pattern: a run of packets arrives after the newer ones.
        val buffer = RtpReorderBuffer<Int>()
        val out = buffer.feed(1, 2, 11, 12, 13, 3, 4, 5, 6, 7, 8, 9, 10, 14)
        assertEquals((1..14).toList(), out)
        assertEquals(0, buffer.skipped)
        assertEquals(0, buffer.dropped)
    }

    @Test
    fun lostPacketIsSkippedOnceTooManyWait() {
        val buffer = RtpReorderBuffer<Int>(maxHeld = 3)
        assertEquals(listOf(1), buffer.feed(1))
        assertEquals(emptyList<Int>(), buffer.feed(3, 4, 5))
        assertEquals(listOf(3, 4, 5, 6), buffer.feed(6))
        assertEquals(1, buffer.skipped)
        // The lost packet turning up afterwards is too late to play.
        assertEquals(emptyList<Int>(), buffer.feed(2))
        assertEquals(1, buffer.dropped)
        assertEquals(listOf(7), buffer.feed(7))
    }

    @Test
    fun duplicatesAreDropped() {
        val buffer = RtpReorderBuffer<Int>()
        assertEquals(listOf(1), buffer.feed(1, 1))
        assertEquals(emptyList<Int>(), buffer.feed(3, 3))
        assertEquals(listOf(2, 3), buffer.feed(2))
        assertEquals(2, buffer.dropped)
    }

    @Test
    fun sequenceWrapsAround() {
        val buffer = RtpReorderBuffer<Int>()
        assertEquals(listOf(0xfffe, 0xffff, 0, 1), buffer.feed(0xfffe, 0, 1, 0xffff))
    }

    @Test
    fun restartedSequenceIsFollowed() {
        val buffer = RtpReorderBuffer<Int>(maxHeld = 3)
        assertEquals(listOf(5000), buffer.feed(5000))
        assertEquals(emptyList<Int>(), buffer.feed(100, 101, 102))
        assertEquals(listOf(103, 104), buffer.feed(103, 104))
    }
}
