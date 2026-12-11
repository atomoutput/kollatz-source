package com.atomoutput.kollatz.param

import com.atomoutput.kollatz.data.ControlScope
import com.atomoutput.kollatz.data.DriftDistribution
import com.atomoutput.kollatz.data.DrumMachine
import com.atomoutput.kollatz.data.EnvelopeMode
import com.atomoutput.kollatz.data.GlitchPatch
import com.atomoutput.kollatz.data.InternalPart
import com.atomoutput.kollatz.data.ModDestination
import com.atomoutput.kollatz.data.RateMode
import com.atomoutput.kollatz.data.VoiceBody
import com.atomoutput.kollatz.data.VoiceSource
import com.atomoutput.kollatz.data.WalkParams
import com.atomoutput.kollatz.data.WavesetMode
import com.atomoutput.kollatz.data.sourceHeard
import com.atomoutput.kollatz.data.bodyHeard

/**
 * The internal voice: what a note on a channel sounds like. Sound mode's source, contour, body,
 * character and modulator pages, and the level, pan and send that mix mode shows.
 *
 * Addressed by channel, not track, because the engine is (see [InternalPart]); the frame asks
 * which channel the focused track plays on. Every write is a plain edit of the project, which the
 * engine follows, so a drag is one undo entry.
 */
object VoiceParams {

    /**
     * @param heard whether the setting does anything on the channel: false leaves its cell absent,
     *   as for the source on a part whose drum machine plays instead (see [sourceHeard]).
     */
    private fun voice(
        key: String, name: String, domain: Domain, unit: String = "",
        labelOf: ((InternalPart) -> String?)? = null,
        heard: ((GlitchPatch, Int) -> Boolean)? = null,
        domainOf: ((GlitchPatch, Int) -> Domain?)? = null,
        read: (InternalPart) -> Float,
        write: (InternalPart, Float) -> InternalPart
    ) = ParamSpec(ParamId(key), name, ParamScope.CHANNEL, domain, unit,
        labelOf = labelOf?.let { f -> { p: GlitchPatch, a: ParamAddress -> if (a.index in 0..15) f(p.internalParts.forChannel(a.index)) else null } },
        domainOf = domainOf?.let { f -> { p: GlitchPatch, a: ParamAddress -> if (a.index in 0..15) f(p, a.index) else null } },
        read = { p, a ->
            if (a.index !in 0..15 || heard?.invoke(p, a.index) == false) null
            else read(p.internalParts.forChannel(a.index))
        },
        write = { p, a, v ->
            if (a.index !in 0..15) p else {
                val part = p.internalParts.forChannel(a.index)
                val next = write(part, v)
                if (next == part) p else p.copy(internalParts = p.internalParts.with(a.index, next))
            }
        })

    /** A setting of one of the part's three Walks, bounded on every write as the engine bounds it. */
    private fun walkOf(
        key: String, name: String, domain: Domain, unit: String = "",
        labelOf: ((InternalPart) -> String?)? = null,
        heard: ((GlitchPatch, Int) -> Boolean)? = null,
        get: (InternalPart) -> WalkParams, put: (InternalPart, WalkParams) -> InternalPart,
        read: (WalkParams) -> Float, write: (WalkParams, Float) -> WalkParams
    ) = voice(key, name, domain, unit, labelOf, heard,
        read = { read(get(it)) },
        write = { part, v ->
            val before = get(part)
            val after = write(before.bounded(), v).bounded()
            if (after == before) part else put(part, after)
        })

    private fun percent(default: Float) = Domain.Continuous(0f, 1f, default, shown = 100f)
    private val PART = InternalPart()

    // ---- what a drum machine leaves heard (docs/drum-machines.md M2) ----------------------
    // A machine plays instead of the source and the contour, so on its part the settings only
    // they read do nothing, and their cells are absent. All of them come back while a step locks
    // the machine off, because that step plays them. Two are still read beside a machine: a bank
    // body reads Walk A's list as its spectrum, so its points stay, and its rate in FREE.

    /** The source and contour are heard: no machine, or a step that plays without one. */
    private val SOURCE_HEARD: (GlitchPatch, Int) -> Boolean = { p, ch -> p.sourceHeard(ch) }

    /** Walk A's list is heard: as the source, or as a bank body's spectrum beside a machine. */
    private val LIST_HEARD: (GlitchPatch, Int) -> Boolean = { p, ch ->
        p.sourceHeard(ch) || p.internalParts.forChannel(ch).body == VoiceBody.BANK
    }

    /** Walk A's rate is heard: as the source, or in FREE as how fast a bank body's spectrum drifts. */
    private val RATE_HEARD: (GlitchPatch, Int) -> Boolean = { p, ch ->
        p.sourceHeard(ch) || p.internalParts.forChannel(ch).let { it.body == VoiceBody.BANK && it.rateMode == RateMode.FREE }
    }
    private val LAWS = Domain.Choice(DriftDistribution.entries.map { it.name.lowercase() })

    // ---- source: walk A, the waveform ----------------------------------------------------

    val SOURCE = voice("voice.source", "source", Domain.Choice(VoiceSource.entries.map { it.label.lowercase() }),
        heard = SOURCE_HEARD, read = { it.source.ordinal.toFloat() }, write = { p, v -> p.copy(source = VoiceSource.entries[v.toInt()]) })

    /** Whether the note tunes the waveform, or a rate does and the note only strikes it. */
    val TUNING = voice("voice.tuning", "tuning", Domain.Choice(listOf("note", "free")),
        read = { it.rateMode.ordinal.toFloat() }, write = { p, v -> p.copy(rateMode = RateMode.entries[v.toInt()]) })

    private fun a(key: String, name: String, domain: Domain, unit: String = "", labelOf: ((InternalPart) -> String?)? = null,
                  heard: ((GlitchPatch, Int) -> Boolean)? = null,
                  read: (WalkParams) -> Float, write: (WalkParams, Float) -> WalkParams) =
        walkOf(key, name, domain, unit, labelOf, heard, { it.walk }, { p, w -> p.copy(walk = w) }, read, write)

    val RATE = a("voice.rate", "rate", Domain.Log(WalkParams.MIN_RATE_HZ, WalkParams.MAX_RATE_HZ, PART.walk.rateHz), "Hz",
        heard = RATE_HEARD, read = { it.rateHz }, write = { w, v -> w.copy(rateHz = v) })
    val POINTS = a("voice.points", "points", Domain.Whole(WalkParams.MIN_POINTS, WalkParams.MAX_POINTS, PART.walk.points),
        heard = LIST_HEARD, read = { it.points.toFloat() }, write = { w, v -> w.copy(points = v.toInt()) })

    /**
     * What each source calls the three Walk controls it reads: a Hénon map's "a" is Walk A's value
     * drift. On a part playing a drum machine they say how it varies from hit to hit
     * (docs/drum-machines.md M6): its timbre, its pitch, and how hard both lean back home.
     */
    val VALUE_DRIFT = a("voice.valueDrift", "value drift", percent(PART.walk.valueDrift), "%",
        labelOf = { if (it.machine != DrumMachine.NONE) "vary" else it.source.valueDriftLabel?.lowercase() },
        read = { it.valueDrift }, write = { w, v -> w.copy(valueDrift = v) })
    val TIME_DRIFT = a("voice.timeDrift", "timing drift", percent(PART.walk.durationDrift), "%",
        labelOf = { if (it.machine != DrumMachine.NONE) "pitch vary" else it.source.durationDriftLabel?.lowercase() },
        read = { it.durationDrift }, write = { w, v -> w.copy(durationDrift = v) })
    val GRAVITY = a("voice.gravity", "gravity", percent(PART.walk.gravity), "%",
        labelOf = { if (it.machine != DrumMachine.NONE) "home" else it.source.gravityLabel?.lowercase() },
        read = { it.gravity }, write = { w, v -> w.copy(gravity = v) })
    val LAW = a("voice.law", "law", LAWS,
        read = { it.distribution.ordinal.toFloat() }, write = { w, v -> w.copy(distribution = DriftDistribution.entries[v.toInt()]) })

    /** The waveform's seed. Flicked on the display rather than set in a cell: a seed is a name, not an amount. */
    val SEED = a("voice.seed", "seed", Domain.Whole(0, 99_999, 0, digits = 5),
        read = { it.seed.coerceIn(0L, 99_999L).toFloat() }, write = { w, v -> w.copy(seed = v.toLong()) })

    // ---- machine: a drum machine in place of source and contour ----------------------------

    /**
     * Which drum machine the part plays, or none (docs/drum-machines.md). Its home is the machine
     * page's display, where the three families are laid out to pick from; choosing one brings its
     * controls with it.
     */
    val MACHINE = voice("voice.machine", "machine", Domain.Choice(DrumMachine.entries.map { it.label }),
        read = { it.machine.ordinal.toFloat() }, write = { p, v -> p.withMachine(DrumMachine.entries[v.toInt()]) })

    /**
     * The machine's eight controls, named by the machine: slot 0 is always its pitch and slot 1
     * how long it lasts. A slot the machine does not have, or any slot with no machine, is absent,
     * so its cell is left empty rather than offering a control that does nothing.
     */
    val MACHINE_CONTROLS: List<ParamSpec> = List(DrumMachine.CONTROLS) { i ->
        ParamSpec(ParamId("voice.machine.$i"), "control ${i + 1}", ParamScope.CHANNEL, percent(0.5f), "%",
            labelOf = { p, a -> if (a.index in 0..15) p.internalParts.forChannel(a.index).machine.controls[i] else null },
            read = { p, a ->
                if (a.index !in 0..15) null else {
                    val part = p.internalParts.forChannel(a.index)
                    if (part.machine.controls[i] == null) null else part.machineParams.getOrElse(i) { part.machine.defaults[i] }
                }
            },
            write = { p, a, v ->
                if (a.index !in 0..15) p else {
                    val part = p.internalParts.forChannel(a.index).bounded()
                    if (part.machine.controls[i] == null || part.machineParams[i] == v) p
                    else p.copy(internalParts = p.internalParts.with(a.index,
                        part.copy(machineParams = part.machineParams.toMutableList().also { it[i] = v })))
                }
            })
    }

    /**
     * How much of each machine control's hit-to-hit variation is heard (docs/drum-machines.md M6):
     * the machine page's second bank, named "vary" and the control's own name. Vary and pitch vary on
     * the source page say how far the controls wander; these say which of them may, so the decay can
     * breathe while the pitch holds still. Absent where the control is, and while nothing varies
     * at all, since then there is nothing to let through.
     */
    val MACHINE_VARY: List<ParamSpec> = List(DrumMachine.CONTROLS) { i ->
        ParamSpec(ParamId("voice.machine.vary.$i"), "vary ${i + 1}", ParamScope.CHANNEL, percent(1f), "%",
            labelOf = { p, a -> if (a.index in 0..15) p.internalParts.forChannel(a.index).machine.controls[i]?.let { "vary $it" } else null },
            read = { p, a ->
                if (a.index !in 0..15) null else {
                    val part = p.internalParts.forChannel(a.index)
                    val drift = if (i == 0) part.walk.durationDrift else part.walk.valueDrift
                    if (part.machine.controls[i] == null || drift <= 0f) null else part.machineVary.getOrElse(i) { 1f }
                }
            },
            write = { p, a, v ->
                if (a.index !in 0..15) p else {
                    val part = p.internalParts.forChannel(a.index).bounded()
                    if (part.machine.controls[i] == null || part.machineVary[i] == v) p
                    else p.copy(internalParts = p.internalParts.with(a.index,
                        part.copy(machineVary = part.machineVary.toMutableList().also { it[i] = v })))
                }
            })
    }

    // ---- contour: walk B, the amplitude --------------------------------------------------

    val ENVELOPE = voice("voice.envelope", "envelope", Domain.Choice(listOf("one shot", "sustain")),
        read = { it.envelope.ordinal.toFloat() }, write = { p, v -> p.copy(envelope = EnvelopeMode.entries[v.toInt()]) })

    val CONTROLS = voice("voice.controls", "controls", Domain.Choice(listOf("live", "per note")),
        read = { it.controls.ordinal.toFloat() }, write = { p, v -> p.copy(controls = ControlScope.entries[v.toInt()]) })

    /** Which choke group the part is in: striking one part of a group cuts the others, as hats do. */
    val CHOKE = voice("voice.choke", "choke", Domain.Choice(listOf("off") + (1..InternalPart.MAX_CHOKE_GROUP).map { "group $it" }),
        read = { it.chokeGroup.toFloat() }, write = { p, v -> p.copy(chokeGroup = v.toInt()) })

    /** A setting of Walk B, the contour, which a drum machine replaces: absent on its part (M2). */
    private fun b(key: String, name: String, domain: Domain, unit: String = "",
                  read: (WalkParams) -> Float, write: (WalkParams, Float) -> WalkParams) =
        walkOf(key, name, domain, unit, null, SOURCE_HEARD, { it.amp }, { p, w -> p.copy(amp = w) }, read, write)

    /**
     * How long the contour takes once through, in seconds: one cycle of its list. The engine's
     * contour rate is that many cycles a second times its points, so the length holds when points
     * change.
     */
    val LENGTH = b("voice.length", "length",
        Domain.Log(1f / InternalPart.MAX_AMP_CYCLE_HZ, 1f / InternalPart.MIN_AMP_CYCLE_HZ, PART.amp.points / PART.amp.rateHz), "s",
        read = { it.points / it.rateHz }, write = { w, v -> w.copy(rateHz = w.points / v) })
    val AMP_POINTS = b("voice.amp.points", "points", Domain.Whole(WalkParams.MIN_POINTS, WalkParams.MAX_POINTS, PART.amp.points),
        read = { it.points.toFloat() },
        write = { w, v -> val seconds = w.points / w.rateHz; w.copy(points = v.toInt(), rateHz = v.toInt() / seconds) })
    val AMP_VALUE_DRIFT = b("voice.amp.valueDrift", "value drift", percent(PART.amp.valueDrift), "%",
        read = { it.valueDrift }, write = { w, v -> w.copy(valueDrift = v) })
    val AMP_TIME_DRIFT = b("voice.amp.timeDrift", "timing drift", percent(PART.amp.durationDrift), "%",
        read = { it.durationDrift }, write = { w, v -> w.copy(durationDrift = v) })
    val AMP_GRAVITY = b("voice.amp.gravity", "gravity", percent(PART.amp.gravity), "%",
        read = { it.gravity }, write = { w, v -> w.copy(gravity = v) })
    val AMP_LAW = b("voice.amp.law", "law", LAWS,
        read = { it.distribution.ordinal.toFloat() }, write = { w, v -> w.copy(distribution = DriftDistribution.entries[v.toInt()]) })

    // ---- body ----------------------------------------------------------------------------

    val BODY = voice("voice.body", "body", Domain.Choice(listOf("none", "string", "bank")),
        read = { it.body.ordinal.toFloat() }, write = { p, v -> p.copy(body = VoiceBody.entries[v.toInt()]) })
    /** A body's settings, absent while the part has no body and no step locks one on. */
    private val BODY_HEARD: (GlitchPatch, Int) -> Boolean = { p, ch -> p.bodyHeard(ch) }

    val BODY_TUNE = voice("voice.body.tune", "tune", Domain.Continuous(0f, 1f, PART.bodyTune, shown = 100f),
        heard = BODY_HEARD, read = { it.bodyTune }, write = { p, v -> p.copy(bodyTune = v) })
    val BODY_DECAY = voice("voice.body.decay", "decay", percent(PART.bodyDecay), "%",
        heard = BODY_HEARD, read = { it.bodyDecay }, write = { p, v -> p.copy(bodyDecay = v) })
    val BODY_DAMP = voice("voice.body.damp", "damping", percent(PART.bodyDamp), "%",
        heard = BODY_HEARD, read = { it.bodyDamp }, write = { p, v -> p.copy(bodyDamp = v) })
    val BODY_MIX = voice("voice.body.mix", "body mix", percent(PART.bodyMix), "%",
        heard = BODY_HEARD, read = { it.bodyMix }, write = { p, v -> p.copy(bodyMix = v) })

    // ---- character -----------------------------------------------------------------------

    val WAVESET = voice("voice.waveset", "process", Domain.Choice(WavesetMode.entries.map { it.label.lowercase() }),
        read = { it.wavesetMode.ordinal.toFloat() }, write = { p, v -> p.copy(wavesetMode = WavesetMode.entries[v.toInt()]) })
    val WAVESET_AMOUNT = voice("voice.waveset.amount", "amount", percent(PART.wavesetAmount), "%",
        read = { it.wavesetAmount }, write = { p, v -> p.copy(wavesetAmount = v) })
    val WAVESET_MIX = voice("voice.waveset.mix", "process mix", percent(PART.wavesetMix), "%",
        read = { it.wavesetMix }, write = { p, v -> p.copy(wavesetMix = v) })
    val FOLD = voice("voice.fold", "fold", percent(PART.fold), "%", read = { it.fold }, write = { p, v -> p.copy(fold = v) })
    val DECIMATE = voice("voice.decimate", "decimate", percent(PART.decimate), "%",
        read = { it.decimate }, write = { p, v -> p.copy(decimate = v) })

    // ---- modulator: walk C ---------------------------------------------------------------

    /**
     * Where the modulator points. Chosen on a map in the display ([ModDestinationMap]), or dragged
     * through in the engine's order; either way each is called what the map calls it on this part.
     */
    val MOD_DESTINATION = voice("voice.mod.destination", "destination", Domain.Choice(ModDestination.entries.map { it.label.lowercase() }),
        domainOf = { p, ch -> Domain.Choice(ModDestinationMap.labels(p.internalParts.forChannel(ch), p.sourceHeard(ch))) },
        read = { it.modDestination.ordinal.toFloat() }, write = { p, v -> p.copy(modDestination = ModDestination.entries[v.toInt()]) })

    /** Its own modulator, or another channel's loudness. */
    val MOD_SOURCE = voice("voice.mod.source", "listens to", Domain.Choice(listOf("own") + List(16) { "ch%02d".format(it + 1) }),
        read = { (it.modSource + 1).toFloat() }, write = { p, v -> p.copy(modSource = v.toInt() - 1) })
    val MOD_STRIKES = voice("voice.mod.strikes", "strikes", onOff(),
        read = { if (it.modStrikes) 1f else 0f }, write = { p, v -> p.copy(modStrikes = v >= 1f) })
    val MOD_DEPTH = voice("voice.mod.depth", "depth", Domain.Continuous(-1f, 1f, 0f, shown = 100f), "%",
        read = { it.modDepth }, write = { p, v -> p.copy(modDepth = v) })

    private fun c(key: String, name: String, domain: Domain, unit: String = "",
                  read: (WalkParams) -> Float, write: (WalkParams, Float) -> WalkParams) =
        walkOf(key, name, domain, unit, null, null, { it.mod }, { p, w -> p.copy(mod = w) }, read, write)

    val MOD_RATE = c("voice.mod.rate", "rate", Domain.Log(WalkParams.MIN_RATE_HZ, WalkParams.MAX_RATE_HZ, PART.mod.rateHz), "Hz",
        read = { it.rateHz }, write = { w, v -> w.copy(rateHz = v) })
    val MOD_POINTS = c("voice.mod.points", "points", Domain.Whole(WalkParams.MIN_POINTS, WalkParams.MAX_POINTS, PART.mod.points),
        read = { it.points.toFloat() }, write = { w, v -> w.copy(points = v.toInt()) })
    val MOD_VALUE_DRIFT = c("voice.mod.valueDrift", "value drift", percent(PART.mod.valueDrift), "%",
        read = { it.valueDrift }, write = { w, v -> w.copy(valueDrift = v) })
    val MOD_TIME_DRIFT = c("voice.mod.timeDrift", "timing drift", percent(PART.mod.durationDrift), "%",
        read = { it.durationDrift }, write = { w, v -> w.copy(durationDrift = v) })
    val MOD_GRAVITY = c("voice.mod.gravity", "gravity", percent(PART.mod.gravity), "%",
        read = { it.gravity }, write = { w, v -> w.copy(gravity = v) })
    val MOD_LAW = c("voice.mod.law", "law", LAWS,
        read = { it.distribution.ordinal.toFloat() }, write = { w, v -> w.copy(distribution = DriftDistribution.entries[v.toInt()]) })

    // ---- mix: level, pan and the two sends, which mix mode's faders show ------------------

    val LEVEL = voice("voice.level", "level", percent(PART.level), "%", read = { it.level }, write = { p, v -> p.copy(level = v) })
    val PAN = voice("voice.pan", "pan", Domain.Continuous(-1f, 1f, 0f, shown = 100f),
        read = { it.pan }, write = { p, v -> p.copy(pan = v) })
    // "space send" in words, though the key stays `voice.send`: keys are stored data (learnt controls).
    val SEND = voice("voice.send", "space send", percent(PART.send), "%", read = { it.send }, write = { p, v -> p.copy(send = v) })
    val ECHO = voice("voice.echo", "echo send", percent(PART.echoSend), "%", read = { it.echoSend }, write = { p, v -> p.copy(echoSend = v) })

    val all: List<ParamSpec> = listOf(
        SOURCE, TUNING, RATE, POINTS, VALUE_DRIFT, TIME_DRIFT, GRAVITY, LAW, SEED, MACHINE,
        ENVELOPE, CONTROLS, CHOKE, LENGTH, AMP_POINTS, AMP_VALUE_DRIFT, AMP_TIME_DRIFT, AMP_GRAVITY, AMP_LAW,
        BODY, BODY_TUNE, BODY_DECAY, BODY_DAMP, BODY_MIX,
        WAVESET, WAVESET_AMOUNT, WAVESET_MIX, FOLD, DECIMATE,
        MOD_DESTINATION, MOD_SOURCE, MOD_STRIKES, MOD_DEPTH, MOD_RATE, MOD_POINTS, MOD_VALUE_DRIFT, MOD_TIME_DRIFT, MOD_GRAVITY, MOD_LAW,
        LEVEL, PAN, SEND, ECHO
    ) + MACHINE_CONTROLS + MACHINE_VARY
}
