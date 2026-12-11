package com.atomoutput.kollatz.logic

import com.atomoutput.kollatz.data.CounterpointMotion
import com.atomoutput.kollatz.data.CounterpointParams
import com.atomoutput.kollatz.data.ScaleConfig
import com.atomoutput.kollatz.data.SequencerStep
import com.atomoutput.kollatz.data.StepNote
import kotlin.math.abs

/**
 * Counterpoint Engine — generates musically valid accompaniment
 * based on voice-leading rules relative to a source track.
 *
 * - Contrary motion: when source goes up N, output goes down N (quantized)
 * - Oblique motion: holds a pedal tone, only moves on large source leaps
 * - Parallel motion: follows source at a fixed interval (3rds, 5ths, etc.)
 * - Magnetic repulsion: enforces minimum semitone distance from source
 * - Rhythmic hocketing: at 100%, plays only in the gaps left by source
 */
object CounterpointEngine {

    fun generate(
        sourceSteps: List<SequencerStep>,
        targetStepCount: Int,
        params: CounterpointParams,
        scaleConfig: ScaleConfig,
        seed: Long
    ): List<SequencerStep> {
        if (sourceSteps.isEmpty()) return List(targetStepCount) { SequencerStep() }

        val notePool = GlitchEngine.buildNotePool(scaleConfig)
        if (notePool.isEmpty()) return List(targetStepCount) { SequencerStep() }

        val rng = kotlin.random.Random(seed)
        val result = mutableListOf<SequencerStep>()
        var lastOutputNote = notePool[notePool.size / 2] // Start at center of range

        // Track the previous source note for motion calculation
        var prevSourceNote = sourceSteps.firstOrNull { it.isActive }
            ?.notes?.firstOrNull()?.pitch ?: notePool[notePool.size / 2]

        // Pre-compute phrase hocket mask if phrase mode is active
        val phraseLen = params.hocketPhrase.coerceIn(0, 8)
        val phraseHocketMask = if (phraseLen > 0 && params.hocketing > 0f) {
            // Divide steps into phrases; within each phrase, play for (1-hocketing)*len steps, rest for the remainder
            val playSteps = ((1f - params.hocketing) * phraseLen).toInt().coerceAtLeast(1)
            BooleanArray(targetStepCount) { i ->
                val posInPhrase = i % phraseLen
                posInPhrase < playSteps
            }
        } else null

        for (i in 0 until targetStepCount) {
            val sourceIdx = i % sourceSteps.size
            val sourceStep = sourceSteps[sourceIdx]
            val sourceNote = sourceStep.notes.firstOrNull()?.pitch

            // Rhythmic hocketing: decide whether this step should play
            val shouldPlay = if (phraseHocketMask != null) {
                // Phrase-aware hocketing: play/rest in structured phrases
                phraseHocketMask[i]
            } else if (params.hocketing > 0f) {
                if (sourceStep.isActive && sourceNote != null) {
                    // Source is active — play with probability (1 - hocketing)
                    rng.nextFloat() > params.hocketing
                } else {
                    // Source is silent — play with probability hocketing
                    rng.nextFloat() < params.hocketing.coerceAtLeast(0.3f)
                }
            } else {
                // No hocketing — mirror source rhythm
                sourceStep.isActive
            }

            if (!shouldPlay || (sourceNote == null && params.motion != CounterpointMotion.OBLIQUE)) {
                result.add(SequencerStep(isActive = false))
                if (sourceNote != null) prevSourceNote = sourceNote
                continue
            }

            // Calculate output note based on motion type
            val currentSourceNote = sourceNote ?: prevSourceNote
            var outputNote = when (params.motion) {
                CounterpointMotion.CONTRARY -> {
                    // Mirror the source's movement
                    val interval = currentSourceNote - prevSourceNote
                    val contraryNote = lastOutputNote - interval
                    quantizeToPool(contraryNote, notePool)
                }
                CounterpointMotion.OBLIQUE -> {
                    // Hold pedal tone; only move on large leaps
                    val interval = abs(currentSourceNote - prevSourceNote)
                    if (interval > params.motionThreshold) {
                        // Move to a nearby scale tone
                        val shiftAmt = params.motionShiftAmount
                        val shift = if (currentSourceNote > prevSourceNote) -shiftAmt else shiftAmt
                        val poolIdx = notePool.indexOfFirst { it >= lastOutputNote }.coerceAtLeast(0)
                        val newIdx = (poolIdx + shift).coerceIn(0, notePool.lastIndex)
                        notePool[newIdx]
                    } else {
                        lastOutputNote // Hold
                    }
                }
                CounterpointMotion.PARALLEL -> {
                    // Follow source at fixed interval
                    val transposed = currentSourceNote + params.parallelInterval.semitones
                    quantizeToPool(transposed, notePool)
                }
            }

            // Apply magnetic repulsion — ensure minimum distance from source
            if (params.repulsion > 0 && sourceNote != null) {
                val distance = abs(outputNote - sourceNote)
                if (distance < params.repulsion) {
                    // Push away from source
                    val direction = if (outputNote >= sourceNote) 1 else -1
                    val targetNote = sourceNote + (params.repulsion * direction)
                    outputNote = quantizeToPool(targetNote, notePool)
                }
            }

            outputNote = outputNote.coerceIn(0, 127)

            val velocity = sourceStep.velocity.coerceIn(70, 120) +
                    rng.nextInt(-10, 11) // Slight velocity humanization
            val gate = 0.4f + rng.nextFloat() * 0.5f

            result.add(SequencerStep(
                isActive = true,
                notes = listOf(StepNote(outputNote, velocity.coerceIn(1, 127), StepNote.lengthOf(gate, 0))),
                velocity = velocity.coerceIn(1, 127),
                gateLength = gate
            ))

            lastOutputNote = outputNote
            if (sourceNote != null) prevSourceNote = sourceNote
        }

        return result
    }

    private fun quantizeToPool(note: Int, pool: List<Int>): Int =
        PitchUtils.quantizeToPool(note, pool)
}
