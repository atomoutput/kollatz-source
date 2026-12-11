package com.atomoutput.kollatz.logic

import com.atomoutput.kollatz.data.AttractorParams
import com.atomoutput.kollatz.data.AttractorShape
import com.atomoutput.kollatz.data.ScaleConfig
import com.atomoutput.kollatz.data.SequencerStep
import com.atomoutput.kollatz.data.StepNote
import com.atomoutput.kollatz.data.ZAxisMapping
import kotlin.math.abs
import kotlin.random.Random

/**
 * Strange Attractor Engine — generates organic, non-repeating, "breathing"
 * melodies using chaotic dynamical systems.
 *
 * A 3D attractor (Lorenz or Rössler) is computed, then a "playhead" samples
 * points along the orbit:
 * - X-axis → time position (implicit via iteration)
 * - Y-axis → pitch (quantized to scale)
 * - Z-axis → configurable: velocity, gate length, or density mask
 *
 * The chaos parameter adjusts attractor constants to control orbital width.
 * Orbit speed controls how fast the playhead traces the shape.
 */
object AttractorEngine {

    /**
     * Where the orbit's journey starts over.
     *
     * Continuing is linear in the generation, and the attractor integrates
     * `stepsPerSample` times per step, so this is the most expensive continuation of the
     * three engines. Kept modest deliberately: at the top of its range a regeneration is
     * still well under a millisecond, and even the shortest wrap is several minutes of
     * music — far longer than the orbit's own period.
     */
    const val MAX_GENERATION = 256

    /**
     * @param generation how many patterns' worth of orbit has already been played.
     *
     * Zero starts where the seed puts the playhead. Each increment carries the orbit on
     * from where the previous pattern left it, so a track evolves across repeats instead
     * of looping one frozen print — the orbit was always continuous, but printing it
     * always restarted from the same point, which is why changing chaos or orbit speed
     * only ever swapped one fixed loop for another.
     *
     * Still a pure function of seed and generation, so a pattern stays reproducible.
     */
    fun generate(
        seed: Long,
        stepCount: Int,
        params: AttractorParams,
        scaleConfig: ScaleConfig,
        generation: Int = 0
    ): List<SequencerStep> {
        val notePool = GlitchEngine.buildNotePool(scaleConfig)
        if (notePool.isEmpty()) return List(stepCount) { SequencerStep() }

        // Restrict to desired octave range
        val rangeOctaves = params.range.coerceIn(1, 4)
        val centerNote = notePool[notePool.size / 2]
        val centerOctave = centerNote / 12
        val minNote = (centerOctave - rangeOctaves / 2) * 12
        val maxNote = (centerOctave + (rangeOctaves + 1) / 2) * 12 + 11
        val rangePool = notePool.filter { it in minNote..maxNote }.ifEmpty { notePool }

        // Initialize attractor state from seed
        val rng = Random(seed)
        val x0 = 0.1 + rng.nextDouble() * 0.5
        val y0 = 0.1 + rng.nextDouble() * 0.5
        val z0 = 0.1 + rng.nextDouble() * 0.5

        // Chaos controls attractor constants
        val chaosScale = 0.5 + params.chaos * 1.5 // 0.5-2.0 multiplier

        // Orbit speed: how many integration steps per sequencer step
        val stepsPerSample = (5 + (params.orbitSpeed * 45)).toInt().coerceIn(5, 50)
        val dt = 0.005 + params.orbitSpeed * 0.015 // Integration timestep

        val samples = orbit(params.shape, x0, y0, z0, chaosScale, dt, stepsPerSample, stepCount, generation)

        // Normalize Y (pitch) and Z (modulation) to 0.0-1.0 range
        val yMin = samples.minOf { it.second }
        val yMax = samples.maxOf { it.second }
        val yRange = (yMax - yMin).coerceAtLeast(0.001)

        val zMin = samples.minOf { it.third }
        val zMax = samples.maxOf { it.third }
        val zRange = (zMax - zMin).coerceAtLeast(0.001)

        // Build steps
        return samples.map { (_, yVal, zVal) ->
            val yNorm = ((yVal - yMin) / yRange).coerceIn(0.0, 1.0)
            val zNorm = ((zVal - zMin) / zRange).coerceIn(0.0, 1.0)

            // Z-axis determines density gating
            val isActive = when (params.zAxisMap) {
                ZAxisMapping.DENSITY -> zNorm > 0.3 // Low Z = rest
                else -> true
            }

            if (!isActive) {
                SequencerStep(isActive = false)
            } else {
                // Y → pitch (map to note pool)
                val noteIdx = (yNorm * (rangePool.size - 1)).toInt().coerceIn(0, rangePool.lastIndex)
                val note = rangePool[noteIdx]

                // Z → velocity or gate
                val velocity = when (params.zAxisMap) {
                    ZAxisMapping.VELOCITY -> (60 + (zNorm * 67).toInt()).coerceIn(1, 127)
                    else -> (80 + rng.nextInt(40)).coerceIn(1, 127)
                }

                val gate = when (params.zAxisMap) {
                    ZAxisMapping.GATE -> (0.2f + zNorm.toFloat() * 0.8f).coerceIn(0.2f, 1f)
                    else -> 0.4f + rng.nextFloat() * 0.5f
                }

                SequencerStep(
                    isActive = true,
                    notes = listOf(StepNote(note, velocity, StepNote.lengthOf(gate, 0))),
                    velocity = velocity,
                    gateLength = gate
                )
            }
        }
    }

    /**
     * Get the raw attractor output values (0.0-1.0) for modulator use.
     * Returns a list of (yNorm, zNorm) pairs for each step.
     * [generation] advances through the same orbit as [generate], so a modulator keeps
     * moving when its track loops and remains reproducible at any saved position.
     */
    fun generateModulationValues(
        seed: Long,
        stepCount: Int,
        params: AttractorParams,
        generation: Int = 0
    ): List<Pair<Float, Float>> {
        val rng = Random(seed)
        val x0 = 0.1 + rng.nextDouble() * 0.5
        val y0 = 0.1 + rng.nextDouble() * 0.5
        val z0 = 0.1 + rng.nextDouble() * 0.5

        val chaosScale = 0.5 + params.chaos * 1.5
        val stepsPerSample = (5 + (params.orbitSpeed * 45)).toInt().coerceIn(5, 50)
        val dt = 0.005 + params.orbitSpeed * 0.015

        // The same orbit as [generate] — a modulator is an attractor anchor observed as control
        // values instead of notes — so a saved seed and generation name one point in it however
        // the track is routed.
        val samples = orbit(params.shape, x0, y0, z0, chaosScale, dt, stepsPerSample, stepCount, generation)
            .map { (_, y, z) -> y to z }

        val yMin = samples.minOf { it.first }
        val yMax = samples.maxOf { it.first }
        val yRange = (yMax - yMin).coerceAtLeast(0.001)
        val zMin = samples.minOf { it.second }
        val zMax = samples.maxOf { it.second }
        val zRange = (zMax - zMin).coerceAtLeast(0.001)

        return samples.map { (yVal, zVal) ->
            val yNorm = ((yVal - yMin) / yRange).coerceIn(0.0, 1.0).toFloat()
            val zNorm = ((zVal - zMin) / zRange).coerceIn(0.0, 1.0).toFloat()
            yNorm to zNorm
        }
    }

    /**
     * The orbit from ([x0], [y0], [z0]), sampled once a step: [stepCount] points, after a warm-up
     * onto the attractor and the [generation]s of it already played.
     *
     * Integrated by Euler steps of [dt], [stepsPerSample] to a sample. The warm-up is not clamped,
     * so generation zero reproduces every pattern this engine has ever printed, bit for bit. The
     * ground already played and the samples are, because those spans can be hundreds of times
     * longer; wrapped rather than held at the ceiling, so a long set comes round again instead of
     * freezing on one pattern.
     *
     * At wide chaos and a fast orbit a whole Euler step is too coarse for a Lorenz orbit: the
     * unclamped warm-up ran off to infinity, and the NaN it became reached a gate and threw, from
     * the default chaos at orbit speed 0.9. Only then is the orbit integrated again, each step cut
     * into [SUBSTEPS] — the same time travelled at the same speed, through the same attractor, only
     * accurately — so every setting that worked before still makes exactly what it made.
     */
    private fun orbit(
        shape: AttractorShape,
        x0: Double, y0: Double, z0: Double,
        chaosScale: Double,
        dt: Double,
        stepsPerSample: Int,
        stepCount: Int,
        generation: Int
    ): List<Triple<Double, Double, Double>> {
        for (substeps in SUBSTEPS) {
            integrate(shape, x0, y0, z0, chaosScale, dt, stepsPerSample, stepCount, generation, substeps)?.let { return it }
        }
        // Not reached at any setting the editor offers (AttractorRangeTest); a still orbit is a
        // pattern of one note, which is better than none.
        return List(stepCount) { Triple(0.0, 0.0, 0.0) }
    }

    /** One step at a time, then four, then sixteen: see [orbit]. */
    private val SUBSTEPS = intArrayOf(1, 4, 16)

    /** [orbit] at [substeps] Euler steps to each of its own; null if the warm-up ran away. */
    private fun integrate(
        shape: AttractorShape,
        x0: Double, y0: Double, z0: Double,
        chaosScale: Double,
        dt: Double,
        stepsPerSample: Int,
        stepCount: Int,
        generation: Int,
        substeps: Int
    ): List<Triple<Double, Double, Double>>? {
        // Divided by one, the step is dt exactly, so one substep is the integration as it always was.
        val h = dt / substeps
        var x = x0
        var y = y0
        var z = z0
        for (i in 0 until 500 * substeps) {
            val (dx, dy, dz) = computeDerivatives(shape, x, y, z, chaosScale)
            x += dx * h
            y += dy * h
            z += dz * h
        }
        if (!x.isFinite() || !y.isFinite() || !z.isFinite()) return null

        val skipSamples = (generation.coerceAtLeast(0) % MAX_GENERATION).toLong() * stepCount
        for (i in 0 until skipSamples * stepsPerSample * substeps) {
            val (dx, dy, dz) = computeDerivatives(shape, x, y, z, chaosScale)
            x = (x + dx * h).coerceIn(-200.0, 200.0)
            y = (y + dy * h).coerceIn(-200.0, 200.0)
            z = (z + dz * h).coerceIn(-200.0, 200.0)
        }

        val samples = ArrayList<Triple<Double, Double, Double>>(stepCount)
        for (i in 0 until stepCount) {
            for (j in 0 until stepsPerSample * substeps) {
                val (dx, dy, dz) = computeDerivatives(shape, x, y, z, chaosScale)
                x += dx * h
                y += dy * h
                z += dz * h
                x = x.coerceIn(-200.0, 200.0)
                y = y.coerceIn(-200.0, 200.0)
                z = z.coerceIn(-200.0, 200.0)
            }
            samples.add(Triple(x, y, z))
        }
        return samples
    }

    private fun computeDerivatives(
        shape: AttractorShape,
        x: Double, y: Double, z: Double,
        chaosScale: Double
    ): Triple<Double, Double, Double> {
        return when (shape) {
            AttractorShape.LORENZ -> {
                // Lorenz: σ=10, ρ=28, β=8/3 (classic values, scaled by chaos)
                val sigma = 10.0 * chaosScale
                val rho = 28.0 * chaosScale
                val beta = 8.0 / 3.0
                val dx = sigma * (y - x)
                val dy = x * (rho - z) - y
                val dz = x * y - beta * z
                Triple(dx, dy, dz)
            }
            AttractorShape.ROSSLER -> {
                // Rössler: a=0.2, b=0.2, c=5.7 (scaled by chaos)
                val a = 0.2 * chaosScale
                val b = 0.2
                val c = 5.7 * chaosScale
                val dx = -y - z
                val dy = x + a * y
                val dz = b + z * (x - c)
                Triple(dx, dy, dz)
            }
        }
    }
}
