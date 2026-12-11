package com.atomoutput.kollatz.ui.panel

import com.atomoutput.kollatz.logic.CircularSequencer.Band

/**
 * The ring's geometry and the one rule its strokes follow: a stroke's meaning is decided where
 * the finger first lands, and never changes while it moves.
 *
 * | Lands on | The stroke |
 * |---|---|
 * | an empty step, on the velocity layer | adds steps along its path; the radius sets their value |
 * | an active step, or any step on another layer | edits the values of the active steps it crosses |
 * | the off band, just inside the ring | removes steps along its path |
 *
 * A stroke that starts on a step never deletes, however low it goes: that is the 13 November
 * fix, kept without an Erase mode. Deleting starts in the off band, which is drawn.
 */
object RingTouch {

    enum class Stroke { ADD, EDIT, ERASE, NONE }

    /**
     * @param focused the edited track's ring, outermost, where a finger has the most room.
     * @param offBand radii, from inside to out, of the band that erases.
     * @param others the other tracks' rings inside it, for seeing, never for touching.
     */
    data class Rings(val focused: Band, val offBand: ClosedFloatingPointRange<Float>, val others: List<Band>)

    /**
     * Lays out [count] rings inside [outer]: the [focused] one outermost and [focusedShare] of
     * the room, then the off band, then the rest in track order, each [gap] apart, around a
     * [core] left free for the track number.
     */
    fun rings(outer: Float, count: Int, focused: Int, offBand: Float, gap: Float, core: Float, focusedShare: Float = 0.42f): Rings {
        val room = (outer - core).coerceAtLeast(0f)
        val width = if (count <= 1) room - offBand else room * focusedShare
        val edit = Band(focused, (outer - width).coerceAtLeast(core), outer)
        val band = (edit.inner - offBand).coerceAtLeast(core)..edit.inner
        val rest = (0 until count).filter { it != focused }
        if (rest.isEmpty()) return Rings(edit, band, emptyList())
        val top = band.start - gap
        val each = ((top - core - gap * (rest.size - 1)) / rest.size).coerceAtLeast(0f)
        val others = rest.mapIndexed { k, track ->
            val o = top - k * (each + gap)
            Band(track, (o - each).coerceAtLeast(0f), o.coerceAtLeast(0f))
        }
        return Rings(edit, band, others)
    }

    /**
     * What a finger landing at [radius] will do.
     *
     * @param outerTolerance how far outside the ring still counts as on it: the step numbers sit
     *   there, and a finger aimed at a number means its step.
     * @param active whether the step under the finger is on.
     * @param velocityLayer whether the ring shows velocity, the one layer on which drawing adds steps.
     * @param manual whether the track's steps are the user's, not a generator's.
     */
    fun classify(radius: Float, rings: Rings, outerTolerance: Float, active: Boolean, velocityLayer: Boolean, manual: Boolean): Stroke {
        val edit = rings.focused
        return when {
            radius >= edit.inner && radius <= edit.outer + outerTolerance ->
                if (!active && velocityLayer && manual) Stroke.ADD else Stroke.EDIT
            radius >= rings.offBand.start && radius < edit.inner -> if (manual) Stroke.ERASE else Stroke.NONE
            else -> Stroke.NONE
        }
    }
}

/**
 * Two fingers turning on the ring turn the loop: a step per wedge they sweep, clockwise later.
 *
 * Fed the angle of the line between the fingers at each move. Nothing turns until the fingers have
 * turned by a wedge and by at least [COMMIT_DEG], so the small turn every pinch has does not shift
 * a pattern; [committed] then tells the pinch that this gesture is a twist, not a zoom.
 */
class RingTwist(private val sweepDeg: Float) {
    private var last: Float? = null
    private var turned = 0f

    /** Whether the fingers have turned far enough for this gesture to be a twist. */
    var committed = false
        private set

    /** The steps to turn the loop by now: positive clockwise (later), negative anticlockwise. */
    fun turn(angleDeg: Float): Int {
        val previous = last
        last = angleDeg
        if (previous == null || sweepDeg <= 0f) return 0
        var d = angleDeg - previous
        while (d > 180f) d -= 360f
        while (d < -180f) d += 360f
        turned += d
        if (!committed && kotlin.math.abs(turned) < maxOf(sweepDeg, COMMIT_DEG)) return 0
        committed = true
        val steps = (turned / sweepDeg).toInt()
        turned -= steps * sweepDeg
        return steps
    }

    /** Another pair of fingers took over: their angle is where they start from, not a turn. */
    fun regrip() { last = null }

    companion object {
        /** The least turn that counts as a twist, however small a wedge is. */
        const val COMMIT_DEG = 12f
    }
}
