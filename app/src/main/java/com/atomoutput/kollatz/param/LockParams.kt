package com.atomoutput.kollatz.param

import com.atomoutput.kollatz.data.DrumMachine
import com.atomoutput.kollatz.data.EngineParam
import com.atomoutput.kollatz.data.GlitchPatch
import com.atomoutput.kollatz.data.MotionLock
import com.atomoutput.kollatz.data.RateMode
import com.atomoutput.kollatz.data.VoiceBody
import com.atomoutput.kollatz.data.internalChannelForTrack
import com.atomoutput.kollatz.data.machineAt
import com.atomoutput.kollatz.logic.GridLens
import com.atomoutput.kollatz.logic.LockTarget
import com.atomoutput.kollatz.logic.StepLens
import kotlin.math.roundToInt

/**
 * A step's locks: the step page's lock sub-pages.
 *
 * A family rather than a list, because what can be locked belongs to the track: its own CC
 * sliders. Lock *n* is the track's
 * *n*-th lock target, named after it, read and written through [StepLens] exactly as the grid's
 * lock lens is. A step that does not lock it reads "—"; dragging up from there locks it, and
 * the hold ring's "default" unlocks it, because a lock's default is not being locked.
 */
object LockParams {

    /** As many as a track can have sliders. */
    const val COUNT = 16

    fun targets(patch: GlitchPatch, track: Int): List<LockTarget> =
        patch.tracks.getOrNull(track)?.let { StepLens.lockTargets(it) } ?: emptyList()

    private fun lock(n: Int) = ParamSpec(
        ParamId("step.lock.$n"), "lock ${n + 1}", ParamScope.STEP,
        Domain.Whole(-1, 127, -1, digits = 3, offLabel = "—"),
        labelOf = { p, a -> targets(p, a.track).getOrNull(n)?.label?.lowercase() },
        read = { p, a ->
            val target = targets(p, a.track).getOrNull(n) ?: return@ParamSpec null
            val track = p.tracks[a.track]
            val step = track.steps.getOrNull(a.step) ?: return@ParamSpec null
            if (!StepLens.isLocked(step, target)) -1f
            else StepLens.value(GridLens.LOCK, step, track, target)?.let { (it * 127).roundToInt().toFloat() } ?: -1f
        },
        write = { p, a, v ->
            val target = targets(p, a.track).getOrNull(n) ?: return@ParamSpec p
            p.withTrack(a.track) { track ->
                val step = track.steps.getOrNull(a.step) ?: return@withTrack track
                val next = when {
                    v < 0f && !StepLens.isLocked(step, target) -> step
                    v < 0f -> StepLens.clear(GridLens.LOCK, step, track, target)
                    else -> StepLens.apply(GridLens.LOCK, step, v / 127f, track, target)
                }
                if (next == step) track else track.copy(steps = track.steps.toMutableList().also { it[a.step] = next })
            }
        }
    )

    val all: List<ParamSpec> = List(COUNT, ::lock)

    /** Which of the track's slider locks [id] is, or null for anything else. */
    fun indexOf(id: ParamId): Int? =
        id.key.removePrefix("step.lock.").takeIf { it != id.key }?.toIntOrNull()?.takeIf { it in 0 until COUNT }
}

/**
 * A step's locks on the internal voice: the step page's voice sub-pages, shown for a track the
 * internal voice plays. Each sets one of the engine's parameters for the step's own note, as a
 * slider lock sets a CC for MIDI gear, and the next step without it puts the part back.
 *
 * Values are the engine's 0..127 control values, the resolution its CC block takes, rather than the
 * voice page's units: the engine owns how a control maps to hertz or seconds. Named as the voice
 * pages name the same settings. "—" is not locked; dragging up from there locks; "default" unlocks.
 */
object VoiceLockParams {

    /** What can be locked, in the order the step page lists it: waveform, contour, character, body and mix. */
    val TARGETS: List<Pair<String, Int>> = listOf(
        "rate" to EngineParam.RATE, "v-drift" to EngineParam.VALUE_DRIFT, "d-drift" to EngineParam.DURATION_DRIFT,
        "gravity" to EngineParam.GRAVITY, "law" to EngineParam.DISTRIBUTION, "source" to EngineParam.SOURCE,
        "length" to EngineParam.AMP_RATE, "contour drift" to EngineParam.AMP_VALUE_DRIFT,
        "fold" to EngineParam.FOLD, "decimate" to EngineParam.DECIMATE, "process" to EngineParam.WAVESET_MODE,
        "amount" to EngineParam.WAVESET_AMOUNT, "process mix" to EngineParam.WAVESET_MIX,
        "mod rate" to EngineParam.MOD_RATE, "mod depth" to EngineParam.MOD_DEPTH, "level" to EngineParam.LEVEL,
        // "body" in front: a machine's own decay locks two pages on, and both cannot be "decay".
        "body" to EngineParam.BODY, "body tune" to EngineParam.BODY_TUNE, "body decay" to EngineParam.BODY_DECAY,
        "body damp" to EngineParam.BODY_DAMP, "body mix" to EngineParam.BODY_MIX,
        "pan" to EngineParam.PAN, "space send" to EngineParam.SEND, "echo send" to EngineParam.ECHO
    )

    /**
     * The key a lock's cell is stored under, from its name — except where the name changed after the
     * key was written: the space's send was "send" until the echo came, and a learnt control may
     * still name `step.voice.send`.
     */
    private fun keyOf(name: String): String = "step.voice." + if (name == "space send") "send" else name.replace(' ', '.')

    private fun lock(
        name: String, param: Int,
        labelOf: ((GlitchPatch, ParamAddress) -> String?)? = null,
        exists: (GlitchPatch, ParamAddress) -> Boolean = { _, _ -> true }
    ) = ParamSpec(
        ParamId(keyOf(name)), name, ParamScope.STEP,
        Domain.Whole(-1, 127, -1, digits = 3, offLabel = "—"),
        labelOf = labelOf,
        read = { p, a ->
            if (!exists(p, a)) null
            else p.tracks.getOrNull(a.track)?.steps?.getOrNull(a.step)?.let { (it.motionLock?.voiceOverrides?.get(param) ?: -1).toFloat() }
        },
        write = { p, a, v ->
            p.withTrack(a.track) { track ->
                val step = track.steps.getOrNull(a.step) ?: return@withTrack track
                val lock = step.motionLock ?: MotionLock()
                val before = lock.voiceOverrides ?: emptyMap()
                val after = if (v < 0f) before - param else before + (param to v.roundToInt().coerceIn(0, 127))
                val next = lock.copy(voiceOverrides = after.ifEmpty { null }).takeUnless { it == MotionLock() }
                if (next == step.motionLock) track
                else track.copy(steps = track.steps.toMutableList().also { it[a.step] = step.copy(motionLock = next) })
            }
        }
    )

    /**
     * Locks a drum machine leaves unheard on the step it plays (docs/drum-machines.md M2): the
     * source and the contour's, which it replaces. The rate is the machine's detune in PITCH and
     * stays; in FREE it is only heard by a bank body, which reads Walk A beside a machine.
     */
    private val UNHEARD_BESIDE_A_MACHINE = setOf(EngineParam.SOURCE, EngineParam.AMP_RATE, EngineParam.AMP_VALUE_DRIFT)

    private fun heard(param: Int): (GlitchPatch, ParamAddress) -> Boolean = when (param) {
        in UNHEARD_BESIDE_A_MACHINE -> { p, a -> p.machineAt(a.track, a.step) == DrumMachine.NONE }
        EngineParam.RATE -> { p, a ->
            p.machineAt(a.track, a.step) == DrumMachine.NONE ||
                p.internalParts.forChannel(internalChannelForTrack(a.track, p.tracks)).let {
                    it.rateMode == RateMode.PITCH || it.body == VoiceBody.BANK
                }
        }
        else -> { _, _ -> true }
    }

    /**
     * Which drum machine plays the step (docs/drum-machines.md M3): the lock that makes one track a
     * kit. Named, not numbered: "—" is not locked, then none and every machine. Stored as the CC 115
     * value in the middle of the machine's zone, which is what the engine is sent.
     */
    val MACHINE: ParamSpec = ParamSpec(
        ParamId("step.voice.machine"), "machine", ParamScope.STEP,
        Domain.Choice(listOf("—") + DrumMachine.entries.map { it.label }),
        read = { p, a ->
            p.tracks.getOrNull(a.track)?.steps?.getOrNull(a.step)?.let { step ->
                step.motionLock?.voiceOverrides?.get(EngineParam.MACHINE)?.let { DrumMachine.fromCc(it).ordinal + 1f } ?: 0f
            }
        },
        write = { p, a, v ->
            p.withTrack(a.track) { track ->
                val step = track.steps.getOrNull(a.step) ?: return@withTrack track
                val lock = step.motionLock ?: MotionLock()
                val before = lock.voiceOverrides ?: emptyMap()
                val chosen = v.roundToInt() - 1
                val after = if (chosen < 0) before - EngineParam.MACHINE
                    else before + (EngineParam.MACHINE to DrumMachine.ccValue(DrumMachine.entries[chosen]))
                val next = lock.copy(voiceOverrides = after.ifEmpty { null }).takeUnless { it == MotionLock() }
                if (next == step.motionLock) track
                else track.copy(steps = track.steps.toMutableList().also { it[a.step] = step.copy(motionLock = next) })
            }
        }
    )

    /**
     * The eight machine controls, named as the step's machine names them: its own machine lock's,
     * or else its track's, so a snare locked onto a kick track offers a snare's controls. Absent
     * where the step plays no machine, and for a control its machine does not have: a lock there
     * would do nothing.
     */
    val MACHINE_CONTROLS: List<ParamSpec> = List(DrumMachine.CONTROLS) { i ->
        lock("m${i + 1}", EngineParam.MACHINE_0 + i,
            labelOf = { p, a -> p.machineAt(a.track, a.step).controls[i] },
            exists = { p, a -> p.machineAt(a.track, a.step).controls[i] != null })
    }

    /** On a machine track, Walk A's drift controls say how the machine varies (docs/drum-machines.md M6). */
    private val MACHINE_NAMES = mapOf(
        EngineParam.VALUE_DRIFT to "vary", EngineParam.DURATION_DRIFT to "pitch vary", EngineParam.GRAVITY to "home"
    )

    /** The engine parameter each voice lock cell sets, by the cell's id. */
    private val engineParams: Map<ParamId, Int> by lazy {
        TARGETS.associate { (name, param) -> ParamId(keyOf(name)) to param } +
            (MACHINE.id to EngineParam.MACHINE) +
            List(DrumMachine.CONTROLS) { i -> ParamId("step.voice.m${i + 1}") to EngineParam.MACHINE_0 + i }
    }

    /** The engine parameter the voice lock cell [id] sets, or null for anything else. */
    fun engineParamOf(id: ParamId): Int? = engineParams[id]

    val all: List<ParamSpec> = TARGETS.map { (name, param) ->
        val renamed = MACHINE_NAMES[param]
        if (renamed == null) lock(name, param, exists = heard(param))
        else lock(name, param, labelOf = { p, a -> if (p.machineAt(a.track, a.step) != DrumMachine.NONE) renamed else null })
    } + MACHINE + MACHINE_CONTROLS

    /**
     * [all] as the step page shows it, a sub-page each: the source and its contour; character and
     * the modulator; what the part is (its machine, its body); the machine's eight controls; and the
     * mix — level, pan and both sends, the dub throw's page.
     */
    val pages: List<List<ParamSpec>> by lazy {
        val byParam = all.associateBy { engineParamOf(it.id) }
        fun of(vararg params: Int) = params.map { byParam.getValue(it) }
        listOf(
            of(EngineParam.RATE, EngineParam.VALUE_DRIFT, EngineParam.DURATION_DRIFT, EngineParam.GRAVITY,
                EngineParam.DISTRIBUTION, EngineParam.SOURCE, EngineParam.AMP_RATE, EngineParam.AMP_VALUE_DRIFT),
            of(EngineParam.FOLD, EngineParam.DECIMATE, EngineParam.WAVESET_MODE, EngineParam.WAVESET_AMOUNT,
                EngineParam.WAVESET_MIX, EngineParam.MOD_RATE, EngineParam.MOD_DEPTH),
            of(EngineParam.MACHINE, EngineParam.BODY, EngineParam.BODY_TUNE, EngineParam.BODY_DECAY,
                EngineParam.BODY_DAMP, EngineParam.BODY_MIX),
            MACHINE_CONTROLS,
            of(EngineParam.LEVEL, EngineParam.PAN, EngineParam.SEND, EngineParam.ECHO)
        )
    }
}
