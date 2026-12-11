package com.atomoutput.kollatz.logic

import com.atomoutput.kollatz.data.CompositionEngineType
import com.atomoutput.kollatz.data.SequencerStep
import com.atomoutput.kollatz.data.StepCondition
import com.atomoutput.kollatz.data.Track
import kotlin.math.roundToInt
import kotlin.random.Random

/** What breeding is allowed to change. Everything else about a track is inherited unchanged. */
enum class MutationTarget(val label: String) {
    TRIGGERS("Triggers"),
    VELOCITY("Velocity"),
    CHANCE("Chance"),
    TIMING("Timing"),
    CONDITIONS("Conditions")
}

/** One candidate: the whole track list as it would sound, and how far it is from its parent. */
data class Offspring(
    val label: String,
    val tracks: List<Track>,
    /** Share of the scoped steps that differ from the parent, 0–100. */
    val difference: Int
)

/**
 * Randomising as selection rather than as a single gamble.
 *
 * A roll replaces the pattern with one result and asks the user to keep it or not. Breeding
 * makes several candidates at increasing strength, lets each be heard, and keeps the one that
 * was chosen as the parent of the next round — so a pattern is steered towards something
 * rather than re-rolled until it lands there.
 *
 * Only the pattern is bred: steps and the Euclidean settings that write them. Sound, routing,
 * lanes and every other field of a track are carried over from the parent untouched, which is
 * what makes it safe to audition a candidate over a project the user is still editing.
 */
object PatternBreeder {

    /** Mutation strength of each offspring relative to the chosen strength, gentlest first. */
    val SPREAD = floatArrayOf(0.4f, 0.7f, 1.0f, 1.4f)
    val LABELS = listOf("A", "B", "C", "D")

    /** How many times an offspring that came out identical to its parent is bred again. */
    private const val REDRAWS = 8

    /** Whether breeding may touch this track. An engine owns its notes and rewrites them each bar. */
    fun canBreed(track: Track): Boolean =
        track.compositionConfig.engine == CompositionEngineType.NONE

    /** Four offspring of [parent], each mutated over [scope] at a strength spread around [strength]. */
    fun breed(
        parent: List<Track>,
        scope: Set<Int>,
        targets: Set<MutationTarget>,
        strength: Int,
        rng: Random
    ): List<Offspring> = SPREAD.map { m ->
        val s = (strength * m).roundToInt().coerceIn(1, 100)
        // A sparse pattern at a gentle strength often comes back unchanged, and an offspring
        // identical to its parent is a wasted card. Redraw a few times before accepting one.
        var tracks = parent
        var diff = 0
        for (attempt in 0 until REDRAWS) {
            tracks = parent.mapIndexed { i, t ->
                if (i in scope && canBreed(t)) mutateTrack(t, targets, s, rng) else t
            }
            diff = difference(parent, tracks, scope)
            if (diff > 0) break
        }
        tracks to diff
    }
        // Labelled by how far each actually went, so "gentlest first" is true of what is shown
        // and not only of the strength each was bred at.
        .sortedBy { it.second }
        .mapIndexed { k, (tracks, diff) -> Offspring(LABELS[k], tracks, diff) }

    /**
     * Four children of [a] and [b]: each scoped track takes its steps from one parent up to a
     * random crossover point and from the other after it, alternating which parent leads, then
     * mutates gently so the four are not merely the two halves swapped.
     */
    fun cross(
        a: Offspring,
        b: Offspring,
        parent: List<Track>,
        scope: Set<Int>,
        targets: Set<MutationTarget>,
        strength: Int,
        rng: Random
    ): List<Offspring> = (0 until 4).map { k ->
        val bLeads = k % 2 == 1
        val tracks = a.tracks.mapIndexed { i, ta ->
            val tb = b.tracks.getOrNull(i)
            if (i !in scope || tb == null || !canBreed(ta)) return@mapIndexed ta
            val len = maxOf(ta.stepCount, 2)
            val cut = 1 + rng.nextInt(len - 1)
            val steps = ta.steps.indices.map { j ->
                val fromB = (j >= cut) != bLeads
                if (fromB) tb.steps.getOrElse(j) { ta.steps[j] } else ta.steps[j]
            }
            val euclid = if (rng.nextBoolean()) ta.euclidean else tb.euclidean
            val child = ta.copy(steps = steps, euclidean = euclid)
            mutateTrack(child, targets, (strength / 6).coerceAtLeast(1), rng)
        }
        Offspring("${a.label}${b.label}${k + 1}", tracks, difference(parent, tracks, scope))
    }

    /** Share of the steps within each scoped track's length that differ between [a] and [b], 0–100. */
    fun difference(a: List<Track>, b: List<Track>, scope: Set<Int>): Int {
        var total = 0
        var changed = 0
        for (i in scope) {
            val ta = a.getOrNull(i) ?: continue
            val tb = b.getOrNull(i) ?: continue
            for (j in 0 until ta.stepCount) {
                total++
                val x = ta.steps.getOrNull(j) ?: continue
                val y = tb.steps.getOrNull(j) ?: continue
                if (x.isActive != y.isActive ||
                    (x.isActive && (
                        kotlin.math.abs(x.velocity - y.velocity) > 12 ||
                            x.probability != y.probability ||
                            x.microTiming != y.microTiming ||
                            x.condition != y.condition ||
                            x.retrigCount != y.retrigCount
                        ))
                ) changed++
            }
        }
        return if (total == 0) 0 else (changed * 100f / total).roundToInt()
    }

    /** [into] with the pattern — and only the pattern — of [from]. */
    fun withPatternOf(into: Track, from: Track): Track =
        into.copy(steps = from.steps, euclidean = from.euclidean, stepCount = from.stepCount)

    /**
     * [track] with its pattern mutated at [strength] (1–100).
     *
     * Triggers are only flipped on hand-drawn tracks. A Euclidean track is mutated through its
     * settings instead — a different rotation and a hit more or fewer — so it stays Euclidean;
     * Logic and Acid tracks write their triggers from elsewhere, so only their dynamics and
     * timing are bred.
     */
    fun mutateTrack(
        track: Track,
        targets: Set<MutationTarget>,
        strength: Int,
        rng: Random
    ): Track {
        if (!canBreed(track)) return track
        val s = strength.coerceIn(1, 100) / 100f
        var result = track
        val manualTriggers = !track.euclidean.enabled && !track.logic.enabled && !track.genericConfig.acidEnabled

        if (MutationTarget.TRIGGERS in targets && track.euclidean.enabled) {
            result = mutateEuclid(result, s, rng)
        }

        val steps = result.steps.toMutableList()
        for (j in 0 until minOf(result.stepCount, steps.size)) {
            var step = steps[j]
            if (MutationTarget.TRIGGERS in targets && manualTriggers && rng.nextFloat() < s * 0.35f) {
                step = toggled(step, track)
            }
            if (step.isActive) {
                if (MutationTarget.VELOCITY in targets) {
                    val delta = ((rng.nextFloat() - 0.5f) * 2f * s * 60f).roundToInt()
                    step = step.withVelocity((step.velocity + delta).coerceIn(1, 127))
                }
                if (MutationTarget.CHANCE in targets && rng.nextFloat() < s * 0.5f) {
                    step = step.copy(probability = CHANCES[rng.nextInt(CHANCES.size)])
                }
                if (MutationTarget.TIMING in targets && rng.nextFloat() < s * 0.5f) {
                    step = step.copy(microTiming = ((rng.nextFloat() - 0.5f) * 2f * s * 30f).roundToInt().coerceIn(-50, 50))
                }
                if (MutationTarget.CONDITIONS in targets && rng.nextFloat() < s * 0.25f) {
                    step = step.copy(condition = StepLens.conditionCycle[rng.nextInt(StepLens.conditionCycle.size)])
                }
            }
            steps[j] = step
        }
        return result.copy(steps = steps)
    }

    private val CHANCES = floatArrayOf(1f, 1f, 0.75f, 0.5f, 0.35f)

    /** The same on/off change [com.atomoutput.kollatz.viewmodel.SequencerViewModel.toggleStep] makes. */
    private fun toggled(step: SequencerStep, track: Track): SequencerStep =
        if (step.isActive) {
            step.copy(isActive = false, notes = emptyList())
        } else if (step.notes.isEmpty()) {
            step.copy(isActive = true, notes = listOf(step.fallbackNote(track.genericConfig.noteNumber)))
        } else {
            step.copy(isActive = true)
        }

    private fun mutateEuclid(track: Track, s: Float, rng: Random): Track {
        val e = track.euclidean
        val n = e.steps.coerceIn(1, 64)
        val rotation = if (rng.nextFloat() < 0.3f + s) rng.nextInt(n) else e.rotation
        val pulseShift = if (rng.nextFloat() < s) (if (rng.nextBoolean()) 1 else -1) else 0
        val settings = e.copy(rotation = rotation, pulses = (e.pulses + pulseShift).coerceIn(1, n))
        val pattern = EuclideanRhythm.generate(settings)
        val steps = track.steps.toMutableList()
        pattern.forEachIndexed { j, hit ->
            if (j >= steps.size) return@forEachIndexed
            val st = steps[j]
            steps[j] = when {
                hit && !st.isActive -> toggled(st, track)
                !hit && st.isActive -> toggled(st, track)
                else -> st
            }
        }
        return track.copy(euclidean = settings, steps = steps)
    }
}
