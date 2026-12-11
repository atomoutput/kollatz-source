package com.atomoutput.kollatz.logic

import com.atomoutput.kollatz.data.SequencerStep
import com.atomoutput.kollatz.data.StepNote
import com.atomoutput.kollatz.data.Track
import kotlin.math.roundToInt

/**
 * Two fingers on the ring set the loop's length: longer as they move apart, shorter as they close.
 *
 * Fed the distance between the fingers at each move. Nothing changes until that distance has
 * grown or shrunk by [COMMIT] of itself, so the small pinch in every twist never resizes a loop;
 * [committed] then tells the twist that this gesture is a pinch, and the length counts from there.
 * Each move scales the length by the new distance over the last, offset by [SOFT] so a short loop
 * still moves: from 16, fingers half as far again apart give 26, twice as far 36; from 4, twice as
 * far gives 12. Each move scales what is shown, so a limit reverses at once.
 */
internal class PinchLength(initial: Int) {
    private var value = initial.coerceIn(1, 64).toDouble()
    private var start = 0f
    private var last = 0f

    /** Whether the fingers have moved apart or together far enough for this gesture to be a pinch. */
    var committed = false
        private set

    /** The length for fingers [distance] apart, or null while the pinch is too small to count. */
    fun stretch(distance: Float): Int? {
        if (!distance.isFinite() || distance <= 0f) return if (committed) value.roundToInt() else null
        if (!committed) {
            if (start == 0f) { start = distance; return null }
            val ratio = distance / start
            if (ratio < 1f + COMMIT && ratio > 1f / (1f + COMMIT)) return null
            committed = true
        } else if (last > 0f) {
            value = ((value + SOFT) * (distance / last) - SOFT).coerceIn(1.0, 64.0)
        }
        last = distance
        return value.roundToInt()
    }

    /**
     * Another pair of fingers took over, one lifted and another landed: their distance is where
     * they start from, not a move. So a pinch can be taken up again to reach further than one hand.
     */
    fun regrip() {
        start = 0f
        last = 0f
    }

    companion object {
        /** The least change in the fingers' distance, as a share of it, that counts as a pinch. */
        const val COMMIT = 0.12f

        /** Added to the length before scaling, so a short loop is not stuck where a ratio barely moves it. */
        const val SOFT = 4.0
    }
}

/** Shrinking a manual loop hides its tail; growing it restores the same notes and locks. */
internal object CircularLengthEdit {
    fun apply(track: Track, length: Int): Track {
        val count = length.coerceIn(1, 64)
        if (count == track.stepCount) return track
        val steps = track.steps.toMutableList()
        while (steps.size < count) steps.add(SequencerStep())
        if (!track.euclidean.enabled) return track.copy(stepCount = count, steps = steps)
        val settings = track.euclidean.copy(steps = count, pulses = track.euclidean.pulses.coerceIn(0, count))
        EuclideanRhythm.generate(settings).forEachIndexed { i, hit ->
            val step = steps[i]
            steps[i] = if (hit) step.copy(isActive = true, notes = step.notes.ifEmpty {
                listOf(StepNote(track.genericConfig.noteNumber, 100, StepNote.lengthOf(step.gateLength, 0)))
            }) else step.copy(isActive = false, notes = emptyList())
        }
        return track.copy(stepCount = count, steps = steps, euclidean = settings)
    }
}
