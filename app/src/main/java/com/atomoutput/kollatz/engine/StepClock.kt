package com.atomoutput.kollatz.engine

import com.atomoutput.kollatz.data.ClockDivision

/**
 * Where a track's steps fall inside one base tick.
 *
 * The sequencer wakes once per sixteenth note. A track running faster than that owes
 * more than one step per wake-up, and the previous accumulator loop emitted all of
 * them at the same instant: a 1/32 track fired two steps together once per sixteenth
 * instead of one step every thirty-second, and triplets came out in uneven clumps on
 * sixteenth boundaries. The step *count* was right, so it looked correct in the UI
 * while the rhythm it advertised was never produced.
 *
 * A track's position is held in exact integer units — [UNITS_PER_STEP] per step —
 * rather than a floating accumulator. Every supported division advances a whole number
 * of those units per tick (see `ClockDivision.subUnits`), so a step boundary lands on
 * an exact position and a triplet cannot drift no matter how long the set runs.
 *
 * Usage per tick, per track:
 * ```
 * val due = StepClock.stepsDue(position, subUnits)
 * for (i in 0 until due) {
 *     val offsetMs = StepClock.subTickFraction(position, subUnits, i) * baseStepMs
 *     // schedule this step offsetMs into the tick
 * }
 * position += subUnits
 * ```
 */
object StepClock {

    /** Position units per sequencer step. See [ClockDivision.UNITS_PER_STEP]. */
    const val UNITS_PER_STEP = ClockDivision.UNITS_PER_STEP

    private fun ceilDiv(a: Long, b: Int): Long = (a + b - 1) / b

    /**
     * How many step boundaries fall in `[position, position + subUnits)`.
     *
     * Zero for divisions slower than the base tick on ticks where nothing is due.
     */
    fun stepsDue(position: Long, subUnits: Int): Int {
        if (subUnits <= 0) return 0
        val first = ceilDiv(position, UNITS_PER_STEP)
        val lastExclusive = ceilDiv(position + subUnits, UNITS_PER_STEP)
        return (lastExclusive - first).toInt()
    }

    /**
     * Where the [index]-th step due this tick falls within it, as a fraction in `[0, 1)`.
     *
     * Multiply by the base step duration to get the delay from the tick's start. A 1/32
     * track yields 0.0 and 0.5; a 1/16T track yields 0.0 and 2/3, then 1/3 on the next
     * tick — which is the 2/3-of-a-sixteenth spacing a triplet is supposed to have.
     */
    fun subTickFraction(position: Long, subUnits: Int, index: Int): Double {
        if (subUnits <= 0) return 0.0
        val first = ceilDiv(position, UNITS_PER_STEP)
        val boundary = (first + index) * UNITS_PER_STEP
        return (boundary - position).toDouble() / subUnits
    }
}
