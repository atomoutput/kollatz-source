package com.atomoutput.kollatz.logic

import com.atomoutput.kollatz.data.ClipboardEntry
import com.atomoutput.kollatz.data.SequencerStep
import com.atomoutput.kollatz.data.StepNote
import com.atomoutput.kollatz.data.StepSettings
import com.atomoutput.kollatz.data.Track

/**
 * The piano roll's note edits, as functions of one track.
 *
 * A note here is a [StepNote] on a step, keyed `(step index, pitch)` as the roll selects it —
 * a step holds at most one note at each pitch. Its velocity, length, offset and chance are its
 * own; its step's chance, timing, retrig, condition and locks apply to every note on it.
 *
 * These used to be written inline in the view model, where moving a note carried its
 * velocity and its own tie and left the rest behind. A note whose length came from the
 * step's tie arrived shorter, and one moved onto an empty step played with whatever that
 * step had been left holding. Now a note is one value and goes whole, and notes that land
 * on a step with none of their own bring their step's settings with them — see [move].
 *
 * On a Euclidean track the pattern decides which steps play, and a step without notes still
 * plays the track's note with its own settings, so there settings stay where they are.
 */
object NoteEdits {

    /**
     * Add a note at [pitch] to [stepIdx], or take it away if there is one.
     *
     * A note added beside others takes their length when they share one, so a chord stays a
     * chord; otherwise it lasts the step's gate, as the note a step turned on plays.
     */
    fun toggle(track: Track, stepIdx: Int, pitch: Int, velocity: Int = 100): Track {
        val step = track.steps.getOrNull(stepIdx) ?: return track
        val edited = if (step.noteAt(pitch) != null) {
            withoutNote(track, step, pitch)
        } else {
            val length = step.notes.map { it.length }.distinct().singleOrNull()
                ?: StepNote.lengthOf(step.gateLength, 0)
            withNote(track, step, StepNote(pitch, velocity.coerceIn(1, 127), length))
        }
        return track.withStep(stepIdx, edited)
    }

    /** Take [notes] away. Their steps keep their settings, as a step turned off does. */
    fun delete(track: Track, notes: Set<Pair<Int, Int>>): Track {
        if (notes.isEmpty()) return track
        val steps = track.steps.toMutableList()
        for ((s, pitch) in notes) {
            val step = steps.getOrNull(s) ?: continue
            if (step.noteAt(pitch) == null) continue
            steps[s] = withoutNote(track, step, pitch)
        }
        return track.copy(steps = steps)
    }

    /**
     * Move [notes] by [deltaStep] steps and [deltaPitch] semitones.
     *
     * A note goes whole — velocity, length, offset and chance. A step the move empties hands
     * its settings to its notes and is left at the defaults; a note landing on a step with no
     * notes of its own brings those settings along, so a moved phrase plays as it did. A note
     * landing among notes that stay joins their step and plays as it does — there is only one
     * set per step.
     *
     * Destinations are clamped to the track, as the roll clamps the drag that asks for them.
     */
    fun move(track: Track, notes: Set<Pair<Int, Int>>, deltaStep: Int, deltaPitch: Int): Track =
        moveUnits(track, notes, deltaStep * StepNote.STEP, deltaPitch)

    /**
     * [move], by [deltaUnits] 48ths of a step: a note's start moves, and with it the step it
     * belongs to and its offset into that step. A move that would take a note off either end
     * of the track keeps it on the end step, at its own offset.
     */
    fun moveUnits(track: Track, notes: Set<Pair<Int, Int>>, deltaUnits: Int, deltaPitch: Int): Track {
        if (notes.isEmpty() || (deltaUnits == 0 && deltaPitch == 0)) return track
        val lastStep = track.stepCount - 1
        val destinations = notes.associateWith { (s, pitch) ->
            val note = track.steps.getOrNull(s)?.noteAt(pitch)
            val start = s * StepNote.STEP + (note?.offset ?: 0) + deltaUnits
            val step = Math.floorDiv(start, StepNote.STEP)
            val placed = if (step in 0..lastStep) start else step.coerceIn(0, lastStep) * StepNote.STEP + (note?.offset ?: 0)
            placed to (pitch + deltaPitch).coerceIn(0, 127)
        }
        return relocate(track, destinations)
    }

    /**
     * Put each note keyed in [destinations] at a new start — in 48ths of a step from the start
     * of the track — and a new pitch. The note's step is the one its start falls in, its offset
     * the rest; everything else about it goes with it.
     *
     * Every note is lifted before any lands, so notes trading places find each other's places
     * free. A step emptied by the lift hands its settings to its notes and is reset; a note
     * landing on a step with no notes brings those settings; one landing among notes that stay
     * joins them. Nothing travels on a Euclidean track, where a step without notes still plays
     * the track's note with its own settings. Starts outside the track are clamped into it.
     */
    fun relocate(track: Track, destinations: Map<Pair<Int, Int>, Pair<Int, Int>>): Track {
        if (destinations.isEmpty() || track.stepCount <= 0) return track
        val lastUnit = track.stepCount * StepNote.STEP - 1
        val steps = track.steps.toMutableList()
        val travels = !track.euclidean.enabled

        class Lifted(val from: Int, val to: Int, val note: StepNote)

        val lifted = mutableListOf<Lifted>()
        val settingsOf = mutableMapOf<Int, StepSettings>()
        for ((key, dest) in destinations.entries.sortedWith(compareBy({ it.key.first }, { it.key.second }))) {
            val (s, pitch) = key
            val step = steps.getOrNull(s) ?: continue
            val note = step.noteAt(pitch)
            if (s >= track.stepCount || note == null) continue
            settingsOf.getOrPut(s) { StepSettings.of(step) }
            val start = dest.first.coerceIn(0, lastUnit)
            lifted += Lifted(
                from = s,
                to = start / StepNote.STEP,
                note = note.copy(pitch = dest.second.coerceIn(0, 127), offset = start % StepNote.STEP)
            )
            steps[s] = withoutNote(track, step, pitch)
        }
        if (travels) {
            for (s in settingsOf.keys) {
                if (steps[s].notes.isEmpty()) steps[s] = StepSettings.DEFAULT.applyTo(steps[s])
            }
        }
        for (l in lifted) {
            var dest = steps[l.to]
            if (travels && dest.notes.isEmpty()) dest = settingsOf.getValue(l.from).applyTo(dest)
            steps[l.to] = withNote(track, dest, l.note)
        }
        return track.copy(steps = steps)
    }

    /**
     * Put [note] on [stepIdx], in place of any note already at its pitch there. For drawing a
     * note of a chosen length and position rather than toggling one of the default length.
     */
    fun add(track: Track, stepIdx: Int, note: StepNote): Track {
        val step = track.steps.getOrNull(stepIdx) ?: return track
        if (stepIdx >= track.stepCount) return track
        return track.withStep(stepIdx, withNote(track, step, note))
    }

    /**
     * [stepIdx] with the note it plays written out: for a step that plays with no note of its own,
     * which plays the track's note. The roll shows such a step with that note, and editing it — or
     * putting a second note beside it — has to start from it, or the note heard would vanish. Only
     * for a step that plays; one with notes is returned as it is.
     */
    fun materialize(track: Track, stepIdx: Int): Track {
        val step = track.steps.getOrNull(stepIdx) ?: return track
        if (step.notes.isNotEmpty() || stepIdx >= track.stepCount) return track
        return track.withStep(stepIdx, step.copy(notes = listOf(step.fallbackNote(track.genericConfig.noteNumber))))
    }

    /** Apply [transform] to each note keyed in [notes], where it is. */
    fun edit(track: Track, notes: Collection<Pair<Int, Int>>, transform: (StepNote) -> StepNote): Track {
        if (notes.isEmpty()) return track
        val steps = track.steps.toMutableList()
        for ((s, pitches) in notes.groupBy({ it.first }, { it.second })) {
            val step = steps.getOrNull(s) ?: continue
            steps[s] = step.copy(notes = step.notes.map { if (it.pitch in pitches) transform(it) else it })
        }
        return track.copy(steps = steps)
    }

    /** [notes] as clipboard entries, placed relative to the earliest step and lowest pitch. */
    fun copy(track: Track, notes: Set<Pair<Int, Int>>): List<ClipboardEntry> {
        if (notes.isEmpty()) return emptyList()
        val minStep = notes.minOf { it.first }
        val minNote = notes.minOf { it.second }
        return notes.sortedWith(compareBy({ it.first }, { it.second })).mapNotNull { (s, pitch) ->
            val step = track.steps.getOrNull(s) ?: return@mapNotNull null
            val note = step.noteAt(pitch) ?: return@mapNotNull null
            ClipboardEntry(
                relStep = s - minStep,
                relNote = pitch - minNote,
                note = note,
                settings = StepSettings.of(step)
            )
        }
    }

    /**
     * Place [clipboard] with its earliest step at [anchorStep] and its lowest pitch at
     * [anchorNote]. Notes that would fall past the end of the track are dropped.
     *
     * As with [move], each note goes whole, and notes pasted onto a step with no notes bring
     * the settings of the step they were copied from.
     */
    fun paste(track: Track, clipboard: List<ClipboardEntry>, anchorStep: Int, anchorNote: Int): Track {
        if (clipboard.isEmpty()) return track
        val steps = track.steps.toMutableList()
        val travels = !track.euclidean.enabled
        for (entry in clipboard) {
            val s = anchorStep + entry.relStep
            if (s !in 0 until track.stepCount || s !in steps.indices) continue
            var dest = steps[s]
            if (travels && dest.notes.isEmpty()) dest = entry.settings.applyTo(dest)
            val pitch = (anchorNote + entry.relNote).coerceIn(0, 127)
            steps[s] = withNote(track, dest, entry.note.copy(pitch = pitch))
        }
        return track.copy(steps = steps)
    }

    /**
     * How many notes share a step with [notes] without being among them: the notes a step
     * setting changes besides the ones selected.
     */
    fun bystanders(track: Track, notes: Set<Pair<Int, Int>>): Int =
        notes.mapTo(HashSet()) { it.first }.sumOf { s ->
            track.steps.getOrNull(s)?.notes?.count { (s to it.pitch) !in notes } ?: 0
        }

    /** [step] with [note] on it, in place of any note already at its pitch. */
    private fun withNote(track: Track, step: SequencerStep, note: StepNote): SequencerStep {
        val at = step.notes.indexOfFirst { it.pitch == note.pitch }
        return step.copy(
            notes = if (at >= 0) step.notes.toMutableList().also { it[at] = note } else step.notes + note,
            isActive = if (track.euclidean.enabled) step.isActive else true
        )
    }

    private fun withoutNote(track: Track, step: SequencerStep, pitch: Int): SequencerStep {
        val notes = step.notes.filterNot { it.pitch == pitch }
        return step.copy(
            notes = notes,
            isActive = if (track.euclidean.enabled) step.isActive else notes.isNotEmpty()
        )
    }

    private fun Track.withStep(index: Int, step: SequencerStep): Track =
        copy(steps = steps.toMutableList().also { it[index] = step })
}
