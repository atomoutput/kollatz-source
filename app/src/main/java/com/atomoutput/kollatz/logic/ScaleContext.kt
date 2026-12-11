package com.atomoutput.kollatz.logic

import com.atomoutput.kollatz.data.ScaleConfig
import kotlin.math.abs

/**
 * Pitch helpers shared by engines that hold a bare note pool rather than a
 * full [ScaleContext].
 */
object PitchUtils {
    /** Nearest note in [pool]; returns [note] clamped when the pool is empty. */
    fun quantizeToPool(note: Int, pool: List<Int>): Int {
        val clamped = note.coerceIn(0, 127)
        if (pool.isEmpty()) return clamped
        return pool.minByOrNull { abs(it - clamped) } ?: clamped
    }
}

/**
 * Shared scale/pitch context for the generative engines.
 *
 * Replaces the ad-hoc scale handling that each engine grew independently:
 * - a note pool (previously only in GlitchEngine.buildNotePool)
 * - a single quantizer (previously duplicated in GhostEngine + CounterpointEngine)
 * - *degree identity* — which entry is the root, third, fifth, octave
 *
 * Degree identity matters because [ScaleConfig.includedSemitones] is a freely
 * toggleable set, not an ordered scale. A user can remove the root entirely,
 * so an engine must not assume `degrees[0]` is the root, `degrees[2]` the third
 * or `degrees[4]` the fifth. Those are resolved here by interval content.
 */
class ScaleContext private constructor(
    /** Pitch class (0-11) the scale is measured from. */
    val rootPitchClass: Int,
    /** Semitone offsets from the root, ascending and distinct. Never empty. */
    val degrees: List<Int>,
    /** Every playable MIDI note in range, ascending. Never empty. */
    val pool: List<Int>,
    val octaveMin: Int,
    val octaveMax: Int
) {
    val size: Int get() = degrees.size

    /** Index of the degree acting as the tonic. */
    val rootDegree: Int = degrees.indexOfFirst { it % 12 == 0 }.takeIf { it >= 0 } ?: 0

    /** Index of the degree acting as the third — minor or major, whichever is present. */
    val thirdDegree: Int = resolveDegree(degrees, preferred = intArrayOf(3, 4), fallbackTarget = 3)

    /** Index of the degree acting as the fifth — perfect, else diminished/augmented. */
    val fifthDegree: Int = resolveDegree(degrees, preferred = intArrayOf(7, 6, 8), fallbackTarget = 7)

    /** Highest degree — stands in for the octave in weighting. */
    val octaveDegree: Int = degrees.lastIndex

    private val lowest = pool.first()
    private val highest = pool.last()

    /**
     * Absolute MIDI note for a scale degree at an absolute octave, folded into
     * the pool's register. Folding (rather than clamping) avoids piling repeated
     * notes against the ceiling when a generator asks for out-of-range pitches.
     */
    fun noteAt(degree: Int, octave: Int): Int {
        val d = degrees[degree.coerceIn(0, degrees.lastIndex)]
        var note = (octave + 1) * 12 + rootPitchClass + d
        while (note > highest && note - 12 >= lowest) note -= 12
        while (note < lowest && note + 12 <= highest) note += 12
        return note.coerceIn(0, 127)
    }

    /** Nearest note in the pool. Replaces the per-engine quantize duplicates. */
    fun quantize(note: Int): Int = PitchUtils.quantizeToPool(note, pool)

    /** Which scale degree a MIDI note most closely represents. */
    fun degreeOfNote(note: Int): Int {
        val rel = ((note - rootPitchClass) % 12 + 12) % 12
        var best = 0
        var bestDist = Int.MAX_VALUE
        for (i in degrees.indices) {
            val d = degrees[i] % 12
            val dist = minOf(abs(d - rel), 12 - abs(d - rel))
            if (dist < bestDist) { bestDist = dist; best = i }
        }
        return best
    }

    /** Absolute octave number a MIDI note falls in. */
    fun octaveOfNote(note: Int): Int = (note / 12) - 1

    /**
     * Shortest distance between two degrees, wrapping at the octave — degree 0
     * and the top degree are melodic neighbours, not a maximal leap.
     */
    fun degreeDistance(a: Int, b: Int): Int {
        val raw = abs(a - b)
        return minOf(raw, size - raw)
    }

    companion object {
        /** Intervals treated as tension tones and de-weighted by melodic generators. */
        val TENSION_INTERVALS = setOf(1, 6, 10)

        private fun resolveDegree(degrees: List<Int>, preferred: IntArray, fallbackTarget: Int): Int {
            for (target in preferred) {
                val idx = degrees.indexOfFirst { it % 12 == target }
                if (idx >= 0) return idx
            }
            // Nothing matched — take whichever degree lands closest to the target.
            var best = 0
            var bestDist = Int.MAX_VALUE
            for (i in degrees.indices) {
                val dist = abs((degrees[i] % 12) - fallbackTarget)
                if (dist < bestDist) { bestDist = dist; best = i }
            }
            return best
        }

        private fun normalizeDegrees(raw: List<Int>): List<Int> {
            val cleaned = raw.filter { it in 0..127 }.distinct().sorted()
            return if (cleaned.isEmpty()) listOf(0) else cleaned
        }

        /**
         * Build the note pool. Behaviourally identical to the original
         * GlitchEngine.buildNotePool, including its noteVariety thinning.
         */
        fun buildPool(config: ScaleConfig): List<Int> {
            val fullPool = mutableListOf<Int>()
            for (octave in config.octaveMin..config.octaveMax) {
                for (semitone in config.includedSemitones) {
                    val midiNote = (octave + 1) * 12 + config.rootNote + semitone
                    if (midiNote in 0..127) fullPool.add(midiNote)
                }
            }
            val sorted = fullPool.sorted()
            if (sorted.size <= 1 || config.noteVariety >= 100) return sorted

            val targetCount = (1 + (sorted.size - 1) * config.noteVariety / 100)
                .coerceIn(1, sorted.size)
            if (targetCount >= sorted.size) return sorted

            return List(targetCount) { i ->
                val idx = i * (sorted.size - 1) / (targetCount - 1).coerceAtLeast(1)
                sorted[idx]
            }.distinct()
        }

        /** Context matching the patch-wide scale settings. */
        fun fromScaleConfig(config: ScaleConfig): ScaleContext =
            of(
                rootPitchClass = config.rootNote,
                degrees = config.includedSemitones,
                octaveMin = config.octaveMin,
                octaveMax = config.octaveMax,
                pool = buildPool(config)
            )

        /**
         * Context from an explicit scale, for engines carrying their own scale
         * selection rather than following the patch.
         */
        fun of(
            rootPitchClass: Int,
            degrees: List<Int>,
            octaveMin: Int,
            octaveMax: Int,
            pool: List<Int>? = null
        ): ScaleContext {
            val root = ((rootPitchClass % 12) + 12) % 12
            val normalized = normalizeDegrees(degrees)
            val loOct = octaveMin.coerceIn(-1, 9)
            val hiOct = octaveMax.coerceIn(loOct, 9)

            val notes = pool?.filter { it in 0..127 }?.sorted()?.takeIf { it.isNotEmpty() }
                ?: buildList {
                    for (octave in loOct..hiOct) {
                        for (d in normalized) {
                            val n = (octave + 1) * 12 + root + d
                            if (n in 0..127) add(n)
                        }
                    }
                }.sorted().takeIf { it.isNotEmpty() }
                ?: listOf(60)  // degenerate config — fall back to middle C

            return ScaleContext(root, normalized, notes, loOct, hiOct)
        }
    }
}
