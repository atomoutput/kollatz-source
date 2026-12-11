package com.atomoutput.kollatz.data

import kotlin.math.ln

/**
 * The internal voice's settings that the ring's lock layer, a modulation lane and an LFO can move
 * (docs/voice-automation.md).
 *
 * Only settings that move by degrees. The ones that choose (source, law, process, body, machine)
 * keep their per-step locks on the step page, where each choice is named; drawn as a curve they would
 * jump between zones a finger cannot see.
 *
 * Values are the engine's 0..1 controls, the scale its CC block and `setPartParam` take, so a value
 * drawn here lands on the same curve as a knob on a controller. [control] reads a part's own setting
 * back onto that scale: what a step without a lock plays, and what an LFO swings around.
 */
object VoiceTargets {

    /** Every movable setting, in the order lists show them: the machine, the waveform, the contour, the body, character, the modulator, the mix. */
    val MOVABLE: List<Int> = List(DrumMachine.CONTROLS) { EngineParam.MACHINE_0 + it } + listOf(
        EngineParam.RATE, EngineParam.VALUE_DRIFT, EngineParam.DURATION_DRIFT, EngineParam.GRAVITY,
        EngineParam.AMP_RATE, EngineParam.AMP_VALUE_DRIFT,
        EngineParam.BODY_TUNE, EngineParam.BODY_DECAY, EngineParam.BODY_DAMP, EngineParam.BODY_MIX,
        EngineParam.FOLD, EngineParam.DECIMATE, EngineParam.WAVESET_AMOUNT, EngineParam.WAVESET_MIX,
        EngineParam.MOD_RATE, EngineParam.MOD_DEPTH,
        EngineParam.LEVEL, EngineParam.PAN, EngineParam.SEND, EngineParam.ECHO
    )

    private val movable = MOVABLE.toSet()

    fun isMovable(param: Int): Boolean = param in movable

    private val NAMES = mapOf(
        EngineParam.RATE to "rate", EngineParam.VALUE_DRIFT to "v-drift", EngineParam.DURATION_DRIFT to "d-drift",
        EngineParam.GRAVITY to "gravity", EngineParam.AMP_RATE to "length", EngineParam.AMP_VALUE_DRIFT to "contour drift",
        EngineParam.BODY_TUNE to "body tune", EngineParam.BODY_DECAY to "body decay",
        EngineParam.BODY_DAMP to "body damp", EngineParam.BODY_MIX to "body mix",
        EngineParam.FOLD to "fold", EngineParam.DECIMATE to "decimate",
        EngineParam.WAVESET_AMOUNT to "process amount", EngineParam.WAVESET_MIX to "process mix",
        EngineParam.MOD_RATE to "mod rate", EngineParam.MOD_DEPTH to "mod depth",
        EngineParam.LEVEL to "level", EngineParam.PAN to "pan", EngineParam.SEND to "space send",
        EngineParam.ECHO to "echo send"
    )

    /**
     * What [param] is called where no machine renames it: the step page's name. The mod page's map
     * uses it for the drifts, which the modulator moves as Walk A's even on a machine.
     */
    fun plainName(param: Int): String? = NAMES[param]

    /** On a machine, Walk A's drifts say how each hit varies (docs/drum-machines.md M6). */
    private val MACHINE_NAMES = mapOf(
        EngineParam.VALUE_DRIFT to "vary", EngineParam.DURATION_DRIFT to "pitch vary", EngineParam.GRAVITY to "home"
    )

    /**
     * What [param] is called on [part]: a machine control by its machine, a drift by what it does
     * on a machine, anything else by the name the step page gives it. Null for a setting that
     * cannot be moved, or a machine control the part's machine does not have.
     */
    fun label(part: InternalPart, param: Int): String? {
        if (!isMovable(param)) return null
        val machine = param - EngineParam.MACHINE_0
        if (machine in 0 until DrumMachine.CONTROLS) return part.machine.controls[machine]
        if (part.machine != DrumMachine.NONE) MACHINE_NAMES[param]?.let { return it }
        return NAMES[param]
    }

    /**
     * What [part] offers, in [MOVABLE]'s order: whatever would be heard. A machine's controls only
     * on a machine; the source's contour only where the source is heard, which a machine replaces
     * (see `GlitchPatch.sourceHeard`); the rate only where it does something beside a machine (in
     * PITCH it detunes the machine, and a bank body reads it); the body's settings only with a body,
     * the process's with a process, the modulator's with a destination.
     */
    fun offered(part: InternalPart, sourceHeard: Boolean = part.machine == DrumMachine.NONE): List<Int> =
        MOVABLE.filter { param -> heard(part, param, sourceHeard) && label(part, param) != null }

    private fun heard(part: InternalPart, param: Int, sourceHeard: Boolean): Boolean = when (param) {
        EngineParam.AMP_RATE, EngineParam.AMP_VALUE_DRIFT -> sourceHeard
        EngineParam.RATE -> sourceHeard || part.rateMode == RateMode.PITCH || part.body == VoiceBody.BANK
        EngineParam.BODY_TUNE, EngineParam.BODY_DECAY, EngineParam.BODY_DAMP, EngineParam.BODY_MIX -> part.body != VoiceBody.NONE
        EngineParam.WAVESET_AMOUNT, EngineParam.WAVESET_MIX -> part.wavesetMode != WavesetMode.OFF
        EngineParam.MOD_RATE, EngineParam.MOD_DEPTH -> part.modDestination != ModDestination.NONE
        else -> true
    }

    /**
     * [part]'s own setting for [param] as the engine's 0..1 control: the inverse of `applyParam`
     * in `cpp/parts.h`, which `VoiceTargetsTest` holds it to. Null for a setting that cannot be
     * moved.
     *
     * The rate in PITCH reads the centre, because there the control detunes a pitch the note has
     * already chosen, and a part on its own is not detuned.
     */
    fun control(part: InternalPart, param: Int): Float? {
        if (!isMovable(param)) return null
        val machine = param - EngineParam.MACHINE_0
        if (machine in 0 until DrumMachine.CONTROLS) return part.machineParams.getOrNull(machine) ?: part.machine.defaults[machine]
        val v = when (param) {
            EngineParam.LEVEL -> part.level
            EngineParam.RATE ->
                if (part.rateMode == RateMode.FREE) exponentialControl(part.walk.rateHz, WalkParams.MIN_RATE_HZ, WalkParams.MAX_RATE_HZ)
                else 0.5f
            EngineParam.VALUE_DRIFT -> part.walk.valueDrift
            EngineParam.DURATION_DRIFT -> part.walk.durationDrift
            EngineParam.GRAVITY -> part.walk.gravity
            EngineParam.AMP_RATE -> exponentialControl(
                part.amp.rateHz / part.amp.points.coerceAtLeast(1), InternalPart.MIN_AMP_CYCLE_HZ, InternalPart.MAX_AMP_CYCLE_HZ)
            EngineParam.AMP_VALUE_DRIFT -> part.amp.valueDrift
            EngineParam.FOLD -> part.fold
            EngineParam.DECIMATE -> part.decimate
            EngineParam.MOD_RATE -> exponentialControl(part.mod.rateHz, WalkParams.MIN_RATE_HZ, WalkParams.MAX_RATE_HZ)
            EngineParam.MOD_DEPTH -> (part.modDepth + 1f) / 2f
            EngineParam.PAN -> (part.pan + 1f) / 2f
            EngineParam.SEND -> part.send
            EngineParam.ECHO -> part.echoSend
            EngineParam.BODY_TUNE -> part.bodyTune
            EngineParam.BODY_DECAY -> part.bodyDecay
            EngineParam.BODY_DAMP -> part.bodyDamp
            EngineParam.BODY_MIX -> part.bodyMix
            EngineParam.WAVESET_AMOUNT -> part.wavesetAmount
            EngineParam.WAVESET_MIX -> part.wavesetMix
            else -> return null
        }
        return if (v.isFinite()) v.coerceIn(0f, 1f) else 0.5f
    }

    /** [control] on the 0..127 scale a lock, a lane step and an LFO hold. */
    fun control127(part: InternalPart, param: Int): Int? =
        control(part, param)?.let { kotlin.math.round(it * 127f).toInt().coerceIn(0, 127) }

    /** The inverse of `exponentialRate` in `cpp/parts.h`: `lo * (hi / lo)^v`. */
    private fun exponentialControl(hz: Float, lo: Float, hi: Float): Float =
        if (!(hz > 0f)) 0f else (ln(hz / lo) / ln(hi / lo)).coerceIn(0f, 1f)
}
