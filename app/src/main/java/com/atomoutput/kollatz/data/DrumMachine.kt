package com.atomoutput.kollatz.data

import kotlinx.serialization.Serializable

/** How a drum machine makes its sound (docs/drum-machines.md). */
@Serializable
enum class MachineFamily(val label: String) {
    NONE("none"),

    /** Two sine operators, the modulator fed back on itself, with a pitch ramp. */
    FM("fm"),

    /** Oscillators and filtered noise, the transistor drum machine's way. */
    ANALOG("analog"),

    /** Struck resonator banks: membranes, bars, plates and grains. */
    MODAL("modal")
}

/**
 * A whole percussion voice a part can play in place of its source and its contour
 * (docs/drum-machines.md).
 *
 * **Ordinals mirror the `kMachine*` constants in `cpp/machines.h`**, and so do [defaults];
 * `EngineParamMirrorTest` asserts both. The order is also CC 115's sweep, which the engine divides
 * into [ZONES] zones rather than into as many as are built, so a machine added later goes at the
 * end and never moves a saved lock onto a different machine.
 *
 * Every machine has eight controls. Slot 0 is always the pitch, or what stands for it on an
 * unpitched machine, and slot 1 always how long it lasts, so a step that locks a different machine
 * keeps its pitch and decay locks meaning the same thing. A null control is one the machine does
 * not have; its cell is left empty.
 *
 * @param code two letters for the picker: what a drum machine's own panel would call it.
 * @param controls what each of the eight controls is called on this machine.
 * @param defaults where they start when the machine is chosen on the panel.
 */
@Serializable
enum class DrumMachine(
    val family: MachineFamily,
    val code: String,
    val label: String,
    val controls: List<String?>,
    val defaults: List<Float>
) {
    NONE(MachineFamily.NONE, "--", "none", List(8) { null }, List(8) { 0.5f }),

    FM_KICK(MachineFamily.FM, "BD", "fm kick",
        listOf("pitch", "decay", "ramp", "ramp time", "mod", "ratio", "mod decay", "feedback"),
        listOf(0.35f, 0.45f, 0.45f, 0.35f, 0.3f, 0.25f, 0.3f, 0.15f)),
    FM_SNARE(MachineFamily.FM, "SD", "fm snare",
        listOf("pitch", "decay", "noise", "noise decay", "mod", "ratio", "mod decay", "tone"),
        listOf(0.4f, 0.35f, 0.65f, 0.45f, 0.35f, 0.45f, 0.3f, 0.55f)),
    FM_TOM(MachineFamily.FM, "TM", "fm tom",
        listOf("pitch", "decay", "ramp", "ramp time", "mod", "ratio", "mod decay", "click"),
        listOf(0.35f, 0.5f, 0.3f, 0.4f, 0.25f, 0.25f, 0.35f, 0.25f)),
    FM_CLAP(MachineFamily.FM, "CP", "fm clap",
        listOf("tone", "decay", "claps", "spread", "mod", "ratio", "noise", "color"),
        listOf(0.5f, 0.4f, 0.55f, 0.4f, 0.6f, 0.6f, 0.6f, 0.55f)),
    FM_RIM(MachineFamily.FM, "RS", "fm rim",
        listOf("pitch", "decay", "mod", "ratio", "body", "body pitch", "body decay", "hpf"),
        listOf(0.5f, 0.25f, 0.45f, 0.5f, 0.5f, 0.5f, 0.3f, 0.4f)),
    FM_BELL(MachineFamily.FM, "CB", "fm bell",
        listOf("pitch", "decay", "snap", "detune", "mod", "ratio", "mod decay", "feedback"),
        listOf(0.5f, 0.4f, 0.5f, 0.55f, 0.2f, 0.3f, 0.4f, 0.1f)),
    FM_HAT(MachineFamily.FM, "HH", "fm hat",
        listOf("pitch", "decay", "trem", "trem rate", "mod", "ratio", "mod decay", "feedback"),
        listOf(0.55f, 0.2f, 0.0f, 0.5f, 0.7f, 0.6f, 0.5f, 0.5f)),
    FM_CYMBAL(MachineFamily.FM, "CY", "fm cymbal",
        listOf("pitch", "decay", "feedback", "hpf", "mod", "ratio", "mod decay", "spread"),
        listOf(0.45f, 0.4f, 0.5f, 0.5f, 0.7f, 0.55f, 0.6f, 0.6f)),

    ANALOG_KICK(MachineFamily.ANALOG, "BD", "analog kick",
        listOf("pitch", "decay", "ramp", "ramp time", "hold", "tick", "noise", "drive"),
        listOf(0.4f, 0.5f, 0.5f, 0.35f, 0.1f, 0.3f, 0.0f, 0.2f)),
    ANALOG_SNARE(MachineFamily.ANALOG, "SD", "analog snare",
        listOf("pitch", "decay", "bump", "bump time", "snap", "tone", "tune", "clip"),
        listOf(0.5f, 0.45f, 0.3f, 0.5f, 0.5f, 0.5f, 0.5f, 0.0f)),
    ANALOG_CLAP(MachineFamily.ANALOG, "CP", "analog clap",
        listOf("tone", "decay", "claps", "rate", "hard", "rich", "room", "room tune"),
        listOf(0.5f, 0.25f, 0.5f, 0.5f, 0.9f, 0.5f, 0.35f, 0.5f)),
    ANALOG_RIM(MachineFamily.ANALOG, "RS", "analog rim",
        listOf("pitch", "decay", "dist", "tune", null, null, null, null),
        listOf(0.5f, 0.25f, 0.0f, 0.42f, 0.5f, 0.5f, 0.5f, 0.5f)),
    ANALOG_BELL(MachineFamily.ANALOG, "CB", "analog bell",
        listOf("pitch", "decay", "enhance", "damp", "tone", "bump", null, null),
        listOf(0.5f, 0.5f, 0.5f, 0.0f, 0.5f, 0.5f, 0.5f, 0.5f)),
    ANALOG_CLOSED_HAT(MachineFamily.ANALOG, "CH", "analog closed hat",
        listOf("metal", "decay", "gap", "hpf", "lpf", null, null, null),
        listOf(0.5f, 0.25f, 0.25f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f)),
    ANALOG_OPEN_HAT(MachineFamily.ANALOG, "OH", "analog open hat",
        listOf("metal", "decay", "gap", "hpf", "lpf", null, null, null),
        listOf(0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f)),
    ANALOG_CYMBAL(MachineFamily.ANALOG, "CY", "analog cymbal",
        listOf("pitch", "decay", "rich", "top", "top tune", "peak", null, null),
        listOf(0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f)),
    ANALOG_SHAKER(MachineFamily.ANALOG, "SH", "analog shaker",
        listOf("tone", "length", "attack", "reverse", "damp", "rattle", "grain", "hard"),
        listOf(0.5f, 0.25f, 0.25f, 0.0f, 0.0f, 0.5f, 0.5f, 0.5f)),
    ANALOG_CLAVE(MachineFamily.ANALOG, "CL", "analog clave",
        listOf("pitch", "decay", "dual", "enhance", "tune", "click", null, null),
        listOf(0.5f, 0.25f, 0.5f, 0.3f, 0.5f, 0.2f, 0.5f, 0.5f)),

    MODAL_KICK(MachineFamily.MODAL, "BD", "modal kick",
        listOf("pitch", "decay", "hard", "hammer", "tension", "damp", null, null),
        listOf(0.3f, 0.45f, 1.0f, 0.75f, 0.25f, 0.95f, 0.5f, 0.5f)),
    MODAL_SNARE(MachineFamily.MODAL, "SD", "modal snare",
        listOf("pitch", "decay", "hard", "ring", "tension", "wires", "wire decay", null),
        listOf(0.5f, 0.5f, 0.5f, 0.15f, 0.0f, 0.8f, 0.75f, 0.5f)),
    MODAL_TOM(MachineFamily.MODAL, "TM", "modal tom",
        listOf("pitch", "decay", "hard", "hammer", "tune", "damp", "size", "position"),
        listOf(0.4f, 0.45f, 0.9f, 0.6f, 0.7f, 0.6f, 0.5f, 0.5f)),
    MODAL_BAR(MachineFamily.MODAL, "BR", "modal bar",
        listOf("pitch", "decay", "hard", "tension", null, null, null, null),
        listOf(0.5f, 0.5f, 0.8f, 0.0f, 0.5f, 0.5f, 0.5f, 0.5f)),
    MODAL_SHAKER(MachineFamily.MODAL, "SH", "modal shaker",
        listOf("pitch", "decay", "grains", "grain time", "hard", null, null, null),
        listOf(0.25f, 0.1f, 0.78f, 0.57f, 0.5f, 0.5f, 0.5f, 0.5f)),
    MODAL_RIM(MachineFamily.MODAL, "RS", "modal rim",
        listOf("pitch", "decay", "hard", "ring", "wires", "wire decay", null, null),
        listOf(0.75f, 0.4f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f)),
    MODAL_RIDE(MachineFamily.MODAL, "RD", "modal ride",
        listOf("pitch", "decay", "hard", "ring", "high", "damp", "low", "grab"),
        listOf(0.5f, 0.55f, 0.75f, 0.25f, 1.0f, 1.0f, 0.5f, 1.0f)),
    MODAL_CRASH(MachineFamily.MODAL, "CR", "modal crash",
        listOf("pitch", "decay", "hard", "ring", "high", "damp", "low", "grab"),
        listOf(0.55f, 0.55f, 0.8f, 0.4f, 1.0f, 0.6f, 0.6f, 1.0f)),
    MODAL_HAT(MachineFamily.MODAL, "HH", "modal hat",
        listOf("pitch", "decay", "clash", "ring", "high", "damp", "low", "close"),
        listOf(0.5f, 0.3f, 0.75f, 0.25f, 1.0f, 1.0f, 0.5f, 1.0f));

    init {
        // A literal: the companion is not initialised yet while the entries are being built.
        require(controls.size == 8 && defaults.size == 8)
    }

    /**
     * The control the modulator's M-TONE destination moves: the machine's most characterful one.
     * **Mirrors `machineToneSlot` in `cpp/machines.h`**, which `EngineParamMirrorTest` reads. Its
     * M-DCY destination is always [DECAY_SLOT].
     */
    val toneSlot: Int
        get() = when {
            family == MachineFamily.FM -> 4
            else -> when (this) {
                ANALOG_KICK -> 7
                ANALOG_SNARE, ANALOG_CLAP, ANALOG_SHAKER -> 5
                ANALOG_BELL, ANALOG_CLOSED_HAT, ANALOG_OPEN_HAT -> 4
                ANALOG_CYMBAL, ANALOG_CLAVE -> 3
                else -> 2
            }
        }

    /**
     * The slots the modulator's five MACHINE_OTHER destinations move: 2 to 7 in order, less
     * [toneSlot], which has a destination of its own. **Mirrors `machineOtherSlot` in
     * `cpp/machines.h`.**
     */
    val otherSlots: List<Int>
        get() = (2 until CONTROLS).filter { it != toneSlot }

    companion object {
        /** Every machine has this many controls. **Mirrors `kMachineParams`.** */
        const val CONTROLS = 8

        /** How many controls a machine has beside its pitch, decay and tone. **Mirrors `kMachineOthers`.** */
        const val OTHERS = 5

        /** The control that says how long a hit lasts, on every machine, and what M-DCY moves. */
        const val DECAY_SLOT = 1

        /** CC 115's sweep is divided into this many zones, built or not. **Mirrors `kMachineZones`.** */
        const val ZONES = 32

        /** Every control's variation heard in full: a part's depths until one is turned down (M6). */
        val FULL_VARY: List<Float> = List(8) { 1f }

        /** The machines a family holds, in order: the picker's rows. */
        fun of(family: MachineFamily): List<DrumMachine> = entries.filter { it.family == family }

        /**
         * The 0..127 value that selects [machine] on CC 115: the middle of its zone, so it lands
         * there however the engine rounds. A per-step lock stores this.
         */
        fun ccValue(machine: DrumMachine): Int = ((machine.ordinal + 0.5f) * 127f / ZONES).toInt().coerceIn(0, 127)

        /** What a 0..127 value on CC 115 selects, the engine's way: floor into a zone, unbuilt is none. */
        fun fromCc(value: Int): DrumMachine {
            val zone = (value.coerceIn(0, 127) / 127f * ZONES).toInt().coerceAtMost(ZONES - 1)
            return entries.getOrNull(zone) ?: NONE
        }
    }
}

/**
 * The drum machine [step] of [track] plays: the step's own machine lock if it has one, or else its
 * part's (docs/drum-machines.md M3). What the step's machine control locks are named by, since a
 * step that locks a snare onto a kick track has a snare's controls.
 */
fun GlitchPatch.machineAt(track: Int, step: Int): DrumMachine {
    val locked = tracks.getOrNull(track)?.steps?.getOrNull(step)?.motionLock?.voiceOverrides?.get(EngineParam.MACHINE)
    return locked?.let(DrumMachine::fromCc) ?: internalParts.forChannel(internalChannelForTrack(track, tracks)).machine
}

/**
 * Whether [channel]'s source and contour are heard at all: its part plays no machine, or a step in
 * the loop of a track it plays locks the machine to none, so that note plays the source. Otherwise
 * the machine plays instead of both (M2), and the controls only they read are left absent rather
 * than offered to do nothing. They come back the moment a step locks the machine off, since that
 * step plays them.
 */
fun GlitchPatch.sourceHeard(channel: Int): Boolean {
    if (internalParts.forChannel(channel).machine == DrumMachine.NONE) return true
    return tracks.withIndex().any { (i, track) ->
        internalChannelForTrack(i, tracks) == channel && track.steps.take(track.stepCount).any { step ->
            step.motionLock?.voiceOverrides?.get(EngineParam.MACHINE)?.let { DrumMachine.fromCc(it) == DrumMachine.NONE } == true
        }
    }
}

/**
 * Whether [channel]'s body is heard at all: its part has one, or a step in the loop of a track it
 * plays locks one on (the engine reads a body value in thirds: none, string, bank). Otherwise the
 * body's tune, decay, damping and mix do nothing, and their cells are absent, as the source's are
 * under a machine (see [sourceHeard]).
 */
fun GlitchPatch.bodyHeard(channel: Int): Boolean {
    if (internalParts.forChannel(channel).body != VoiceBody.NONE) return true
    return tracks.withIndex().any { (i, track) ->
        internalChannelForTrack(i, tracks) == channel && track.steps.take(track.stepCount).any { step ->
            step.motionLock?.voiceOverrides?.get(EngineParam.BODY)?.let { it.coerceIn(0, 127) * 3 >= 127 } == true
        }
    }
}
