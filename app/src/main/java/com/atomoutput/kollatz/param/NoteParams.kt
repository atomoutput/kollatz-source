package com.atomoutput.kollatz.param

import com.atomoutput.kollatz.data.AcidGenerationMode
import com.atomoutput.kollatz.data.AcidPatternConfig
import com.atomoutput.kollatz.data.AttractorShape
import com.atomoutput.kollatz.data.CompositionConfig
import com.atomoutput.kollatz.data.CompositionEngineType
import com.atomoutput.kollatz.data.CounterpointMotion
import com.atomoutput.kollatz.data.DriftDistribution
import com.atomoutput.kollatz.data.EuclideanSettings
import com.atomoutput.kollatz.data.GlitchPatch
import com.atomoutput.kollatz.data.LogicOp
import com.atomoutput.kollatz.data.ModulatorTarget
import com.atomoutput.kollatz.data.ParallelInterval
import com.atomoutput.kollatz.data.SequencerStep
import com.atomoutput.kollatz.data.StepNote
import com.atomoutput.kollatz.data.TrackRole
import com.atomoutput.kollatz.data.Track
import com.atomoutput.kollatz.data.ZAxisMapping
import com.atomoutput.kollatz.logic.CompositionPatchEditor
import com.atomoutput.kollatz.logic.EuclideanRhythm
import com.atomoutput.kollatz.logic.PatternSource
import kotlin.math.abs

/**
 * What writes a track's notes, and every setting of each writer: the pattern › notes page.
 *
 * Writes mirror the view model's setters, clamps included. Two of them differ on purpose:
 * every write is undoable (several setters record nothing), and an Euclidean write that
 * changes nothing does not reprint the steps.
 */
object NoteParams {

    // ---- source --------------------------------------------------------------------------

    /** Which writer owns the track. A command: switching one off and another on is one undo step. */
    val SOURCE = commandParam("track.source", "source",
        Domain.Choice(PatternSource.entries.map { it.label.lowercase() }),
        read = { PatternSource.of(it).ordinal.toFloat() })

    // ---- euclid --------------------------------------------------------------------------

    /**
     * [track] with [settings], and its steps reprinted from them, as the view model's
     * `generateEuclideanPattern` does. Unchanged settings leave the steps alone; a track that
     * is not Euclidean keeps the settings without being reprinted.
     */
    private fun withEuclid(track: Track, settings: EuclideanSettings): Track {
        if (settings == track.euclidean) return track
        if (!settings.enabled) return track.copy(euclidean = settings)
        val pattern = EuclideanRhythm.generate(settings)
        val steps = track.steps.toMutableList()
        while (steps.size < settings.steps) steps.add(SequencerStep())
        pattern.forEachIndexed { i, hit ->
            if (i >= steps.size) return@forEachIndexed
            val s = steps[i]
            steps[i] = if (hit) {
                s.copy(isActive = true, notes = s.notes.ifEmpty {
                    listOf(StepNote(track.genericConfig.noteNumber, 100, StepNote.lengthOf(s.gateLength, 0)))
                })
            } else s.copy(isActive = false, notes = emptyList())
        }
        return track.copy(euclidean = settings, steps = steps, stepCount = settings.steps)
    }

    val EUCLID_PULSES = trackParam("track.euclid.pulses", "pulses", Domain.Whole(0, 64, 4),
        read = { it.euclidean.pulses.toFloat() },
        write = { t, v -> withEuclid(t, t.euclidean.copy(pulses = v.toInt().coerceIn(0, t.euclidean.steps))) })

    val EUCLID_ROTATION = trackParam("track.euclid.rotation", "rotate", Domain.Whole(-63, 63, 0, signed = true),
        read = { it.euclidean.rotation.toFloat() },
        write = { t, v -> withEuclid(t, t.euclidean.copy(rotation = v.toInt())) })

    val EUCLID_RATIO_TOP = trackParam("track.euclid.ratioTop", "ratio top", Domain.Whole(1, 16, 1),
        read = { it.euclidean.polyrhythmNum.toFloat() },
        write = { t, v -> withEuclid(t, t.euclidean.copy(polyrhythmNum = v.toInt())) })

    val EUCLID_RATIO_BOTTOM = trackParam("track.euclid.ratioBottom", "ratio bottom", Domain.Whole(1, 16, 1),
        read = { it.euclidean.polyrhythmDenom.toFloat() },
        write = { t, v -> withEuclid(t, t.euclidean.copy(polyrhythmDenom = v.toInt())) })

    private val PRESETS = EuclideanRhythm.Presets.all

    private fun presetOf(e: EuclideanSettings): Int = PRESETS.indexOfFirst {
        it.steps == e.steps && it.pulses == e.pulses && it.rotation == e.rotation &&
            it.polyrhythmNum == e.polyrhythmNum && it.polyrhythmDenom == e.polyrhythmDenom
    } + 1

    /** "—" while the settings are no preset's; choosing one sets all five at once. */
    val EUCLID_PRESET = trackParam("track.euclid.preset", "preset",
        Domain.Choice(listOf("—") + PRESETS.map { it.name.lowercase() }, presetOf(EuclideanSettings())),
        read = { presetOf(it.euclidean).toFloat() },
        write = { t, v ->
            val p = PRESETS.getOrNull(v.toInt() - 1) ?: return@trackParam t
            withEuclid(t, t.euclidean.copy(steps = p.steps, pulses = p.pulses, rotation = p.rotation,
                polyrhythmNum = p.polyrhythmNum, polyrhythmDenom = p.polyrhythmDenom))
        })

    // ---- logic ---------------------------------------------------------------------------

    /** A logic source must be another track that exists: the view model refuses anything else. */
    private fun logicSource(p: GlitchPatch, t: Int, v: Float, set: (Track, Int) -> Track): GlitchPatch {
        val source = v.toInt()
        if (source == t || source !in p.tracks.indices) return p
        return p.withTrack(t) { set(it, source) }
    }

    val LOGIC_A = projectTrackParam("track.logic.a", "source a", Domain.Choice(trackChoices(), 0),
        read = { it.logic.sourceA.toFloat() },
        write = { p, t, v -> logicSource(p, t, v) { track, s -> track.copy(logic = track.logic.copy(sourceA = s)) } })

    val LOGIC_B = projectTrackParam("track.logic.b", "source b", Domain.Choice(trackChoices(), 1),
        read = { it.logic.sourceB.toFloat() },
        write = { p, t, v -> logicSource(p, t, v) { track, s -> track.copy(logic = track.logic.copy(sourceB = s)) } })

    val LOGIC_OP = trackParam("track.logic.op", "operation", Domain.Choice(LogicOp.entries.map { it.label.lowercase() }),
        read = { it.logic.operation.ordinal.toFloat() },
        write = { t, v -> t.copy(logic = t.logic.copy(operation = LogicOp.entries[v.toInt()])) })

    // ---- acid ----------------------------------------------------------------------------

    private fun acid(
        key: String, name: String, domain: Domain, unit: String = "",
        read: (AcidPatternConfig) -> Float, write: (AcidPatternConfig, Float) -> AcidPatternConfig
    ) = trackParam(key, name, domain, unit,
        read = { read(it.genericConfig.acidConfig) },
        write = { t, v -> t.copy(genericConfig = t.genericConfig.copy(acidConfig = write(t.genericConfig.acidConfig, v))) })

    private val ACID_DEFAULTS = AcidPatternConfig()

    val ACID_MODE = acid("track.acid.mode", "acid mode",
        Domain.Choice(AcidGenerationMode.entries.map { it.name.lowercase() }, ACID_DEFAULTS.mode.ordinal),
        read = { it.mode.ordinal.toFloat() }, write = { a, v -> a.copy(mode = AcidGenerationMode.entries[v.toInt()]) })

    val ACID_DENSITY = acid("track.acid.density", "note density", Domain.Whole(0, 100, ACID_DEFAULTS.noteDensity), "%",
        read = { it.noteDensity.toFloat() }, write = { a, v -> a.copy(noteDensity = v.toInt()) })

    val ACID_ACCENT = acid("track.acid.accent", "accents", Domain.Whole(0, 100, ACID_DEFAULTS.accentDensity), "%",
        read = { it.accentDensity.toFloat() }, write = { a, v -> a.copy(accentDensity = v.toInt()) })

    val ACID_SLIDE = acid("track.acid.slide", "slides", Domain.Whole(0, 100, ACID_DEFAULTS.slideProbability), "%",
        read = { it.slideProbability.toFloat() }, write = { a, v -> a.copy(slideProbability = v.toInt()) })

    val ACID_STEPWISE = acid("track.acid.stepwise", "stepwise", Domain.Whole(0, 100, ACID_DEFAULTS.stepwiseBias), "%",
        read = { it.stepwiseBias.toFloat() }, write = { a, v -> a.copy(stepwiseBias = v.toInt()) })

    val ACID_GATE = acid("track.acid.gate", "acid gate", Domain.Whole(0, 100, ACID_DEFAULTS.gateVariation), "%",
        read = { it.gateVariation.toFloat() }, write = { a, v -> a.copy(gateVariation = v.toInt()) })

    val ACID_RATCHET = acid("track.acid.ratchet", "ratchets", Domain.Whole(0, 100, ACID_DEFAULTS.ratchetChance), "%",
        read = { it.ratchetChance.toFloat() }, write = { a, v -> a.copy(ratchetChance = v.toInt()) })

    // ---- engine --------------------------------------------------------------------------

    /** A composition setting, through the editor every composition change goes through. */
    private fun engine(
        key: String, name: String, domain: Domain, unit: String = "",
        read: (CompositionConfig) -> Float, write: (CompositionConfig, Float) -> CompositionConfig
    ) = projectTrackParam(key, name, domain, unit,
        read = { read(it.compositionConfig) },
        write = { p, t, v -> CompositionPatchEditor.updateConfig(p, t) { write(it, v) } })

    private val CMP = CompositionConfig()

    val ROLE = projectTrackParam("track.role", "role", Domain.Choice(TrackRole.entries.map { it.name.lowercase() }),
        read = { it.compositionConfig.role.ordinal.toFloat() },
        write = { p, t, v -> CompositionPatchEditor.setRole(p, t, TrackRole.entries[v.toInt()]) })

    val ENGINE = projectTrackParam("track.engine", "engine", Domain.Choice(CompositionEngineType.entries.map { it.name.lowercase() }),
        read = { it.compositionConfig.engine.ordinal.toFloat() },
        write = { p, t, v -> CompositionPatchEditor.setEngine(p, t, CompositionEngineType.entries[v.toInt()]) })

    /** The track a ghost, counterpoint or modulator follows; "—" for none. Cycles are refused. */
    val LISTENS = projectTrackParam("track.engine.source", "listens to", Domain.Choice(listOf("—") + trackChoices()),
        read = { (it.compositionConfig.sourceTrackIndex + 1).toFloat() },
        write = { p, t, v -> CompositionPatchEditor.setSource(p, t, v.toInt() - 1) })

    val FREEZE = engine("track.engine.freeze", "freeze", onOff(),
        read = { if (it.freeze) 1f else 0f }, write = { c, v -> c.copy(freeze = v >= 1f) })

    val TURING_LENGTH = engine("track.turing.length", "register", Domain.Whole(2, 32, CMP.turingParams.registerLength),
        read = { it.turingParams.registerLength.toFloat() },
        write = { c, v -> c.copy(turingParams = c.turingParams.copy(registerLength = v.toInt())) })

    val TURING_MUTATE = engine("track.turing.mutate", "mutation", percent(CMP.turingParams.mutateProbability), "%",
        read = { it.turingParams.mutateProbability },
        write = { c, v -> c.copy(turingParams = c.turingParams.copy(mutateProbability = v)) })

    val TURING_DENSITY = engine("track.turing.density", "density", percent(CMP.turingParams.density), "%",
        read = { it.turingParams.density },
        write = { c, v -> c.copy(turingParams = c.turingParams.copy(density = v)) })

    val TURING_RANGE = engine("track.turing.range", "range", Domain.Whole(1, 4, CMP.turingParams.range),
        read = { it.turingParams.range.toFloat() },
        write = { c, v -> c.copy(turingParams = c.turingParams.copy(range = v.toInt())) })

    /** The multipliers the ghost has always offered; another value reads as the nearest. */
    private val GHOST_SPEEDS = listOf(0.25f, 0.5f, 0.75f, 1f, 1.333f, 1.5f, 2f, 3f, 4f)

    val GHOST_SPEED = engine("track.ghost.speed", "ghost speed",
        Domain.Choice(listOf("×0.25", "×0.5", "×0.75", "×1", "×1.33", "×1.5", "×2", "×3", "×4"), GHOST_SPEEDS.indexOf(1f)),
        read = { c -> GHOST_SPEEDS.indices.minBy { abs(GHOST_SPEEDS[it] - c.ghostParams.speedMultiplier) }.toFloat() },
        write = { c, v -> c.copy(ghostParams = c.ghostParams.copy(speedMultiplier = GHOST_SPEEDS[v.toInt()])) })

    val GHOST_PHASE = engine("track.ghost.phase", "phase", percent(CMP.ghostParams.phaseShift), "%",
        read = { it.ghostParams.phaseShift }, write = { c, v -> c.copy(ghostParams = c.ghostParams.copy(phaseShift = v)) })

    val GHOST_TRANSPOSE = engine("track.ghost.transpose", "transpose", Domain.Whole(-48, 48, 0, signed = true),
        read = { it.ghostParams.transpose.toFloat() },
        write = { c, v -> c.copy(ghostParams = c.ghostParams.copy(transpose = v.toInt())) })

    val GHOST_INVERT = engine("track.ghost.invert", "invert", onOff(),
        read = { if (it.ghostParams.invert) 1f else 0f }, write = { c, v -> c.copy(ghostParams = c.ghostParams.copy(invert = v >= 1f)) })

    val GHOST_VELOCITY = engine("track.ghost.velocity", "velocity spread", percent(0f), "%",
        read = { it.ghostParams.velocityVariation },
        write = { c, v -> c.copy(ghostParams = c.ghostParams.copy(velocityVariation = v)) })

    val GHOST_GATE = engine("track.ghost.gate", "gate spread", percent(0f), "%",
        read = { it.ghostParams.gateVariation }, write = { c, v -> c.copy(ghostParams = c.ghostParams.copy(gateVariation = v)) })

    val CTP_MOTION = engine("track.ctp.motion", "motion", Domain.Choice(CounterpointMotion.entries.map { it.label.lowercase() }),
        read = { it.counterpointParams.motion.ordinal.toFloat() },
        write = { c, v -> c.copy(counterpointParams = c.counterpointParams.copy(motion = CounterpointMotion.entries[v.toInt()])) })

    val CTP_INTERVAL = engine("track.ctp.interval", "interval", Domain.Choice(ParallelInterval.entries.map { it.label.lowercase() }),
        read = { it.counterpointParams.parallelInterval.ordinal.toFloat() },
        write = { c, v -> c.copy(counterpointParams = c.counterpointParams.copy(parallelInterval = ParallelInterval.entries[v.toInt()])) })

    val CTP_REPULSION = engine("track.ctp.repulsion", "repulsion", Domain.Whole(0, 12, CMP.counterpointParams.repulsion),
        read = { it.counterpointParams.repulsion.toFloat() },
        write = { c, v -> c.copy(counterpointParams = c.counterpointParams.copy(repulsion = v.toInt())) })

    val CTP_HOCKET = engine("track.ctp.hocket", "hocket", percent(0f), "%",
        read = { it.counterpointParams.hocketing },
        write = { c, v -> c.copy(counterpointParams = c.counterpointParams.copy(hocketing = v)) })

    val CTP_PHRASE = engine("track.ctp.phrase", "phrase", Domain.Whole(0, 8, CMP.counterpointParams.hocketPhrase),
        read = { it.counterpointParams.hocketPhrase.toFloat() },
        write = { c, v -> c.copy(counterpointParams = c.counterpointParams.copy(hocketPhrase = v.toInt())) })

    val CTP_THRESHOLD = engine("track.ctp.threshold", "threshold", Domain.Whole(1, 12, CMP.counterpointParams.motionThreshold),
        read = { it.counterpointParams.motionThreshold.toFloat() },
        write = { c, v -> c.copy(counterpointParams = c.counterpointParams.copy(motionThreshold = v.toInt())) })

    val CTP_SHIFT = engine("track.ctp.shift", "shift", Domain.Whole(1, 6, CMP.counterpointParams.motionShiftAmount),
        read = { it.counterpointParams.motionShiftAmount.toFloat() },
        write = { c, v -> c.copy(counterpointParams = c.counterpointParams.copy(motionShiftAmount = v.toInt())) })

    val ATTRACTOR_SHAPE = engine("track.attractor.shape", "shape", Domain.Choice(AttractorShape.entries.map { it.label.lowercase() }),
        read = { it.attractorParams.shape.ordinal.toFloat() },
        write = { c, v -> c.copy(attractorParams = c.attractorParams.copy(shape = AttractorShape.entries[v.toInt()])) })

    val ATTRACTOR_SPEED = engine("track.attractor.speed", "orbit speed", percent(CMP.attractorParams.orbitSpeed), "%",
        read = { it.attractorParams.orbitSpeed },
        write = { c, v -> c.copy(attractorParams = c.attractorParams.copy(orbitSpeed = v)) })

    val ATTRACTOR_CHAOS = engine("track.attractor.chaos", "chaos", percent(CMP.attractorParams.chaos), "%",
        read = { it.attractorParams.chaos }, write = { c, v -> c.copy(attractorParams = c.attractorParams.copy(chaos = v)) })

    val ATTRACTOR_Z = engine("track.attractor.z", "depth drives", Domain.Choice(listOf("velocity", "gate", "density")),
        read = { it.attractorParams.zAxisMap.ordinal.toFloat() },
        write = { c, v -> c.copy(attractorParams = c.attractorParams.copy(zAxisMap = ZAxisMapping.entries[v.toInt()])) })

    val ATTRACTOR_RANGE = engine("track.attractor.range", "orbit range", Domain.Whole(1, 4, CMP.attractorParams.range),
        read = { it.attractorParams.range.toFloat() },
        write = { c, v -> c.copy(attractorParams = c.attractorParams.copy(range = v.toInt())) })

    /** Walk settings are bounded on every write, as the view model's are. */
    private fun walk(
        key: String, name: String, domain: Domain, unit: String = "",
        read: (com.atomoutput.kollatz.data.WalkParams) -> Float,
        write: (com.atomoutput.kollatz.data.WalkParams, Float) -> com.atomoutput.kollatz.data.WalkParams
    ) = engine(key, name, domain, unit, read = { read(it.walkParams) },
        write = { c, v -> c.copy(walkParams = write(c.walkParams.bounded(), v).bounded()) })

    private val WALK = CMP.walkParams

    val WALK_POINTS = walk("track.walk.points", "points", Domain.Whole(2, 64, WALK.points),
        read = { it.points.toFloat() }, write = { w, v -> w.copy(points = v.toInt()) })

    val WALK_CROSSINGS = walk("track.walk.crossings", "crossings", Domain.Continuous(0.05f, 8f, WALK.crossingsPerStep, decimals = 2),
        read = { it.crossingsPerStep }, write = { w, v -> w.copy(crossingsPerStep = v) })

    val WALK_VALUE_DRIFT = walk("track.walk.valueDrift", "value drift", percent(WALK.valueDrift), "%",
        read = { it.valueDrift }, write = { w, v -> w.copy(valueDrift = v) })

    val WALK_TIME_DRIFT = walk("track.walk.timeDrift", "timing drift", percent(WALK.durationDrift), "%",
        read = { it.durationDrift }, write = { w, v -> w.copy(durationDrift = v) })

    val WALK_LAW = walk("track.walk.law", "law", Domain.Choice(DriftDistribution.entries.map { it.name.lowercase() }, WALK.distribution.ordinal),
        read = { it.distribution.ordinal.toFloat() }, write = { w, v -> w.copy(distribution = DriftDistribution.entries[v.toInt()]) })

    val WALK_GRAVITY = walk("track.walk.gravity", "gravity", percent(WALK.gravity), "%",
        read = { it.gravity }, write = { w, v -> w.copy(gravity = v) })

    val MOD_TARGET = engine("track.mod.target", "target track", Domain.Choice(listOf("—") + trackChoices()),
        read = { (it.modulatorRouting.targetTrackIndex + 1).toFloat() },
        write = { c, v -> c.copy(modulatorRouting = c.modulatorRouting.copy(targetTrackIndex = v.toInt() - 1)) })

    val MOD_PARAM = engine("track.mod.param", "target", Domain.Choice(ModulatorTarget.entries.map { it.label.lowercase() }),
        read = { it.modulatorRouting.targetParam.ordinal.toFloat() },
        write = { c, v -> c.copy(modulatorRouting = c.modulatorRouting.copy(targetParam = ModulatorTarget.entries[v.toInt()])) })

    val MOD_DEPTH = engine("track.mod.depth", "depth", percent(CMP.modulatorRouting.depth), "%",
        read = { it.modulatorRouting.depth },
        write = { c, v -> c.copy(modulatorRouting = c.modulatorRouting.copy(depth = v)) })

    /** The two ends of the velocity range push each other, so the range never turns inside out. */
    val DYN_VELOCITY_MIN = engine("track.dyn.velocityMin", "velocity low", Domain.Whole(1, 127, CMP.dynamics.velocityMin, digits = 3),
        read = { it.dynamics.velocityMin.toFloat() },
        write = { c, v -> c.copy(dynamics = c.dynamics.copy(velocityMin = v.toInt(), velocityMax = maxOf(c.dynamics.velocityMax, v.toInt()))) })

    val DYN_VELOCITY_MAX = engine("track.dyn.velocityMax", "velocity high", Domain.Whole(1, 127, CMP.dynamics.velocityMax, digits = 3),
        read = { it.dynamics.velocityMax.toFloat() },
        write = { c, v -> c.copy(dynamics = c.dynamics.copy(velocityMax = v.toInt(), velocityMin = minOf(c.dynamics.velocityMin, v.toInt()))) })

    val DYN_HUMANIZE = engine("track.dyn.humanize", "humanize", percent(CMP.dynamics.velocityHumanize), "%",
        read = { it.dynamics.velocityHumanize }, write = { c, v -> c.copy(dynamics = c.dynamics.copy(velocityHumanize = v)) })

    val DYN_ACCENT = engine("track.dyn.accent", "accent every", Domain.Whole(0, 16, CMP.dynamics.accentEvery),
        read = { it.dynamics.accentEvery.toFloat() }, write = { c, v -> c.copy(dynamics = c.dynamics.copy(accentEvery = v.toInt())) })

    val DYN_GATE = engine("track.dyn.gate", "gate variation", percent(CMP.dynamics.gateVariation), "%",
        read = { it.dynamics.gateVariation }, write = { c, v -> c.copy(dynamics = c.dynamics.copy(gateVariation = v)) })

    private fun percent(default: Float) = Domain.Continuous(0f, 1f, default, shown = 100f)

    /** Every composition setting: a write to any of these asks the engines to run again. */
    val composition: List<ParamSpec> = listOf(
        ROLE, ENGINE, LISTENS,
        TURING_LENGTH, TURING_MUTATE, TURING_DENSITY, TURING_RANGE,
        GHOST_SPEED, GHOST_PHASE, GHOST_TRANSPOSE, GHOST_INVERT, GHOST_VELOCITY, GHOST_GATE,
        CTP_MOTION, CTP_INTERVAL, CTP_REPULSION, CTP_HOCKET, CTP_PHRASE, CTP_THRESHOLD, CTP_SHIFT,
        ATTRACTOR_SHAPE, ATTRACTOR_SPEED, ATTRACTOR_CHAOS, ATTRACTOR_Z, ATTRACTOR_RANGE,
        WALK_POINTS, WALK_CROSSINGS, WALK_VALUE_DRIFT, WALK_TIME_DRIFT, WALK_LAW, WALK_GRAVITY,
        MOD_TARGET, MOD_PARAM, MOD_DEPTH,
        DYN_VELOCITY_MIN, DYN_VELOCITY_MAX, DYN_HUMANIZE, DYN_ACCENT, DYN_GATE
    )

    val all: List<ParamSpec> = listOf(
        SOURCE,
        EUCLID_PULSES, EUCLID_ROTATION, EUCLID_RATIO_TOP, EUCLID_RATIO_BOTTOM, EUCLID_PRESET,
        LOGIC_A, LOGIC_B, LOGIC_OP,
        ACID_MODE, ACID_DENSITY, ACID_ACCENT, ACID_SLIDE, ACID_STEPWISE, ACID_GATE, ACID_RATCHET,
        FREEZE
    ) + composition
}

/**
 * Up to four playheads reading one track's steps, each at its own rate, direction, pitch and
 * level: the pattern › heads page. Head 1 is the track's own playhead: it can be silenced so only
 * the others play, its rate and direction are the track's, and the rest it does not have. Every
 * head follows the track's mute and solo. Writes mirror the view model's setters.
 */
object HeadParams {

    /** Heads mode, and logic off when it comes on: the two exclude each other. */
    val HEADS = trackParam("track.heads", "heads", onOff(),
        read = { if (it.headsConfig.enabled) 1f else 0f },
        write = { t, v ->
            val on = v >= 1f
            t.copy(headsConfig = t.headsConfig.copy(enabled = on), logic = if (on) t.logic.copy(enabled = false) else t.logic)
        })

    val OVERLAP = trackParam("track.heads.overlap", "overlap guard", onOff(),
        read = { if (!it.headsConfig.enabled) null else if (it.headsConfig.overlapProtection) 1f else 0f },
        write = { t, v -> t.copy(headsConfig = t.headsConfig.copy(overlapProtection = v >= 1f)) })

    /** Head 1 is the track's own playhead: off, it keeps time and only the other heads sound. */
    val ON = headParam("head.on", "plays", onOff(),
        mainRead = { if (it.headsConfig.mainPlays) 1f else 0f },
        mainWrite = { t, v -> t.copy(headsConfig = t.headsConfig.copy(mainPlays = v >= 1f)) },
        read = { if (it.enabled) 1f else 0f }, write = { h, v -> h.copy(enabled = v >= 1f) })

    /** How loud a head plays its notes, as a share of their own velocity. Head 1 plays them as written. */
    val LEVEL = headParam("head.level", "level", Domain.Whole(0, 100, 100), "%",
        read = { it.level.toFloat() }, write = { h, v -> h.copy(level = v.toInt().coerceIn(0, 100)) })

    val OCTAVE = headParam("head.octave", "octave", Domain.Whole(-4, 4, 0, signed = true, digits = 1),
        read = { it.octaveOffset.toFloat() }, write = { h, v -> h.copy(octaveOffset = v.toInt()) })

    val SEMITONE = headParam("head.semitone", "semitone", Domain.Whole(-12, 12, 0, signed = true),
        read = { it.semitoneOffset.toFloat() }, write = { h, v -> h.copy(semitoneOffset = v.toInt()) })

    val RATE = headParam("head.division", "rate",
        Domain.Choice(com.atomoutput.kollatz.data.ClockDivision.entries.map { it.label },
            com.atomoutput.kollatz.data.ClockDivision.SIXTEENTH.ordinal),
        mainRead = { it.clockDivision.ordinal.toFloat() },
        mainWrite = { t, v -> t.copy(clockDivision = com.atomoutput.kollatz.data.ClockDivision.entries[v.toInt()]) },
        read = { it.clockDivision.ordinal.toFloat() },
        write = { h, v -> h.copy(clockDivision = com.atomoutput.kollatz.data.ClockDivision.entries[v.toInt()]) })

    val DIRECTION = headParam("head.direction", "direction",
        Domain.Choice(com.atomoutput.kollatz.data.PlayDirection.entries.map { it.name.lowercase() }),
        mainRead = { it.direction.ordinal.toFloat() },
        mainWrite = { t, v -> t.copy(direction = com.atomoutput.kollatz.data.PlayDirection.entries[v.toInt()]) },
        read = { it.direction.ordinal.toFloat() },
        write = { h, v -> h.copy(direction = com.atomoutput.kollatz.data.PlayDirection.entries[v.toInt()]) })

    val DELAY = headParam("head.delay", "delay", Domain.Whole(-15, 15, 0, signed = true),
        read = { it.delaySteps.toFloat() }, write = { h, v -> h.copy(delaySteps = v.toInt()) })

    val INVERT = headParam("head.invert", "invert", onOff(),
        read = { if (it.invert) 1f else 0f }, write = { h, v -> h.copy(invert = v >= 1f) })

    val all: List<ParamSpec> = listOf(HEADS, OVERLAP, ON, LEVEL, OCTAVE, SEMITONE, RATE, DIRECTION, DELAY, INVERT)
}
