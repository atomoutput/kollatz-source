package com.atomoutput.kollatz.logic

import com.atomoutput.kollatz.data.StepNote
import kotlin.math.roundToLong

/**
 * Where notes played on a MIDI keyboard land on a track.
 *
 * While the sequence plays, a note is placed by when it was played: the step the track was on
 * and how far into it, in 48ths of a step ([StepNote.STEP]). Snapped, it goes to the nearer
 * step instead, so a note played a hair early lands on the beat it was meant for.
 */
object NoteRecorder {

    private const val STEP = StepNote.STEP

    /**
     * The step and offset a note played [sinceStepNs] after the track's step [step] began lands
     * on, on a track of [stepCount] steps each lasting [trackStepNs]. [snap] puts it on the nearer
     * step, at no offset; otherwise it keeps its place inside the step. Either way the result
     * wraps round the pattern.
     *
     * [sinceStepNs] can be negative: the clock can name a step a moment before it begins, and a
     * note played in that moment belongs to the step before.
     */
    fun place(step: Int, sinceStepNs: Long, trackStepNs: Long, stepCount: Int, snap: Boolean): Pair<Int, Int> {
        val n = stepCount.coerceAtLeast(1).toLong()
        val into = if (trackStepNs <= 0) 0L else (sinceStepNs * STEP / trackStepNs.toDouble()).roundToLong()
        val total = Math.floorMod(step.toLong() * STEP + into, n * STEP)
        return if (snap) {
            Math.floorMod((total + STEP / 2) / STEP, n).toInt() to 0
        } else {
            (total / STEP).toInt() to (total % STEP).toInt()
        }
    }

    /**
     * The length, in 48ths of a step, of a note held for [heldNs] on a track stepping every
     * [trackStepNs]: at least one, and never more than the whole pattern. [snap] rounds it to
     * whole steps, at least one.
     */
    fun length(heldNs: Long, trackStepNs: Long, stepCount: Int, snap: Boolean): Int {
        val most = stepCount.coerceAtLeast(1) * STEP
        if (trackStepNs <= 0) return STEP
        val units = (heldNs.coerceAtLeast(0) * STEP / trackStepNs.toDouble()).roundToLong().toInt()
        return if (snap) ((units + STEP / 2) / STEP).coerceAtLeast(1).times(STEP).coerceAtMost(most)
        else units.coerceIn(1, most)
    }
}
