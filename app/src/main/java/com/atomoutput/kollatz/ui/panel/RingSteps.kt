package com.atomoutput.kollatz.ui.panel

import com.atomoutput.kollatz.data.LogicOp
import com.atomoutput.kollatz.data.SequencerStep
import com.atomoutput.kollatz.data.Track
import com.atomoutput.kollatz.logic.EuclideanRhythm
import com.atomoutput.kollatz.logic.PatternSource

/**
 * The steps a track plays this pass, as the rings draw them: an engine's printed output, its
 * Euclidean or logic hits merged in, and the overlay the user keeps on top (chance, locks,
 * condition, timing, retrig). Moved here with the old sequence screens' removal.
 */
internal fun ringSteps(track: Track, index: Int, all: List<Track>, output: Map<Int, List<SequencerStep>>): List<SequencerStep> {
    val generated = if (PatternSource.of(track) == PatternSource.ENGINE) output[index] ?: track.steps else track.steps
    val euclid = if (track.euclidean.enabled) EuclideanRhythm.generate(track.euclidean) else emptyList()
    val logic = logicPattern(track, all, output)
    return List(track.stepCount) { i ->
        val s = generated.getOrNull(i) ?: SequencerStep()
        val overlay = track.steps.getOrNull(i) ?: s
        s.copy(isActive = s.isActive || euclid.getOrElse(i) { false } || logic.getOrElse(i) { false },
            probability = overlay.probability, motionLock = overlay.motionLock, condition = overlay.condition,
            microTiming = overlay.microTiming, retrigCount = overlay.retrigCount)
    }
}

/** A logic track's hits, from its two sources. */
internal fun logicPattern(
    track: Track,
    allTracks: List<Track>,
    cmpOutput: Map<Int, List<SequencerStep>>
): List<Boolean> {
    if (!track.logic.enabled) return emptyList()
    val srcA = allTracks.getOrNull(track.logic.sourceA) ?: return emptyList()
    val srcB = allTracks.getOrNull(track.logic.sourceB) ?: return emptyList()
    val eucA = if (srcA.euclidean.enabled) EuclideanRhythm.generate(srcA.euclidean) else null
    val eucB = if (srcB.euclidean.enabled) EuclideanRhythm.generate(srcB.euclidean) else null
    val stepsA = cmpOutput[track.logic.sourceA] ?: srcA.steps
    val stepsB = cmpOutput[track.logic.sourceB] ?: srcB.steps
    return List(track.stepCount) { step ->
        val aIdx = step % srcA.stepCount
        val bIdx = step % srcB.stepCount
        val a = eucA?.getOrElse(aIdx) { false } ?: (aIdx < stepsA.size && stepsA[aIdx].isActive)
        val b = eucB?.getOrElse(bIdx) { false } ?: (bIdx < stepsB.size && stepsB[bIdx].isActive)
        when (track.logic.operation) {
            LogicOp.AND -> a && b
            LogicOp.OR -> a || b
            LogicOp.XOR -> a xor b
            LogicOp.NAND -> !(a && b)
            LogicOp.A_NOT_B -> a && !b
            LogicOp.B_NOT_A -> b && !a
        }
    }
}
