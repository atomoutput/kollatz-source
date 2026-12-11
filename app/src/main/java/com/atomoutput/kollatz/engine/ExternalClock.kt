package com.atomoutput.kollatz.engine

import kotlin.math.roundToInt

/**
 * Turns an incoming 24-ppqn MIDI clock into base sequencer steps.
 *
 * At 1x, six clock ticks make one sixteenth-note base step. The speed modifier changes
 * that ratio, and the old counter took it as `(6.0 / speed).toInt()`: exact for the
 * six speeds the UI offers, but truncating for anything else, so a patch carrying 1.333x
 * ran at 1.5x. It also emitted its first step on the sixth tick after Start rather than
 * on the first, which put every note a sixteenth behind the master for as long as the
 * transport ran.
 *
 * Position is kept in exact integer units — [UNITS_PER_STEP] per base step, one tick
 * advancing [speedUnits] of them — so any ratio lands its steps as evenly as the incoming
 * clock resolution allows and never drifts. This mirrors [StepClock], which does the same
 * for a track's own division inside a base step.
 */
class ExternalClock {

    private var position = 0L

    /** Aligns the next tick to a step boundary. Call on Start and Continue. */
    fun reset() {
        position = 0L
    }

    /**
     * Advances by one clock tick and answers how many base steps it owes.
     *
     * One at most for every speed the UI offers (2x is still three ticks per step), but
     * the count is honest so a faster modifier cannot silently swallow steps.
     */
    fun onTick(speedUnits: Int): Int {
        val units = speedUnits.coerceAtLeast(1)
        val first = ceilDiv(position, UNITS_PER_STEP)
        position += units
        val lastExclusive = ceilDiv(position, UNITS_PER_STEP)
        return (lastExclusive - first).toInt()
    }

    companion object {
        /** Clock ticks per base step at 1x. 24 ppqn / 4 sixteenths. */
        const val TICKS_PER_STEP_AT_1X = 6

        /** Fixed-point scale for the speed modifier: 1.0x is [SPEED_SCALE] units. */
        const val SPEED_SCALE = 100

        /** Position units per base step. One 1x tick is worth [SPEED_SCALE] of them. */
        const val UNITS_PER_STEP = TICKS_PER_STEP_AT_1X * SPEED_SCALE

        /** The speed modifier as exact integer units, over the range the transport allows. */
        fun speedUnits(multiplier: Float): Int =
            (multiplier.coerceIn(0.25f, 2.0f) * SPEED_SCALE).roundToInt().coerceAtLeast(1)

        /**
         * Base step duration at this speed, from a measured sixteenth.
         *
         * The measurement is the master's sixteenth; a step at 0.5x spans two of them.
         * Gates, swing, microtiming and retrigs all size themselves from this, so passing
         * the unscaled measurement — which is what used to happen — articulated every
         * modified-speed step as though the transport were still at 1x.
         */
        fun stepDurationNs(sixteenthNs: Long, speedUnits: Int): Long =
            sixteenthNs * SPEED_SCALE / speedUnits.coerceAtLeast(1)

        private fun ceilDiv(a: Long, b: Int): Long = (a + b - 1) / b
    }
}
