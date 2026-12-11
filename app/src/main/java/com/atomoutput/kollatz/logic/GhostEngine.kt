package com.atomoutput.kollatz.logic

import com.atomoutput.kollatz.data.GhostParams
import com.atomoutput.kollatz.data.ScaleConfig
import com.atomoutput.kollatz.data.SequencerStep

/**
 * Ghost Engine — Steve Reich-style phasing and polymetry.
 *
 * Reads a source track's steps and applies time/pitch transformations:
 * - Speed multiplier: resamples step positions (1.5x = plays faster, creating polyrhythm)
 * - Phase shift: rotates the pattern by fractional steps
 * - Transpose: shifts all notes by semitones, re-quantized to scale
 * - Inversion: mirrors notes around the midpoint of the range
 */
object GhostEngine {

    /**
     * Transform source track steps according to ghost parameters.
     *
     * @param sourceSteps The source track's step data
     * @param targetStepCount Output step count (ghost track's stepCount)
     * @param params Ghost engine parameters
     * @param scaleConfig Scale settings for re-quantization after transpose
     * @return Transformed step list
     */
    fun generate(
        sourceSteps: List<SequencerStep>,
        targetStepCount: Int,
        params: GhostParams,
        scaleConfig: ScaleConfig
    ): List<SequencerStep> {
        if (sourceSteps.isEmpty()) return List(targetStepCount) { SequencerStep() }

        val sourceSize = sourceSteps.size
        val notePool = GlitchEngine.buildNotePool(scaleConfig)
        val rng = kotlin.random.Random(sourceSteps.hashCode().toLong())

        // Calculate effective source positions based on speed multiplier
        // 1.5x speed means we sample 1.5 source steps per output step
        val speed = params.speedMultiplier.coerceIn(0.25f, 4f)
        val phaseOffset = params.phaseShift * sourceSize // Convert 0.0-1.0 to step offset

        val result = mutableListOf<SequencerStep>()

        // Find note range for inversion midpoint
        val allNotes = sourceSteps.flatMap { it.pitches }
        val midNote = if (allNotes.isNotEmpty()) {
            (allNotes.min() + allNotes.max()) / 2
        } else 60

        for (i in 0 until targetStepCount) {
            // Calculate which source step this output step maps to
            val sourcePos = (i * speed + phaseOffset) % sourceSize
            val sourceIdx = sourcePos.toInt().coerceIn(0, sourceSize - 1)
            val sourceStep = sourceSteps[sourceIdx]

            if (!sourceStep.isActive) {
                result.add(SequencerStep(isActive = false))
                continue
            }

            // Transform notes
            val transformedNotes = sourceStep.notes.map { sourceNote ->
                var transformed = sourceNote.pitch

                // Apply inversion (mirror around midpoint)
                if (params.invert) {
                    transformed = midNote * 2 - transformed
                }

                // Apply transpose
                transformed += params.transpose

                // Re-quantize to scale
                if (notePool.isNotEmpty()) {
                    quantizeToScale(transformed, notePool)
                } else {
                    transformed.coerceIn(0, 127)
                }
            }

            // Apply velocity variation
            val velocity = if (params.velocityVariation > 0f) {
                val maxDev = (params.velocityVariation * 40).toInt()
                (sourceStep.velocity + rng.nextInt(-maxDev, maxDev + 1)).coerceIn(1, 127)
            } else sourceStep.velocity

            // Apply gate variation
            val gate = if (params.gateVariation > 0f) {
                val maxDev = params.gateVariation * 0.5f
                (sourceStep.gateLength + (rng.nextFloat() - 0.5f) * maxDev * 2f).coerceIn(0.1f, 1.0f)
            } else sourceStep.gateLength

            // Each echo keeps its source note's length past its own step, at the ghost's gate.
            val echoes = sourceStep.notes.zip(transformedNotes) { source, pitch ->
                source.copy(pitch = pitch, velocity = velocity)
            }.distinctBy { it.pitch }

            result.add(sourceStep.copy(notes = echoes, velocity = velocity).withGate(gate))
        }

        return result
    }

    /**
     * Quantize a MIDI note to the nearest note in the scale pool.
     */
    internal fun quantizeToScale(note: Int, pool: List<Int>): Int =
        PitchUtils.quantizeToPool(note, pool)
}
