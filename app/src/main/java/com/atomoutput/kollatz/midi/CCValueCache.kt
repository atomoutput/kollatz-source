package com.atomoutput.kollatz.midi

import java.util.concurrent.atomic.AtomicIntegerArray

/**
 * Remembers the last CC value sent for each (channel, controller) pair so that
 * redundant sends can be dropped — LFOs and modulation lanes generate far more
 * CC traffic than the 31250 baud MIDI wire can carry.
 *
 * The cache is only correct if *every* outgoing CC is recorded, including the
 * unfiltered ones. A send that bypasses [record] leaves the cache describing a
 * value the hardware never received, and the next filtered send of the cached
 * value is then dropped as a false duplicate — the parameter appears stuck.
 * [MidiController.sendCC] is the single choke point that guarantees this.
 *
 * Values that are queued but never reach the wire (device disconnect, queue
 * flush) must be forgotten via [reset] for the same reason.
 *
 * Thread-safe: written from the sequencer, retrig and UI threads concurrently.
 */
class CCValueCache {

    private val values = AtomicIntegerArray(CHANNELS * CONTROLLERS)

    init {
        reset()
    }

    private fun key(channel: Int, control: Int) =
        (channel and 0x0F) * CONTROLLERS + (control and 0x7F)

    /** Forget everything; the next send on any controller will go through. */
    fun reset() {
        for (i in 0 until values.length()) values.set(i, UNKNOWN)
    }

    /** Note that [value] has been sent for this channel and controller. */
    fun record(channel: Int, control: Int, value: Int) {
        values.set(key(channel, control), value and 0x7F)
    }

    /** Forget one controller, so the next send of any value on it goes through. */
    fun forget(channel: Int, control: Int) {
        values.set(key(channel, control), UNKNOWN)
    }

    /**
     * Forget every CC carried by the first [size] bytes of [buffer].
     *
     * Recording happens when a CC is enqueued, which is what keeps the filter cheap and
     * lets it suppress duplicates that are still sitting in the queue. The cost is that a
     * write which then fails leaves the cache describing a value the device never
     * received, and an identical retry — exactly what a parameter that is being held
     * steady produces — is dropped as a duplicate, stranding the parameter until
     * something else changes it. So a failed write hands its bytes back here.
     *
     * Parsing stops at anything this app does not send rather than guessing a length and
     * corrupting the rest of the walk.
     */
    fun forgetAll(buffer: ByteArray, size: Int) {
        var i = 0
        while (i < size) {
            val status = buffer[i].toInt() and 0xFF
            val length = messageLength(status)
            if (length == 0) return
            if (status in 0xB0..0xBF && i + 1 < size) {
                forget(status and 0x0F, buffer[i + 1].toInt())
            }
            i += length
        }
    }

    /** Bytes in a MIDI message with this status byte; 0 for anything unrecognised. */
    private fun messageLength(status: Int): Int = when {
        status < 0x80 -> 0          // data byte — running status is never produced here
        status < 0xC0 -> 3          // note off/on, poly pressure, control change
        status < 0xE0 -> 2          // program change, channel pressure
        status < 0xF0 -> 3          // pitch bend
        status >= 0xF8 -> 1         // clock, start, continue, stop
        else -> 0                   // system common and sysex — not sent by this app
    }

    /** The last value sent for this controller, or null when nothing has been. */
    fun last(channel: Int, control: Int): Int? = values.get(key(channel, control)).takeIf { it != UNKNOWN }

    /** True when [value] is already the last value sent for this controller. */
    fun isDuplicate(channel: Int, control: Int, value: Int): Boolean =
        values.get(key(channel, control)) == (value and 0x7F)

    /**
     * True when [value] is within [tolerance] of the last value sent. Used to shed
     * low-priority traffic when the send queue is backed up; a difference of a
     * couple of steps is perceptually transparent on most parameters.
     *
     * Always false when nothing has been sent yet, so the first value on a
     * controller is never suppressed.
     */
    fun isWithinTolerance(channel: Int, control: Int, value: Int, tolerance: Int): Boolean {
        val last = values.get(key(channel, control))
        if (last == UNKNOWN) return false
        return kotlin.math.abs((value and 0x7F) - last) <= tolerance
    }

    companion object {
        const val UNKNOWN = -1
        private const val CHANNELS = 16
        private const val CONTROLLERS = 128
    }
}
