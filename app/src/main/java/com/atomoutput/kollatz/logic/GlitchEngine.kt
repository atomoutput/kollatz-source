package com.atomoutput.kollatz.logic

import com.atomoutput.kollatz.data.*
import kotlin.random.Random

/**
 * Deterministic randomization engine for generating IDM/glitch patches.
 * Seed-based: same seed always produces the same patch.
 *
 * Design principles (Autechre-inspired):
 *   - Polyrhythmic: tracks use different step counts AND clock divisions
 *   - Retrig-heavy: rapid-fire subdivisions create machine-gun textures
 *   - Parameter drift: motion locks + scatter create evolving timbres
 *   - Conditional triggers: patterns that evolve over multiple loops
 *   - Non-linear: pendulum/random play directions break repetition
 */
object GlitchEngine {

    fun generatePatchFromSeed(seed: Long, scaleConfig: ScaleConfig? = null, intensity: Int = 100): GlitchPatch {
        val rng = Random(seed)

        val tracks = List(6) { i -> generateRandomTrack(i, rng, scaleConfig, intensity) }

        return GlitchPatch(
            name = "Seed #$seed",
            masterSeed = seed,
            tracks = tracks,
            masterSwing = if (rng.nextFloat() > 0.6f) rng.nextInt(55, 75) else 50,
            paramScatter = if (rng.nextFloat() > 0.7f) rng.nextInt(5, 25) else 0
        )
    }

    fun generateRandomTrack(id: Int, rng: Random, scaleConfig: ScaleConfig? = null, intensity: Int = 100): Track {
        // Polyrhythmic: 40% chance of non-16 length (was 20%)
        val randomStepCount = if (rng.nextFloat() > 0.6f) rng.nextInt(3, 16) else 16

        // Clock division: weighted toward 1/16 but with interesting deviations
        val division = pickClockDivision(rng)

        // Play direction: mostly forward, but chaos sprinkled in
        val direction = if (rng.nextFloat() > 0.75f) {
            PlayDirection.entries_list[rng.nextInt(PlayDirection.entries_list.size)]
        } else {
            PlayDirection.FORWARD
        }

        val notePool = scaleConfig?.let { buildNotePool(it) }
        val steps = generateStepsWithNotes(rng, 64, scaleConfig, notePool, intensity)

        return Track(
            id = id,
            stepCount = randomStepCount,
            steps = steps,
            clockDivision = division,
            swing = if (rng.nextFloat() > 0.7f) rng.nextInt(55, 70) else 50,
            direction = direction,
            trackScatter = if (rng.nextFloat() > 0.8f) rng.nextInt(5, 20) else 0
        )
    }

    // ==================== MUSICAL SCALE HELPERS ====================

    /** Delegates to the shared implementation; kept as the engine's entry point. */
    fun buildNotePool(config: ScaleConfig): List<Int> = ScaleContext.buildPool(config)

    fun generateMusicalNote(rng: Random, pool: List<Int>, prevNote: Int, intensity: Int, config: ScaleConfig): Int {
        if (pool.isEmpty()) return 60

        // Chaos: occasional chromatic note outside scale
        if (config.chaosEnabled && rng.nextInt(100) < config.chaosProbability) {
            val octaveBase = (config.octaveMin + 1) * 12
            val octaveTop = ((config.octaveMax + 2) * 12 - 1).coerceAtMost(127)
            return if (octaveTop > octaveBase) rng.nextInt(octaveBase, octaveTop + 1) else 60
        }

        // Find closest pool index to prevNote for stepwise motion
        if (intensity < 50 && prevNote > 0) {
            val closestIdx = pool.indices.minByOrNull { kotlin.math.abs(pool[it] - prevNote) } ?: 0
            val maxStep = 1 + (intensity * 3 / 50)  // 1-4 scale degrees
            val lo = (closestIdx - maxStep).coerceAtLeast(0)
            val hi = (closestIdx + maxStep).coerceAtMost(pool.lastIndex)
            return pool[rng.nextInt(lo, hi + 1)]
        }

        // Higher intensity: uniform random from pool
        return pool[rng.nextInt(pool.size)]
    }

    fun generateMusicalVelocity(rng: Random, intensity: Int): Int {
        val center = 90
        val range = 10 + (intensity * 40 / 100)  // 10-50 range spread
        val min = (center - range / 2).coerceAtLeast(30)
        val max = (center + range / 2).coerceAtMost(127)
        return rng.nextInt(min, max + 1)
    }

    private fun generateStepsWithNotes(rng: Random, count: Int, scaleConfig: ScaleConfig?,
                                       notePool: List<Int>?, intensity: Int): List<SequencerStep> {
        var prevNote = -1
        return List(count) { stepIdx ->
            val step = generateStep(rng, stepIdx, scaleConfig = scaleConfig, notePool = notePool,
                prevNote = prevNote, intensity = intensity)
            step.notes.firstOrNull()?.let { prevNote = it.pitch }
            step
        }
    }

    // ==================== STEP GENERATION ====================

    private fun generateStep(rng: Random, @Suppress("UNUSED_PARAMETER") stepIndex: Int, density: Int = 35,
                             scaleConfig: ScaleConfig? = null, notePool: List<Int>? = null,
                             prevNote: Int = -1, intensity: Int = 100): SequencerStep {
        val active = rng.nextFloat() < (density / 100.0f)
        if (!active) return SequencerStep(isActive = false)

        val retrig = if (rng.nextFloat() > 0.85f) rng.nextInt(2, 5) else 1
        val microTime = if (rng.nextFloat() > 0.9f) rng.nextInt(-20, 21) else 0
        val condition = pickCondition(rng, light = true)

        val velocity = if (scaleConfig != null) generateMusicalVelocity(rng, intensity) else rng.nextInt(80, 127)
        val notes = if (scaleConfig != null && notePool != null && notePool.isNotEmpty()) {
            listOf(StepNote(generateMusicalNote(rng, notePool, prevNote, intensity, scaleConfig), velocity))
        } else emptyList()

        return SequencerStep(
            isActive = true,
            velocity = velocity,
            probability = if (rng.nextFloat() > 0.9f) 0.5f else 1.0f,
            retrigCount = retrig,
            retrigDecay = if (retrig > 1) rng.nextInt(10, 60) else 0,
            microTiming = microTime,
            condition = condition,
            notes = notes
        )
    }

    private fun pickClockDivision(rng: Random): ClockDivision {
        // Weighted: 50% 1/16, 15% 1/8, 10% 1/32, 10% triplets, 15% others
        val roll = rng.nextFloat()
        return when {
            roll < 0.50f -> ClockDivision.SIXTEENTH
            roll < 0.65f -> ClockDivision.EIGHTH
            roll < 0.75f -> ClockDivision.THIRTY_SECOND
            roll < 0.80f -> ClockDivision.SIXTEENTH_TRIPLET
            roll < 0.85f -> ClockDivision.EIGHTH_TRIPLET
            roll < 0.90f -> ClockDivision.QUARTER
            roll < 0.95f -> ClockDivision.HALF
            else -> ClockDivision.QUARTER_TRIPLET
        }
    }

    private fun pickCondition(rng: Random, light: Boolean): StepCondition {
        if (light) {
            // Normal mode: 85% ALWAYS, 15% conditional
            if (rng.nextFloat() < 0.85f) return StepCondition.ALWAYS
            val conditions = listOf(
                StepCondition.FILL, StepCondition.NOT_FILL,
                StepCondition.EVERY_2, StepCondition.PLAY_1_OF_2,
                StepCondition.PERCENT_50
            )
            return conditions[rng.nextInt(conditions.size)]
        } else {
            // Chaos mode: 60% ALWAYS, 40% conditional
            if (rng.nextFloat() < 0.60f) return StepCondition.ALWAYS
            val conditions = StepCondition.classic.filter { it != StepCondition.ALWAYS }
            return conditions[rng.nextInt(conditions.size)]
        }
    }

    /**
     * Randomize only the steps of an existing track, preserving track-level params. Locks are
     * left alone: a generated lock would need to know the track's sliders. (The Volca's were
     * layer and shared values, generated here until its support was removed.)
     */
    fun randomizeTrackSteps(track: Track, rng: Random,
                            scaleConfig: ScaleConfig? = null, intensity: Int = 100): Track {
        val notePool = scaleConfig?.let { buildNotePool(it) }
        var prevNote = -1
        val newSteps = track.steps.mapIndexed { idx, step ->
            if (idx >= track.stepCount) {
                step // outside active range, leave alone
            } else {
                // Re-generate step with higher motion lock chance
                val active = step.isActive || rng.nextFloat() < 0.25f
                if (!active) {
                    SequencerStep(isActive = false)
                } else {
                    val retrig = if (rng.nextFloat() > 0.8f) rng.nextInt(2, 6) else 1
                    val condition = pickCondition(rng, light = rng.nextFloat() > 0.3f)
                    val velocity = if (scaleConfig != null) generateMusicalVelocity(rng, intensity) else rng.nextInt(50, 127)
                    val notes = if (scaleConfig != null && notePool != null && notePool.isNotEmpty()) {
                        val note = generateMusicalNote(rng, notePool, prevNote, intensity, scaleConfig)
                        prevNote = note
                        listOf(StepNote(note, velocity))
                    } else emptyList()
                    SequencerStep(
                        isActive = true,
                        velocity = velocity,
                        probability = if (rng.nextFloat() > 0.85f) rng.nextFloat() * 0.5f + 0.25f else 1.0f,
                        retrigCount = retrig,
                        retrigDecay = if (retrig > 1) rng.nextInt(10, 70) else 0,
                        microTiming = if (rng.nextFloat() > 0.85f) rng.nextInt(-30, 31) else 0,
                        condition = condition,
                        motionLock = step.motionLock,
                        notes = notes
                    )
                }
            }
        }
        return track.copy(steps = newSteps)
    }

    // ==================== TRIGGER-ONLY RANDOMIZATION ====================

    /**
     * Randomize only the step on/off pattern, preserving all other step data.
     */
    fun randomizeTriggers(track: Track, rng: Random, density: Int = track.density,
                           scaleConfig: ScaleConfig? = null): Track {
        val threshold = density / 100.0f
        val notePool = scaleConfig?.let { buildNotePool(it) }
        var prevNote = -1
        val newSteps = track.steps.mapIndexed { idx, step ->
            if (idx >= track.stepCount) step
            else {
                val shouldBeActive = rng.nextFloat() < threshold
                if (shouldBeActive && step.notes.isEmpty() && notePool != null && notePool.isNotEmpty()) {
                    // Newly activated step needs a note (scaleConfig guaranteed non-null when notePool is non-null)
                    val note = generateMusicalNote(rng, notePool, prevNote, 100, scaleConfig)
                    prevNote = note
                    val velocity = if (step.velocity == 100) generateMusicalVelocity(rng, 100) else step.velocity
                    step.copy(isActive = true, velocity = velocity,
                        notes = listOf(StepNote(note, velocity, StepNote.lengthOf(step.gateLength, 0))))
                } else {
                    if (shouldBeActive) step.notes.firstOrNull()?.let { prevNote = it.pitch }
                    step.copy(isActive = shouldBeActive)
                }
            }
        }
        return track.copy(steps = newSteps)
    }

    // ==================== SEQUENCE SHIFT ====================

    fun shiftSteps(steps: List<SequencerStep>, stepCount: Int, direction: Int): List<SequencerStep> {
        if (stepCount <= 1) return steps
        val active = steps.subList(0, stepCount).toMutableList()
        val rest = steps.subList(stepCount, steps.size)
        if (direction > 0) {
            // Shift right: last goes to front
            active.add(0, active.removeAt(active.size - 1))
        } else {
            // Shift left: first goes to end
            active.add(active.removeAt(0))
        }
        return active + rest
    }

    /**
     * Rotate a track's *coupled* trigger lanes in step with its notes.
     *
     * Shifting `steps` alone leaves SLIDE/ACCENT/GATE/SKIP articulation behind
     * on the old step indices, so a rotated pattern plays its accents and slides
     * against the wrong notes.
     *
     * Only coupled lanes are rotated. A coupled lane is read at
     * `trackStepIndex % lane.stepCount`, so it has a fixed alignment to the notes
     * that rotation must preserve. An uncoupled lane runs its own playhead at its
     * own clock division — its phase against the notes drifts by design, so there
     * is no alignment to preserve and rotating it would just corrupt a pattern the
     * user deliberately decoupled.
     *
     * Note the modulus is the lane's own `stepCount`, not the track's: setting a
     * track's length does not resize its lanes, so the two legitimately differ.
     */
    fun shiftTriggerLanes(lanes: List<TriggerLane>, direction: Int): List<TriggerLane> =
        lanes.map { lane ->
            if (!lane.isCoupled) return@map lane
            val count = lane.stepCount.coerceAtMost(lane.steps.size)
            if (count <= 1) return@map lane

            val active = lane.steps.subList(0, count).toMutableList()
            val rest = lane.steps.subList(count, lane.steps.size)
            if (direction > 0) active.add(0, active.removeAt(active.size - 1))
            else active.add(active.removeAt(0))
            lane.copy(steps = active + rest)
        }

    // ==================== FILTERED RANDOMIZATION ====================

    /**
     * Randomize only the fields [settings] enables, leaving every other one alone.
     *
     * Built by copying [base] and overwriting what is enabled, rather than constructing a
     * fresh track from a list of fields. The difference is the whole finding (ENG-019):
     * the old form reset anything it did not mention, so RAND with every box unticked
     * still wiped the track's label, its dynamic generic LFOs, probability mask,
     * per-track beat repeat and fill, and replaced its step count, clock division, swing,
     * direction and scatter — none of which has a box to untick. Callers had grown a
     * compensating `.copy(...)` listing seven more fields to undo part of the damage.
     *
     * Copying from the base makes preservation the default, so a field added to
     * [Track] tomorrow is safe without anyone remembering this function exists.
     *
     * Fields with no setting are not randomized. RAND randomizes what is ticked.
     */
    fun generateFilteredTrack(id: Int, rng: Random, settings: RandSettings, base: Track,
                              scaleConfig: ScaleConfig? = null, intensity: Int = 100): Track {
        val full = generateRandomTrack(id, rng, scaleConfig, intensity)
        val sliders = base.genericConfig.ccSliders
        return base.copy(
            id = id,
            steps = base.steps.mapIndexed { idx, baseStep ->
                if (idx >= base.stepCount) baseStep
                else filterStep(full.steps.getOrElse(idx) { SequencerStep() }.copy(motionLock = randomLock(sliders, rng)), baseStep, settings)
            }
        )
    }

    /**
     * What RAND's "locks" puts on a step: about one step in seven locks one of the track's own
     * sliders to a random value, and the rest lock nothing. A track with no sliders has nothing
     * to lock. (A lock was a Volca layer snapshot until its support was removed.)
     */
    private fun randomLock(sliders: List<GenericCCSlider>, rng: Random): MotionLock? {
        if (sliders.isEmpty() || rng.nextFloat() > LOCK_CHANCE) return null
        return MotionLock(genericCCOverrides = mapOf(sliders[rng.nextInt(sliders.size)].id to rng.nextInt(0, 128)))
    }

    private const val LOCK_CHANCE = 0.15f

    /**
     * One step's worth of the same rule.
     *
     * An inactive step used to be returned as an empty [SequencerStep], which threw away
     * its payload even when triggers were protected — so RAND with triggers unticked
     * silently emptied every step that happened to be off. A step that is not playing
     * still holds the notes, gate and locks it will play with when it is switched back
     * on, so the payload survives regardless.
     *
     * Gate length and ties have no setting, so they are never randomized: new notes take the
     * length the step's own notes had, or its gate. A velocity, generated or kept, is every
     * note's velocity — the step's alone never reached a note that had one. Probability
     * follows [RandSettings.randomizeConditions]: it is the same musical control as the
     * conditional triggers that read it, and it previously ignored the setting entirely.
     */
    private fun filterStep(gen: SequencerStep, base: SequencerStep, s: RandSettings): SequencerStep {
        return base.copy(
            isActive = if (s.randomizeTriggers) gen.isActive else base.isActive,
            velocity = if (s.randomizeVelocity) gen.velocity else base.velocity,
            probability = if (s.randomizeConditions) gen.probability else base.probability,
            retrigCount = if (s.randomizeRetrig) gen.retrigCount else base.retrigCount,
            retrigDecay = if (s.randomizeRetrig) gen.retrigDecay else base.retrigDecay,
            microTiming = if (s.randomizeMicroTiming) gen.microTiming else base.microTiming,
            condition = if (s.randomizeConditions) gen.condition else base.condition,
            motionLock = if (s.randomizeMotionLocks) gen.motionLock else base.motionLock,
            notes = notesFor(gen, base, s)
        )
    }

    private fun notesFor(gen: SequencerStep, base: SequencerStep, s: RandSettings): List<StepNote> {
        val velocity = if (s.randomizeVelocity) gen.velocity else base.velocity
        return when {
            s.randomizeNotes -> {
                val length = base.notes.firstOrNull()?.length ?: StepNote.lengthOf(base.gateLength, 0)
                gen.notes.map { it.copy(velocity = velocity, length = length) }
            }
            s.randomizeVelocity -> base.notes.map { it.copy(velocity = velocity) }
            else -> base.notes
        }
    }

    // ==================== LFO COMPUTATION ====================

    /**
     * Computes LFO waveform output at a given phase position.
     * @param phase normalized phase 0.0..1.0
     * @return value in range -1.0..1.0
     */
    fun computeLfoWaveform(waveform: LfoWaveform, phase: Double, rng: Random): Float {
        val p = phase % 1.0
        return when (waveform) {
            LfoWaveform.SINE -> kotlin.math.sin(p * 2.0 * Math.PI).toFloat()
            LfoWaveform.TRIANGLE -> (if (p < 0.5) 4.0 * p - 1.0 else 3.0 - 4.0 * p).toFloat()
            LfoWaveform.SAW_UP -> (2.0 * p - 1.0).toFloat()
            LfoWaveform.SAW_DOWN -> (1.0 - 2.0 * p).toFloat()
            LfoWaveform.SQUARE -> if (p < 0.5) 1.0f else -1.0f
            LfoWaveform.RANDOM -> rng.nextFloat() * 2f - 1f
            LfoWaveform.SAMPLE_HOLD -> {
                // S&H changes value once per cycle (quantized to integer phase)
                val seed = (phase).toLong()
                Random(seed).nextFloat() * 2f - 1f
            }
        }
    }

    // ==================== INTENSITY BLENDING ====================

    /**
     * A randomized track at [intensity]: the whole of [randomized] at 100, otherwise [current].
     * What lay between was a blend of the Volca's sound settings, which tracks no longer have.
     */
    fun blendTrack(current: Track, randomized: Track, intensity: Int): Track =
        if (intensity >= 100) randomized else current

    /**
     * Evaluates whether a step's condition is met.
     */
    /**
     * Whether [condition] lets its step play this pass.
     *
     * [previous] is the result of the last remembered condition on this track, and [neighbour]
     * the same on the track before it — what [StepCondition.PREVIOUS] and
     * [StepCondition.NEIGHBOUR] read. The caller records the result of every condition that is
     * [StepCondition.remembered].
     */
    fun evaluateCondition(
        condition: StepCondition,
        patternPlayCount: Int,
        isFillActive: Boolean,
        rng: Random,
        previous: Boolean = false,
        neighbour: Boolean = false
    ): Boolean {
        if (condition.isRatio) return patternPlayCount % condition.b == condition.a - 1
        return when (condition) {
            StepCondition.FILL -> isFillActive
            StepCondition.NOT_FILL -> !isFillActive
            StepCondition.FIRST -> patternPlayCount == 0
            StepCondition.NOT_FIRST -> patternPlayCount > 0
            StepCondition.PERCENT_50 -> rng.nextFloat() < 0.50f
            StepCondition.PERCENT_25 -> rng.nextFloat() < 0.25f
            StepCondition.PERCENT_75 -> rng.nextFloat() < 0.75f
            StepCondition.PREVIOUS -> previous
            StepCondition.NOT_PREVIOUS -> !previous
            StepCondition.NEIGHBOUR -> neighbour
            StepCondition.NOT_NEIGHBOUR -> !neighbour
            else -> true
        }
    }

    /**
     * Calculates the next step index based on play direction.
     */
    fun nextStepIndex(
        currentIndex: Int,
        stepCount: Int,
        direction: PlayDirection,
        pendulumForward: Boolean,
        rng: Random
    ): Pair<Int, Boolean> {
        return when (direction) {
            PlayDirection.FORWARD -> {
                Pair((currentIndex + 1) % stepCount, true)
            }
            PlayDirection.REVERSE -> {
                val next = currentIndex - 1
                Pair(if (next < 0) stepCount - 1 else next, true)
            }
            PlayDirection.PENDULUM -> {
                if (stepCount <= 1) return Pair(0, true)
                if (stepCount == 2) {
                    // 2-step: simply alternate 0→1→0→1
                    return Pair(if (currentIndex == 0) 1 else 0, currentIndex != 0)
                }
                if (pendulumForward) {
                    val next = currentIndex + 1
                    if (next >= stepCount) Pair(stepCount - 2, false)
                    else Pair(next, true)
                } else {
                    val next = currentIndex - 1
                    if (next < 0) Pair(1, true)
                    else Pair(next, false)
                }
            }
            PlayDirection.RANDOM -> {
                Pair(rng.nextInt(stepCount), true)
            }
        }
    }

    /**
     * Calculate swing delay for a step position.
     * Even steps: no delay. Odd steps: displaced proportional to distance from center.
     * swing=50 means no swing. Values further from 50 (in either direction) increase displacement.
     */
}
