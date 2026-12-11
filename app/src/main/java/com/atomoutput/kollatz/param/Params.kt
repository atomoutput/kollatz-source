package com.atomoutput.kollatz.param

import com.atomoutput.kollatz.data.ClockDivision
import com.atomoutput.kollatz.data.CompositionEngineType
import com.atomoutput.kollatz.data.GlitchPatch
import com.atomoutput.kollatz.data.PlayDirection
import com.atomoutput.kollatz.data.ScalePreset
import com.atomoutput.kollatz.data.SequencerStep
import com.atomoutput.kollatz.data.StepCondition
import com.atomoutput.kollatz.data.Track
import com.atomoutput.kollatz.logic.CircularLengthEdit
import kotlin.math.abs

/**
 * The catalogue: every parameter the frame can show, each described once.
 *
 * This holds what the first frame needs: the loop page, the step values the ring edits as
 * layers, and the tempo page. Each page adds its parameters here as it lands, so a parameter
 * never exists in the interface without a name, a range, a default and an undoable write.
 *
 * Writes mirror the view model's setters for the same fields, clamps included, with one
 * deliberate difference: every write here is undoable (see [ParamSpec]), where several of
 * those setters record nothing.
 */
object Params {

    // ---- loop: the track as a loop -------------------------------------------------------

    /** Same edit as the ring's length handle, so the two can never disagree. */
    val TRACK_LENGTH = trackParam("track.length", "length", Domain.Whole(1, 64, 16),
        read = { it.stepCount.toFloat() },
        write = { t, v -> CircularLengthEdit.apply(t, v.toInt()) })

    /** Rate and feel together: the model holds them as one [ClockDivision]. */
    val TRACK_DIVISION = trackParam("track.division", "rate",
        Domain.Choice(ClockDivision.entries.map { it.label }, ClockDivision.SIXTEENTH.ordinal),
        read = { it.clockDivision.ordinal.toFloat() },
        write = { t, v -> t.copy(clockDivision = ClockDivision.entries[v.toInt()]) })

    val TRACK_DIRECTION = trackParam("track.direction", "direction",
        Domain.Choice(PlayDirection.entries.map { it.name.lowercase() }),
        read = { it.direction.ordinal.toFloat() },
        write = { t, v -> t.copy(direction = PlayDirection.entries[v.toInt()]) })

    /** 0–63, as every setter clamps it; the model's "0-15" comment predates 64 steps. */
    val TRACK_OFFSET = trackParam("track.offset", "offset", Domain.Whole(0, 63, 0, signed = true),
        read = { it.offset.toFloat() },
        write = { t, v -> t.copy(offset = v.toInt()) })

    val TRACK_SWING = trackParam("track.swing", "swing", Domain.Whole(50, 100, 50), unit = "%",
        read = { it.swing.toFloat() },
        write = { t, v -> t.copy(swing = v.toInt()) })

    /** How much of the Euclidean pattern is masked out: an amount, not a set of steps. */
    val TRACK_MASK = trackParam("track.mask", "mask", Domain.Whole(0, 100, 0), unit = "%",
        read = { it.probabilityMask.toFloat() },
        write = { t, v -> t.copy(probabilityMask = v.toInt()) })

    val TRACK_HOLD_ACROSS_LOOP = trackParam("track.holdAcrossLoop", "loop ties", onOff(),
        read = { if (it.holdAcrossLoop) 1f else 0f },
        write = { t, v -> t.copy(holdAcrossLoop = v >= 1f) })

    // ---- step: what the ring's layers edit ----------------------------------------------

    /** Every note on the step follows, as the grid's velocity bar always has. */
    val STEP_VELOCITY = stepParam("step.velocity", "velocity", Domain.Whole(1, 127, 100, digits = 3),
        engineLocked = true,
        read = { it.velocity.toFloat() },
        write = { s, v -> s.withVelocity(v.toInt()) })

    val STEP_CHANCE = stepParam("step.chance", "chance", Domain.Continuous(0f, 1f, 1f, shown = 100f), unit = "%",
        read = { it.probability },
        write = { s, v -> s.copy(probability = v) })

    /** A percentage of the track's step, early or late. */
    val STEP_TIMING = stepParam("step.timing", "timing", Domain.Whole(-50, 50, 0, signed = true), unit = "%",
        read = { it.microTiming.toFloat() },
        write = { s, v -> s.copy(microTiming = v.toInt()) })

    val STEP_RETRIG = stepParam("step.retrig", "retrig", Domain.Whole(1, 8, 1),
        read = { it.retrigCount.toFloat() },
        write = { s, v -> s.copy(retrigCount = v.toInt()) })

    val STEP_CONDITION = stepParam("step.condition", "condition",
        Domain.Choice(StepCondition.entries.map { it.label.lowercase() }),
        read = { it.condition.ordinal.toFloat() },
        write = { s, v -> s.copy(condition = StepCondition.entries[v.toInt()]) })

    /** The step's gate and every note's, as a proportion of the step. */
    val STEP_GATE = stepParam("step.gate", "gate", Domain.Continuous(0.1f, 2f, 1f, shown = 100f), unit = "%",
        engineLocked = true,
        read = { it.gateLength },
        write = { s, v -> s.withGate(v) })

    /**
     * Whole steps every note on the step is held past its own. A step without notes has
     * nothing to hold, so it reads 0 and a write leaves it alone.
     */
    val STEP_TIE = stepParam("step.tie", "tie", Domain.Whole(0, 63, 0),
        engineLocked = true,
        read = { s -> (s.notes.maxOfOrNull { it.tie } ?: 0).toFloat() },
        write = { s, v -> s.copy(notes = s.notes.map { it.withTie(v.toInt()) }) })

    // ---- tempo: the project's clock ------------------------------------------------------

    val PATCH_BPM = patchParam("patch.bpm", "tempo", Domain.Whole(40, 300, 120, digits = 3), unit = "bpm",
        read = { it.bpm.toFloat() },
        write = { p, v -> p.copy(bpm = v.toInt()) })

    /** The multipliers the app offers. A file may hold another; it reads as the nearest. */
    private val SPEEDS = listOf(0.25f, 0.5f, 0.75f, 1f, 1.5f, 2f)

    val PATCH_SPEED = patchParam("patch.speed", "speed",
        Domain.Choice(listOf("×0.25", "×0.5", "×0.75", "×1", "×1.5", "×2"), SPEEDS.indexOf(1f)),
        read = { p -> SPEEDS.indices.minBy { abs(SPEEDS[it] - p.speedMultiplier) }.toFloat() },
        write = { p, v -> p.copy(speedMultiplier = SPEEDS[v.toInt()], isHalfTime = false) })

    val PATCH_SWING = patchParam("patch.swing", "master swing", Domain.Whole(50, 100, 50), unit = "%",
        read = { it.masterSwing.toFloat() },
        write = { p, v -> p.copy(masterSwing = v.toInt()) })

    val PATCH_SCATTER = patchParam("patch.scatter", "scatter", Domain.Whole(0, 100, 0), unit = "%",
        read = { it.paramScatter.toFloat() },
        write = { p, v -> p.copy(paramScatter = v.toInt()) })

    val PATCH_ROOT = patchParam("patch.root", "root",
        Domain.Choice(listOf("c", "c#", "d", "d#", "e", "f", "f#", "g", "g#", "a", "a#", "b")),
        read = { it.scaleConfig.rootNote.toFloat() },
        write = { p, v -> p.copy(scaleConfig = p.scaleConfig.copy(rootNote = v.toInt())) })

    /** Choosing a scale also chooses its notes, as the scale menu always has. */
    val PATCH_SCALE = patchParam("patch.scale", "scale",
        Domain.Choice(ScalePreset.entries.map { it.label.lowercase() }),
        read = { it.scaleConfig.scalePreset.ordinal.toFloat() },
        write = { p, v ->
            val preset = ScalePreset.entries[v.toInt()]
            p.copy(scaleConfig = p.scaleConfig.copy(scalePreset = preset, includedSemitones = preset.intervals))
        })

    // ---- the catalogue -------------------------------------------------------------------

    /** The loop, step and tempo parameters above: what the first frame was built with. */
    private val core: List<ParamSpec> = listOf(
        TRACK_LENGTH, TRACK_DIVISION, TRACK_DIRECTION, TRACK_OFFSET, TRACK_SWING, TRACK_MASK,
        TRACK_HOLD_ACROSS_LOOP,
        STEP_VELOCITY, STEP_CHANCE, STEP_TIMING, STEP_RETRIG, STEP_CONDITION, STEP_GATE, STEP_TIE,
        PATCH_BPM, PATCH_SPEED, PATCH_SWING, PATCH_SCATTER, PATCH_ROOT, PATCH_SCALE
    )

    val all: List<ParamSpec> by lazy { core + NoteParams.all + HeadParams.all + LockParams.all + VoiceLockParams.all + LaneParams.all + TrigParams.all + VaryParams.all +
        VoiceParams.all + MidiParams.all + MixParams.all + PlayParams.all + SetupParams.all + RollParams.all }

    private val byId: Map<ParamId, ParamSpec> by lazy { all.associateBy { it.id } }

    operator fun get(id: ParamId): ParamSpec? = byId[id]
}
