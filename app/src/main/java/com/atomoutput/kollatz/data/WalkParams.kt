package com.atomoutput.kollatz.data

import kotlinx.serialization.Serializable

/**
 * How far a breakpoint may wander, and by what law.
 *
 * These are Xenakis' parameters rather than a synthesiser's. GENDYN is not steered by
 * cutoff and resonance; it is steered by *which distribution* governs a random step and
 * *how far* that step is allowed to reach. The character of the sound comes almost
 * entirely from this choice — a uniform walk of the same magnitude as a Cauchy one
 * sounds like a different instrument, because the Cauchy's tails let a point occasionally
 * leap the whole range while the uniform never does.
 */
@Serializable
enum class DriftDistribution(val label: String) {
    /** Even across the range. Predictable, and the least interesting. */
    UNIFORM("UNI"),

    /** Clustered near zero. Mostly small moves with an occasional larger one. */
    GAUSSIAN("GAU"),

    /**
     * Heavy-tailed. Usually tiny, rarely enormous — the one that produces GENDYN's
     * characteristic sudden discontinuities. Unbounded in principle, which is why
     * [WalkParams] folds rather than clamps.
     */
    CAUCHY("CAU"),

    /**
     * Pushed to the extremes, hollow in the middle. A point tends to slam between the
     * bounds rather than settle, which at audio rate reads as harsh and at step rate as
     * a pattern that keeps changing its mind.
     */
    ARCSINE("ARC"),

    /**
     * Not a distribution at all — the Collatz trajectory, which is why it sounds unlike
     * the other four.
     *
     * Every step above draws from a law with no memory: the next value knows nothing
     * about the last, so what you hear is texture without shape. A hailstone sequence is
     * fully determined and structurally lumpy instead. Halving runs descend in a
     * straight line for as long as the run lasts, and each odd number throws the value
     * back up by a larger jump than any single halving takes away. Stopping times vary
     * wildly between neighbouring starting numbers, so the phrase lengths are uneven in
     * a way no random generator produces.
     *
     * The app is named for this. Until now [com.atomoutput.kollatz.data.CollatzUtils]
     * only fed a readout along the bottom of the screen.
     */
    HAILSTONE("HAI")
}

/**
 * A Walk: the only generator in the instrument.
 *
 * A circular list of breakpoints, each carrying a value and a duration, each drifting by
 * a bounded random step as the read head passes it, the whole list traversed at [rateHz].
 *
 * What it *is* depends on [rateHz] alone. Below roughly twenty breakpoints per second the
 * crossings are heard as separate events and this is a step sequencer; above it they fuse
 * and the same list is a waveform. There is no mode switch and no second implementation —
 * that identity is the whole design, and it is why this type carries a rate at all rather
 * than leaving tempo to the caller.
 *
 * Two properties are load-bearing and are tested as such:
 *
 *  - **Zero drift is a locked loop.** With both bounds at zero the breakpoints never move
 *    and the list repeats exactly. Everything the sequencer does today is that case, so
 *    this generalises the existing behaviour instead of replacing it.
 *  - **A seed fixes everything.** Same seed, same points, same walk, forever. The app
 *    already promises this for patterns; the sound has to keep the same promise or a
 *    seed stops being a description of the whole instrument.
 */
@Serializable
data class WalkParams(
    /** Breakpoints in the list. */
    val points: Int = 12,

    /** Breakpoints crossed per second. The horizon, in absolute time. */
    val rateHz: Float = 2f,

    /**
     * Breakpoints crossed per sequencer step. The horizon, in the grid's own terms.
     *
     * Two rate fields rather than one because the two consumers live in genuinely
     * different domains and unifying them would mean faking a conversion. Rendering
     * audio happens in absolute time and wants [rateHz]. Generating a pattern happens
     * on a grid with no tempo attached — the same list of steps plays at any BPM — so
     * it wants a rate relative to the step, and deriving one from the other would make
     * a generated pattern silently change when the tempo did.
     *
     * Same head, same list, same drift; only the size of the increment differs. Below
     * one, crossings are sparser than steps and the pattern has rests. At one, roughly
     * every step fires. Above one, the extra crossings land inside a step and become
     * retrigs — which is the flutter band of the horizon, expressed in the vocabulary
     * the sequencer already has.
     */
    val crossingsPerStep: Float = 0.75f,

    /** How far a value may step when its breakpoint is crossed, as a fraction of range. */
    val valueDrift: Float = 0.1f,

    /** How far a duration may step, as a fraction of its nominal length. */
    val durationDrift: Float = 0.1f,

    /** The law the steps obey. */
    val distribution: DriftDistribution = DriftDistribution.UNIFORM,

    /**
     * How strongly a breakpoint is pulled back toward where it started.
     *
     * This is what makes the Walk musical rather than merely alive. With drift alone a
     * breakpoint performs an unbiased random walk, so it never returns: the pattern
     * evolves and evolves and nothing ever comes back, which is exactly the quality
     * that makes pure stochastic synthesis read as texture instead of melody. Zero
     * drift avoids that by never moving at all. Between those two there was nothing.
     *
     * Gravity supplies the middle. Each step is followed by a pull of this fraction
     * back toward the point's original value, so the list wanders away and finds its
     * way home — the same shape recognisably recurring while never repeating exactly.
     * At `0` it is the free walk. Near `1` it is dragged back as fast as it leaves and
     * behaves like a locked loop with a tremor. Around a fifth is where a motif
     * survives being varied.
     *
     * Applied only when the value is actually drifting, so a locked Walk stays locked.
     */
    val gravity: Float = 0.2f,

    val seed: Long = 0L
) {

    /**
     * This, with every field inside the range the engine can actually run.
     *
     * Called by the engine rather than trusted from the caller: these arrive from
     * serialized projects, from generative randomisation and eventually from a MIDI CC,
     * and a zero [points] or a negative rate is a hang rather than a wrong sound.
     */
    fun bounded(defaults: WalkParams = WalkParams()): WalkParams = copy(
        points = points.coerceIn(MIN_POINTS, MAX_POINTS),
        rateHz = rateHz.finiteIn(MIN_RATE_HZ, MAX_RATE_HZ, defaults.rateHz),
        crossingsPerStep = crossingsPerStep.finiteIn(
            MIN_CROSSINGS_PER_STEP, MAX_CROSSINGS_PER_STEP, defaults.crossingsPerStep
        ),
        valueDrift = valueDrift.finiteIn(0f, 1f, defaults.valueDrift),
        durationDrift = durationDrift.finiteIn(0f, 1f, defaults.durationDrift),
        gravity = gravity.finiteIn(0f, 1f, defaults.gravity)
    )

    private fun Float.finiteIn(min: Float, max: Float, fallback: Float): Float =
        if (isFinite()) coerceIn(min, max) else fallback

    /** True when the list is frozen and the Walk is an ordinary cyclic sequence. */
    val isLocked: Boolean get() = valueDrift == 0f && durationDrift == 0f

    /**
     * Cycles of the whole list per second — the fundamental, once [rateHz] is high
     * enough for there to be one.
     */
    val cycleHz: Float get() = rateHz / points.coerceAtLeast(1)

    /** Which side of the horizon this sits on. Presentation only; nothing branches on it. */
    val band: Band
        get() = when {
            rateHz < 0.2f -> Band.FORM
            rateHz < 3f -> Band.PATTERN
            rateHz < HORIZON_HZ -> Band.FLUTTER
            rateHz < 200f -> Band.GRAIN
            else -> Band.TIMBRE
        }

    enum class Band(val label: String) {
        FORM("FORM"), PATTERN("PTRN"), FLUTTER("FLUT"), GRAIN("GRAIN"), TIMBRE("TIMBR")
    }

    companion object {
        const val MIN_POINTS = 2
        const val MAX_POINTS = 64

        /** Slow enough for one breakpoint to span a minute and a half. */
        const val MIN_RATE_HZ = 0.01f

        /**
         * Two breakpoints per sample at the highest rate a phone stream runs at.
         *
         * This was 20 kHz — the top of hearing, which is the right ceiling for a Walk whose
         * crossings are heard as *events*. As a waveform the audible thing is the cycle, at
         * [cycleHz], so that figure capped a 64-point voice at 312 Hz: below middle C, and
         * unreachable for the audio engine that this rate exists to serve. Widening a bound
         * cannot change what a saved patch means, so nothing migrates.
         *
         * There is no useful shape above this. Past roughly one breakpoint per two samples
         * the segments are gone and what is left is aliasing — intrinsic to the method, and
         * not corrected.
         */
        const val MAX_RATE_HZ = 96_000f

        /** Where events stop being countable. Nothing in the engine branches here. */
        const val HORIZON_HZ = 20f

        /** One crossing every twenty steps — sparse enough to feel like punctuation. */
        const val MIN_CROSSINGS_PER_STEP = 0.05f

        /** Capped at the retrig ceiling: more crossings than eight cannot be expressed. */
        const val MAX_CROSSINGS_PER_STEP = 8f
    }
}
