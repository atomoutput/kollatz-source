package com.atomoutput.kollatz.logic

import com.atomoutput.kollatz.data.SequencerStep
import com.atomoutput.kollatz.data.TriggerLane
import com.atomoutput.kollatz.data.Track

/**
 * One-touch edits of a track's whole loop: the full-screen ring's tool keys.
 *
 * Each is a pure function of the track, so it can be tested without the view model and undone as
 * one edit. They change the loop's steps only (and, for reverse, the trigger lanes coupled to them,
 * as a shift does), never its sound, its lanes' own settings or anything past the loop's end.
 */
object RingTools {

    /** The tools, in the order their keys stand. */
    enum class Tool(val word: String) {
        EVERY_2("÷2"), EVERY_3("÷3"), EVERY_4("÷4"), INVERT("invert"), REVERSE("reverse"), DOUBLE("×2")
    }

    /** A loop copied to be pasted on another track, or the same one later: its steps and its length. */
    data class Clip(val steps: List<SequencerStep>, val stepCount: Int)

    fun apply(track: Track, tool: Tool, from: Int): Track = when (tool) {
        Tool.EVERY_2 -> every(track, from, 2)
        Tool.EVERY_3 -> every(track, from, 3)
        Tool.EVERY_4 -> every(track, from, 4)
        Tool.INVERT -> inverted(track)
        Tool.REVERSE -> reversed(track)
        Tool.DOUBLE -> doubled(track)
    }

    /**
     * On every [n]th step counting from [from], off between, across the loop: ÷4 from the first
     * step is four on the floor. A step turned on keeps whatever values it had; one turned off
     * keeps them too, as a tap leaves them, so turning it back on brings them back.
     */
    fun every(track: Track, from: Int, n: Int): Track {
        val count = track.stepCount.coerceIn(1, track.steps.size)
        val start = from.coerceIn(0, count - 1)
        return withLoop(track) { i, step -> step.copy(isActive = ((i - start) % n + n) % n == 0) }
    }

    /** Every step of the loop flipped, on to off and off to on. */
    fun inverted(track: Track): Track = withLoop(track) { _, step -> step.copy(isActive = !step.isActive) }

    /**
     * The loop played backwards: the last step first. Trigger lanes coupled to the steps turn with
     * them (as [GlitchEngine.shiftTriggerLanes] does for a shift), so an accent stays on its note.
     */
    fun reversed(track: Track): Track {
        val count = track.stepCount.coerceIn(1, track.steps.size)
        val steps = track.steps.subList(0, count).reversed() + track.steps.subList(count, track.steps.size)
        return track.copy(steps = steps, triggerLanes = track.triggerLanes.map(::reversedLane))
    }

    private fun reversedLane(lane: TriggerLane): TriggerLane {
        if (!lane.isCoupled) return lane
        val count = lane.stepCount.coerceAtMost(lane.steps.size)
        if (count <= 1) return lane
        return lane.copy(steps = lane.steps.subList(0, count).reversed() + lane.steps.subList(count, lane.steps.size))
    }

    /**
     * The loop twice as long, its second half a copy of the first: room to vary a repeat. Up to the
     * longest loop a track can have; a loop already that long is unchanged.
     */
    fun doubled(track: Track): Track {
        val count = track.stepCount.coerceIn(1, track.steps.size)
        val next = (count * 2).coerceAtMost(track.steps.size)
        if (next == count) return track
        val steps = track.steps.mapIndexed { i, step -> if (i in count until next) track.steps[i - count] else step }
        return track.copy(steps = steps, stepCount = next)
    }

    /** The loop as a [Clip]. */
    fun copy(track: Track): Clip {
        val count = track.stepCount.coerceIn(1, track.steps.size)
        return Clip(track.steps.subList(0, count).toList(), count)
    }

    /** [track] playing [clip]: its steps and its length. Steps past the clip's end are left as they were. */
    fun paste(track: Track, clip: Clip): Track {
        val count = clip.stepCount.coerceIn(1, track.steps.size)
        val steps = track.steps.mapIndexed { i, step -> if (i < count) clip.steps.getOrElse(i) { step } else step }
        return track.copy(steps = steps, stepCount = count)
    }

    private fun withLoop(track: Track, edit: (Int, SequencerStep) -> SequencerStep): Track {
        val count = track.stepCount.coerceIn(1, track.steps.size)
        val steps = track.steps.mapIndexed { i, step -> if (i < count) edit(i, step) else step }
        return if (steps == track.steps) track else track.copy(steps = steps)
    }
}
