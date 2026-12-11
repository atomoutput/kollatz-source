package com.atomoutput.kollatz.engine

import com.atomoutput.kollatz.data.PlayDirection
import kotlin.math.floor

/**
 * Where a loop is in time, published by the sequencer at each of its steps so the screen can draw
 * a playhead that glides between them rather than guessing from when the step number changes.
 *
 * Guessing was jittery. The sequencer publishes step numbers once per sixteenth, and a loop faster
 * than that (1/32, the triplets) owes two or three steps a tick, so its number arrived in pairs,
 * or as two then one, or after gaps of one tick then two; and a screen sees any change only on its
 * next frame. Measured from those, a step's length swung from one step to the next.
 *
 * [step] is the step the loop is on, [atNs] when it falls on the grid on the `System.nanoTime`
 * clock (a moment ahead, for a step still to come later in this tick), [stepNs] how long the loop's
 * steps last, [direction] which way it moves through them (1 forward, -1 backward) and [count] its
 * length. Immutable and published whole, so a reader never pairs one step's time with another's
 * number.
 */
data class LoopClock(val step: Int, val atNs: Long, val stepNs: Long, val direction: Int, val count: Int) {

    /** How far through [step] the loop is at [now]: below 0 while that step is still to come. */
    private fun through(now: Long): Double =
        if (stepNs <= 0L) 0.0 else ((now - atNs).toDouble() / stepNs).coerceIn(-MAX_AHEAD, LAST)

    /**
     * Where the loop is at [now], in steps from its start, in `0 until count`. A wedge k covers k to
     * k + 1; going forward the head crosses into it as the step falls, going backward it enters at
     * k + 1. A step published ahead puts it back in the steps before, where it really is; and it
     * never runs into a step the sequencer has not yet published, so a late tick holds it at the
     * edge rather than letting it guess.
     */
    fun position(now: Long): Float {
        if (count <= 0) return 0f
        val f = through(now)
        val p = if (direction < 0) step + 1.0 - f else step + f
        return (((p % count) + count) % count).toFloat()
    }

    /** The step the loop is in at [now]: [step], or one before it while that is still to come. */
    fun cell(now: Long): Int {
        if (count <= 0) return 0
        val back = floor(through(now)).toInt()
        return (if (direction < 0) step - back else step + back).mod(count)
    }

    companion object {
        /** The furthest ahead a step is published: the fastest division owes three steps a tick. */
        const val MAX_AHEAD = 4.0

        /** Just short of the next step, which only the sequencer can say has come. */
        private const val LAST = 0.999

        /**
         * Which way a loop playing in [direction] moves on from [current], given which way a
         * pendulum was [forward]: what [com.atomoutput.kollatz.logic.GlitchEngine.nextStepIndex]
         * will do next. Random order glides forward through each step before it jumps.
         */
        fun travel(direction: PlayDirection, current: Int, forward: Boolean, count: Int): Int = when (direction) {
            PlayDirection.FORWARD, PlayDirection.RANDOM -> 1
            PlayDirection.REVERSE -> -1
            PlayDirection.PENDULUM -> when {
                count <= 1 -> 1
                count == 2 -> if (current == 0) 1 else -1
                forward -> if (current + 1 >= count) -1 else 1
                else -> if (current - 1 < 0) 1 else -1
            }
        }
    }
}

/**
 * A step a track really played, published by the sequencer for the screen to flash: only once the
 * step has passed everything that can keep it silent (its chance and condition, mute and solo, a
 * skip, every note's own chance), and stamped with when it is heard, swing and micro-timing
 * included. Flashing every active step the playhead crossed showed a 10 % step on every pass, and
 * an off-beat swung step before its note.
 *
 * [id] is new for every hit, so a step played on two passes is two hits; [velocity] is the loudest
 * note's, 0..1; [retrigs] how many times the step strikes.
 */
data class LoopHit(val id: Long, val step: Int, val atNs: Long, val velocity: Float, val retrigs: Int)
