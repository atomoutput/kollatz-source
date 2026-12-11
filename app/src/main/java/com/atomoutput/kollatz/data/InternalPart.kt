package com.atomoutput.kollatz.data

import kotlinx.serialization.Serializable

/**
 * Where a part's Walk gets its rate, which is the same question as where the horizon sits.
 *
 * Not a mode switch inside the Walk — the traversal is identical either way, and that identity
 * is the design. It is a choice about which number feeds `rateHz`, and the two answers are
 * genuinely different instruments: one plays notes, the other holds a rate you sweep by hand.
 */
@Serializable
enum class RateMode(val label: String) {
    /**
     * The note decides. `rateHz = noteHz * points`, so the list completes once per cycle of the
     * pitch played and the part is in tune with everything else.
     *
     * The ceiling is [WalkParams.MAX_RATE_HZ] divided by the number of breakpoints, so a part
     * with many points runs out of keyboard before the top of it. That is why the ceiling is
     * 96 kHz rather than the top of hearing.
     */
    PITCH("PITCH"),

    /**
     * A control decides, and a note only triggers.
     *
     * This is the side of the instrument the survey was about: one rate spanning form to
     * timbre, crossing the horizon at twenty breakpoints a second, with notes as the thing
     * that starts a sound rather than the thing that tunes it.
     */
    FREE("FREE")
}

/**
 * What a Note Off is allowed to do to a sounding note (D7).
 *
 * Two modes and no third, because the interesting question is not the shape of a release — the
 * contour is a Walk and already has one — but whether the player's release is part of the sound
 * at all. A drum's is not; a held note's is.
 */
@Serializable
enum class EnvelopeMode(val label: String) {
    /**
     * The contour runs once and the note retires. Note Off is ignored.
     *
     * What the Volca does with the same message, and what every internal note did before the
     * contour existed. The default, because the app is a drum sequencer first.
     */
    ONE_SHOT("ONE"),

    /**
     * The contour holds on its last breakpoint until Note Off, then completes.
     *
     * Generic mode already sends a Note Off at a real gate length, so this costs no new
     * parameter — and it is what turns gate length divided by onset interval into a granular
     * density control, which is the thing the survey wanted and the sequencer already computes.
     */
    SUSTAIN("SUS")
}

/**
 * Whether a part's controls reach the notes already sounding.
 *
 * The engine copies a part into a voice when it is struck (D5), so that a per-step lock on the next
 * step cannot rewrite the tail of this one. Its cost was that a knob, an LFO or a mod lane did nothing
 * to a held note until it was struck again — on a drone, nothing at all. Both are instruments: a mono
 * synth's filter is LIVE, an Elektron p-lock is PER NOTE.
 */
@Serializable
enum class ControlScope(val label: String) {
    /**
     * Every control reaches the part's sounding notes, except the four that would restructure a
     * voice rather than move it — points, seed, envelope mode and striking — which wait for the next
     * note. The default: a control that visibly moves and audibly does not is the worse surprise.
     */
    LIVE("LIVE"),

    /** A note keeps what it was struck with. Per-step timbre locks stay on their own step. */
    PER_NOTE("PER NOTE")
}

/**
 * Where a part's third Walk points.
 *
 * Named for the destination rather than the target because `ModTarget` is already taken, by the
 * sequencer's modulation lanes — which aim at CCs and hardware parameters and have nothing to do
 * with this. Two things called the same thing on either side of the `MidiSink` seam would be
 * exactly the confusion that seam exists to prevent.
 *
 * **Ordinals mirror the `kMod*` constants in `cpp/parts.h`** and `EngineParamMirrorTest` asserts
 * it, because the value crosses a JNI boundary as a plain integer and a silent reordering here
 * would aim a modulator at the wrong parameter.
 *
 * The list is D2's restriction written out: everything here can be moved while a Walk's head is
 * running. `points` and `seed` are absent and always will be — changing either re-derives the
 * breakpoint list, so a modulator reaching them would rebuild the waveform underneath itself once
 * per sample.
 */
@Serializable
enum class ModDestination(val label: String) {
    /** The default, and it costs nothing: a part pointed nowhere does not advance a third Walk. */
    NONE("---"),

    /**
     * Walk A's rate, exponentially, two octaves either way at full depth.
     *
     * The one that spans the instrument. Slowly it is vibrato; at the horizon it is a flutter;
     * above it the modulator is no longer a control at all and the pair is an FM operator.
     */
    RATE("RATE"),

    VALUE_DRIFT("V-DRF"),
    DURATION_DRIFT("D-DRF"),
    GRAVITY("GRAV"),
    FOLD("FOLD"),
    DECIMATE("DECIM"),

    /** Tremolo below the horizon, and ring modulation above it. */
    LEVEL("LEVEL"),

    /**
     * The body's tune, ±2 octaves at full depth (docs/voice-engines.md E6). On a string at audio
     * rate this is FM on the string itself. Does nothing on a part with no body.
     */
    BODY_TUNE("B-TUNE"),

    /** The body's decay: how long it rings, pulled while it rings. */
    BODY_DECAY("B-DCY"),
    WAVESET_AMOUNT("W-SHAPE"),
    WAVESET_MIX("W-MIX"),

    /**
     * A drum machine's decay, pulled by up to its whole range (docs/drum-machines.md). Its pitch is
     * [RATE]: on a machine the rate is the pitch. Does nothing on a part with no machine.
     */
    MACHINE_DECAY("M-DCY"),

    /** A drum machine's most characterful control: FM depth, a hat's filter, how hard a plate is struck. */
    MACHINE_TONE("M-TONE"),

    /**
     * The contour's length, ±2 octaves at full depth: under strikes, the grain size. Does nothing on
     * a machine, which is its own contour.
     */
    CONTOUR_LENGTH("C-LEN"),

    /** How far the contour's breakpoints wander as the head arrives at them. */
    CONTOUR_DRIFT("C-DRF"),

    /** The body's damping, followed as its tune and decay are, and its mix. */
    BODY_DAMP("B-DAMP"),
    BODY_MIX("B-MIX"),

    /**
     * A drum machine's other five controls: slots 2 to 7 less [DrumMachine.toneSlot], in order
     * ([DrumMachine.otherSlots]). With [RATE] as its pitch, [MACHINE_DECAY] and [MACHINE_TONE],
     * every control a machine has is a destination, and none is two.
     */
    MACHINE_OTHER_1("M-CTL1"),
    MACHINE_OTHER_2("M-CTL2"),
    MACHINE_OTHER_3("M-CTL3"),
    MACHINE_OTHER_4("M-CTL4"),
    MACHINE_OTHER_5("M-CTL5");

    /** Which of a machine's other controls this is, 0 to 4, or null for any other destination. */
    val machineOther: Int?
        get() = (ordinal - MACHINE_OTHER_1.ordinal).takeIf { it in 0 until DrumMachine.OTHERS }
}

/**
 * What reads a part's first Walk — where its waveform comes from (docs/voice-engines.md).
 *
 * WALK is the Walk read per sample, as it always was, and the default: every part saved before this
 * existed is WALK and sounds exactly as it did. Every other source replaces only that read. The
 * contour, the modulator, strikes, fold, decimate, pan, send and the space are shared, so each
 * source inherits the horizon and the drift between notes without learning either exists.
 *
 * **No source has parameters of its own** (E3). Walk A's value drift, duration drift and gravity
 * keep their CCs (71 to 73) and their modulation destinations, and each source reads them as its
 * own controls — which is how every LFO, mod lane and p-lock reaches every source with nothing new
 * wired. The labels below are what the panel calls them; a hardware controller still says "gravity".
 *
 * **Ordinals mirror the `kSource*` constants in `cpp/sources.h`**, asserted by
 * `EngineParamMirrorTest`. The order is also CC 87's sweep, smooth to broken (E9), so it is never
 * reordered: a new source goes at the end.
 *
 * @param valueDriftLabel what CC 71 means on this source, or null where it is not read.
 * @param durationDriftLabel what CC 72 means, or null.
 * @param gravityLabel what CC 73 means, or null.
 * @param isOrbit a chaotic map iterated on a clock (E4): pitched by restarting every `points`
 *   iterations, and read between iterations by step, linear or cubic interpolation, which is what
 *   its drift law control chooses instead of a law.
 */
@Serializable
enum class VoiceSource(
    val label: String,
    val valueDriftLabel: String?,
    val durationDriftLabel: String?,
    val gravityLabel: String?,
    val isOrbit: Boolean = false
) {
    WALK("WALK", "V-DRIFT", "D-DRIFT", "GRAVITY"),

    /** A band-limited impulse train. Value drift is the number of harmonics. */
    BLIP("BLIP", "HARMS", null, null),

    /**
     * Walk A crossfaded toward a second seed's list, both completing a cycle together. Value drift is
     * where between them, so neither list's values wander — gravity has nothing to pull and is not
     * shown — while both still drift in duration.
     */
    MORPH("MORPH", "MORPH", "D-DRIFT", null),

    /** The Lorenz attractor, one midpoint step per iteration. `points` is how much of it a cycle traces. */
    LORENZ("LORENZ", "RHO", "JITTER", "SIGMA", isOrbit = true),

    /** The Hénon map: a from 1.0 to the classic 1.4, b from 0 to 0.3. */
    HENON("HENON", "A", "JITTER", "B", isOrbit = true),

    /** The Chirikov standard map. Past K ≈ 0.97 the chaos is global. */
    STANDARD("STNDRD", "K", "JITTER", "PULL", isOrbit = true),

    /** The gingerbreadman map. It has no parameter of its own; the seed chooses the orbit. */
    GINGER("GINGER", "OFFSET", "JITTER", "PULL", isOrbit = true),

    /** SuperCollider's Crackle equation: one parameter from smooth, through doubling, to noise. */
    CRACKLE("CRACKL", "CHAOS", "JITTER", "PULL", isOrbit = true),

    /** A ball falling onto Walk A as a moving floor. Each impact is an impulse. */
    BALL("BALL", "BOUNCE", "FLOOR", "GRAVITY"),

    /** Poisson impulses. Rate is density. */
    DUST("DUST", "BIPOLAR", "SPREAD", null)
}

/**
 * What a voice plays into, after its contour (docs/voice-engines.md E6). **Ordinals mirror the
 * `kBody*` constants in `cpp/bodies.h`.**
 *
 * NONE is the default and costs nothing. With a body, the contour shapes the *excitation* and the
 * body's own decay makes the tail, so a voice outlives its contour and retires when the ringing has
 * died away.
 */
@Serializable
enum class VoiceBody(val label: String) {
    NONE("---"),

    /** Karplus-Strong, driven by the source for as long as the contour lasts: plucked to bowed. */
    STRING("STRING"),

    /** Eight resonators tuned from Walk A's breakpoints: the same list heard as a spectrum. */
    BANK("BANK")
}

/**
 * One channel's voice: what a note on that channel sounds like.
 *
 * A *part* rather than a track on purpose, and it is worth being precise about why, because the
 * choice is forced rather than preferred. A note reaches the engine as MIDI bytes through
 * [com.atomoutput.kollatz.midi.AudioEngineSink], and those bytes carry a channel and no track.
 * Two tracks addressing one channel are indistinguishable to the engine — not hard to
 * disambiguate, *impossible*, because the information is not on the wire. So the engine is
 * channel-addressed, and its sounds are keyed the same way.
 *
 * **This lives in [GlitchPatch] and not in `DeviceSettings`, unlike [ChannelDestinations].** A
 * destination describes what is plugged in; this describes a sound, and a sound belongs to the
 * music. The consequence is worth knowing before it surprises anyone: loading a preset built on
 * a different track-to-channel layout puts its internal sounds on the wrong tracks, exactly as
 * a hardware multitimbral synth does when it takes somebody else's patch dump.
 */
@Serializable
data class InternalPart(
    /** Walk A: the waveform. */
    val walk: WalkParams = WalkParams(rateHz = DEFAULT_FREE_RATE_HZ),

    val rateMode: RateMode = RateMode.PITCH,

    /**
     * Walk B: the amplitude contour, and therefore the note's length.
     *
     * The same type as [walk] and not an envelope type, which is the design rather than reuse.
     * A Walk spans 0.01 Hz to 96 kHz with nothing branching on where it sits, so writing a
     * separate envelope generator would have put a mode boundary exactly where the instrument's
     * main gesture is meant to cross freely. At [DEFAULT_AMP_RATE_HZ] over six breakpoints it
     * completes in about a third of a second; the same list at audio rate would be a waveform.
     *
     * Its breakpoint zero is pinned to silence by the engine — see `Walk::anchorAtZero` — so the
     * contour starts and ends at nothing however far the rest of it drifts.
     */
    val amp: WalkParams = WalkParams(
        points = 6,
        rateHz = DEFAULT_AMP_RATE_HZ,
        valueDrift = 0.15f,
        durationDrift = 0.1f,
        gravity = 0.3f
    ),

    /** Whether a Note Off ends this part's notes, or is thrown away as a drum's would be. */
    val envelope: EnvelopeMode = EnvelopeMode.ONE_SHOT,

    /** Whether a control reaches notes already sounding, or only the next one. */
    val controls: ControlScope = ControlScope.LIVE,

    /**
     * Gain into a reflection: the wavefolder, downstream of the waveform and before the contour.
     *
     * Normalised, like everything on the CC map, because the engine owns the curve. Zero is
     * exactly transparent rather than nearly so.
     */
    val fold: Float = 0f,

    /** Sample-and-hold rate reduction, from every sample at zero to one in sixty-four at one. */
    val decimate: Float = 0f,

    /** CDP-inspired streaming shape stage, before fold/decimate and the contour. */
    val wavesetMode: WavesetMode = WavesetMode.OFF,
    val wavesetAmount: Float = 0.5f,
    val wavesetMix: Float = 1f,

    /**
     * Walk C: the modulator, and the only thing in the voice that reaches a note already sounding.
     *
     * Everything else is copied into the voice when it is struck and cannot be taken back, so a
     * control sweep steps once per note. This is the answer to that rather than an exception to
     * it — and being a Walk rather than an LFO, its rate crosses the horizon like every other, so
     * the same control is movement at one end and timbre at the other.
     *
     * Inert while [modDestination] is [ModDestination.NONE], which is the default: the engine does not
     * advance a third list at all, and a part nobody has pointed anywhere costs nothing.
     */
    val mod: WalkParams = WalkParams(
        points = 4,
        rateHz = DEFAULT_MOD_RATE_HZ,
        valueDrift = 0.2f,
        durationDrift = 0.1f,
        gravity = 0.2f
    ),

    val modDestination: ModDestination = ModDestination.NONE,

    /**
     * How far [mod] pulls its destination, signed.
     *
     * Bipolar because the sign is musically real and a second control for it would be a waste of a
     * dial: below zero the modulation is inverted rather than reduced, and zero is off.
     */
    val modDepth: Float = 0f,

    /**
     * Whether each of [mod]'s crossings restarts the contour — the modulator *articulating* the note.
     *
     * The horizon made audible. Walk A below twenty crossings a second is a movement no speaker
     * reproduces; a Walk whose crossings strike something is heard at every rate. With this on,
     * [mod]'s rate is one control that runs from a rhythm inside a held note, through flutter and
     * grains (the contour's length is the grain size), to amplitude modulation at audio rate.
     *
     * ONE-SHOT plays [mod]'s list once, a grain per breakpoint; SUSTAIN keeps striking until Note
     * Off. Independent of [modDestination]: a modulator can strike and pull at once, or only strike.
     * Off by default, which leaves every existing sound exactly as it was.
     */
    val modStrikes: Boolean = false,

    /**
     * What drives the modulation bus: -1 for this part's own [mod], or a channel 0..15 whose
     * loudness this part follows instead — one voice moving with how loud another is, the
     * "Listener" of the Horizon design. Unipolar: a silent source is no modulation, and
     * [modDepth]'s sign decides which way a loud one pushes. Striking stays with [mod].
     */
    val modSource: Int = -1,

    /** Between the speakers, -1 left to 1 right. Reaches notes already sounding. */
    val pan: Float = 0f,

    /** How much of this part goes to the space, 0..1. Reaches notes already sounding. */
    val send: Float = 0f,

    /**
     * How much of this part goes to the echo, 0..1, after [pan]: a part on the left echoes on the
     * left. Reaches notes already sounding. Zero by default, so a project from before the echo
     * sounds as it did.
     */
    val echoSend: Float = 0f,

    /** What reads [walk]. Reaches the next note, under LIVE controls as well (E9). */
    val source: VoiceSource = VoiceSource.WALK,

    /** What the voice plays into, after the contour. Reaches the next note. */
    val body: VoiceBody = VoiceBody.NONE,

    /**
     * The body's pitch relative to the note, ±2 octaves about the centre (STRING), or how far its
     * modes are stretched from harmonic (BANK). Normalised: the engine owns the curves.
     */
    val bodyTune: Float = 0.5f,

    /** How long the body rings, 20 ms to 20 s, exponentially. */
    val bodyDecay: Float = 0.4f,

    /** How much faster the high partials die than the low ones. */
    val bodyDamp: Float = 0.3f,

    /** Dry source at zero, body alone at one. */
    val bodyMix: Float = 1f,

    /** MORPH's second seed: the list [walk]'s waveform crossfades toward. */
    val morphSeed: Long = 1L,

    /**
     * The drum machine this part plays instead of its source and its contour, or NONE
     * (docs/drum-machines.md). Reaches the next note, like [source]. With a machine, [walk]'s value
     * drift, duration drift, gravity and drift law say how the machine varies from hit to hit (M6).
     */
    val machine: DrumMachine = DrumMachine.NONE,

    /** The machine's eight controls, normalised: the engine owns every curve. */
    val machineParams: List<Float> = DrumMachine.NONE.defaults,

    /**
     * How much of each machine control's hit-to-hit variation is heard, 0 to 1 (M6): the decay can
     * wander while the pitch holds still. Full depth everywhere is what the variation always did, so
     * a file written before this existed plays as it did.
     */
    val machineVary: List<Float> = DrumMachine.FULL_VARY,

    /**
     * Which choke group this part is in, 0 for none, up to [MAX_CHOKE_GROUP]: striking any part in
     * a group cuts the others sounding, as a closed hat cuts an open one. The sink does it, so it
     * reaches whatever the part plays, machine or Walk.
     */
    val chokeGroup: Int = 0,

    /**
     * Part gain, applied at mix time rather than at strike.
     *
     * The one parameter that reaches a sounding voice. Everything else is copied into the voice
     * when it is struck and cannot be taken back — see the note on copy-at-strike in
     * `audio_engine.cpp` — but level is a multiply in the mix loop, so it costs nothing to make
     * it live and a level control that only took effect on the next note would be useless.
     */
    val level: Float = 0.8f
) {

    /** This, with every field inside the range the engine can actually run. */
    fun bounded(): InternalPart {
        val defaults = InternalPart()
        return copy(
            walk = walk.bounded(defaults.walk),
            amp = amp.bounded(defaults.amp),
            mod = mod.bounded(defaults.mod),
            fold = fold.finiteIn(0f, 1f, defaults.fold),
            decimate = decimate.finiteIn(0f, 1f, defaults.decimate),
            wavesetAmount = wavesetAmount.finiteIn(0f, 1f, defaults.wavesetAmount),
            wavesetMix = wavesetMix.finiteIn(0f, 1f, defaults.wavesetMix),
            modDepth = modDepth.finiteIn(-1f, 1f, defaults.modDepth),
            modSource = if (modSource in -1..15) modSource else -1,
            pan = pan.finiteIn(-1f, 1f, defaults.pan),
            send = send.finiteIn(0f, 1f, defaults.send),
            echoSend = echoSend.finiteIn(0f, 1f, defaults.echoSend),
            bodyTune = bodyTune.finiteIn(0f, 1f, defaults.bodyTune),
            bodyDecay = bodyDecay.finiteIn(0f, 1f, defaults.bodyDecay),
            bodyDamp = bodyDamp.finiteIn(0f, 1f, defaults.bodyDamp),
            bodyMix = bodyMix.finiteIn(0f, 1f, defaults.bodyMix),
            machineParams = List(DrumMachine.CONTROLS) { i ->
                machineParams.getOrNull(i)?.finiteIn(0f, 1f, machine.defaults[i]) ?: machine.defaults[i]
            },
            machineVary = List(DrumMachine.CONTROLS) { i -> machineVary.getOrNull(i)?.finiteIn(0f, 1f, 1f) ?: 1f },
            chokeGroup = chokeGroup.coerceIn(0, MAX_CHOKE_GROUP),
            level = level.finiteIn(0f, 1f, defaults.level)
        )
    }

    /**
     * This part playing [next], its controls where that machine starts. Choosing a machine is
     * choosing an instrument, so the controls come with it, and every one of them varies again at
     * full depth: a slot's meaning past pitch and length belongs to its machine. A lock or a CC that
     * changes the machine on a step leaves them where they are instead (M4). The same machine again
     * changes nothing.
     */
    fun withMachine(next: DrumMachine): InternalPart =
        if (next == machine) this else copy(machine = next, machineParams = next.defaults, machineVary = DrumMachine.FULL_VARY)

    private fun Float.finiteIn(min: Float, max: Float, fallback: Float): Float =
        if (isFinite()) coerceIn(min, max) else fallback

    companion object {
        /**
         * A3 on twelve breakpoints — 220 Hz times twelve.
         *
         * Only read in [RateMode.FREE], since [RateMode.PITCH] overwrites it from the note. It
         * is an audible value rather than [WalkParams]' own default of 2 Hz so that switching a
         * part to FREE before touching anything produces a sound rather than a puzzle.
         */
        const val DEFAULT_FREE_RATE_HZ = 2640f

        /** Choke groups a part can be in, besides none. */
        const val MAX_CHOKE_GROUP = 4

        /**
         * Six breakpoints at 2.857 cycles a second — a note about 350 ms long.
         *
         * That number is where every internal note used to end, back when it was a constant in
         * `AudioEngineSink` and a Note On carried nothing better. It survives as a default and
         * not as a law, which is the whole of what changed.
         */
        const val DEFAULT_AMP_RATE_HZ = 17.14f

        /**
         * Four breakpoints at six cycles a second — the rate a vibrato lives at.
         *
         * Just below the horizon, which is the side of it a modulator is normally imagined on and
         * exactly the assumption this instrument exists to let you break. Inert until [modDestination]
         * points somewhere, but a default that is musical when switched on is worth more than one
         * that is merely neutral.
         */
        const val DEFAULT_MOD_RATE_HZ = 24f

        /**
         * The span a contour's *length* control covers: twenty seconds down to five milliseconds.
         *
         * Cycles of the list per second, so it means a note length whatever [amp]'s `points` is —
         * `rateHz = cycleHz * points`, the same derivation D3 uses for pitch. **Mirrors
         * `kMinAmpCycleHz` and `kMaxAmpCycleHz` in `cpp/parts.h`**, which is what CC 74 maps onto,
         * so the slider and the controller cover the same ground rather than nearly the same.
         * `EngineParamMirrorTest` asserts it.
         */
        const val MIN_AMP_CYCLE_HZ = 0.05f
        const val MAX_AMP_CYCLE_HZ = 200f
    }
}

/**
 * The voice on each of the sixteen MIDI channels.
 *
 * Deliberately the same shape as [ChannelDestinations] — `forChannel`, `with`, `bounded`, a
 * total accessor and a repair on load — because it answers the same kind of question about the
 * same sixteen addresses, and two channel-keyed types that behaved differently would be a trap.
 */
@Serializable
data class InternalParts(
    val perChannel: List<InternalPart> = List(CHANNELS) {
        // A different seed per channel, so sixteen untouched parts are sixteen different sounds
        // rather than the same one addressed sixteen ways. A seed is the whole description of a
        // Walk, so this is the cheapest possible variety.
        //
        // The contour gets its own seed, offset past the channel numbers so that a part's shape is
        // not the first six breakpoints of its own waveform.
        InternalPart(
            walk = WalkParams(rateHz = InternalPart.DEFAULT_FREE_RATE_HZ, seed = it.toLong()),
            amp = InternalPart().amp.copy(seed = (it + CHANNELS).toLong()),
            mod = InternalPart().mod.copy(seed = (it + 2 * CHANNELS).toLong())
        )
    },

    /**
     * The engine's output level in dB, before its saturator: a level at the quiet end and a drive
     * at the loud end, since the saturator never passes full scale.
     *
     * Referenced to the old fixed pre-gain of 0.25, which put one full-scale voice near -15 dBFS —
     * quiet on a phone speaker — so the default sits 6 dB above it. One value for all sixteen
     * parts, because it is the instrument's volume rather than any one sound's; each part keeps
     * its own [InternalPart.level]. **Mirrors `kMinOutputDb`, `kMaxOutputDb` and
     * `kDefaultOutputDb` in `cpp/parts.h`.**
     */
    val outputDb: Float = DEFAULT_OUTPUT_DB,

    /** The space every part's [InternalPart.send] goes to. One for the instrument, like [outputDb]. */
    val space: SpaceSettings = SpaceSettings(),

    /** The echo every part's [InternalPart.echoSend] goes to. One for the instrument, like [space]. */
    val echo: EchoSettings = EchoSettings()
) {

    /**
     * The voice on [channel]. Out-of-range channels answer the default.
     *
     * Total by construction, for the reason [ChannelDestinations.forChannel] is: this is read
     * on the path that publishes to the engine, and a throw there would take out a thread
     * mid-send.
     */
    fun forChannel(channel: Int): InternalPart =
        perChannel.getOrElse(channel and 0x0F) { InternalPart() }

    fun with(channel: Int, part: InternalPart): InternalParts {
        val ch = channel and 0x0F
        if (forChannel(ch) == part) return this
        val next = bounded().perChannel.toMutableList()
        next[ch] = part
        return copy(perChannel = next)
    }

    /**
     * This, resized to exactly sixteen entries and each of them bounded.
     *
     * A preset is a file on a device the user can reach, and these values go straight into an
     * audio callback: a zero `points` is a hang rather than a wrong sound, so the repair happens
     * on load and not on trust.
     */
    fun bounded(): InternalParts = InternalParts(
        List(CHANNELS) { perChannel.getOrElse(it) { InternalPart() }.bounded() },
        if (outputDb.isFinite()) outputDb.coerceIn(MIN_OUTPUT_DB, MAX_OUTPUT_DB) else DEFAULT_OUTPUT_DB,
        space.bounded(),
        echo.bounded()
    )

    fun withSpace(next: SpaceSettings): InternalParts = copy(space = next).bounded()

    fun withEcho(next: EchoSettings): InternalParts = copy(echo = next).bounded()

    fun withOutputDb(db: Float): InternalParts = copy(outputDb = db).bounded()

    /**
     * This, with the first eight channels playing [STARTER_KIT]: what a new project sounds like.
     *
     * Applied where a project is made — the first launch and "new" — never as the class's default,
     * because a default is also what a saved part without a machine field reads as, and a project
     * written before the machines existed must not wake up playing drums.
     */
    fun withStarterKit(): InternalParts = copy(perChannel = perChannel.mapIndexed { ch, part ->
        val kit = STARTER_KIT.getOrNull(ch)?.let(part::withMachine) ?: part
        // The two hats share a choke group, as on a drum machine: the closed one cuts the open one.
        if (ch in STARTER_HATS) kit.copy(chokeGroup = 1) else kit
    })

    companion object {
        const val CHANNELS = 16
        const val MIN_OUTPUT_DB = -24f
        const val MAX_OUTPUT_DB = 18f
        const val DEFAULT_OUTPUT_DB = 6f

        /**
         * A drum kit on channels 1–8, in the order a drum machine's tracks usually run: kick,
         * snare, closed and open hat, clap, tom, rim, cymbal. A new project should make a drum
         * sound on the first tap, not the abstract Walk voice the parts default to.
         */
        val STARTER_KIT: List<DrumMachine> = listOf(
            DrumMachine.ANALOG_KICK, DrumMachine.ANALOG_SNARE, DrumMachine.ANALOG_CLOSED_HAT, DrumMachine.ANALOG_OPEN_HAT,
            DrumMachine.ANALOG_CLAP, DrumMachine.FM_TOM, DrumMachine.ANALOG_RIM, DrumMachine.ANALOG_CYMBAL
        )

        /** The starter kit's closed and open hat, which choke each other. */
        val STARTER_HATS = setOf(2, 3)
    }
}

/**
 * Which parameter a control is aiming at.
 *
 * Plain integers because the far end is C++ — `audio_engine.cpp` mirrors this list and the two
 * must agree. `EngineParamTest` asserts the values rather than leaving the agreement to a
 * comment, since a silent renumbering here would send a gravity value to a rate.
 *
 * Every number in the CC block now reaches something; nothing here is reserved.
 *
 * `points`, `seed`, the envelope mode and Walk C's target are absent, permanently: the first two
 * restructure a breakpoint list, and all four describe what a part *is* rather than where one of
 * its controls is standing. They come from the patch.
 *
 * [SOURCE] and [BODY] are the exception, and a deliberate one (docs/voice-engines.md E9). They also
 * describe what a part is, but they take effect at the next strike, where rebuilding a voice costs
 * nothing because the voice is new anyway — so putting them on a CC costs nothing either, and buys
 * a p-lock that changes the engine per step.
 */
object EngineParam {
    const val LEVEL = 0
    const val RATE = 1
    const val VALUE_DRIFT = 2
    const val DURATION_DRIFT = 3
    const val GRAVITY = 4
    const val DISTRIBUTION = 5

    /** Walk B's rate, which is how long a note lasts. */
    const val AMP_RATE = 6

    /** Walk B's value drift: how much the contour differs from hit to hit. */
    const val AMP_VALUE_DRIFT = 7

    const val FOLD = 8
    const val DECIMATE = 9

    /** Walk C's rate. The whole span, 0.01 Hz to 96 kHz — the horizon control. */
    const val MOD_RATE = 10

    /** How far Walk C pulls, signed. The CC's centre is off and its lower half inverts. */
    const val MOD_DEPTH = 11

    /** Between the speakers. CC 10, the MIDI spec's pan: 0 left, 64 centre, 127 right. */
    const val PAN = 12

    /** How much of the part goes to the space. CC 91, the MIDI spec's reverb send. */
    const val SEND = 13

    /**
     * Which [VoiceSource] reads Walk A, in ten zones: CC 87. Reaches the next note, which is what
     * lets a p-lock change the engine per step (docs/voice-engines.md E9).
     */
    const val SOURCE = 14

    /** Which [VoiceBody] the voice plays into, in three zones: CC 88. Reaches the next note. */
    const val BODY = 15

    /** The body's four settings: CC 92 to 95, clear of every Volca mapping (E6). */
    const val BODY_TUNE = 16
    const val BODY_DECAY = 17
    const val BODY_DAMP = 18
    const val BODY_MIX = 19

    /** Waveset mode, shape and mix: CC 3, 9 and 102. */
    const val WAVESET_MODE = 20
    const val WAVESET_AMOUNT = 21
    const val WAVESET_MIX = 22

    /**
     * Which [DrumMachine] the part plays, in [DrumMachine.ZONES] zones: CC 115. Reaches the next
     * note, so a lock can change the machine per step (docs/drum-machines.md M3).
     */
    const val MACHINE = 23

    /**
     * The machine's eight controls, [MACHINE_0] to [MACHINE_0] + 7: CC 12, 13, 35, 41, 44, 45, 62
     * and 63 (see `AudioEngineSink.MACHINE_CONTROL_CCS` for why those).
     */
    const val MACHINE_0 = 24

    /**
     * How much of the part goes to the echo, after its pan: CC 54 (see `AudioEngineSink.ECHO_CC`).
     * Last because the numbers are saved, in every voice lock.
     */
    const val ECHO = 32

    /** One past the last. The native side rejects anything at or above this. */
    const val COUNT = 33
}

/**
 * Which channel a track's notes land on, and therefore which internal voice plays them.
 *
 * The engine is addressed by channel because a channel is the only address a note carries (see
 * `data/InternalPart.kt`), while the user is looking at a *track*, which stores its channel.
 * (While the Volca Drum was supported the answer also depended on its split or single channel
 * mode.)
 *
 * A pure function of state the screen has already collected, rather than a view-model method
 * reading its own fields: called during composition, the latter would not recompose when a
 * track's channel changed, and the panel would go on editing the voice the track used to play
 * through.
 *
 * The consequence worth seeing rather than hiding: two tracks pointed at one channel edit one
 * voice, exactly as two tracks pointed at one part of a real multitimbral synth do.
 */
fun internalChannelForTrack(trackIdx: Int, tracks: List<Track>): Int =
    (tracks.getOrNull(trackIdx)?.genericConfig?.midiChannel ?: 0) and 0x0F
