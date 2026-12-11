package com.atomoutput.kollatz.midi

import kotlin.math.abs

/**
 * When to hand on MIDI that came over Bluetooth: at the time the sender stamped it, a steady
 * delay later, instead of when each packet happened to arrive.
 *
 * Bluetooth LE delivers in connection events, 30 to 50 ms apart with BlueZ's defaults, so
 * messages sent evenly arrive in bunches. Measured from GrainBrick on 2026-12-11: sixteenths
 * arrived anywhere from 15 ms early to 25 ms late against the beat, played as they came. The
 * sender's own stamps were within a few ms. So each message is handed on at its stamp, turned
 * into this phone's time, plus a delay just long enough to cover how late most packets come.
 * Notes go the same way as the clock, so a note keeps its place against the beat it was played to.
 *
 * - **The delay** is a high [percentile] of how far recent messages arrived after their stamps
 *   (the last [window]). It glides to that, [riseNs] later or [fallNs] earlier per message, so
 *   the clock never jumps; at 120 BPM a step of 0.1 ms is a tempo change of 0.5 %.
 * - **Starting**: the first message sets the delay to its own lateness plus [startMarginNs], on
 *   the safe side, and it glides down from there as the window fills.
 * - **Late**: a message that arrives after its time is handed on at once, never dropped. One
 *   whose time is more than [maxHoldNs] off is handed on at once too: no stamp holds the line.
 * - **Stamps that make no sense**: some senders stamp every message alike, or with anything.
 *   When most of the window lies more than [strayNs] from its middle, the stamps are not telling
 *   the time, and messages go as they arrive (a bunched clock beats a stuttering one) until a
 *   whole window agrees again. A sender whose clock jumped (it started again) settles the same way.
 * - **A silence** of [resyncAfterNs] starts again from scratch.
 *
 * Free of Android, so a plain unit test reaches it. One per sender; not thread-safe.
 */
class BleMidiTimer(
    private val window: Int = 96,
    private val percentile: Double = 0.95,
    private val startMarginNs: Long = 50_000_000,
    private val riseNs: Long = 250_000,
    private val fallNs: Long = 100_000,
    private val resyncAfterNs: Long = 3_000_000_000,
    private val maxHoldNs: Long = 250_000_000,
    private val strayNs: Long = 100_000_000
) {
    private val clock = BleMidiClock()
    private val lateness = LongArray(window)
    private val sorted = LongArray(window)
    private var count = 0
    private var started = false
    private var trusted = true
    private var delayNs = 0L
    private var lastArrivedNs = 0L

    /** The delay in force now: stamp plus this is when a message is handed on. For tests. */
    val delay: Long get() = delayNs

    /** Whether the sender's stamps are being followed, rather than messages going as they come. */
    val following: Boolean get() = trusted

    /** When to hand on a message stamped [stampMs] (13 bits) that arrived at [arrivedNs]; never before it arrived. */
    fun deliverAt(arrivedNs: Long, stampMs: Int): Long {
        if (count > 0 && arrivedNs - lastArrivedNs > resyncAfterNs) restart()
        lastArrivedNs = arrivedNs
        val stampNs = clock.unwrap(stampMs) * 1_000_000L
        val late = arrivedNs - stampNs
        lateness[count % window] = late
        count++
        val n = minOf(count, window)
        lateness.copyInto(sorted, 0, 0, n)
        sorted.sort(0, n)

        val middle = sorted[n / 2]
        var strays = 0
        for (i in 0 until n) if (abs(sorted[i] - middle) > strayNs) strays++
        if (trusted && n >= MIN_SAMPLES && strays * 2 > n) {
            trusted = false
        } else if (!trusted && n == window && strays * 8 <= n) {
            trusted = true
            started = false
        }
        if (!trusted) return arrivedNs

        val goal = sorted[((n - 1) * percentile).toInt()]
        when {
            !started -> {
                started = true
                delayNs = late + startMarginNs
            }
            count < MIN_SAMPLES -> Unit
            // Far from where it was: the sender's clock moved. Start from where the window is now.
            abs(goal - delayNs) > maxHoldNs -> delayNs = goal + startMarginNs
            else -> delayNs += (goal - delayNs).coerceIn(-fallNs, riseNs)
        }
        val at = stampNs + delayNs
        return if (at - arrivedNs > maxHoldNs) arrivedNs else maxOf(at, arrivedNs)
    }

    private fun restart() {
        clock.reset()
        count = 0
        started = false
        trusted = true
    }

    companion object {
        /** Messages seen before the window's own figure is trusted over the starting guess. */
        const val MIN_SAMPLES = 24
    }
}

/**
 * The sender's 13-bit millisecond clock, which wraps every 8.192 s, made one that keeps counting,
 * so two stamps further apart than a wrap can still be told apart. Each stamp is taken as the
 * nearest to the one before it, forwards or back: clocks arrive in order but a few ms of shuffling
 * between runs is not a wrap.
 */
class BleMidiClock {
    private var started = false
    private var last = 0L

    /** [stamp], 13 bits, as milliseconds counted on from the first stamp seen; may go below it. */
    fun unwrap(stamp: Int): Long {
        val s = (stamp and WRAP_MASK).toLong()
        if (!started) {
            started = true
            last = s
            return s
        }
        var delta = s - (last and WRAP_MASK.toLong())
        if (delta > WRAP / 2) delta -= WRAP
        if (delta < -WRAP / 2) delta += WRAP
        last += delta
        return last
    }

    fun reset() { started = false }

    companion object {
        const val WRAP = 8192L
        private const val WRAP_MASK = 0x1FFF
    }
}
