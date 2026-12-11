package com.atomoutput.kollatz.logic

import com.atomoutput.kollatz.data.DriftDistribution
import com.atomoutput.kollatz.data.WalkParams
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.random.Random

/**
 * A read head crossing a drifting list of breakpoints.
 *
 * One generator, and what it produces depends only on how fast the head is moving.
 * Cross a few breakpoints a second and each crossing is a step: [advance] reports them
 * and the caller triggers a note. Cross a few thousand a second and [value] is a
 * waveform. Both are the same object in the same state; nothing switches.
 *
 * ### Position is exact
 *
 * The head's position is held in integer units, [UNITS_PER_POINT] to a nominal
 * breakpoint, and never in a float. This is the same discipline as
 * [com.atomoutput.kollatz.engine.StepClock] and for a sharper version of the same
 * reason: a float phase accumulator at 48 kHz takes on rounding error a hundred and
 * seventy thousand times a second, and a drone left running for an hour would slide
 * audibly off pitch with nothing in the parameters having changed. The one floating
 * point step — turning a rate in hertz into an increment per sample — happens in
 * [incrementPerSample], once, when the rate changes.
 *
 * ### Drift is per crossing
 *
 * A breakpoint moves when the head passes it, not on a timer and not all at once. That
 * is Xenakis' model and it is also the cheap one: O(1) per crossing rather than O(n),
 * which matters when the head is crossing twenty thousand a second.
 *
 * ### Not thread-safe
 *
 * One Walk belongs to one voice on one thread. The audio thread owns it outright;
 * parameter changes arrive as a whole new [WalkParams] through [retune], which is
 * cheap and allocation-free.
 */
class Walk(params: WalkParams) {

    private var params: WalkParams = params.bounded()

    /** Breakpoint values, in [-1, 1]. */
    private var values = FloatArray(this.params.points)

    /**
     * Where each breakpoint started, which is where [WalkParams.gravity] pulls it back to.
     *
     * Held separately rather than recomputed from the seed on demand: the pull happens
     * on every crossing, up to twenty thousand times a second at the top of the horizon,
     * and re-deriving a seeded value there would dominate the traversal.
     */
    private var origins = FloatArray(this.params.points)

    /** Breakpoint durations in position units. Never below [MIN_DURATION_UNITS]. */
    private var durations = LongArray(this.params.points)

    /** The breakpoint the head has most recently passed. */
    private var index = 0

    /** How far into the current segment the head has travelled, in units. */
    private var offset = 0L

    private var rng = Random(this.params.seed)

    /** Current position in the Collatz trajectory. Only used by [DriftDistribution.HAILSTONE]. */
    private var hailstoneN = 0L

    init { reset() }

    // ==================== STATE ====================

    /**
     * Return to the beginning of this seed's universe.
     *
     * Re-derives the breakpoints rather than remembering them, so a Walk reset after an
     * hour of drift is bit-identical to one just constructed. That is what makes a seed
     * a description of the instrument rather than of its first few seconds.
     */
    fun reset() {
        val p = params
        rng = Random(p.seed)
        if (values.size != p.points) {
            values = FloatArray(p.points)
            origins = FloatArray(p.points)
            durations = LongArray(p.points)
        }
        for (i in 0 until p.points) {
            values[i] = rng.nextFloat() * 2f - 1f
            origins[i] = values[i]
            // Nominal length, spread by up to ±40% — but only as far as the duration
            // drift allows. An unconditional spread here made a fully locked Walk phase
            // against the step grid instead of repeating, because its cycle was no
            // longer a whole number of steps long. That quietly broke the property the
            // whole design leans on: that zero drift leaves the ordinary sequencer
            // behind. Scaling the spread by the drift means "locked" means locked, and
            // the first turn of the knob brings the irregularity back.
            val spread = 1.0 + (rng.nextFloat() - 0.5f) * 0.8 * p.durationDrift
            durations[i] = (UNITS_PER_POINT * spread).toLong().coerceAtLeast(MIN_DURATION_UNITS)
        }
        index = 0
        offset = 0L
        // Zero forces the first draw to seed a trajectory, so the hailstone walk resets
        // with everything else and a seed still describes the whole instrument.
        hailstoneN = 0L
    }

    /**
     * Adopt new parameters, keeping the head where it is.
     *
     * The head's position is preserved so that turning the rate knob — the instrument's
     * main gesture — sweeps continuously instead of restarting the pattern on every
     * touch. A change to [WalkParams.points] or [WalkParams.seed] cannot be absorbed
     * that way and re-derives the list; anything else leaves it alone.
     */
    fun retune(next: WalkParams) {
        val bounded = next.bounded()
        val restructured = bounded.points != params.points || bounded.seed != params.seed
        params = bounded
        if (restructured) reset()
    }

    /** The parameters currently in force, already bounded. */
    fun params(): WalkParams = params

    // ==================== TRAVERSAL ====================

    /**
     * Move the head [units] forward, calling [onCross] once per breakpoint passed.
     *
     * The callback is where a note gets triggered below the horizon and where nothing
     * happens above it — a caller rendering audio passes null and reads [value] instead.
     * It receives the index and value of the breakpoint just arrived at, *after* that
     * breakpoint has drifted, since the drift is what the arrival consists of.
     *
     * Crossings per call are capped at [MAX_CROSSINGS_PER_ADVANCE]. A caller that asks
     * for an hour of a 20 kHz Walk in one call is not making music, and the cap turns
     * what would be a frozen audio thread into a bounded amount of work. The head keeps
     * whatever position it reached, so nothing is silently skipped in ordinary use.
     */
    fun advance(units: Long, onCross: ((index: Int, value: Float) -> Unit)? = null) {
        if (units <= 0L) return
        var remaining = units
        var crossings = 0
        while (remaining > 0L) {
            val segment = durations[index]
            val left = segment - offset
            if (remaining < left) {
                offset += remaining
                return
            }
            remaining -= left
            index = if (index + 1 >= values.size) 0 else index + 1
            offset = 0L
            drift(index)
            onCross?.invoke(index, values[index])
            if (++crossings >= MAX_CROSSINGS_PER_ADVANCE) return
        }
    }

    /**
     * The head's current output, linearly interpolated between the breakpoint it has
     * passed and the one it is heading for.
     *
     * Linear rather than cubic on purpose: the straight segments between breakpoints are
     * what a GENDYN waveform *is*, and smoothing them would round off the discontinuities
     * that give it its character.
     */
    fun value(): Float {
        val segment = durations[index]
        if (segment <= 0L) return values[index]
        val next = if (index + 1 >= values.size) 0 else index + 1
        val t = (offset.toDouble() / segment).toFloat()
        return values[index] + (values[next] - values[index]) * t
    }

    /** The breakpoint the head has most recently passed. */
    fun currentIndex(): Int = index

    /**
     * Length of the segment the head is currently inside, in position units.
     *
     * Read from inside an [advance] callback this is the duration of the breakpoint just
     * arrived at, already drifted — which is how a caller turns the Walk's duration axis
     * into something musical rather than throwing it away. Exposed as an accessor rather
     * than passed to the callback so the traversal signature stays the two things every
     * caller wants.
     */
    fun currentDurationUnits(): Long = durations[index]

    /** A copy of the list as it stands, for display. Allocates; not for the audio thread. */
    fun snapshot(): List<Pair<Float, Long>> =
        values.indices.map { values[it] to durations[it] }

    // ==================== DRIFT ====================

    /**
     * Move breakpoint [i] by one bounded random step.
     *
     * Values fold rather than clamp. Clamping would let a point that reached the edge
     * *stay* there — every subsequent outward step is a no-op, so with a wide drift the
     * whole list collects at ±1 within seconds and the Walk flattens into a square wave.
     * Folding reflects the excess back inward, which keeps the distribution alive at the
     * edges and is what Xenakis' mirrors do.
     */
    private fun drift(i: Int) {
        val p = params
        if (p.valueDrift > 0f) {
            val step = sample(p.distribution) * p.valueDrift
            // Wander, then lean home. Without the second term this is an unbiased walk
            // and the point never comes back, which is why a drifting pattern stops
            // sounding like a phrase and starts sounding like weather.
            val wandered = fold(values[i] + step, -1f, 1f)
            values[i] = if (p.gravity > 0f) {
                fold(wandered + (origins[i] - wandered) * p.gravity, -1f, 1f)
            } else {
                wandered
            }
        }
        if (p.durationDrift > 0f) {
            val step = sample(p.distribution) * p.durationDrift
            val nominal = durations[i].toDouble() / UNITS_PER_POINT
            val folded = fold((nominal + step).toFloat(), MIN_DURATION_SCALE, MAX_DURATION_SCALE)
            durations[i] = (folded.toDouble() * UNITS_PER_POINT).toLong()
                .coerceAtLeast(MIN_DURATION_UNITS)
        }
    }

    /**
     * One draw in roughly [-1, 1], by the chosen law.
     *
     * "Roughly" because [DriftDistribution.CAUCHY] is unbounded by definition — that is
     * the entire point of choosing it — so its tail is left long and [fold] deals with
     * whatever comes out. Non-finite draws are the one thing that cannot be folded and
     * are replaced rather than propagated: a NaN in a breakpoint is silence for the rest
     * of the session, which is a far worse outcome than one dull step.
     */
    private fun sample(distribution: DriftDistribution): Float {
        val raw = when (distribution) {
            DriftDistribution.UNIFORM -> rng.nextFloat() * 2f - 1f

            DriftDistribution.GAUSSIAN -> {
                // Box-Muller, one of the pair. u1 is kept off zero so ln stays finite.
                val u1 = rng.nextDouble().coerceAtLeast(1e-12)
                val u2 = rng.nextDouble()
                (sqrt(-2.0 * ln(u1)) * cos(2.0 * PI * u2) / 3.0).toFloat()
            }

            DriftDistribution.CAUCHY -> {
                // Held off the poles at ±π/2, where tan runs away to infinity.
                val u = rng.nextDouble().coerceIn(1e-6, 1.0 - 1e-6)
                (tan(PI * (u - 0.5)) / 8.0).toFloat()
            }

            DriftDistribution.ARCSINE -> {
                // Density piles up at the ends and hollows out in the middle.
                val u = rng.nextDouble()
                (2.0 * asin(2.0 * u - 1.0) / PI).toFloat()
            }

            DriftDistribution.HAILSTONE -> hailstoneStep()
        }
        return if (raw.isFinite()) raw else 0f
    }

    /**
     * One step of a Collatz trajectory, measured the way it is actually shaped.
     *
     * Taking the parity as a coin flip would waste the sequence — that produces
     * something statistically indistinguishable from noise, which the four laws above
     * already do better. What makes a hailstone sequence sound like anything is its
     * behaviour *in log space*: halving divides by two, so it descends by a fixed
     * amount, while `3n+1` multiplies by roughly three and so climbs by
     * `log2(3) ≈ 1.585` — more than a single halving takes away. Scaled so the climb is
     * one, a descent is `0.631`.
     *
     * The audible consequence is asymmetry with structure. A long run of even numbers
     * walks steadily downward for exactly as long as that run happens to last, and a
     * single odd number undoes several of them at once. Run lengths are set by number
     * theory rather than by a distribution, so phrases come out uneven in a way no
     * random source reproduces.
     *
     * Restarting matters as much as the walk. Every trajectory eventually falls into
     * `4 → 2 → 1`, which would leave the drift oscillating in a three-cycle forever, so
     * reaching one draws a fresh starting number. Because stopping times vary enormously
     * between neighbouring integers, each restart hands over a phrase of a genuinely
     * different length — which is the whole reason to use this rather than a sawtooth.
     */
    private fun hailstoneStep(): Float {
        if (hailstoneN <= 1L || hailstoneN > HAILSTONE_CEILING) {
            // 3n+1 grows without bound in principle; the ceiling keeps it inside a Long
            // no matter how long a climb runs, and reads as just another restart.
            hailstoneN = rng.nextLong(2L, 1L shl 20)
        }
        return if (hailstoneN % 2L == 0L) {
            hailstoneN /= 2L
            -HAILSTONE_DESCENT
        } else {
            hailstoneN = 3L * hailstoneN + 1L
            1f
        }
    }

    companion object {

        /**
         * Position units in one nominal breakpoint.
         *
         * Chosen so both ends of the horizon survive the one conversion from hertz.
         * At the slow end, 0.01 Hz against a 48 kHz sample rate still yields a
         * per-sample increment of nearly nine hundred units, so the head actually
         * moves rather than truncating to a standstill. At the fast end, 20 kHz gives
         * an increment around 1.8e9, comfortably inside a Long even multiplied by a
         * block of samples.
         */
        const val UNITS_PER_POINT: Long = 1L shl 32

        /** A breakpoint may never be zero-length; a zero-length one is an infinite loop. */
        const val MIN_DURATION_UNITS: Long = 1L shl 12

        /** How short and long a breakpoint may drift, relative to nominal. */
        const val MIN_DURATION_SCALE = 0.2f
        const val MAX_DURATION_SCALE = 3.0f

        /** Bounds the work one [advance] can do, so a bad argument is slow, not fatal. */
        const val MAX_CROSSINGS_PER_ADVANCE = 8192

        /**
         * A halving, relative to a `3n+1` climb, in log space: `1 / log2(3)`.
         *
         * The asymmetry is the sound. Equal steps up and down would be a square wave.
         */
        const val HAILSTONE_DESCENT = 0.6309298f

        /** Where a climb is abandoned and restarted, well below Long overflow on `3n+1`. */
        const val HAILSTONE_CEILING = 1L shl 50

        /**
         * Position units the head moves per audio sample at [rateHz].
         *
         * The only floating-point arithmetic in the traversal, and it is deliberately
         * confined here: call it when the rate changes, keep the result, and add it per
         * sample. Rounds to nearest rather than truncating, which at the slow end of the
         * horizon is the difference between a very long breakpoint and a stationary head.
         */
        fun incrementPerSample(rateHz: Float, sampleRate: Int): Long {
            if (sampleRate <= 0) return 0L
            val exact = rateHz.toDouble() * UNITS_PER_POINT / sampleRate
            return Math.round(exact).coerceAtLeast(0L)
        }

        /**
         * Position units the head moves per sequencer step, at [crossingsPerStep].
         *
         * The grid-relative twin of [incrementPerSample], and the reason the Walk works
         * unchanged in both domains: the traversal has no idea whether a unit is a
         * fraction of a sample or of a sixteenth note, so the same list drifting the same
         * way serves the pattern generator and the audio engine with nothing but this
         * number differing between them.
         */
        fun incrementPerStep(crossingsPerStep: Float): Long =
            Math.round(crossingsPerStep.toDouble() * UNITS_PER_POINT).coerceAtLeast(0L)

        /**
         * Reflect [x] into [[lo], [hi]], however far outside it starts.
         *
         * Total for any finite input, which is what [DriftDistribution.CAUCHY] requires:
         * a single `if (x > hi) x = 2*hi - x` only works while the overshoot is smaller
         * than the range, and a heavy tail routinely produces one that is not.
         */
        fun fold(x: Float, lo: Float, hi: Float): Float {
            val span = hi - lo
            if (span <= 0f || !x.isFinite()) return lo
            val period = 2f * span
            var t = (x - lo) % period
            if (t < 0f) t += period
            return lo + if (t <= span) t else period - t
        }

        /** Distance between two values, for tests and for display. */
        fun spread(values: FloatArray): Float {
            if (values.isEmpty()) return 0f
            var lo = values[0]
            var hi = values[0]
            for (v in values) {
                if (v < lo) lo = v
                if (v > hi) hi = v
            }
            return abs(hi - lo)
        }
    }
}
