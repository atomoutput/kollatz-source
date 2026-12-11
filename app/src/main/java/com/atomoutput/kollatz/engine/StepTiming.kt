package com.atomoutput.kollatz.engine

import com.atomoutput.kollatz.data.StepNote

/**
 * Every duration and offset the sequencer schedules against, in one place.
 *
 * This is the logical timing model: what time a step, its release and its retrig hits
 * *should* land on, expressed against the start of the base tick that owns them. It knows
 * nothing about wall clocks, coroutines or wake-up jitter, which is the point — the
 * arithmetic can then be traced exactly, and a scheduler's real output compared against a
 * trace rather than against another run of itself.
 *
 * Before this existed the same expressions were written inline at each scheduling site in
 * the playback loop, where they could only be exercised by playing the sequencer and
 * listening. Swing, microtiming, the speed multiplier, gate length and retrig spacing had
 * no test between them.
 *
 * Nanoseconds throughout
 * ----------------------
 * The model used to be denominated in whole milliseconds, which put a floor under how
 * accurately any tempo could be expressed. A sixteenth at 140 BPM is 107.142857 ms and the
 * sequencer ran it at 107 — about 0.13% fast, roughly 0.3 seconds ahead over four minutes
 * of a device holding the same nominal tempo. Nothing sounded wrong on its own; playing
 * alongside anything else, it drifted, and the drift was a property of the tempo rather
 * than of the machine, so it was reproducible and unfixable from the outside.
 *
 * A nanosecond base leaves an error under one part in a hundred million — a nanosecond or
 * so per sixteenth, which is orders of magnitude below the jitter of the wake-up that
 * services it. The clock loop, the retrig scheduler and the external clock all already
 * counted in nanoseconds; it was only the tempo they took their lead from that did not.
 *
 * Two things this model states that the scheduler does not yet honour:
 *
 *  - [triggerOffsetNs] can be negative. A step nudged earlier than its grid position is a
 *    real musical request and has a real answer; the playback loop clamps it to zero
 *    because it computes a tick at the moment that tick is due and cannot emit into the
 *    past. See ENG-009.
 *  - Offsets are exact integers derived from the tick, so they do not accumulate.
 */
object StepTiming {

    /** Bounds on the master speed multiplier, matching the UI's range. */
    const val MIN_SPEED = 0.25f
    const val MAX_SPEED = 2.0f

    /** Bounds on a step's gate length, as a proportion of the step. */
    const val MIN_GATE = 0.1f
    const val MAX_GATE = 2.0f

    /** Gate ceiling for a retrig hit, which has to release before the next one fires. */
    const val MAX_RETRIG_GATE = 1.0f

    /** How far a note's release is kept clear of its own next step. */
    const val GATE_COLLISION_MARGIN_NS = 5_000_000L

    /** How far a retrig's release is kept clear of the following hit. */
    const val RETRIG_GATE_HEADROOM_NS = 1_000_000L

    /** Hits in one retrig burst, matching the step editor's range. */
    const val MAX_RETRIG_COUNT = 8

    /**
     * A sixteenth note at [bpm], before the speed multiplier is applied.
     *
     * One division, taken as late as possible, so the only rounding is the last one: at
     * 140 BPM this is 107,142,857 ns against a true 107,142,857.14, and the sixteenth the
     * previous millisecond model produced was 107,000,000.
     */
    fun baseStepNs(bpm: Int): Long = 60_000_000_000L / (bpm.coerceAtLeast(1).toLong() * 4L)

    /**
     * How long one base tick lasts — the sixteenth the sequencer wakes on.
     *
     * Every other duration here is derived from this one rather than from the tempo, so a
     * tempo or speed change moves all of them together and nothing has to be rescaled.
     *
     * Divided in Double, not Float. A nanosecond tick needs more than the 24 bits of
     * mantissa a Float carries, so dividing there would reintroduce, at a different scale,
     * exactly the rounding this model exists to avoid.
     */
    fun tickNs(bpm: Int, speedMultiplier: Float): Long =
        (baseStepNs(bpm) / speedMultiplier.coerceIn(MIN_SPEED, MAX_SPEED).toDouble()).toLong()

    /**
     * How late an odd-numbered step falls under [swing], in nanoseconds.
     *
     * Proportional to the track's own step rather than the base tick, so a track running
     * at 1/8 swings by an eighth of its own feel and not by a sixteenth of somebody
     * else's. 50 is straight.
     */
    fun swingOffsetNs(stepIndex: Int, trackStepNs: Long, swing: Int): Long {
        if (swing == 50) return 0L
        if (stepIndex % 2 == 0) return 0L
        return (trackStepNs * ((swing - 50) / 100.0)).toLong()
    }

    /**
     * How far a step is nudged off its grid position, in nanoseconds.
     *
     * [microTiming] is a percentage of the track's step in `[-50, 50]`, so the nudge
     * scales with the division exactly as swing does. Negative values pull the step
     * earlier and are returned as negative — see the class note on ENG-009.
     */
    fun microOffsetNs(trackStepNs: Long, microTiming: Int): Long =
        (trackStepNs * microTiming.coerceIn(-50, 50)) / 100

    /**
     * When a step should sound, relative to the start of the base tick that owns it.
     *
     * [subTickOffsetNs] places the step inside the tick for divisions faster than the
     * base rate — see [StepClock]. Swing and microtiming then move it from there.
     *
     * May be negative. That is the model being honest about a request the scheduler
     * currently rounds up to zero.
     */
    fun triggerOffsetNs(
        subTickOffsetNs: Double,
        trackStepNs: Long,
        stepIndex: Int,
        swing: Int,
        microTiming: Int
    ): Long = subTickOffsetNs.toLong() +
        swingOffsetNs(stepIndex, trackStepNs, swing) +
        microOffsetNs(trackStepNs, microTiming)

    /**
     * How long a note sounds, as a proportion of its own step.
     *
     * Above 1.0 the note outlasts its step and ties into the next one, which is why the
     * ceiling is [MAX_GATE] rather than 1.0. Ties aside, callers cap this with
     * [maxGateNs].
     *
     * Multiplied in Double. The millisecond version did this in Float on purpose: gate
     * length arrives as a Float, `0.11f` is really 0.10999999, and at millisecond
     * resolution widening it first turned a 3-second step gated at "0.11" into a gate a
     * whole millisecond short of what the user asked for, where staying in Float rounded
     * back to it. A nanosecond step has three more digits below that error, so the
     * rounding it was protecting against no longer reaches the result — and Float's own
     * resolution at this magnitude is now the coarser of the two.
     */
    fun gateNs(trackStepNs: Long, gateLength: Float): Long =
        (trackStepNs * gateLength.coerceIn(MIN_GATE, MAX_GATE).toDouble()).toLong()

    /**
     * The longest a note may sound without colliding with its own next step.
     *
     * The margin keeps a release from landing on the instant the next trigger does,
     * where the two race and a device can hear the pair as one held note. On a step too
     * short for the margin to fit, half the step is used instead — a gate that always
     * releases beats an exact one that sometimes does not.
     */
    fun maxGateNs(trackStepNs: Long): Long =
        (trackStepNs - GATE_COLLISION_MARGIN_NS).coerceAtLeast(trackStepNs / 2)

    /**
     * How long [note] sounds, from its own start, on a step lasting [trackStepNs].
     *
     * Its length is cut where the pass ends: [stepsLeft] is how many steps the pass has left
     * after this one, and a note reaching past them stops at the end of the last. A note that
     * reaches no later step releases [GATE_COLLISION_MARGIN_NS] clear of the next one, as
     * [maxGateNs] keeps a step's own hit; one that reaches into a later step is held through
     * that step's start and needs no margin.
     *
     * This is what a gate and a tie came to before notes had lengths: the gate cut to the
     * step without a tie, and gate plus tie, cut at the pass, with one.
     */
    fun noteGateNs(trackStepNs: Long, note: StepNote, stepsLeft: Int): Long {
        val ns = trackStepNs * note.lengthWithin(stepsLeft) / StepNote.STEP
        if (note.heldSteps.coerceAtMost(stepsLeft) > 0) return ns
        val offsetNs = noteOffsetNs(trackStepNs, note.offset)
        val room = (maxGateNs(trackStepNs) - offsetNs).coerceAtLeast(trackStepNs / (2 * StepNote.STEP))
        return ns.coerceAtMost(room)
    }

    /** How far into a step lasting [trackStepNs] a note [offset] 48ths in starts. */
    fun noteOffsetNs(trackStepNs: Long, offset: Int): Long =
        trackStepNs * offset.coerceIn(0, StepNote.STEP - 1) / StepNote.STEP

    /** Spacing between hits in a retrig burst that fills exactly one step. */
    fun retrigIntervalNs(trackStepNs: Long, retrigCount: Int): Long =
        trackStepNs / retrigCount.coerceIn(1, MAX_RETRIG_COUNT)

    /** When the [index]-th hit of a burst falls, relative to the burst's start. */
    fun retrigHitOffsetNs(index: Int, intervalNs: Long): Long = index * intervalNs

    /** How long a retrig hit sounds, as a proportion of the gap to the next one. */
    fun retrigGateNs(intervalNs: Long, gateLength: Float): Long =
        (intervalNs * gateLength.coerceIn(MIN_GATE, MAX_RETRIG_GATE).toDouble()).toLong()

    /**
     * When a retrig hit releases when another follows it.
     *
     * Kept [RETRIG_GATE_HEADROOM_NS] clear of the next hit. Without that margin a long
     * gate releases at the same instant the next hit sounds, and on a device that treats
     * the pair as one event the burst turns into a single held note.
     *
     * The last hit of a burst has nothing to make room for and uses [retrigGateNs]
     * directly, which is how a burst can end on a note longer than its own spacing.
     */
    fun retrigReleaseOffsetNs(intervalNs: Long, gateLength: Float): Long =
        retrigGateNs(intervalNs, gateLength).coerceAtMost(intervalNs - RETRIG_GATE_HEADROOM_NS)

    /**
     * Velocity of the [index]-th hit in a burst of [count] under [decayPercent].
     *
     * A positive decay falls from the step's velocity by that much across the burst; a
     * negative one rises to it from that much below, so a burst can swell into its step as
     * well as fade out of it.
     *
     * Here rather than with the note logic because it is the other half of what makes a
     * burst read as one gesture: the spacing above and this ramp are chosen together.
     */
    fun retrigVelocity(baseVelocity: Int, index: Int, count: Int, decayPercent: Int): Int {
        val along = index.toFloat() / (count - 1).coerceAtLeast(1)
        val depth = kotlin.math.abs(decayPercent) / 100.0f
        val factor = if (decayPercent >= 0) 1.0f - depth * along else 1.0f - depth * (1.0f - along)
        return (baseVelocity * factor).toInt().coerceIn(1, 127)
    }

    /** The pitch of the [index]-th hit of a burst that moves [semitones] a hit from [pitch]. */
    fun retrigPitch(pitch: Int, index: Int, semitones: Int): Int = (pitch + index * semitones).coerceIn(0, 127)
}
