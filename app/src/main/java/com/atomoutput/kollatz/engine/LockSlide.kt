package com.atomoutput.kollatz.engine

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * A parameter lock that glides into its value instead of jumping to it.
 *
 * A step marked to slide takes its locked CC values from wherever each controller last was,
 * reaching them at the end of the step. MIDI carries only whole values, so the glide is a
 * run of sends: one per value it passes through, up to [MAX_POINTS], evenly spaced.
 */
object LockSlide {

    /** The most sends one glide makes: past this the steps are finer than a step lasts. */
    const val MAX_POINTS = 32

    /**
     * When to send what, from [from] to [to] over [durationNs]: pairs of an offset from the
     * step's start and a value, the last of them [to] at [durationNs]. Empty when there is
     * nowhere to go.
     */
    fun points(from: Int, to: Int, durationNs: Long): List<Pair<Long, Int>> {
        val distance = to - from
        if (distance == 0 || durationNs <= 0) return emptyList()
        val n = abs(distance).coerceAtMost(MAX_POINTS)
        return (1..n).map { k -> durationNs * k / n to (from + distance * k / n.toFloat()).roundToInt() }
    }
}
