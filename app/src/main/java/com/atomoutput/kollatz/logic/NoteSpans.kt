package com.atomoutput.kollatz.logic

import com.atomoutput.kollatz.data.PlayDirection
import com.atomoutput.kollatz.data.StepNote
import com.atomoutput.kollatz.data.Track

/**
 * Where a tied note sits on its track's grid: the steps it sounds through.
 *
 * A tie is a length of time — it holds through the steps the track plays next, and ends with
 * the pass (see [com.atomoutput.kollatz.engine.TieHolds]). The piano roll drew every tie
 * rightwards from its step and cut it at the right-hand edge of the grid, which is only where
 * the track goes when it plays forwards from step 1. A reversed track plays the steps to the
 * left next; one with a start offset begins its pass part-way along, so a tie near the end of
 * the grid carries on from the left; and a pendulum or random track has no fixed next step
 * at all. Meanwhile the Tie controls offered lengths the pass would cut short.
 *
 * A pass starts where the playhead starts: at step [Track.offset], moving forwards from
 * it or, reversed, backwards from it.
 */
object NoteSpans {

    /**
     * A note held from [origin] for [heldSteps] more steps, ending on [lastStep].
     *
     * [segments] are the grid steps it covers, in grid order and at most two — two when it
     * runs off one edge of the grid and carries on from the other. [lastStep] and [segments]
     * are null when the track's direction does not fix which steps come next; then only the
     * origin is drawn, and [heldSteps] is the length it asks for, which a pass may cut short.
     */
    data class Span(val origin: Int, val heldSteps: Int, val lastStep: Int?, val segments: List<IntRange>?) {
        fun covers(step: Int): Boolean = segments?.any { step in it } ?: (step == origin)
    }

    /** Whether [direction] plays the steps in a fixed order, so a tie covers known steps. */
    fun isPlaceable(direction: PlayDirection): Boolean =
        direction == PlayDirection.FORWARD || direction == PlayDirection.REVERSE

    /** Where [step] falls in its track's pass: 0 for the first step played. */
    private fun positionInPass(step: Int, track: Track): Int {
        val n = track.stepCount.coerceAtLeast(1)
        val offset = track.offset.mod(n)
        return if (track.direction == PlayDirection.REVERSE) (offset - step).mod(n) else (step - offset).mod(n)
    }

    /**
     * The longest tie [step] can hold: the steps left in its pass once it has played.
     *
     * For a pendulum or random track that depends on the pass, so it is the longest any pass
     * could give it.
     */
    fun maxTie(step: Int, track: Track): Int {
        val n = track.stepCount.coerceAtLeast(1)
        // Held across the loop, a tie runs on into the next pass, up to all the way round.
        if (!isPlaceable(track.direction) || track.holdAcrossLoop) return n - 1
        return n - 1 - positionInPass(step, track)
    }

    /** The steps a note on [origin] tied for [tie] steps covers. */
    fun span(origin: Int, tie: Int, track: Track): Span {
        val n = track.stepCount.coerceAtLeast(1)
        if (!isPlaceable(track.direction)) return Span(origin, tie.coerceIn(0, n - 1), null, null)
        val held = tie.coerceIn(0, maxTie(origin, track))
        return if (track.direction == PlayDirection.REVERSE) {
            val end = origin - held
            val segments = if (end >= 0) listOf(end..origin) else listOf(0..origin, (n + end) until n)
            Span(origin, held, end.mod(n), segments)
        } else {
            val end = origin + held
            val segments = if (end < n) listOf(origin..end) else listOf(origin until n, 0..(end - n))
            Span(origin, held, end.mod(n), segments)
        }
    }

    /**
     * Where [note], on step [origin], is drawn across the grid, in 48ths of a step from the
     * grid's left edge ([StepNote.STEP] to a step): at most two ranges, two when it runs off
     * one edge and carries on from the other.
     *
     * Its length is cut where the pass ends, as playback cuts it (see
     * [com.atomoutput.kollatz.engine.StepTiming.noteGateNs]). Reversed, time runs right to
     * left — through a step as well as across them — so a note starts [StepNote.offset] in
     * from its step's right edge and runs leftwards. A pendulum or random track has no fixed
     * next step, so the note is drawn only within its own step; its length past that is what
     * [span]'s [Span.heldSteps] says.
     */
    fun unitSegments(origin: Int, note: StepNote, track: Track): List<IntRange> {
        val n = track.stepCount.coerceAtLeast(1)
        val width = n * StepNote.STEP
        val offset = note.offset.coerceIn(0, StepNote.STEP - 1)
        if (!isPlaceable(track.direction)) {
            val start = origin * StepNote.STEP + offset
            return listOf(start until (start + note.length).coerceAtMost((origin + 1) * StepNote.STEP))
        }
        val units = note.lengthWithin(maxTie(origin, track))
        val start = if (track.direction == PlayDirection.REVERSE) {
            (origin + 1) * StepNote.STEP - offset - units
        } else {
            origin * StepNote.STEP + offset
        }
        val end = start + units
        return when {
            start < 0 -> listOf(0 until end, (width + start) until width)
            end > width -> listOf(start until width, 0 until (end - width))
            else -> listOf(start until end)
        }
    }

    /**
     * Where [note]'s end is drawn, in the units of [unitSegments]: the edge a drag lengthens,
     * which is its left edge on a reversed track. Null where the direction does not place it.
     */
    fun endUnit(origin: Int, note: StepNote, track: Track): Int? {
        if (!isPlaceable(track.direction)) return null
        val width = track.stepCount.coerceAtLeast(1) * StepNote.STEP
        val units = note.lengthWithin(maxTie(origin, track))
        val offset = note.offset.coerceIn(0, StepNote.STEP - 1)
        return if (track.direction == PlayDirection.REVERSE) {
            ((origin + 1) * StepNote.STEP - offset - units).mod(width)
        } else {
            (origin * StepNote.STEP + offset + units - 1).mod(width) + 1
        }
    }

    /**
     * The tie a drag of a note's end to [step] asks for: how far along the pass [step] is from
     * [origin]. A step the pass has already left behind asks for no tie at all.
     */
    fun tieReaching(origin: Int, step: Int, track: Track): Int {
        val n = track.stepCount.coerceAtLeast(1)
        val along = if (track.direction == PlayDirection.REVERSE) (origin - step).mod(n) else (step - origin).mod(n)
        return if (along > maxTie(origin, track)) 0 else along
    }
}
