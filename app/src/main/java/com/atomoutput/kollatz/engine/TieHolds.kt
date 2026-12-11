package com.atomoutput.kollatz.engine

import com.atomoutput.kollatz.data.StepNote

/**
 * Which pitches one track is holding through a tie, and until which of its steps.
 *
 * A tie used to hold the whole track. While one ran, every step it covered was skipped,
 * whatever that step held — so a note placed on a covered step in the piano roll was drawn
 * like any other and never sounded. A tie set on one note in the roll silenced nothing at
 * all, so the two kinds of tie disagreed about what being held meant.
 *
 * Now a tie holds its pitches. On a step it covers, a note the tie is already holding is part
 * of the held note and is not struck again — which is what a run of tied steps on one note
 * has always sounded like — and every other note on that step plays.
 *
 * Holds end at the end of a pass: the caller clamps a tie to the steps left in it and calls
 * [clear] when the track loops, as the counter this replaced was reset there.
 *
 * Counted in steps the track has played rather than step indices, because a tie is a length
 * of time: on a reversed or pendulum track the steps it covers are the ones played next, not
 * the ones to its right. Allocation-free, because it runs on the tick path. Each track's
 * holds are touched only by the thread running the tick.
 */
class TieHolds {

    /** For each pitch, the last step (in [played] numbering) its hold covers. */
    private val holdUntil = IntArray(128) { -1 }

    /** The latest step any hold covers, so a track with no holds pays nothing per step. */
    private var latestEnd = -1

    /** Steps played since the last [clear]; the step being played now. */
    private var played = 0

    /** Move to the next step the track plays. Call once per step, before asking about it. */
    fun advance() {
        played++
    }

    /** Whether any hold covers the current step. */
    fun anyHeld(): Boolean = latestEnd >= played

    /** Whether [note] is held through the current step, and so must not be struck again. */
    fun isHeld(note: Int): Boolean = note in 0..127 && holdUntil[note] >= played

    /**
     * The notes of [notes] to strike on the current step: every one no tie is holding.
     *
     * Returns [notes] itself when nothing is held, which is almost every step.
     */
    fun strike(notes: List<Int>): List<Int> =
        if (!anyHeld()) notes else notes.filterNot { isHeld(it) }

    /** [strike] for a step's notes: every one whose pitch no tie is holding. */
    fun strikeNotes(notes: List<StepNote>): List<StepNote> =
        if (!anyHeld()) notes else notes.filterNot { isHeld(it.pitch) }

    /** Hold [note], struck on the current step, through the [steps] steps played after it. */
    fun hold(note: Int, steps: Int) {
        if (steps <= 0 || note !in 0..127) return
        val end = played + steps
        holdUntil[note] = end
        if (end > latestEnd) latestEnd = end
    }

    /** Let go of everything: the pass has ended, or playback has. */
    fun clear() {
        holdUntil.fill(-1)
        latestEnd = -1
        played = 0
    }
}
