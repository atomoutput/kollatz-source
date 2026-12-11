package com.atomoutput.kollatz.logic

import com.atomoutput.kollatz.data.ScaleConfig
import com.atomoutput.kollatz.data.SequencerStep
import com.atomoutput.kollatz.data.StepNote
import com.atomoutput.kollatz.data.TuringParams
import kotlin.random.Random

/**
 * Turing Machine engine — LFSR (Linear Feedback Shift Register) based
 * pattern generator that produces repeatable, slowly evolving sequences.
 *
 * At 0% mutation: locked loop (same pattern every cycle).
 * At 100% mutation: pure random noise.
 * In between: gradual evolution from the original pattern.
 */
object TuringEngine {

    /** Where the register's journey starts over. See [generate]. */
    const val MAX_GENERATION = 1024

    /**
     * Generate a sequence of steps using an LFSR shift register.
     *
     * @param seed Deterministic seed for reproducibility
     * @param stepCount Number of steps to generate (track's stepCount)
     * @param params Turing engine parameters
     * @param scaleConfig Scale/key settings for note quantization
     * @return List of SequencerStep with isActive, notes, velocity, gateLength set
     */
    /**
     * @param generation how many patterns' worth of shifting has already been played.
     *
     * A shift register is a continuous process that this used to restart from the seed
     * on every print, so a Turing track played one frozen loop forever and the mutation
     * probability only chose *which* loop. Each increment carries the register — and the
     * mutation stream driving it — on from where the previous pattern left it.
     *
     * Still a pure function of seed and generation, so a pattern stays reproducible.
     */
    fun generate(
        seed: Long,
        stepCount: Int,
        params: TuringParams,
        scaleConfig: ScaleConfig,
        generation: Int = 0
    ): List<SequencerStep> {
        val rng = Random(seed)
        val registerLength = params.registerLength.coerceIn(2, 32)

        // Initialize shift register with random bits from seed
        var register = 0
        for (i in 0 until registerLength) {
            if (rng.nextBoolean()) register = register or (1 shl i)
        }

        // Carry the register past the ground already played. Wrapped rather than
        // clamped, so a long set eventually comes round again instead of sticking on
        // one pattern — which is the failure this whole parameter exists to remove.
        repeat((generation.coerceAtLeast(0) % MAX_GENERATION) * registerLength) {
            val bit = (register and 1) == 1
            register = register shr 1
            val newBit = if (rng.nextFloat() < params.mutateProbability) rng.nextBoolean() else bit
            if (newBit) register = register or (1 shl (registerLength - 1))
        }

        // Build note pool from scale
        val notePool = GlitchEngine.buildNotePool(scaleConfig)
        if (notePool.isEmpty()) return List(stepCount) { SequencerStep() }

        // Restrict to desired octave range
        val rangeOctaves = params.range.coerceIn(1, 4)
        val centerNote = notePool[notePool.size / 2]
        val centerOctave = centerNote / 12
        val minNote = (centerOctave - rangeOctaves / 2) * 12
        val maxNote = (centerOctave + (rangeOctaves + 1) / 2) * 12 + 11
        val rangePool = notePool.filter { it in minNote..maxNote }.ifEmpty { notePool }

        // Generate raw pattern from shift register
        val rawActive = mutableListOf<Boolean>()
        val rawNoteIndices = mutableListOf<Int>()
        for (i in 0 until registerLength) {
            // Read the LSB to determine if step is active
            val bit = (register and 1) == 1
            rawActive.add(bit)

            // Use lower bits to pick a note from the pool
            val noteIdx = (register and 0xFF) % rangePool.size
            rawNoteIndices.add(noteIdx)

            // Shift register right
            register = register shr 1

            // Apply mutation: with mutateProbability chance, flip the incoming MSB
            val newBit = if (rng.nextFloat() < params.mutateProbability) {
                rng.nextBoolean()
            } else {
                bit // feed back the same bit (locked)
            }
            if (newBit) {
                register = register or (1 shl (registerLength - 1))
            }
        }

        // Apply Euclidean density thinning
        val totalActive = rawActive.count { it }
        val desiredActive = (registerLength * params.density).toInt().coerceIn(0, registerLength)
        val euclideanMask = if (desiredActive < totalActive && desiredActive > 0) {
            EuclideanRhythm.generate(registerLength, desiredActive)
        } else {
            null
        }

        // Build steps, mapping register pattern to stepCount
        val steps = mutableListOf<SequencerStep>()
        for (i in 0 until stepCount) {
            // Map step index to register position (wrap around)
            val regIdx = i % registerLength
            var active = rawActive[regIdx]

            // Apply Euclidean mask
            if (euclideanMask != null && regIdx < euclideanMask.size) {
                active = active && euclideanMask[regIdx]
            }

            if (active) {
                val note = rangePool[rawNoteIndices[regIdx]]
                val velocity = 80 + rng.nextInt(48) // 80-127
                val gate = 0.4f + rng.nextFloat() * 0.5f // 0.4-0.9

                steps.add(SequencerStep(
                    isActive = true,
                    notes = listOf(StepNote(note, velocity, StepNote.lengthOf(gate, 0))),
                    velocity = velocity,
                    gateLength = gate
                ))
            } else {
                steps.add(SequencerStep(isActive = false))
            }
        }

        return steps
    }

    /**
     * Mutate an existing pattern by applying slight variations.
     * Used by the ITERATE button to evolve patterns over time.
     */
    fun mutate(
        steps: List<SequencerStep>,
        mutationAmount: Float,
        scaleConfig: ScaleConfig,
        rng: Random
    ): List<SequencerStep> {
        val notePool = GlitchEngine.buildNotePool(scaleConfig)
        if (notePool.isEmpty()) return steps

        return steps.map { step ->
            if (rng.nextFloat() < mutationAmount) {
                if (step.isActive) {
                    // Mutate: shift note by 1-2 scale degrees
                    val currentNote = step.notes.firstOrNull()?.pitch ?: return@map step
                    val currentIdx = notePool.indexOfFirst { it >= currentNote }.coerceAtLeast(0)
                    val shift = if (rng.nextBoolean()) rng.nextInt(1, 3) else -rng.nextInt(1, 3)
                    val newIdx = (currentIdx + shift).coerceIn(0, notePool.lastIndex)
                    val newNote = notePool[newIdx]
                    step.copy(notes = listOf(StepNote(newNote, step.velocity, StepNote.lengthOf(step.gateLength, 0))))
                } else {
                    // Small chance to activate a rest
                    if (rng.nextFloat() < 0.2f) {
                        val note = notePool[rng.nextInt(notePool.size)]
                        val gate = 0.5f + rng.nextFloat() * 0.4f
                        step.copy(
                            isActive = true,
                            notes = listOf(StepNote(note, 100, StepNote.lengthOf(gate, 0))),
                            velocity = 100,
                            gateLength = gate
                        )
                    } else step
                }
            } else step
        }
    }
}
