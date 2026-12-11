package com.atomoutput.kollatz.param

import com.atomoutput.kollatz.data.CompositionEngineType
import com.atomoutput.kollatz.data.StepNote
import kotlin.math.roundToInt

/**
 * One note on the roll: the pattern › roll page's bank. Addressed by step and pitch, so a chord's
 * notes are edited one at a time. Refused on a track an engine writes, which reprints its notes
 * every bar, as the roll's own edits are.
 */
object RollParams {

    private fun note(
        key: String, name: String, domain: Domain, unit: String = "",
        read: (StepNote) -> Float,
        write: (StepNote, Float) -> StepNote
    ) = ParamSpec(ParamId(key), name, ParamScope.NOTE, domain, unit,
        read = { p, a -> p.tracks.getOrNull(a.track)?.steps?.getOrNull(a.step)?.noteAt(a.index)?.let(read) },
        write = { p, a, v ->
            p.withTrack(a.track) { track ->
                if (track.compositionConfig.engine != CompositionEngineType.NONE) return@withTrack track
                val step = track.steps.getOrNull(a.step) ?: return@withTrack track
                val old = step.noteAt(a.index) ?: return@withTrack track
                val new = write(old, v)
                if (new == old) track
                else track.copy(steps = track.steps.toMutableList().also {
                    it[a.step] = step.copy(notes = step.notes.map { n -> if (n.pitch == a.index) new else n })
                })
            }
        })

    private const val QUARTER = StepNote.STEP / 4

    val VELOCITY = note("note.velocity", "velocity", Domain.Whole(1, 127, 100, digits = 3),
        read = { it.velocity.toFloat() }, write = { n, v -> n.copy(velocity = v.toInt()) })

    /** How long it sounds, in quarter steps, shown in steps: 1.00 is one step. */
    val LENGTH = note("note.length", "length", Domain.Whole(1, 256, 4, per = 4), "steps",
        read = { (it.length.toFloat() / QUARTER).roundToInt().coerceAtLeast(1).toFloat() },
        write = { n, v -> if ((n.length.toFloat() / QUARTER).roundToInt() == v.toInt()) n else n.copy(length = v.toInt() * QUARTER) })

    /** How late in its step it starts, in 48ths of a step, shown as a part of the step. */
    val OFFSET = note("note.offset", "offset", Domain.Whole(0, StepNote.STEP - 1, 0, per = StepNote.STEP),
        read = { it.offset.toFloat() }, write = { n, v -> n.copy(offset = v.toInt()) })

    val CHANCE = note("note.chance", "chance", Domain.Continuous(0f, 1f, 1f, shown = 100f), "%",
        read = { it.chance }, write = { n, v -> n.copy(chance = v) })

    val all: List<ParamSpec> = listOf(VELOCITY, LENGTH, OFFSET, CHANCE)
}
