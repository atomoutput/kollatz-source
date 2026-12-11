package com.atomoutput.kollatz.logic

import com.atomoutput.kollatz.data.PlayDirection
import com.atomoutput.kollatz.data.SequencerStep
import com.atomoutput.kollatz.data.StepNote
import com.atomoutput.kollatz.data.Track

/**
 * The piano roll's arithmetic, apart from the pixels: which pitches it shows, where a touch
 * lands, and what a drag draws.
 *
 * Time is in 48ths of a step from the grid's left edge — [StepNote.STEP] to a step — the unit
 * [NoteSpans.unitSegments] draws notes in, so a touch is compared with what is on the screen.
 */
object RollGeometry {

    /** The grids a drawn, moved or resized note lands on. */
    enum class Snap(val units: Int) {
        STEP(StepNote.STEP),
        HALF(StepNote.STEP / 2),
        THIRD(StepNote.STEP / 3),
        QUARTER(StepNote.STEP / 4),
        OFF(1)
    }

    /**
     * The pitches the roll shows, highest first.
     *
     * Folded, only the pitches of the scale — [pitchClasses], each 0..11 — and any pitch that
     * already holds a note, so folding never hides one. Unfolded, or with no scale, all 128.
     */
    fun rows(fold: Boolean, pitchClasses: Set<Int>, used: Set<Int>): List<Int> =
        if (!fold || pitchClasses.isEmpty() || pitchClasses.size >= 12) (127 downTo 0).toList()
        else (127 downTo 0).filter { it % 12 in pitchClasses || it in used }

    /** [unit] moved down onto [grid]. */
    fun snapDown(unit: Int, grid: Int): Int = if (grid <= 1) unit else unit - unit.mod(grid)

    /** [unit] moved to the nearer line of [grid], later on a tie. */
    fun snapNearest(unit: Int, grid: Int): Int = if (grid <= 1) unit else snapDown(unit + grid / 2, grid)

    /**
     * The note a drag from [from] to [to] draws, as its start and length: from the grid line at
     * or before where the finger went down to the one after where it is now, and at least one
     * grid long. A drag leftwards draws the shortest note rather than one going backwards.
     */
    fun drawn(from: Int, to: Int, grid: Int): Pair<Int, Int> {
        val g = grid.coerceAtLeast(1)
        val start = snapDown(from, g)
        val end = snapDown(to, g) + g
        return start to (end - start).coerceAtLeast(g)
    }

    /**
     * Whether a note can be placed off the step grid on [track]. Only a forward track plays a
     * step's time left to right, so only there does a position inside a cell mean a moment.
     */
    fun placesFreely(track: Track): Boolean = track.direction == PlayDirection.FORWARD

    /**
     * A note as a page of the roll draws it: [start] and [end] in steps from the page's first step,
     * so a note that began on an earlier page starts below zero. [implied] is a step that plays with
     * no note of its own, shown with the one it plays: the track's note.
     */
    data class PageNote(val step: Int, val pitch: Int, val start: Float, val end: Float, val velocity: Int, val implied: Boolean) {
        val key: Pair<Int, Int> get() = step to pitch
    }

    /**
     * The notes on a page of [columns] steps from [first], on the rows [pitches], drawn from [steps] as
     * the ring draws them — pass what the ring shows, Euclidean and logic hits and an engine's output
     * included, so the two never disagree about what plays. Only active steps; each note from its step
     * plus its offset, for its length. A step that plays without notes of its own plays [fallback], and
     * is shown with it rather than left blank, as it was. Notes still sounding from an earlier page
     * are included.
     */
    fun pageNotes(steps: List<SequencerStep>, count: Int, first: Int, columns: Int, pitches: IntRange, fallback: Int): List<PageNote> {
        val out = mutableListOf<PageNote>()
        val last = (first + columns).coerceAtMost(count)
        for (s in 0 until last) {
            val step = steps.getOrNull(s) ?: continue
            if (!step.isActive) continue
            val notes = step.notes.ifEmpty { listOf(step.fallbackNote(fallback)) }
            val implied = step.notes.isEmpty()
            for (n in notes) {
                if (n.pitch !in pitches) continue
                val start = s - first + n.offset / StepNote.STEP.toFloat()
                val end = start + n.length / StepNote.STEP.toFloat()
                if (end <= 0f) continue
                out += PageNote(s, n.pitch, start, end, n.velocity, implied)
            }
        }
        return out
    }

    /** The note drawn at column [col] (in steps from the page's first) on [pitch]'s row: the latest to start, where they overlap. */
    fun pageHit(notes: List<PageNote>, col: Float, pitch: Int): PageNote? =
        notes.filter { it.pitch == pitch && col >= it.start && col < it.end }.maxByOrNull { it.start }

    /**
     * Which columns of a page have notes above [pitches] and which below: what the roll marks at its
     * top and bottom edges, so notes in another octave are not taken for an empty track.
     */
    fun outside(steps: List<SequencerStep>, count: Int, first: Int, columns: Int, pitches: IntRange, fallback: Int): Pair<Set<Int>, Set<Int>> {
        val above = mutableSetOf<Int>()
        val below = mutableSetOf<Int>()
        for (c in 0 until columns) {
            val step = steps.getOrNull(first + c)?.takeIf { it.isActive && first + c < count } ?: continue
            for (n in step.notes.ifEmpty { listOf(step.fallbackNote(fallback)) }) {
                if (n.pitch > pitches.last) above += c
                if (n.pitch < pitches.first) below += c
            }
        }
        return above to below
    }

    /** What a touch at [unit] on the row of [pitch] is on. */
    data class Hit(val key: Pair<Int, Int>, val onEnd: Boolean)

    /**
     * The note under a touch at [unit] on [pitch]'s row, or null. Within [endReach] of a note's
     * drawn end the touch is on its end — what a drag lengthens. Where notes at one pitch
     * overlap, the one starting latest is the one drawn on top, and the one found.
     */
    fun hit(track: Track, unit: Int, pitch: Int, endReach: Int): Hit? {
        for (s in (track.stepCount - 1).coerceAtMost(track.steps.lastIndex) downTo 0) {
            val note = track.steps[s].noteAt(pitch) ?: continue
            val end = NoteSpans.endUnit(s, note, track)
            val onEnd = end != null && kotlin.math.abs(unit - end) <= endReach
            if (onEnd || NoteSpans.unitSegments(s, note, track).any { unit in it }) return Hit(s to pitch, onEnd)
        }
        return null
    }
}
