package com.atomoutput.kollatz.data

/**
 * A value brought inside its documented range, and what had to be changed to get it there.
 *
 * [repairs] is a de-duplicated, capped list — a file with six thousand bad velocities is
 * one thing wrong with it, not six thousand — and is meant to be shown to whoever asked
 * for the import.
 */
data class Validated<T>(val value: T, val repairs: List<String>, val repairCount: Int = repairs.size) {
    val isClean: Boolean get() = repairCount == 0
}

/**
 * The boundary between a decoded file and domain state.
 *
 * Deserialization checks types and nothing else. A preset — hand-edited, produced by a
 * newer version, corrupted in transit, or simply hostile — could put values into the app
 * that the code downstream assumes cannot exist. Several of them are not merely wrong,
 * they are fatal, because the playback loop indexes and divides by them:
 *
 * - `bpm` of zero divides by zero in the tick loop.
 * - `stepCount`, `beatRepeatLength` or a lane's `stepCount` of zero is a modulo by zero.
 * - A negative track `offset` indexes before the start of the step list.
 * - A project needs at least one track: the code that focuses and plays tracks assumes one.
 * - `NaN` in a float field survives `coerceIn` — comparisons against it are all false —
 *   and reaches the transport as a zero-length step.
 *
 * The rest are not crashes but wrong output: MIDI values outside 0..127 are masked with
 * `and 0x7F` on the way to the wire, so a channel of 42 silently becomes channel 10 and a
 * note of 200 becomes note 72. Bounding them here means the app plays what the file says
 * or says what it corrected — not something else without comment.
 *
 * Nothing is rejected outright. A preset is somebody's work, and refusing the whole file
 * over one bad number would be the worse failure; every value is instead brought into
 * range and the change is reported.
 */
object PatchValidation {

    const val MAX_TRACKS = 16
    /** A Volca Drum project's six parts: the tracks it opens with, now that it opens as generic. */
    const val VOLCA_TRACKS = 6
    const val MAX_STEPS = 64
    const val MAX_MOD_LANES = 8
    const val MAX_TRIGGER_LANES = 8
    const val MAX_LFOS = 8
    const val MAX_CC_SLIDERS = 16
    const val MAX_CHORD_NOTES = 16
    const val MAX_CLIP_SCENES = 64

    /** Places in a scene chain: as many as there can be scenes. */
    const val MAX_CHAIN = 64
    const val MAX_SNAPSHOTS = 32
    const val MAX_RULES = 64
    const val MAX_ACID_STEPS = 64
    /** HEADS carries one primary playhead and three secondaries, read positionally. */
    const val HEADS_PLAYHEADS = 4
    const val MAX_NAME_LENGTH = 64
    const val MAX_LABEL_LENGTH = 32
    /** How many distinct repairs are worth telling somebody about. */
    const val MAX_REPORTED_REPAIRS = 20

    // ==================== ENTRY POINTS ====================

    fun validate(patch: GlitchPatch): Validated<GlitchPatch> {
        val r = Repairs()
        val value = patch(patch, r)
        return Validated(value, r.list(), r.count)
    }

    fun validate(sound: TrackSound): Validated<TrackSound> {
        val r = Repairs()
        val value = trackSound(sound, r)
        return Validated(value, r.list(), r.count)
    }

    fun validate(kit: DrumKit): Validated<DrumKit> {
        val r = Repairs()
        val value = kit.copy(
            name = r.name(kit.name, "kit name"),
            tracks = r.capped(kit.tracks, MAX_TRACKS, "kit track count").map { trackSound(it, r) }
        )
        return Validated(value, r.list(), r.count)
    }

    // ==================== PATCH ====================

    private fun patch(p: GlitchPatch, r: Repairs): GlitchPatch {
        // Volca Drum support was removed on 14 November 2026. A project saved in that mode opens
        // as generic: its six parts, the only tracks it played, each a track on its own channel
        // (1 to 6, as split mode had them) playing the track's note, which a Volca in split mode
        // still answers. The parts' sounds were CCs the app no longer sends, and the model no longer
        // has fields for them, so they are dropped when the file is next saved.
        val wasVolca = p.deviceMode == DeviceMode.VOLCA_DRUM
        var tracks = r.capped(p.tracks, MAX_TRACKS, "track count")
        if (wasVolca) {
            r.note("a Volca Drum project, opened as generic")
            tracks = List(VOLCA_TRACKS) { i ->
                val t = tracks.getOrNull(i) ?: Track(id = i)
                t.copy(genericConfig = t.genericConfig.copy(midiChannel = i))
            }
        }
        val required = 1
        if (tracks.size < required) {
            r.note("track count below the minimum for this device mode")
            tracks = tracks + List(required - tracks.size) { i ->
                val idx = tracks.size + i
                Track(id = idx, genericConfig = GenericTrackConfig(midiChannel = idx and 0x0F))
            }
        }
        // Track identity is positional everywhere downstream; a file carrying duplicate or
        // arbitrary ids would make labels and lookups disagree with playback.
        // The note a Generic track plays on a step without notes of its own, which old files
        // need to keep a tie that was set on such a step. See SequencerStep.withLegacyNotesMoved.
        val fallbackPitches = tracks.map { t ->
            t.genericConfig.noteNumber.coerceIn(0, 127)
        }
        val validTracks = tracks.mapIndexed { idx, t ->
            track(if (t.id == idx) t else t.copy(id = idx).also { r.note("track id") }, r, fallbackPitches[idx])
        }
        val trackRange = validTracks.indices
        val fallbackOf = { trackIdx: Int -> fallbackPitches.getOrNull(trackIdx) }

        return p.copy(
            deviceMode = DeviceMode.GENERIC,
            name = r.name(p.name, "patch name"),
            bpm = r.int(p.bpm, 30, 300, "bpm"),
            tracks = validTracks,
            speedMultiplier = r.float(p.speedMultiplier, 0.25f, 2.0f, 1.0f, "speed modifier"),
            beatRepeatLength = r.int(p.beatRepeatLength, 1, 16, "beat repeat length"),
            masterSwing = r.int(p.masterSwing, 0, 100, "master swing"),
            patternPlayCount = r.int(p.patternPlayCount, 0, Int.MAX_VALUE, "pattern play count"),
            paramScatter = r.int(p.paramScatter, 0, 100, "param scatter"),
            masterGenerativeBars = r.int(p.masterGenerativeBars, 1, 64, "master generative bars"),
            masterDensity = r.int(p.masterDensity, 0, 100, "master density"),
            randIntensity = r.int(p.randIntensity, 0, 100, "rand intensity"),
            randProtectedTracks = p.randProtectedTracks.filterTo(mutableSetOf()) { it in trackRange }
                .also { if (it.size != p.randProtectedTracks.size) r.note("protected track index") },
            vectorPad = vectorPad(p.vectorPad, r),
            internalParts = internalParts(p.internalParts, r),
            scaleConfig = scale(p.scaleConfig, r),
            clipScenes = r.capped(p.clipScenes, MAX_CLIP_SCENES, "clip scene count")
                .map { clipScene(it, trackRange, fallbackOf, r) },
            // A chain names scenes by id: one no longer in the project is a place that plays nothing.
            sceneChain = r.capped(p.sceneChain, MAX_CHAIN, "chain length")
                .filter { id -> p.clipScenes.any { it.id == id } }
                .also { if (it.size != p.sceneChain.size.coerceAtMost(MAX_CHAIN)) r.note("chain scene") },
            chainBars = r.int(p.chainBars, 1, 64, "chain bars"),
            conditionalRules = r.capped(p.conditionalRules, MAX_RULES, "conditional rule count")
                .map { rule(it, trackRange, r) },
            compositionSnapshots = r.cappedMap(p.compositionSnapshots, MAX_SNAPSHOTS, "snapshot count")
                .mapValues { (_, snap) -> snapshot(snap, trackRange, fallbackOf, r) },
            compositionLiveBars = r.int(p.compositionLiveBars, 1, 64, "composition live bars"),
            compositionDrift = r.float(p.compositionDrift, 0f, 1f, 0.5f, "composition drift"),
            morphBars = r.int(p.morphBars, 1, 64, "morph bars"),
            morphProgress = r.float(p.morphProgress, 0f, 1f, 0f, "morph progress")
        )
    }

    // ==================== TRACK ====================

    private fun track(t: Track, r: Repairs, fallbackPitch: Int?): Track {
        val stepCount = r.int(t.stepCount, 1, MAX_STEPS, "step count")
        val steps = r.sized(t.steps, MAX_STEPS, "step list length") { SequencerStep() }
            .map { step(it, r, fallbackPitch) }
        return t.copy(
            label = r.label(t.label, "track label"),
            steps = steps,
            stepCount = stepCount,
            swing = r.int(t.swing, 0, 100, "track swing"),
            trackScatter = r.int(t.trackScatter, 0, 100, "track scatter"),
            generativeBars = r.int(t.generativeBars, 1, 64, "track generative bars"),
            density = r.int(t.density, 0, 100, "track density"),
            // Negative offsets index before the start of the step list.
            offset = r.int(t.offset, 0, stepCount - 1, "track offset"),
            randIntensity = r.int(t.randIntensity, 0, 100, "track rand intensity"),
            genericLfos = r.capped(t.genericLfos, MAX_LFOS, "LFO count").map { lfo(it, r) },
            euclidean = euclidean(t.euclidean, r),
            logic = logic(t.logic, r),
            genericConfig = genericConfig(t.genericConfig, stepCount, r),
            modulationLanes = r.capped(t.modulationLanes, MAX_MOD_LANES, "modulation lane count")
                .map { modLane(it, r) },
            probabilityMask = r.int(t.probabilityMask, 0, 100, "probability mask"),
            perTrackBeatRepeatLength = r.int(t.perTrackBeatRepeatLength, 0, 16, "track beat repeat length"),
            triggerLanes = r.capped(t.triggerLanes, MAX_TRIGGER_LANES, "trigger lane count")
                .map { triggerLane(it, r) },
            acidPattern = t.acidPattern?.let { p ->
                p.copy(steps = r.capped(p.steps, MAX_ACID_STEPS, "acid pattern length").map { acidStep(it, r) })
            },
            compositionConfig = composition(t.compositionConfig, r),
            headsConfig = heads(t.headsConfig, r)
        )
    }

    private fun step(s: SequencerStep, r: Repairs, fallbackPitch: Int?): SequencerStep {
        // Files from before notes had their own lengths keep them in parallel lists. Moving
        // them across is reading an old format, not repairing a bad one, so it is not reported.
        val m = s.withLegacyNotesMoved(fallbackPitch)
        val notes = r.capped(m.notes, MAX_CHORD_NOTES, "chord size").map { note(it, r) }
        val distinct = notes.distinctBy { it.pitch }
        if (distinct.size != notes.size) r.note("pitch repeated on one step")
        return m.copy(
            velocity = r.velocity(m.velocity, "step velocity"),
            probability = r.float(m.probability, 0f, 1f, 1f, "step probability"),
            retrigCount = r.int(m.retrigCount, 1, 8, "retrig count"),
            // Negative decay is a burst that rises into the step.
            retrigDecay = r.int(m.retrigDecay, -100, 100, "retrig decay"),
            retrigPitch = r.int(m.retrigPitch, -12, 12, "retrig pitch step"),
            microTiming = r.int(m.microTiming, -50, 50, "micro timing"),
            // A Volca project's locks held only the layer and shared values the model has dropped:
            // what is left of them locks nothing, which is reading an old file, not a repair.
            motionLock = m.motionLock?.let { motionLock(it, r) }
                ?.takeUnless { it.genericCCOverrides.isNullOrEmpty() && it.voiceOverrides.isNullOrEmpty() },
            notes = distinct,
            gateLength = r.float(m.gateLength, 0.1f, 2.0f, 1.0f, "gate length")
        )
    }

    private fun note(n: StepNote, r: Repairs): StepNote = n.copy(
        pitch = r.note7(n.pitch, "note pitch"),
        velocity = r.velocity(n.velocity, "note velocity"),
        length = r.int(n.length, 1, MAX_STEPS * StepNote.STEP, "note length"),
        offset = r.int(n.offset, 0, StepNote.STEP - 1, "note offset"),
        chance = r.float(n.chance, 0f, 1f, 1f, "note chance")
    )

    private fun internalParts(parts: InternalParts, r: Repairs): InternalParts {
        val defaults = InternalParts()
        val channels = r.sized(
            parts.perChannel,
            InternalParts.CHANNELS,
            "internal part count"
        ) { defaults.forChannel(it) }
        return InternalParts(
            channels.mapIndexed { channel, part ->
                internalPart(part, defaults.forChannel(channel), r)
            },
            r.float(
                parts.outputDb,
                InternalParts.MIN_OUTPUT_DB,
                InternalParts.MAX_OUTPUT_DB,
                InternalParts.DEFAULT_OUTPUT_DB,
                "internal output level"
            ),
            space(parts.space, r),
            echo(parts.echo, r)
        )
    }

    private fun space(space: SpaceSettings, r: Repairs): SpaceSettings {
        val d = SpaceSettings()
        return SpaceSettings(
            decaySeconds = r.float(
                space.decaySeconds, SpaceSettings.MIN_DECAY_SECONDS,
                SpaceSettings.MAX_DECAY_SECONDS, SpaceSettings.DEFAULT_DECAY_SECONDS, "space decay"
            ),
            damping = r.float(space.damping, 0f, 1f, SpaceSettings.DEFAULT_DAMPING, "space damping"),
            returnDb = r.float(
                space.returnDb, SpaceSettings.MIN_RETURN_DB, SpaceSettings.MAX_RETURN_DB,
                SpaceSettings.DEFAULT_RETURN_DB, "space return"
            ),
            size = r.float(space.size, SpaceSettings.MIN_SIZE, SpaceSettings.MAX_SIZE, d.size, "space size"),
            predelayMs = r.float(space.predelayMs, 0f, SpaceSettings.MAX_PREDELAY_MS, d.predelayMs, "space pre-delay"),
            diffusion = r.float(space.diffusion, 0f, 1f, d.diffusion, "space diffusion"),
            lowCutHz = r.float(space.lowCutHz, SpaceSettings.MIN_LOW_CUT_HZ, SpaceSettings.MAX_LOW_CUT_HZ, d.lowCutHz, "space low cut"),
            width = r.float(space.width, 0f, 1f, d.width, "space width"),
            motion = r.float(space.motion, 0f, 1f, d.motion, "space motion"),
            shimmer = r.float(space.shimmer, 0f, 1f, d.shimmer, "space shimmer"),
            interval = r.int(space.interval, 0, SpaceSettings.INTERVALS.lastIndex, "space interval"),
            freeze = space.freeze,
            duck = r.float(space.duck, 0f, 1f, d.duck, "space duck")
        )
    }

    private fun echo(echo: EchoSettings, r: Repairs): EchoSettings {
        val d = EchoSettings()
        return EchoSettings(
            sync = echo.sync,
            division = r.int(echo.division, 0, EchoSettings.DIVISIONS.lastIndex, "echo division"),
            timeMs = r.float(echo.timeMs, EchoSettings.MIN_TIME_MS, EchoSettings.MAX_TIME_MS, d.timeMs, "echo time"),
            feedback = r.float(echo.feedback, 0f, EchoSettings.MAX_FEEDBACK, d.feedback, "echo feedback"),
            mode = r.int(echo.mode, 0, EchoSettings.MODES.lastIndex, "echo mode"),
            highCutHz = r.float(echo.highCutHz, EchoSettings.MIN_HIGH_CUT_HZ, EchoSettings.MAX_HIGH_CUT_HZ, d.highCutHz, "echo high cut"),
            lowCutHz = r.float(echo.lowCutHz, EchoSettings.MIN_LOW_CUT_HZ, EchoSettings.MAX_LOW_CUT_HZ, d.lowCutHz, "echo low cut"),
            drive = r.float(echo.drive, 0f, 1f, d.drive, "echo drive"),
            spread = r.float(echo.spread, 0f, 1f, d.spread, "echo spread"),
            wow = r.float(echo.wow, 0f, 1f, d.wow, "echo wow"),
            smear = r.float(echo.smear, 0f, 1f, d.smear, "echo smear"),
            freeze = echo.freeze,
            duck = r.float(echo.duck, 0f, 1f, d.duck, "echo duck"),
            returnDb = r.float(echo.returnDb, SpaceSettings.MIN_RETURN_DB, SpaceSettings.MAX_RETURN_DB, d.returnDb, "echo return"),
            toSpace = r.float(echo.toSpace, 0f, 1f, d.toSpace, "echo to space")
        )
    }

    private fun internalPart(part: InternalPart, defaults: InternalPart, r: Repairs): InternalPart =
        part.copy(
            walk = walk(part.walk, defaults.walk, "internal waveform", r),
            amp = walk(part.amp, defaults.amp, "internal contour", r),
            fold = r.float(part.fold, 0f, 1f, defaults.fold, "internal fold"),
            decimate = r.float(part.decimate, 0f, 1f, defaults.decimate, "internal decimate"),
            mod = walk(part.mod, defaults.mod, "internal modulator", r),
            modDepth = r.float(part.modDepth, -1f, 1f, defaults.modDepth, "internal modulation depth"),
            modSource = r.int(part.modSource, -1, 15, "internal modulation source"),
            pan = r.float(part.pan, -1f, 1f, defaults.pan, "internal pan"),
            send = r.float(part.send, 0f, 1f, defaults.send, "internal send"),
            echoSend = r.float(part.echoSend, 0f, 1f, defaults.echoSend, "internal echo send"),
            level = r.float(part.level, 0f, 1f, defaults.level, "internal level")
        )

    private fun walk(value: WalkParams, defaults: WalkParams, what: String, r: Repairs): WalkParams =
        value.copy(
            points = r.int(value.points, WalkParams.MIN_POINTS, WalkParams.MAX_POINTS, "$what point count"),
            rateHz = r.float(
                value.rateHz, WalkParams.MIN_RATE_HZ, WalkParams.MAX_RATE_HZ,
                defaults.rateHz, "$what rate"
            ),
            crossingsPerStep = r.float(
                value.crossingsPerStep,
                WalkParams.MIN_CROSSINGS_PER_STEP,
                WalkParams.MAX_CROSSINGS_PER_STEP,
                defaults.crossingsPerStep,
                "$what crossings per step"
            ),
            valueDrift = r.float(value.valueDrift, 0f, 1f, defaults.valueDrift, "$what value drift"),
            durationDrift = r.float(
                value.durationDrift, 0f, 1f, defaults.durationDrift, "$what duration drift"
            ),
            gravity = r.float(value.gravity, 0f, 1f, defaults.gravity, "$what gravity")
        )

    private fun motionLock(m: MotionLock, r: Repairs): MotionLock = m.copy(
        genericCCOverrides = m.genericCCOverrides?.mapValues { (_, v) -> r.cc(v, "P-LOCK CC value") },
        voiceOverrides = m.voiceOverrides?.let { locks ->
            val known = locks.filterKeys { it in 0 until EngineParam.COUNT }
            if (known.size != locks.size) r.note("voice lock on an unknown parameter")
            known.mapValues { (_, v) -> r.cc(v, "voice lock value") }.ifEmpty { null }
        }
    )

    private fun lfo(l: LfoState, r: Repairs): LfoState = l.copy(
        rate = r.cc(l.rate, "LFO rate"),
        depth = r.cc(l.depth, "LFO depth"),
        phase = r.cc(l.phase, "LFO phase"),
        voiceParam = l.voiceParam?.let { param ->
            when {
                !VoiceTargets.isMovable(param) -> { r.note("LFO on an unknown voice setting"); null }
                l.genericCCSliderId != null -> { r.note("LFO pointed at a slider and the voice"); null }
                else -> param
            }
        }
    )

    private fun euclidean(e: EuclideanSettings, r: Repairs): EuclideanSettings {
        val steps = r.int(e.steps, 1, MAX_STEPS, "euclidean steps")
        return e.copy(
            steps = steps,
            pulses = r.int(e.pulses, 0, steps, "euclidean pulses"),
            rotation = r.int(e.rotation, -MAX_STEPS, MAX_STEPS, "euclidean rotation"),
            polyrhythmNum = r.int(e.polyrhythmNum, 1, 16, "polyrhythm numerator"),
            polyrhythmDenom = r.int(e.polyrhythmDenom, 1, 16, "polyrhythm denominator")
        )
    }

    private fun logic(l: LogicSettings, r: Repairs): LogicSettings = l.copy(
        sourceA = r.int(l.sourceA, 0, MAX_TRACKS - 1, "logic source A"),
        sourceB = r.int(l.sourceB, 0, MAX_TRACKS - 1, "logic source B")
    )

    private fun genericConfig(g: GenericTrackConfig, stepCount: Int, r: Repairs): GenericTrackConfig {
        val sliders = r.capped(g.ccSliders, MAX_CC_SLIDERS, "CC slider count")
        val seenIds = mutableSetOf<Int>()
        return g.copy(
            midiChannel = r.channel(g.midiChannel, "MIDI channel"),
            noteNumber = r.note7(g.noteNumber, "note number"),
            ccSliders = sliders.map { s ->
                // Sliders are addressed by id from LFOs, P-LOCKs and mod lanes; a duplicate
                // would make two controls answer to one target.
                val id = if (seenIds.add(s.id)) s.id else {
                    r.note("duplicate CC slider id")
                    generateSequence(0) { it + 1 }.first { seenIds.add(it) }
                }
                s.copy(
                    id = id,
                    ccNumber = r.cc(s.ccNumber, "CC number"),
                    label = r.label(s.label.ifEmpty { "CC ${s.ccNumber}" }, "CC slider label"),
                    value = r.cc(s.value, "CC value"),
                    channel = s.channel?.let { r.channel(it, "CC slider channel") }
                )
            },
            label = r.label(g.label, "track config label"),
            acidConfig = acidConfig(g.acidConfig, r),
            lockedSteps = g.lockedSteps.filterTo(mutableSetOf()) { it in 0 until stepCount }
                .also { if (it.size != g.lockedSteps.size) r.note("locked step index") }
        )
    }

    /**
     * A track's note engine, to the ranges its editor offers. Generated from as soon as a project
     * opens, so a value the editor never writes is an engine fault rather than an odd sound: a low
     * velocity above the high one, or a spread too large to add to a velocity, threw out of the
     * generator, and a NaN spread out of rounding a gate. Found by CompositionHostileConfigTest.
     */
    private fun composition(c: CompositionConfig, r: Repairs): CompositionConfig {
        val t = c.turingParams
        val g = c.ghostParams
        val cp = c.counterpointParams
        val at = c.attractorParams
        val m = c.modulatorRouting
        val d = c.dynamics
        val walk = c.walkParams.bounded()
        if (walk != c.walkParams) r.note("walk engine settings")
        val velocityMin = r.int(d.velocityMin, 1, 127, "engine velocity low")
        return c.copy(
            // A source that is no track is none, not the nearest track.
            sourceTrackIndex = if (c.sourceTrackIndex in -1 until MAX_TRACKS) c.sourceTrackIndex
                else -1.also { r.note("engine source track") },
            turingParams = t.copy(
                registerLength = r.int(t.registerLength, 2, 32, "turing register length"),
                mutateProbability = r.float(t.mutateProbability, 0f, 1f, 0f, "turing mutation"),
                density = r.float(t.density, 0f, 1f, 0.5f, "turing density"),
                range = r.int(t.range, 1, 4, "turing range")
            ),
            ghostParams = g.copy(
                speedMultiplier = r.float(g.speedMultiplier, 0.25f, 4f, 1f, "ghost speed"),
                phaseShift = r.float(g.phaseShift, 0f, 1f, 0f, "ghost phase"),
                transpose = r.int(g.transpose, -48, 48, "ghost transpose"),
                velocityVariation = r.float(g.velocityVariation, 0f, 1f, 0f, "ghost velocity spread"),
                gateVariation = r.float(g.gateVariation, 0f, 1f, 0f, "ghost gate spread")
            ),
            counterpointParams = cp.copy(
                repulsion = r.int(cp.repulsion, 0, 12, "counterpoint repulsion"),
                hocketing = r.float(cp.hocketing, 0f, 1f, 0f, "counterpoint hocket"),
                hocketPhrase = r.int(cp.hocketPhrase, 0, 8, "counterpoint phrase"),
                motionThreshold = r.int(cp.motionThreshold, 1, 12, "counterpoint threshold"),
                motionShiftAmount = r.int(cp.motionShiftAmount, 1, 6, "counterpoint shift")
            ),
            attractorParams = at.copy(
                orbitSpeed = r.float(at.orbitSpeed, 0f, 1f, 0.5f, "attractor speed"),
                chaos = r.float(at.chaos, 0f, 1f, 0.5f, "attractor chaos"),
                range = r.int(at.range, 1, 4, "attractor range")
            ),
            walkParams = walk,
            modulatorRouting = m.copy(
                targetTrackIndex = if (m.targetTrackIndex in -1 until MAX_TRACKS) m.targetTrackIndex
                    else -1.also { r.note("modulator target track") },
                depth = r.float(m.depth, 0f, 1f, 0.5f, "modulator depth")
            ),
            dynamics = d.copy(
                velocityMin = velocityMin,
                velocityMax = r.int(d.velocityMax, velocityMin, 127, "engine velocity high"),
                velocityHumanize = r.float(d.velocityHumanize, 0f, 1f, 0f, "engine humanize"),
                accentEvery = r.int(d.accentEvery, 0, 16, "engine accent every"),
                gateVariation = r.float(d.gateVariation, 0f, 1f, 0f, "engine gate variation")
            )
        )
    }

    private fun acidConfig(a: AcidPatternConfig, r: Repairs): AcidPatternConfig = a.copy(
        rootNote = r.int(a.rootNote, 0, 11, "acid root note"),
        baseOctave = r.int(a.baseOctave, 0, 8, "acid base octave"),
        euclideanHits = r.int(a.euclideanHits, 0, MAX_STEPS, "acid euclidean hits"),
        euclideanRotation = r.int(a.euclideanRotation, -MAX_STEPS, MAX_STEPS, "acid euclidean rotation"),
        accentVelocity = r.velocity(a.accentVelocity, "acid accent velocity"),
        baseVelocity = r.velocity(a.baseVelocity, "acid base velocity"),
        accentCcNumber = a.accentCcNumber?.let { r.cc(it, "acid accent CC") },
        // Chances and weights out of a hundred, as the editor's are. A gate variation of
        // Int.MAX_VALUE used to overflow the generator's random range and throw.
        noteWeightRoot = r.int(a.noteWeightRoot, 0, 100, "acid root weight"),
        noteWeightFifth = r.int(a.noteWeightFifth, 0, 100, "acid fifth weight"),
        noteWeightThird = r.int(a.noteWeightThird, 0, 100, "acid third weight"),
        noteWeightOctave = r.int(a.noteWeightOctave, 0, 100, "acid octave weight"),
        stepwiseBias = r.int(a.stepwiseBias, 0, 100, "acid stepwise"),
        accentOnBeat1 = r.int(a.accentOnBeat1, 0, 100, "acid accent on one"),
        accentBeforeKick = r.int(a.accentBeforeKick, 0, 100, "acid accent before kick"),
        accentOnSlide = r.int(a.accentOnSlide, 0, 100, "acid accent on slide"),
        accentRandom = r.int(a.accentRandom, 0, 100, "acid random accent"),
        maxConsecutiveSlides = r.int(a.maxConsecutiveSlides, 0, MAX_STEPS, "acid slides in a row"),
        gateVariation = r.int(a.gateVariation, 0, 100, "acid gate"),
        noteDensity = r.int(a.noteDensity, 0, 100, "acid density"),
        accentDensity = r.int(a.accentDensity, 0, 100, "acid accents"),
        slideProbability = r.int(a.slideProbability, 0, 100, "acid slides"),
        ratchetChance = r.int(a.ratchetChance, 0, 100, "acid ratchets"),
        maxRatchets = r.int(a.maxRatchets, 1, 8, "acid ratchet limit")
    )

    private fun acidStep(s: AcidStep, r: Repairs): AcidStep = s.copy(
        note = s.note?.let { r.note7(it, "acid step note") },
        gateLength = r.int(s.gateLength, 1, 200, "acid step gate"),
        ratchets = r.int(s.ratchets, 1, 8, "acid step ratchets")
    )

    private fun modLane(l: ModulationLane, r: Repairs): ModulationLane {
        val stepCount = r.int(l.stepCount, 1, MAX_STEPS, "lane step count")
        return l.copy(
            targetDisplayName = r.label(l.targetDisplayName, "lane target name"),
            steps = r.sized(l.steps, maxOf(stepCount, 1), "lane step list") { LaneStep() }
                .map { it.copy(value = r.cc(it.value, "lane step value")) },
            stepCount = stepCount
        )
    }

    private fun triggerLane(l: TriggerLane, r: Repairs): TriggerLane {
        val stepCount = r.int(l.stepCount, 1, MAX_STEPS, "trigger lane step count")
        return l.copy(
            steps = r.sized(l.steps, maxOf(stepCount, 1), "trigger lane step list") { TriggerLaneStep() }
                .map { it.copy(value = r.cc(it.value, "trigger lane step value")) },
            stepCount = stepCount
        )
    }

    private fun heads(h: HeadsConfig, r: Repairs): HeadsConfig = h.copy(
        // The playhead list is read positionally, 0 for the primary and 1..3 for the rest.
        playheads = r.sized(h.playheads, HEADS_PLAYHEADS, "playhead count") { PlayheadConfig() }
            .map {
                it.copy(
                    octaveOffset = r.int(it.octaveOffset, -4, 4, "playhead octave offset"),
                    semitoneOffset = r.int(it.semitoneOffset, -24, 24, "playhead semitone offset"),
                    // Negative too: a head can run behind the track. Clamped at zero, a delay of
                    // -3 came back as 0 the next time the project was opened.
                    delaySteps = r.int(it.delaySteps, -(MAX_STEPS - 1), MAX_STEPS - 1, "playhead delay"),
                    level = r.int(it.level, 0, 100, "playhead level")
                )
            }
    )

    // ==================== PATCH-LEVEL STRUCTURES ====================

    private fun vectorPad(v: VectorPadState, r: Repairs): VectorPadState = v.copy(
        humanize = r.int(v.humanize, 0, 100, "vector humanize"),
        motionSensitivity = r.int(v.motionSensitivity, 0, 100, "vector motion sensitivity"),
        ccMappings = r.capped(v.ccMappings, MAX_CC_SLIDERS, "vector CC mapping count").map { m ->
            m.copy(
                ccNumber = r.cc(m.ccNumber, "vector CC number"),
                channel = r.channel(m.channel, "vector CC channel"),
                xAmount = r.int(m.xAmount, -127, 127, "vector CC X amount"),
                yAmount = r.int(m.yAmount, -127, 127, "vector CC Y amount"),
                centerValue = r.cc(m.centerValue, "vector CC centre"),
                label = r.label(m.label, "vector CC label")
            )
        }
    )

    private fun scale(s: ScaleConfig, r: Repairs): ScaleConfig {
        val semitones = s.includedSemitones.filter { it in 0..11 }.distinct()
        if (semitones.size != s.includedSemitones.size) r.note("scale semitone")
        val octaveMin = r.int(s.octaveMin, 0, 8, "scale octave minimum")
        return s.copy(
            rootNote = r.int(s.rootNote, 0, 11, "scale root note"),
            // An empty pool leaves the note generator with nothing to choose from.
            includedSemitones = semitones.ifEmpty { (0..11).toList().also { r.note("empty scale") } },
            octaveMin = octaveMin,
            octaveMax = r.int(s.octaveMax, octaveMin, 9, "scale octave maximum"),
            chaosProbability = r.int(s.chaosProbability, 0, 100, "scale chaos probability"),
            noteVariety = r.int(s.noteVariety, 0, 100, "scale note variety")
        )
    }

    private fun clipScene(c: ClipScene, trackRange: IntRange, fallbackOf: (Int) -> Int?, r: Repairs): ClipScene = c.copy(
        name = r.name(c.name, "scene name"),
        bpm = r.int(c.bpm, 30, 300, "scene bpm"),
        speedMultiplier = r.float(c.speedMultiplier, 0.25f, 2.0f, 1.0f, "scene speed modifier"),
        scaleConfig = scale(c.scaleConfig, r),
        trackClips = c.trackClips
            .filter { clip ->
                val ok = clip.trackIdx in trackRange
                if (!ok) r.note("scene clip track index")
                ok
            }
            .map { clip ->
                val stepCount = r.int(clip.stepCount, 1, MAX_STEPS, "scene clip step count")
                clip.copy(
                    steps = r.sized(clip.steps, MAX_STEPS, "scene clip step list") { SequencerStep() }
                        .map { step(it, r, fallbackOf(clip.trackIdx)) },
                    stepCount = stepCount,
                    swing = r.int(clip.swing, 0, 100, "scene clip swing"),
                    modulationLanes = r.capped(clip.modulationLanes, MAX_MOD_LANES, "scene clip lane count")
                        .map { modLane(it, r) },
                    triggerLanes = r.capped(clip.triggerLanes, MAX_TRIGGER_LANES, "scene clip trigger lane count")
                        .map { triggerLane(it, r) },
                    // Launching a scene puts all of these on its track as they are, so each is held
                    // to what the track's own would be: they used to arrive unchecked.
                    compositionConfig = composition(clip.compositionConfig, r),
                    acidPattern = clip.acidPattern?.let { p ->
                        p.copy(steps = r.capped(p.steps, MAX_ACID_STEPS, "scene clip acid length").map { acidStep(it, r) })
                    },
                    euclidean = euclidean(clip.euclidean, r),
                    logic = logic(clip.logic, r),
                    genericLfos = r.capped(clip.genericLfos, MAX_LFOS, "scene clip LFO count").map { lfo(it, r) },
                    headsConfig = heads(clip.headsConfig, r)
                )
            }
    )

    private fun rule(c: ConditionalRule, trackRange: IntRange, r: Repairs): ConditionalRule = c.copy(
        triggerTrackIndex = r.int(c.triggerTrackIndex, trackRange.first, trackRange.last, "rule trigger track"),
        triggerValue = r.int(c.triggerValue, 0, 512, "rule trigger value"),
        triggerThreshold = r.float(c.triggerThreshold, 0f, 1f, 0.5f, "rule threshold"),
        actionTrackIndex = r.int(c.actionTrackIndex, trackRange.first, trackRange.last, "rule action track"),
        actionValue = r.float(c.actionValue, 0f, 1f, 0f, "rule action value")
    )

    private fun snapshot(s: CompositionSnapshot, trackRange: IntRange, fallbackOf: (Int) -> Int?, r: Repairs): CompositionSnapshot = s.copy(
        label = r.label(s.label, "snapshot label"),
        trackConfigs = r.capped(s.trackConfigs, MAX_TRACKS, "snapshot config count").map { composition(it, r) },
        trackSteps = r.capped(s.trackSteps, MAX_TRACKS, "snapshot track count").mapIndexed { idx, steps ->
            r.capped(steps, MAX_STEPS, "snapshot step list").map { step(it, r, fallbackOf(idx)) }
        },
        scaleConfig = scale(s.scaleConfig, r),
        conditionalRules = r.capped(s.conditionalRules, MAX_RULES, "snapshot rule count")
            .map { rule(it, trackRange, r) }
    )

    private fun trackSound(s: TrackSound, r: Repairs): TrackSound = s.copy(
        name = r.name(s.name, "sound name"),
        genericLfos = r.capped(s.genericLfos, MAX_LFOS, "sound LFO count").map { lfo(it, r) }
    )

    // ==================== REPAIR COLLECTION ====================

    private class Repairs {
        private val messages = LinkedHashSet<String>()
        var count = 0
            private set

        fun note(what: String) {
            count++
            if (messages.size < MAX_REPORTED_REPAIRS) messages.add(what)
        }

        fun list(): List<String> = messages.toList()
    }

    private fun Repairs.int(value: Int, min: Int, max: Int, what: String): Int {
        if (min > max) return min
        val coerced = value.coerceIn(min, max)
        if (coerced != value) note(what)
        return coerced
    }

    /** NaN survives [coerceIn] — every comparison against it is false — so it is caught here. */
    private fun Repairs.float(value: Float, min: Float, max: Float, fallback: Float, what: String): Float {
        if (value.isNaN() || value.isInfinite()) {
            note(what)
            return fallback
        }
        val coerced = value.coerceIn(min, max)
        if (coerced != value) note(what)
        return coerced
    }

    private fun Repairs.cc(value: Int, what: String) = int(value, 0, 127, what)
    private fun Repairs.note7(value: Int, what: String) = int(value, 0, 127, what)
    private fun Repairs.velocity(value: Int, what: String) = int(value, 1, 127, what)
    private fun Repairs.channel(value: Int, what: String) = int(value, 0, 15, what)

    private fun Repairs.name(value: String, what: String): String {
        val trimmed = value.take(MAX_NAME_LENGTH).trim()
        if (trimmed.isEmpty()) {
            note(what)
            return "Untitled"
        }
        if (trimmed.length != value.length) note(what)
        return trimmed
    }

    private fun Repairs.label(value: String, what: String): String {
        if (value.length <= MAX_LABEL_LENGTH) return value
        note(what)
        return value.take(MAX_LABEL_LENGTH)
    }

    private fun <T> Repairs.capped(list: List<T>, max: Int, what: String): List<T> {
        if (list.size <= max) return list
        note(what)
        return list.take(max)
    }

    private fun <K, V> Repairs.cappedMap(map: Map<K, V>, max: Int, what: String): Map<K, V> {
        if (map.size <= max) return map
        note(what)
        return map.entries.take(max).associate { it.key to it.value }
    }

    /**
     * Forces a list to exactly [size], padding or truncating.
     *
     * For the lists other code reads positionally — step slots, lane steps, the HEADS
     * playheads — where a short list is an index out of bounds.
     */
    private fun <T> Repairs.sized(list: List<T>, size: Int, what: String, factory: (Int) -> T): List<T> {
        if (list.size == size) return list
        note(what)
        return List(size) { list.getOrNull(it) ?: factory(it) }
    }
}
