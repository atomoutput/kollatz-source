package com.atomoutput.kollatz.data

import com.atomoutput.kollatz.logic.NoteEdits
import com.atomoutput.kollatz.param.NoteParams
import com.atomoutput.kollatz.param.ParamAddress

/**
 * What the library holds before anything has been saved: a handful of patterns and kits to start
 * from, so a first session opens on something that plays rather than on an empty list.
 *
 * Built in code rather than shipped as files. A preset is a whole project, a third of a megabyte
 * of JSON, and almost all of it defaults; these few lines say what each pattern is, and they go
 * through the app's own edits (a note added as the roll adds one, a Euclidean track printed as its
 * pulses key prints it), so they cannot describe something the app would not make itself.
 *
 * Written into the library once, by [PresetRepository.seedFactory], under [VERSION]: a pattern the
 * user deletes stays deleted, and one they have replaced under the same name is left alone.
 */
object FactoryContent {

    /** Raise when the content changes, so it is written again; files already there are kept. */
    const val VERSION = 1

    private const val KICK = 0
    private const val SNARE = 1
    private const val CLOSED = 2
    private const val OPEN = 3
    private const val CLAP = 4
    private const val TOM = 5
    private const val RIM = 6
    private const val CYMBAL = 7

    /** The patterns, each on the starter kit (see [InternalParts.STARTER_KIT]). */
    fun presets(): List<GlitchPatch> = listOf(
        pattern("four to the floor", 124) {
            hits(KICK, 0, 4, 8, 12)
            hits(CLAP, 4, 12)
            hits(CLOSED, *(0 until 16).toList().toIntArray(), velocity = { if (it % 2 == 0) 70 else 100 })
            hits(OPEN, 2, 6, 10, 14, velocity = { 90 })
            hits(CYMBAL, 0, velocity = { 80 })
            condition(CYMBAL, 0, StepCondition.PLAY_1_OF_4)
        },
        pattern("break", 96) {
            hits(KICK, 0, 2, 10)
            hits(SNARE, 4, 12)
            hits(SNARE, 7, 9, 15, velocity = { 45 })
            hits(CLOSED, 0, 2, 4, 6, 8, 10, 12, 14)
            hits(OPEN, 14, velocity = { 85 })
            chance(SNARE, 15, 0.5f)
        },
        pattern("electro", 128) {
            hits(KICK, 0, 6, 10)
            hits(SNARE, 4, 12)
            hits(CLAP, 12, velocity = { 90 })
            hits(CLOSED, *(0 until 16).toList().toIntArray(), velocity = { if (it % 4 == 2) 110 else 75 })
            hits(RIM, 3, 11, velocity = { 80 })
            hits(TOM, 14, 15, velocity = { 90 })
        },
        pattern("half time", 140) {
            hits(KICK, 0, 10)
            hits(SNARE, 8)
            hits(CLOSED, 0, 2, 4, 6, 8, 10, 12, 14)
            hits(CLOSED, 7, 15, velocity = { 70 })
            retrig(CLOSED, 15, 3)
            hits(RIM, 13, velocity = { 70 })
        },
        // Patterning's strength: every track its own length, so the loop never quite repeats.
        pattern("polymeter", 118) {
            hits(KICK, 0, 4, 8, 12)
            length(CLOSED, 12); hits(CLOSED, 0, 2, 5, 8, 10)
            length(RIM, 7); hits(RIM, 0, 3, 5)
            length(TOM, 5); hits(TOM, 0, 3, velocity = { 85 })
            hits(CLAP, 4, 12)
            length(OPEN, 9); hits(OPEN, 4, velocity = { 80 })
        },
        // Printed by the Euclidean writer, so each track is still a Euclid on the notes page.
        pattern("euclid", 112) {
            euclid(KICK, 16, 4)
            euclid(SNARE, 16, 2, rotation = 4)
            euclid(CLOSED, 16, 11)
            euclid(RIM, 16, 5, rotation = 2)
            euclid(TOM, 12, 3, rotation = 1)
            euclid(CLAP, 16, 3, rotation = 6)
        }
    )

    /** Kits: the starter kit, and the same eight places played by each family alone. */
    fun kits(): List<DrumKit> = listOf(
        kit("analog", InternalParts.STARTER_KIT, choke = InternalParts.STARTER_HATS),
        kit("fm", listOf(DrumMachine.FM_KICK, DrumMachine.FM_SNARE, DrumMachine.FM_HAT, DrumMachine.FM_CYMBAL,
            DrumMachine.FM_CLAP, DrumMachine.FM_TOM, DrumMachine.FM_RIM, DrumMachine.FM_BELL)),
        kit("modal", listOf(DrumMachine.MODAL_KICK, DrumMachine.MODAL_SNARE, DrumMachine.MODAL_HAT, DrumMachine.MODAL_RIDE,
            DrumMachine.MODAL_SHAKER, DrumMachine.MODAL_TOM, DrumMachine.MODAL_RIM, DrumMachine.MODAL_CRASH)),
        kit("mixed", listOf(DrumMachine.ANALOG_KICK, DrumMachine.FM_SNARE, DrumMachine.ANALOG_CLOSED_HAT, DrumMachine.MODAL_RIDE,
            DrumMachine.ANALOG_CLAP, DrumMachine.MODAL_TOM, DrumMachine.FM_RIM, DrumMachine.MODAL_CRASH))
    )

    /** A kit of [machines] on channels 1-8; the channels in [choke] share choke group 1, and only they. */
    private fun kit(name: String, machines: List<DrumMachine>, choke: Set<Int> = emptySet()): DrumKit {
        val base = GlitchPatch.starter()
        val parts = base.internalParts.copy(perChannel = base.internalParts.perChannel.mapIndexed { ch, part ->
            (machines.getOrNull(ch)?.let(part::withMachine) ?: part).copy(chokeGroup = if (ch in choke) 1 else 0)
        })
        return base.copy(internalParts = parts).captureKit(name)
    }

    private fun pattern(name: String, bpm: Int, build: Builder.() -> Unit): GlitchPatch =
        Builder(GlitchPatch.starter().copy(name = name, bpm = bpm)).apply(build).patch

    /** Writes one pattern, a track at a time, through the same edits the panel makes. */
    private class Builder(var patch: GlitchPatch) {

        private fun edit(track: Int, transform: (Track) -> Track) {
            val t = patch.tracks.getOrNull(track) ?: return
            patch = patch.copy(tracks = patch.tracks.toMutableList().also { it[track] = transform(t) })
        }

        private fun step(track: Int, index: Int, transform: (SequencerStep) -> SequencerStep) = edit(track) { t ->
            val s = t.steps.getOrNull(index) ?: return@edit t
            t.copy(steps = t.steps.toMutableList().also { it[index] = transform(s) })
        }

        /** Hits on [steps], at [velocity] (by step index), each its track's own note. */
        fun hits(track: Int, vararg steps: Int, velocity: (Int) -> Int = { 100 }) {
            for (s in steps) {
                val v = velocity(s).coerceIn(1, 127)
                edit(track) { t -> NoteEdits.add(t, s, StepNote(t.genericConfig.noteNumber, v, StepNote.STEP)) }
                step(track, s) { it.copy(velocity = v) }
            }
        }

        fun length(track: Int, steps: Int) = edit(track) { it.copy(stepCount = steps) }

        fun condition(track: Int, index: Int, condition: StepCondition) = step(track, index) { it.copy(condition = condition) }

        fun chance(track: Int, index: Int, chance: Float) = step(track, index) { it.copy(probability = chance) }

        fun retrig(track: Int, index: Int, count: Int) = step(track, index) { it.copy(retrigCount = count, retrigDecay = 30) }

        fun euclid(track: Int, steps: Int, pulses: Int, rotation: Int = 0) {
            edit(track) { it.copy(euclidean = EuclideanSettings(enabled = true, steps = steps, pulses = 0, rotation = rotation)) }
            patch = NoteParams.EUCLID_PULSES.set(patch, ParamAddress(NoteParams.EUCLID_PULSES.id, track), pulses.toFloat())
        }
    }
}
