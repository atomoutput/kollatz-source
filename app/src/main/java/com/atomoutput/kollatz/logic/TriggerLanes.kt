package com.atomoutput.kollatz.logic

import com.atomoutput.kollatz.data.TriggerLane
import com.atomoutput.kollatz.data.TriggerLaneStep
import com.atomoutput.kollatz.data.TriggerLaneType
import com.atomoutput.kollatz.data.Track
import kotlin.math.roundToInt

/**
 * Editing a track's trigger lanes: skip, accent and slide, which are on or off per step, and
 * gate, which is a length per step.
 *
 * A track has at most one lane of each kind. A lane exists once something is painted on it, so
 * nothing has to be added first; clearing it removes it. That matters for gate alone: the others
 * do nothing where they are off, but a gate lane replaces every step's own gate while it exists.
 * So a new gate lane starts from the steps' own gates, and painting one step changes that one.
 */
object TriggerLanes {

    /** Whether a lane of [type] is on or off per step, rather than a value. */
    fun binary(type: TriggerLaneType): Boolean = type != TriggerLaneType.GATE

    /** The value painted steps hold, 0 to 127; for an on/off lane, 64 and over is on. */
    fun valueOf(type: TriggerLaneType, step: TriggerLaneStep?): Int = when {
        step == null -> if (binary(type)) 0 else NEUTRAL
        binary(type) -> if (step.active) 127 else 0
        else -> step.value
    }

    /** A gate lane's step when nothing has set it: half the step. */
    const val NEUTRAL = 64

    /**
     * What step [i] of [track] sounds for without a gate lane, as a gate lane value: its first
     * note's gate, or the step's own on a step without notes. A lane gate is at most the step.
     */
    fun ownGate(track: Track, i: Int): Int {
        val step = track.steps.getOrNull(i) ?: return NEUTRAL
        val gate = step.notes.firstOrNull()?.gate ?: step.gateLength
        return (gate.coerceIn(0f, 1f) * 127).roundToInt()
    }

    /**
     * Step [i] of [track]'s lane of [type] as 0..127. Before the lane exists: off for an on/off
     * lane, and for gate the step's own gate, which is what painting the lane first keeps.
     */
    fun valueAt(track: Track, type: TriggerLaneType, i: Int): Int {
        val lane = of(track, type)
        return when {
            lane != null -> valueOf(type, lane.steps.getOrNull(i))
            binary(type) -> 0
            else -> ownGate(track, i)
        }
    }

    /** The lane of [type] on [track], or null if it has none. */
    fun of(track: Track, type: TriggerLaneType): TriggerLane? = track.triggerLanes.firstOrNull { it.type == type }

    /**
     * How many steps a lane of [type] on [track] shows: its own length, or, before it exists,
     * the track's, which is what painting it first gives it.
     */
    fun length(track: Track, type: TriggerLaneType): Int =
        (of(track, type)?.stepCount ?: track.stepCount).coerceIn(1, 64)

    /**
     * [track] with [values] (step to 0..127) painted on its lane of [type], made first if there
     * is none: as long as the track, following it. Steps outside the lane's length are ignored.
     * The same instance when nothing changes.
     */
    fun paint(track: Track, type: TriggerLaneType, values: Map<Int, Int>): Track {
        if (values.isEmpty()) return track
        val existing = of(track, type)
        val lane = existing ?: TriggerLane(
            type = type,
            steps = List(track.stepCount) { if (binary(type)) TriggerLaneStep() else TriggerLaneStep(value = ownGate(track, it)) },
            stepCount = track.stepCount,
            clockDivision = track.clockDivision,
            direction = track.direction,
            isCoupled = true
        )
        val steps = lane.steps.toMutableList()
        while (steps.size < lane.stepCount) steps += TriggerLaneStep()
        for ((i, v) in values) {
            if (i !in 0 until lane.stepCount) continue
            val value = v.coerceIn(0, 127)
            steps[i] = if (binary(type)) steps[i].copy(active = value >= 64) else steps[i].copy(value = value)
        }
        val painted = lane.copy(steps = steps)
        if (painted == existing) return track
        // A lane painted with nothing on is not made: an empty skip, accent or slide lane is no lane.
        if (existing == null && binary(type) && steps.none { it.active }) return track
        val lanes = if (existing == null) track.triggerLanes + painted
            else track.triggerLanes.map { if (it.type == type) painted else it }
        return track.copy(triggerLanes = lanes)
    }

    /** [track] without its lane of [type]; the same instance if it had none. */
    fun clear(track: Track, type: TriggerLaneType): Track =
        if (of(track, type) == null) track else track.copy(triggerLanes = track.triggerLanes.filter { it.type != type })

    /** Every step of an on/off lane flipped; a gate lane mirrored about the middle. */
    fun inverted(track: Track, type: TriggerLaneType): Map<Int, Int> =
        (0 until length(track, type)).associateWith { 127 - valueAt(track, type, it) }

    /** On every [every] steps counting from [from], off between: the whole lane. */
    fun every(track: Track, type: TriggerLaneType, from: Int, every: Int): Map<Int, Int> {
        val n = length(track, type)
        return (0 until n).associateWith { if (((it - from) % every + every) % every == 0) 127 else 0 }
    }
}
