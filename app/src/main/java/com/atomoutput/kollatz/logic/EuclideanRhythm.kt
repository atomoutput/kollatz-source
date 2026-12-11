package com.atomoutput.kollatz.logic

import com.atomoutput.kollatz.data.EuclideanSettings

/**
 * Euclidean rhythm generator using Bjorklund's algorithm.
 *
 * Distributes `pulses` as evenly as possible across `steps` positions.
 * This creates maximally even rhythms found in music worldwide:
 * - Tresillo (3,8), Clave (3,8 rotated), Bembe (7,12)
 * - Bossa Nova (5,16), Son (4,8), Habanera (4,8 with specific rotation)
 *
 * Polyrhythmic extension: applies rational ratios to create cross-rhythms.
 */
object EuclideanRhythm {

    // Cache Bjorklund results to avoid GC pressure during slider drags
    private val cache = LinkedHashMap<Pair<Int, Int>, List<Boolean>>(64, 0.75f, true)
    private const val MAX_CACHE_SIZE = 128

    /**
     * Generate Euclidean pattern using Bjorklund's algorithm.
     * @param steps Total number of steps
     * @param pulses Number of hits to distribute
     * @return List of Boolean where true = hit, false = rest
     */
    fun generate(steps: Int, pulses: Int): List<Boolean> {
        if (steps <= 0) return emptyList()
        if (pulses <= 0) return List(steps) { false }
        if (pulses >= steps) return List(steps) { true }

        val key = Pair(steps, pulses)
        cache[key]?.let { return it }

        val result = bjorklund(steps, pulses)
        if (cache.size >= MAX_CACHE_SIZE) {
            cache.remove(cache.keys.first())
        }
        cache[key] = result
        return result
    }

    fun clearCache() { cache.clear() }

    /**
     * Proper Bjorklund's algorithm implementation.
     * Produces authentic Euclidean rhythms found in world music.
     *
     * Examples:
     * - (8, 3) → [T,F,F,T,F,F,T,F] = Tresillo (Cuban clave)
     * - (12, 7) → [T,F,T,F,T,F,T,F,T,F,T,F] = Bembe (Yoruba bell)
     * - (16, 5) → [T,F,F,T,F,F,T,F,F,T,F,F,T,F,F,F] = Bossanova
     */
    private fun bjorklund(steps: Int, pulses: Int): List<Boolean> {
        if (pulses == 0) return List(steps) { false }
        if (pulses >= steps) return List(steps) { true }

        // Correct implementation following Toussaint's paper
        // Start with pulses as [1] and rests as [0]
        val ones = MutableList(pulses) { listOf(1) }
        val zeros = MutableList(steps - pulses) { listOf(0) }

        // Combine: all ones first, then all zeros
        var groups = ones + zeros

        while (true) {
            // Find where the ones end (boundary between first type and rest)
            val first = groups[0]
            var boundary = 0
            while (boundary < groups.size && groups[boundary] == first) {
                boundary++
            }

            // boundary = number of groups matching the first type
            // groups.size - boundary = number of different groups

            // If we can't distribute (only 1 or 0 different groups), we're done
            val numDifferent = groups.size - boundary
            if (numDifferent <= 1) break

            // Distribute: append each 'first' group to a 'different' group
            val newGroups = mutableListOf<List<Int>>()

            for (i in 0 until numDifferent) {
                val combined = mutableListOf<Int>()
                // Start with the different group (from the zeros section)
                combined.addAll(groups[boundary + i])
                // Append a 'first' group if available
                if (i < boundary) {
                    combined.addAll(groups[i])
                }
                newGroups.add(combined)
            }

            // Add any remaining 'first' groups that couldn't be distributed
            for (i in numDifferent until boundary) {
                newGroups.add(groups[i])
            }

            // If we didn't make progress, we're done
            if (newGroups.size >= groups.size) break

            groups = newGroups
        }

        // Flatten and convert to boolean
        var result = groups.flatten().take(steps).map { it == 1 }

        // Rotate to standard musical form: smallest gap at the end
        // This produces the culturally authentic form (e.g., tresillo = 3+3+2 not 3+2+3)
        val pulseIndices = result.mapIndexedNotNull { i, v -> if (v) i else null }
        if (pulseIndices.size >= 2) {
            // Calculate gaps between consecutive pulses
            val gaps = mutableListOf<Int>()
            for (i in 0 until pulseIndices.size - 1) {
                gaps.add(pulseIndices[i + 1] - pulseIndices[i])
            }
            // Add wraparound gap
            gaps.add(steps - pulseIndices.last() + pulseIndices.first())

            // Find the smallest gap
            val minGapIndex = gaps.indexOfMin()

            // Rotate so the smallest gap is at the end
            // The smallest gap at index i means we rotate by pulseIndices[(i+1) % pulses]
            if (minGapIndex >= 0) {
                val nextPulseIndex = (minGapIndex + 1) % pulseIndices.size
                val rotation = pulseIndices[nextPulseIndex]
                result = result.drop(rotation) + result.take(rotation)
            }
        }

        return result
    }

    private fun <T : Comparable<T>> List<T>.indexOfMin(): Int {
        if (isEmpty()) return -1
        var minIndex = 0
        for (i in 1 until size) {
            if (this[i] < this[minIndex]) minIndex = i
        }
        return minIndex
    }

    /**
     * Generate pattern with polyrhythmic ratio applied.
     * @param steps Base step count
     * @param pulses Number of hits
     * @param num Polyrhythm numerator
     * @param denom Polyrhythm denominator
     * @return Pattern mapped back to original step grid
     */
    fun generateWithPolyrhythm(steps: Int, pulses: Int, num: Int, denom: Int): List<Boolean> {
        if (num == 1 && denom == 1) {
            return generate(steps, pulses)
        }
        if (denom <= 0 || num <= 0) return generate(steps, pulses)

        // Calculate effective steps for the polyrhythmic feel
        // Example: 4 pulses over 16 steps with 3/2 ratio
        // Feels like 4 pulses over 24 steps (16 * 3/2)
        val effectiveSteps = (steps * num.toDouble() / denom).toInt().coerceIn(1, 256)

        // Generate pattern at effective resolution
        val highResPattern = generate(effectiveSteps, pulses.coerceIn(1, effectiveSteps))

        // Map back to original step grid by sampling
        return (0 until steps).map { i ->
            val highResIndex = (i * effectiveSteps / steps) % effectiveSteps
            highResPattern.getOrElse(highResIndex) { false }
        }
    }

    /**
     * Generate pattern with rotation (phase shift).
     * @param steps Total steps
     * @param pulses Number of hits
     * @param rotation Steps to rotate (positive = right, negative = left)
     * @return Rotated pattern
     */
    fun generateWithRotation(steps: Int, pulses: Int, rotation: Int): List<Boolean> {
        val pattern = generate(steps, pulses)
        if (rotation == 0) return pattern

        // Normalize rotation to positive range
        val normalizedRotation = ((rotation % steps) + steps) % steps

        // Rotate right by normalizedRotation
        return pattern.drop(normalizedRotation) + pattern.take(normalizedRotation)
    }

    /**
     * Generate complete Euclidean pattern with all parameters.
     */
    fun generate(settings: EuclideanSettings): List<Boolean> {
        val steps = settings.steps.coerceIn(1, 64)
        val pulses = settings.pulses.coerceIn(0, steps)

        // Generate with polyrhythm first, then rotate
        val pattern = if (settings.polyrhythmNum != 1 || settings.polyrhythmDenom != 1) {
            generateWithPolyrhythm(steps, pulses, settings.polyrhythmNum, settings.polyrhythmDenom)
        } else {
            generate(steps, pulses)
        }

        // Apply rotation
        if (settings.rotation == 0) return pattern

        val normalizedRotation = ((settings.rotation % steps) + steps) % steps
        return pattern.drop(normalizedRotation) + pattern.take(normalizedRotation)
    }

    /**
     * Get the indices of active steps in the pattern.
     */
    fun getActiveIndices(settings: EuclideanSettings): List<Int> {
        val pattern = generate(settings)
        return pattern.mapIndexedNotNull { index, isActive ->
            if (isActive) index else null
        }
    }

    /**
     * Common Euclidean rhythm presets.
     */
    object Presets {
        data class EuclideanPreset(
            val name: String,
            val steps: Int,
            val pulses: Int,
            val rotation: Int = 0,
            val polyrhythmNum: Int = 1,
            val polyrhythmDenom: Int = 1,
            val description: String
        )

        val bembe = EuclideanPreset(
            name = "Bembe",
            steps = 12,
            pulses = 7,
            description = "Yoruba bell pattern, West African"
        )

        val tresillo = EuclideanPreset(
            name = "Tresillo",
            steps = 8,
            pulses = 3,
            description = "Cuban, foundational Latin rhythm"
        )

        val sonClave = EuclideanPreset(
            name = "Son Clave",
            steps = 8,
            pulses = 3,
            rotation = 1,
            description = "Cuban son, 3-2 clave"
        )

        val bossaNova = EuclideanPreset(
            name = "Bossa Nova",
            steps = 16,
            pulses = 5,
            description = "Brazilian bossa nova pattern"
        )

        val habanera = EuclideanPreset(
            name = "Habanera",
            steps = 8,
            pulses = 4,
            rotation = 1,
            description = "Cuban contradanza"
        )

        val tresillo32 = EuclideanPreset(
            name = "3-3-2",
            steps = 8,
            pulses = 3,
            rotation = -1,
            description = "Common in reggaeton and hip-hop"
        )

        val standard = EuclideanPreset(
            name = "Standard",
            steps = 16,
            pulses = 4,
            description = "Even quarter notes"
        )

        val syncopated = EuclideanPreset(
            name = "Syncopated",
            steps = 16,
            pulses = 5,
            rotation = 1,
            description = "Off-beat emphasis"
        )

        val dense = EuclideanPreset(
            name = "Dense",
            steps = 16,
            pulses = 11,
            description = "Complex IDM texture"
        )

        val all: List<EuclideanPreset> = listOf(
            standard, tresillo, tresillo32, sonClave, bossaNova,
            habanera, bembe, syncopated, dense
        )
    }
}
