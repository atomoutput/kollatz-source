package com.atomoutput.kollatz.acid

import com.atomoutput.kollatz.data.AcidGenerationMode
import com.atomoutput.kollatz.data.AcidPattern
import com.atomoutput.kollatz.data.AcidPatternConfig
import com.atomoutput.kollatz.data.AcidStep
import com.atomoutput.kollatz.logic.EuclideanRhythm
import com.atomoutput.kollatz.logic.ScaleContext
import kotlin.random.Random

/**
 * Unified acid pattern generator combining all 5 generation modes.
 *
 * Pitch material comes from a [ScaleContext] supplied by the caller, so the
 * generator works identically whether the track follows the patch-wide scale
 * or its own. Degree *function* (root/third/fifth) is resolved by the context
 * rather than by list position — the patch scale is a freely toggleable
 * semitone set, so position tells you nothing about harmonic role.
 */
object AcidGenerator {

    /** Gate length written to rest steps. Unused by playback; keeps the UI stable. */
    private const val REST_GATE = 30

    /**
     * The [AcidPatternConfig.noteDensity] value treated as "no change".
     * Modes that already have their own density control (Euclidean's hit count,
     * an archetype's cell) scale around this so the slider is live without the
     * default position silently altering the mode's nominal output.
     */
    private const val NEUTRAL_DENSITY = 75

    /**
     * @param existingPattern source for EVOLVE, and the material restored into
     *   any [lockedSteps].
     * @param lockedSteps step indices to carry over from [existingPattern]
     *   untouched, letting a good bar be pinned while the rest is re-rolled.
     */
    fun generate(
        config: AcidPatternConfig,
        length: Int,
        scale: ScaleContext,
        existingPattern: AcidPattern? = null,
        lockedSteps: Set<Int> = emptySet()
    ): AcidPattern {
        if (length <= 0) return AcidPattern(steps = emptyList(), generatedWithSeed = 0)

        val seed = config.seed ?: System.currentTimeMillis()
        val random = Random(seed)

        val generated = when (config.mode) {
            AcidGenerationMode.RANDOM -> generateRandom(config, length, scale, random)
            AcidGenerationMode.ARCHETYPE -> generateArchetype(config, length, scale, random)
            AcidGenerationMode.MOTIF -> generateMotif(config, length, scale, random)
            AcidGenerationMode.EUCLIDEAN -> generateEuclidean(config, length, scale, random)
            AcidGenerationMode.EVOLVE -> {
                if (existingPattern != null && existingPattern.steps.isNotEmpty()) {
                    evolvePattern(existingPattern.steps, config, length, scale, random)
                } else {
                    generateRandom(config, length, scale, random)
                }
            }
        }

        // Restore pinned steps before finalize, so the slide constraints run
        // across the seam between locked and regenerated material.
        val withLocks = if (lockedSteps.isEmpty() || existingPattern == null) generated
        else generated.mapIndexed { i, step ->
            if (i in lockedSteps) existingPattern.steps.getOrNull(i) ?: step else step
        }

        return AcidPattern(
            steps = finalize(withLocks, length, config, random, lockedSteps),
            generatedWithSeed = seed
        )
    }

    /**
     * Shared exit path: pad/trim to the requested length, enforce the slide
     * constraint, and drop slides that lead into a rest (a slide has nothing to
     * glide to, and playback would hang the note past the gap).
     */
    private fun finalize(
        steps: List<AcidStep>, length: Int, config: AcidPatternConfig,
        random: Random, lockedSteps: Set<Int> = emptySet()
    ): List<AcidStep> {
        val out = steps.take(length).toMutableList()
        while (out.size < length) out.add(AcidStep(note = null, gateLength = REST_GATE))

        var consecutive = 0
        for (i in out.indices) {
            if (out[i].note == null) {
                if (out[i].slide) out[i] = out[i].copy(slide = false)
                if (out[i].ratchets != 1) out[i] = out[i].copy(ratchets = 1)
                consecutive = 0
                continue
            }
            if (!out[i].slide) { consecutive = 0; continue }

            // A slide must land on a note. The pattern loops, so the step after
            // the last one is step 0.
            val next = out[(i + 1) % out.size]
            if (next.note == null || consecutive >= config.maxConsecutiveSlides) {
                out[i] = out[i].copy(slide = false)
                consecutive = 0
            } else {
                consecutive++
            }
        }

        applyRatchets(out, config, random, lockedSteps)
        return out
    }

    /**
     * Assign ratchets after slides are settled.
     *
     * Ratchets and slides are mutually exclusive gestures: a ratchet
     * re-articulates the note, a slide ties it into the next one. A step doing
     * both would re-trigger a note it is supposed to be gliding away from.
     *
     * Every eligible step is assigned outright rather than only ever being
     * switched on, so ratchet density stays at the configured rate instead of
     * creeping upward across a chain of evolutions. Pinned steps keep theirs.
     */
    private fun applyRatchets(
        pattern: MutableList<AcidStep>, config: AcidPatternConfig,
        random: Random, lockedSteps: Set<Int>
    ) {
        val maxRatchets = config.maxRatchets.coerceIn(1, 8)
        for (i in pattern.indices) {
            if (i in lockedSteps) continue
            val step = pattern[i]
            if (step.note == null || step.slide) {
                if (step.ratchets != 1) pattern[i] = step.copy(ratchets = 1)
                continue
            }
            val count = if (maxRatchets >= 2 && checkChance(random, config.ratchetChance)) {
                randomInt(random, 2, maxRatchets)
            } else 1
            if (count != step.ratchets) pattern[i] = step.copy(ratchets = count)
        }
    }

    // ── Random Generation ──────────────────────────────────────────────

    /**
     * Segment count that divides [length] exactly, preferring 4-step phrases.
     * The old `if (length % 2 == 0) 4 else 1` truncated any length that wasn't a
     * multiple of 4 (10 -> 8 steps) and gave odd lengths no phrase structure.
     */
    private fun segmentCountFor(length: Int): Int {
        for (candidate in intArrayOf(4, 2)) {
            if (length % candidate == 0 && length / candidate >= 2) return candidate
        }
        return 1
    }

    private fun generateRandom(
        config: AcidPatternConfig, length: Int, scale: ScaleContext, random: Random
    ): List<AcidStep> {
        val splitNumber = segmentCountFor(length)
        val segmentLength = length / splitNumber
        val pattern = mutableListOf<AcidStep>()
        var previousSegment: List<AcidStep> = emptyList()
        var prevDegree: Int? = null
        var prevOctave = scale.octaveMin
        var consecutiveEmpty = 0
        val restChance = (100 - config.noteDensity).coerceIn(0, 100)

        for (seg in 0 until splitNumber) {
            val segment = mutableListOf<AcidStep>()

            for (step in 0 until segmentLength) {
                if (consecutiveEmpty < 3 && checkChance(random, restChance)) {
                    segment.add(AcidStep(note = null, gateLength = REST_GATE))
                    consecutiveEmpty++
                    // Keep prevDegree: melodic line should resume where it left
                    // off rather than restarting from nowhere after a rest.
                    continue
                }
                consecutiveEmpty = 0

                val degree = selectNoteDegree(scale, config, prevDegree, random)
                val octave = selectOctave(prevOctave, degree, scale, random)
                val gate = jitterGate(50, config, random)

                segment.add(AcidStep(
                    note = scale.noteAt(degree, octave),
                    accent = false,
                    slide = checkChance(random, config.slideProbability),
                    gateLength = gate
                ))

                prevDegree = degree
                prevOctave = octave
            }

            // Repeat the previous segment sometimes — the source of A/A/B/A form.
            val toAdd = if (seg > 0 && previousSegment.isNotEmpty() && checkChance(random, 50)) {
                previousSegment
            } else {
                previousSegment = segment
                segment
            }
            pattern.addAll(toAdd)
        }

        applyAccents(pattern, config, random)
        return pattern
    }

    // ── Archetype Generation ───────────────────────────────────────────

    private fun generateArchetype(
        config: AcidPatternConfig, length: Int, scale: ScaleContext, random: Random
    ): List<AcidStep> {
        val archetype = AcidArchetypes.ALL.getOrElse(config.archetypeIndex) { AcidArchetypes.ALL[0] }
        val pattern = mutableListOf<AcidStep>()
        val cellLength = archetype.notes.size.coerceAtLeast(1)
        val restChance = (100 - config.noteDensity).coerceIn(0, 100)

        // An archetype is a seed, not a template. Its contour is its identity, so
        // repeats are transposed by whole scale degrees rather than rewritten —
        // literal repetition for the full pattern length is what made this mode
        // sound mechanical.
        var cellTranspose = 0

        var i = 0
        while (pattern.size < length) {
            val idx = i % cellLength
            if (idx == 0 && i > 0) {
                cellTranspose = if (checkChance(random, 35)) {
                    listOf(-2, -1, 1, 2).random(random)
                } else 0
            }
            i++

            // Density thins the cell so the slider does something in this mode.
            if (checkChance(random, restChance / 2)) {
                pattern.add(AcidStep(note = null, gateLength = REST_GATE))
                continue
            }

            val rawDegree = archetype.notes[idx] + cellTranspose
            // Transposing past either end of the scale moves to the next octave,
            // preserving the interval shape.
            val degree = ((rawDegree % scale.size) + scale.size) % scale.size
            val octaveShift = when {
                rawDegree < 0 -> -1
                rawDegree >= scale.size -> 1
                else -> 0
            }
            val octave = scale.octaveMin + archetype.octaves.getOrElse(idx) { 0 } + octaveShift
            val baseGate = archetype.gateLengths?.getOrElse(idx) { 50 } ?: 50

            // Archetype slide/accent are the baseline; the sliders bias around it.
            val archSlide = archetype.slides.getOrElse(idx) { false }
            val archAccent = archetype.accents.getOrElse(idx) { false }

            pattern.add(AcidStep(
                note = scale.noteAt(degree, octave),
                accent = if (archAccent) checkChance(random, 50 + config.accentDensity)
                         else checkChance(random, config.accentDensity / 3),
                slide = if (archSlide) checkChance(random, 50 + config.slideProbability / 2)
                        else checkChance(random, config.slideProbability / 4),
                gateLength = jitterGate(baseGate, config, random)
            ))
        }
        return pattern
    }

    // ── Motif Generation ───────────────────────────────────────────────

    private fun generateMotif(
        config: AcidPatternConfig, length: Int, scale: ScaleContext, random: Random
    ): List<AcidStep> {
        val motif = AcidMotifs.ALL.getOrElse(config.motifIndex) { AcidMotifs.ALL[0] }
        val pattern = mutableListOf<AcidStep>()
        var prevDegree: Int? = null
        var prevOctave = scale.octaveMin
        // Motifs carry their own rests; only thin further at genuinely low density
        // so the motif keeps its identity.
        val extraRestChance = ((100 - config.noteDensity) / 4).coerceIn(0, 100)

        var i = 0
        while (pattern.size < length) {
            val idx = i % motif.pattern.size
            i++

            if (motif.pattern[idx] == MotifStep.REST || checkChance(random, extraRestChance)) {
                pattern.add(AcidStep(note = null, gateLength = REST_GATE))
                continue
            }

            val degree = selectNoteDegree(scale, config, prevDegree, random)
            val octave = selectOctave(prevOctave, degree, scale, random)
            val gate = jitterGate(randomInt(random, motif.gateRange.first, motif.gateRange.last), config, random)

            pattern.add(AcidStep(
                note = scale.noteAt(degree, octave),
                accent = false,
                slide = checkChance(random, config.slideProbability),
                gateLength = gate
            ))
            prevDegree = degree
            prevOctave = octave
        }

        applyAccents(pattern, config, random)
        return pattern
    }

    // ── Euclidean Generation ───────────────────────────────────────────

    private fun generateEuclidean(
        config: AcidPatternConfig, length: Int, scale: ScaleContext, random: Random
    ): List<AcidStep> {
        // Density trims the hit count around the neutral point, so HITS still
        // means what it says at the default density.
        val hits = (config.euclideanHits * config.noteDensity / NEUTRAL_DENSITY).coerceIn(1, length)
        val rhythm = EuclideanRhythm.generateWithRotation(length, hits, config.euclideanRotation)

        val pattern = mutableListOf<AcidStep>()
        var prevDegree: Int? = null
        var prevOctave = scale.octaveMin

        for (i in 0 until length) {
            if (!rhythm.getOrElse(i) { false }) {
                pattern.add(AcidStep(note = null, gateLength = REST_GATE))
                continue
            }

            val degree = selectNoteDegree(scale, config, prevDegree, random)
            val octave = selectOctave(prevOctave, degree, scale, random)

            pattern.add(AcidStep(
                note = scale.noteAt(degree, octave),
                accent = false,
                slide = checkChance(random, config.slideProbability),
                gateLength = jitterGate(50, config, random)
            ))
            prevDegree = degree
            prevOctave = octave
        }

        applyAccents(pattern, config, random)
        return pattern
    }

    // ── Evolve/Mutate ──────────────────────────────────────────────────

    /**
     * Mutate an existing pattern. Note movement is by scale *degree*, not by
     * raw semitones — chromatic drift used to walk patterns off the scale
     * entirely after a few evolutions.
     */
    private fun evolvePattern(
        steps: List<AcidStep>, config: AcidPatternConfig, length: Int,
        scale: ScaleContext, random: Random
    ): List<AcidStep> {
        val source = if (steps.size >= length) steps.take(length)
                     else steps + List(length - steps.size) { AcidStep(note = null, gateLength = REST_GATE) }

        // Silencing notes and filling rests at the same rate biases toward
        // silence whenever notes outnumber rests, so density bleeds away over a
        // chain of evolutions. Balance the two rates so density holds steady in
        // expectation while the rhythm still churns.
        val noteCount = source.count { it.note != null }
        val restCount = source.size - noteCount
        val silenceChance = 8
        val fillChance =
            if (restCount == 0) 0
            else (silenceChance * noteCount / restCount).coerceIn(0, 40)

        val mutated = source.map { step ->
            var m = step

            if (m.note != null) {
                // Occasionally silence a note so the rhythm can evolve too.
                if (checkChance(random, silenceChance)) {
                    m = m.copy(note = null, slide = false, accent = false, gateLength = REST_GATE)
                } else if (checkChance(random, 15)) {
                    val degree = scale.degreeOfNote(m.note!!)
                    val octave = scale.octaveOfNote(m.note!!)
                    val shifted = degree + randomInt(random, -1, 1)
                    // Walking off either end of the scale moves to the adjacent octave.
                    val wrapped = ((shifted % scale.size) + scale.size) % scale.size
                    val octaveAdjust = when {
                        shifted < 0 -> -1
                        shifted >= scale.size -> 1
                        else -> 0
                    }
                    m = m.copy(note = scale.noteAt(wrapped, octave + octaveAdjust))
                }
            } else if (checkChance(random, fillChance)) {
                // Fill a rest, seeded near the tonic.
                val degree = selectNoteDegree(scale, config, null, random)
                m = m.copy(
                    note = scale.noteAt(degree, scale.octaveMin),
                    gateLength = jitterGate(50, config, random)
                )
            }

            if (m.note != null) {
                if (!m.slide && checkChance(random, 20)) m = m.copy(slide = true)
                else if (m.slide && checkChance(random, 10)) m = m.copy(slide = false)

                if (!m.accent && checkChance(random, 15)) m = m.copy(accent = true)
                else if (m.accent && checkChance(random, 15)) m = m.copy(accent = false)

                // Pull gate back toward the 50% centre so repeated evolutions
                // don't random-walk every gate to an extreme.
                val centred = (m.gateLength * 3 + 50) / 4
                m = m.copy(gateLength = (centred + randomInt(random, -12, 12)).coerceIn(10, 100))
            }
            m
        }

        return if (checkChance(random, 10)) {
            if (checkChance(random, 50)) mutated.drop(1) + mutated.first()
            else listOf(mutated.last()) + mutated.dropLast(1)
        } else mutated
    }

    // ── Note Selection (weighted, with melodic memory) ──────────────────

    /**
     * Weighted degree choice combining harmonic function with melodic contour.
     *
     * Harmonic weights come from the config sliders and are applied to the
     * degrees the [ScaleContext] identifies as root/third/fifth/octave. The
     * contour term then biases toward motion near [prevDegree], controlled by
     * [AcidPatternConfig.stepwiseBias]; at 0 it is a no-op and selection is
     * independent per step, as it was before.
     */
    private fun selectNoteDegree(
        scale: ScaleContext, config: AcidPatternConfig, prevDegree: Int?, random: Random
    ): Int {
        val n = scale.size
        if (n <= 1) return 0

        val weights = IntArray(n) { 8 }  // passing-tone baseline
        weights[scale.rootDegree] = config.noteWeightRoot
        weights[scale.thirdDegree] = config.noteWeightThird
        weights[scale.fifthDegree] = config.noteWeightFifth
        weights[scale.octaveDegree] = config.noteWeightOctave

        for (i in 0 until n) {
            if ((scale.degrees[i] % 12) in ScaleContext.TENSION_INTERVALS) {
                weights[i] = minOf(weights[i], 2)
            }
        }

        if (prevDegree != null) {
            val bias = config.stepwiseBias.coerceIn(0, 100)
            for (i in 0 until n) {
                val mult = when (scale.degreeDistance(i, prevDegree)) {
                    0 -> 100 - bias / 2          // repeats: 100 -> 50
                    1 -> 100 + bias * 2          // stepwise: 100 -> 300
                    2 -> 100                     // thirds: neutral
                    else -> 100 - bias * 4 / 5   // leaps: 100 -> 20
                }
                weights[i] = (weights[i] * mult / 100)
            }
        }

        val degrees = (0 until n).toList()
        return choiceWeighted(random, degrees, degrees.map { maxOf(1, weights[it]) })
    }

    /**
     * Octave placement. Root and fifth are the notes a 303 line jumps on; other
     * degrees stay put. Result is confined to the context's octave range.
     */
    private fun selectOctave(
        prevOctave: Int, currentDegree: Int, scale: ScaleContext, random: Random
    ): Int {
        val lo = scale.octaveMin
        val hi = scale.octaveMax
        if (hi <= lo) return lo

        val isJumpNote = currentDegree == scale.rootDegree || currentDegree == scale.fifthDegree
        val target = when {
            isJumpNote && checkChance(random, 40) -> if (prevOctave > lo) lo else prevOctave + 1
            prevOctave > lo && checkChance(random, 60) -> lo
            else -> prevOctave
        }
        return target.coerceIn(lo, hi)
    }

    // ── Accents ────────────────────────────────────────────────────────

    /**
     * Place accents by scoring every note step, then sampling without
     * replacement. The previous greedy forward pass let early steps consume the
     * whole accent budget, so accents clustered at the start of the pattern.
     *
     * Scores use the four accent-shaping config values, which until now were
     * declared but read by nothing.
     */
    private fun applyAccents(
        pattern: MutableList<AcidStep>, config: AcidPatternConfig, random: Random
    ) {
        val noteIndices = pattern.indices.filter { pattern[it].note != null }
        if (noteIndices.isEmpty() || config.accentDensity <= 0) return

        val maxAccents = (noteIndices.size * config.accentDensity / 100).coerceAtLeast(1)

        val candidates = noteIndices.toMutableList()
        val scores = noteIndices.associateWith { i ->
            var score = config.accentRandom
            if (i % 4 == 0) score += config.accentOnBeat1
            if (i > 0 && pattern[i - 1].slide) score += config.accentOnSlide
            // "Before kick": the step leading into the next downbeat.
            if ((i + 1) % 4 == 0) score += config.accentBeforeKick
            maxOf(1, score)
        }.toMutableMap()

        repeat(minOf(maxAccents, candidates.size)) {
            val picked = choiceWeighted(random, candidates.toList(), candidates.map { scores[it] ?: 1 })
            pattern[picked] = pattern[picked].copy(accent = true)
            candidates.remove(picked)
        }
    }

    // ── Helpers ────────────────────────────────────────────────────────

    private fun jitterGate(base: Int, config: AcidPatternConfig, random: Random): Int =
        (base + randomInt(random, -config.gateVariation, config.gateVariation)).coerceIn(10, 100)

    /**
     * [min] to [max], both included. The same draw as always, so a locked seed still makes the pattern
     * it made; only a [max] of [Int.MAX_VALUE], whose `+ 1` wrapped to an empty range and threw, stops
     * one short of it.
     */
    private fun randomInt(random: Random, min: Int, max: Int): Int =
        if (max <= min) min else random.nextInt(min, if (max == Int.MAX_VALUE) max else max + 1)

    /** True with probability [threshold]/100. */
    private fun checkChance(random: Random, threshold: Int): Boolean =
        threshold > 0 && random.nextInt(100) < threshold

    private fun <T> choiceWeighted(random: Random, items: List<T>, weights: List<Int>): T {
        val total = weights.sum()
        if (total <= 0) return items[random.nextInt(items.size)]
        var r = random.nextInt(total)
        for (i in items.indices) {
            r -= weights[i]
            if (r < 0) return items[i]
        }
        return items.last()
    }
}
