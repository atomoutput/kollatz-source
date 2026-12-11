package com.atomoutput.kollatz.logic

import com.atomoutput.kollatz.data.ScaleConfig
import com.atomoutput.kollatz.data.SequencerStep
import com.atomoutput.kollatz.data.StepNote
import com.atomoutput.kollatz.data.WalkParams
import com.atomoutput.kollatz.logic.Walk.Companion.UNITS_PER_POINT

/**
 * Walk Engine — a drifting breakpoint list, printed onto the step grid.
 *
 * The rhythm here does not come from a probability, a Euclidean fill or a shift
 * register. It comes from the fact that the breakpoints have *continuous, drifting
 * durations* and the grid does not: crossings land where they land, and which step they
 * fall on is a consequence rather than a decision. Turn the drift off and the same list
 * repeats forever — [WalkParams.isLocked] — which is what makes this a generalisation of
 * an ordinary pattern rather than a different kind of thing.
 *
 * Both axes of the Walk are spent, because throwing one away would leave half a
 * generator:
 *
 *  - **value → pitch**, quantised to the scale like every other engine here.
 *  - **duration → gate length**, so a breakpoint the head lingers on plays long.
 *  - **crossings landing inside one step → retrigs**, which is the horizon's flutter
 *    band arriving in the vocabulary the sequencer already speaks.
 *  - **where a crossing falls within its step → micro-timing**, which is the only way
 *    the continuous timing survives being quantised at all.
 *
 * That last one is the point of the whole exercise. A generator that rounded crossings
 * to the grid and stopped there would sound like every other step sequencer; keeping the
 * remainder as a nudge is what preserves the irregularity the drift produced.
 */
object WalkEngine {

    /**
     * Sub-step resolution used to locate a crossing inside its step.
     *
     * Sixty-four gives a micro-timing granularity of about one and a half percent of a
     * step, comfortably finer than the ±50 integer range the field is stored in, so the
     * quantisation here is never the thing that limits the result.
     */
    private const val SUBDIVISIONS = 64

    /** A breakpoint arrival: where it landed, what it was, how long it lasts. */
    private data class Crossing(
        /** Position in steps, fractional. */
        val position: Double,
        /** Breakpoint value in [-1, 1]. */
        val value: Float,
        /** Length of the segment entered, relative to nominal. */
        val durationScale: Float
    )

    /**
     * @param generation how many pattern-lengths the Walk has already travelled.
     *
     * Zero prints the opening of this seed's universe. Each increment continues the
     * *same* walk from where the previous pattern left it, which is what makes a WALK
     * track evolve across repeats instead of looping one frozen print. Advancing rather
     * than remembering keeps this a pure function: the same seed and generation always
     * give the same bar, so a pattern is still reproducible and still survives being
     * saved, undone or replayed.
     */
    fun generate(
        seed: Long,
        stepCount: Int,
        params: WalkParams,
        scaleConfig: ScaleConfig,
        generation: Int = 0
    ): List<SequencerStep> {
        if (stepCount <= 0) return emptyList()

        val notePool = GlitchEngine.buildNotePool(scaleConfig)
        if (notePool.isEmpty()) return List(stepCount) { SequencerStep() }

        val bounded = params.bounded().copy(seed = seed)
        val walk = Walk(bounded)

        // Travel the ground already covered, discarding it. The window opens half a step
        // before the bar nominally starts — see [skip] for why that half step is not an
        // off-by-one but the fix for one.
        val wrapped = generation % MAX_GENERATION
        val offset = if (wrapped > 0) -0.5 else 0.0
        if (wrapped > 0) skip(walk, bounded, wrapped * stepCount)

        val crossings = collect(walk, bounded, stepCount, offset)
        return print(crossings, stepCount, notePool)
    }

    /**
     * Where the journey starts over.
     *
     * Fast-forwarding is linear in [generation], so an unbounded counter would make
     * every repeat cost more than the last and eventually stall the regeneration. This
     * wraps rather than clamps: clamping would freeze the pattern at the ceiling, which
     * is the very complaint this whole mechanism exists to fix — it would just take an
     * hour to appear instead of a bar. Wrapping returns to the opening of the seed's
     * universe and travels it again, which at a sixteen-step pattern is several minutes
     * of music and far longer than any drift period worth hearing.
     */
    private const val MAX_GENERATION = 1024

    /**
     * Advance the Walk to half a step before [steps], recording nothing.
     *
     * Separate from [collect] because collecting would build a Crossing for every
     * breakpoint passed over the whole skipped span — tens of thousands of objects
     * thrown away immediately — and because none of the sub-step resolution that
     * [collect] exists to provide matters for ground that will not be printed.
     *
     * The half step is the interesting part. [print] assigns a crossing to the *nearest*
     * step boundary, so one landing in the last half of a bar's final step rounds
     * forward onto the bar line — which belongs to the *next* bar. Skipping exactly
     * `steps` would walk straight past those crossings and print them nowhere: a dead
     * zone half a step wide at every boundary, quietly swallowing a few percent of the
     * pattern and doing it on the downbeat, where it is most audible. Opening the window
     * early and offsetting the recorded positions to match puts them where they belong.
     *
     * Stepped one step at a time so [Walk.MAX_CROSSINGS_PER_ADVANCE] is never reached;
     * a single advance of the whole span would silently stop partway and leave the walk
     * short of where the caller asked for.
     */
    private fun skip(walk: Walk, params: WalkParams, steps: Int) {
        val increment = Walk.incrementPerStep(params.crossingsPerStep)
        if (increment <= 0L || steps <= 0) return
        repeat(steps - 1) { walk.advance(increment) }
        walk.advance(increment / 2L)
    }

    /**
     * Traverse [stepCount] steps and record every breakpoint arrival.
     *
     * The head is advanced to an exact cumulative target on each sub-step rather than by
     * a fixed sub-increment, so the rounding error of `increment / SUBDIVISIONS` cannot
     * accumulate across a long pattern and slide the crossings late. Same reason
     * [com.atomoutput.kollatz.engine.StepClock] holds a position instead of adding a
     * delta: over sixty-four steps the drift would be small, and it would also be a
     * different pattern than the same parameters produced yesterday.
     */
    private fun collect(
        walk: Walk,
        params: WalkParams,
        stepCount: Int,
        positionOffset: Double
    ): List<Crossing> {
        val increment = Walk.incrementPerStep(params.crossingsPerStep)
        if (increment <= 0L) return emptyList()

        val out = mutableListOf<Crossing>()

        // At the very beginning the head is already sitting on a breakpoint, and
        // [Walk.advance] only reports breakpoints it *arrives* at — so without this the
        // first bar of a pattern has a silent downbeat while every later bar, which
        // opens half a step early and therefore catches its own, does not. That
        // inconsistency is audible on the one step that matters most.
        if (positionOffset == 0.0) {
            out.add(
                Crossing(
                    position = 0.0,
                    value = walk.value(),
                    durationScale = walk.currentDurationUnits().toDouble()
                        .div(UNITS_PER_POINT).toFloat()
                )
            )
        }

        val totalSubs = stepCount.toLong() * SUBDIVISIONS
        var reached = 0L

        for (sub in 1..totalSubs) {
            // Exact target for this sub-step, computed from the origin every time.
            val target = increment * sub / SUBDIVISIONS
            val delta = target - reached
            reached = target
            if (delta <= 0L) continue

            // [positionOffset] carries the half step that [skip] opened the window early
            // by, so a crossing recorded here lands on the step it actually belongs to.
            val position = sub.toDouble() / SUBDIVISIONS + positionOffset
            walk.advance(delta) { _, value ->
                out.add(
                    Crossing(
                        position = position,
                        value = value,
                        durationScale = walk.currentDurationUnits().toDouble()
                            .div(UNITS_PER_POINT).toFloat()
                    )
                )
            }
        }
        return out
    }

    /**
     * Assign crossings to steps and build the pattern.
     *
     * A crossing goes to the *nearest* step boundary rather than the one it happened
     * inside. Rounding down would push everything systematically late and waste half the
     * micro-timing range; rounding to nearest keeps the offset in [-0.5, +0.5] of a step,
     * which is exactly the range [SequencerStep.microTiming] can express.
     */
    private fun print(
        crossings: List<Crossing>,
        stepCount: Int,
        notePool: List<Int>
    ): List<SequencerStep> {
        val perStep = HashMap<Int, MutableList<Crossing>>()
        for (c in crossings) {
            val nearest = Math.round(c.position).toInt()
            if (nearest !in 0 until stepCount) continue
            perStep.getOrPut(nearest) { mutableListOf() }.add(c)
        }

        return List(stepCount) { step ->
            val here = perStep[step]
            if (here.isNullOrEmpty()) return@List SequencerStep()

            val first = here.first()
            val offset = first.position - step          // in [-0.5, 0.5]

            val velocity = velocityFor(first.value)
            val gate = gateFor(first.durationScale)
            SequencerStep(
                isActive = true,
                velocity = velocity,
                retrigCount = here.size.coerceIn(1, MAX_RETRIG),
                microTiming = Math.round(offset * 100).toInt().coerceIn(-50, 50),
                notes = listOf(StepNote(noteFor(first.value, notePool), velocity, StepNote.lengthOf(gate, 0))),
                gateLength = gate
            )
        }
    }

    /**
     * Map a breakpoint value onto the scale.
     *
     * Linear across the pool, so the Walk's own distribution decides which notes come up
     * — a Gaussian drift clusters around the middle of the range and an arcsine one
     * favours the extremes, which is audible and is the point of offering the choice.
     */
    private fun noteFor(value: Float, pool: List<Int>): Int {
        val t = ((value + 1f) / 2f).coerceIn(0f, 1f)
        val idx = (t * (pool.size - 1)).toInt().coerceIn(0, pool.size - 1)
        return pool[idx]
    }

    /**
     * Louder toward the edges of the range.
     *
     * A breakpoint that has wandered far from centre reads as an event; one near zero
     * reads as passing through. Dynamics post-processing in
     * [CompositionEngine.applyDynamics] runs after this and can flatten or exaggerate it,
     * so this only has to be a defensible starting shape.
     */
    private fun velocityFor(value: Float): Int {
        val magnitude = kotlin.math.abs(value).coerceIn(0f, 1f)
        return (70 + magnitude * 50).toInt().coerceIn(1, 127)
    }

    /** A long breakpoint plays long. Clamped to what the step model accepts. */
    private fun gateFor(durationScale: Float): Float =
        (durationScale * 0.6f).coerceIn(0.15f, 1f)

    /** The sequencer's retrig ceiling; more crossings than this cannot be expressed. */
    private const val MAX_RETRIG = 8
}
