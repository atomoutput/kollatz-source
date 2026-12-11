package com.atomoutput.kollatz.audio

/**
 * What the mix meters and the sound trace do with what the engine reports, kept apart from the
 * drawing so it can be checked without a screen.
 */
object Meters {

    /** How fast a meter falls once the sound stops rising: full scale in about two thirds of a second. */
    const val FALL_PER_SECOND = 1.5f

    /** How long a clip stays marked after it happens, so a single over can be seen. */
    const val CLIP_HOLD_NS = 1_500_000_000L

    /**
     * A meter's next height, 0..1: up at once to [peak], otherwise down from [previous] at
     * [FALL_PER_SECOND]. A peak above full scale reads as full; [clipped] says it was over.
     */
    fun fall(previous: Float, peak: Float, seconds: Float): Float =
        maxOf(peak.coerceIn(0f, 1f), previous - FALL_PER_SECOND * seconds.coerceAtLeast(0f)).coerceIn(0f, 1f)

    /** Whether [peak] was over full scale: the part alone was louder than the output can carry. */
    fun clipped(peak: Float): Boolean = peak > 1f

    /**
     * Where to start drawing [window] samples of [trace] so the picture stands still, as an
     * oscilloscope's trigger does: the first rising zero crossing that leaves a whole window
     * after it, or the newest window when there is none (silence, or a sound with no crossing).
     */
    fun traceStart(trace: FloatArray, window: Int): Int {
        val last = trace.size - window
        if (last <= 0) return 0
        for (i in 1..last) {
            if (trace[i - 1] <= 0f && trace[i] > 0f) return i
        }
        return last
    }

    /** Whether [trace] holds any sound worth drawing. */
    fun audible(trace: FloatArray): Boolean = trace.any { kotlin.math.abs(it) > 1e-4f }
}
