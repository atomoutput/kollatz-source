package com.atomoutput.kollatz.engine

import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * A Link session's beats against the clock, as the sequencer reads them: when a beat falls, and
 * which beat it is now. [LinkSession] answers from the network; a test answers from arithmetic.
 *
 * Times are on the `System.nanoTime` clock, the one the sequencer waits on.
 */
interface LinkTimeline {
    /** When [beat] falls. */
    fun timeAtBeat(beat: Double): Long

    /** The beat at [ns]. */
    fun beatAt(ns: Long): Double

    /** Beats per minute, now. */
    val tempo: Double
}

/**
 * Where the sequencer's ticks fall on a Link session's beats.
 *
 * With Link on, a tick is not a fixed time after the last one. Each is a beat, a sixteenth apart
 * at 1x, and plays when the session says that beat falls. A tempo change anywhere in the session
 * then moves the next tick without anything here having to hear about it, and two apps that
 * count beats alike play together.
 *
 * Link shares phase within a [QUANTUM] of four beats, a bar. The sequencer's first step is put on
 * a bar's first beat, so a loop starts where the other apps' bars do.
 */
object LinkGrid {

    /** Four beats, a bar of sixteen sixteenths: what Link keeps in phase between apps. */
    const val QUANTUM = 4.0

    /** Link's own limits on a session's tempo. */
    const val MIN_TEMPO = 20.0
    const val MAX_TEMPO = 999.0

    /** Below this two beats are the same beat: arithmetic on doubles is not exact. */
    private const val SAME = 1e-9

    /** The beats one base tick spans at [speed]: a sixteenth at 1x, a thirty-second at 2x. */
    fun beatsPerTick(speed: Float): Double = 0.25 / speed.coerceIn(0.25f, 2f)

    /** How long a base tick lasts at [tempo] and [speed], for gates, swing and retrigs. */
    fun tickNs(tempo: Double, speed: Float): Long =
        (60_000_000_000.0 / tempo.coerceIn(MIN_TEMPO, MAX_TEMPO) * beatsPerTick(speed)).toLong()

    /** The first beat at or after [beat] whose phase in [quantum] is [phase]. */
    fun nextInPhase(beat: Double, phase: Double, quantum: Double = QUANTUM): Double {
        val onBar = floor(beat / quantum) * quantum + phase.mod(quantum)
        return if (onBar >= beat - SAME) onBar else onBar + quantum
    }

    /**
     * The beat the tick due on [nextBeat] is played on: [nextBeat] itself, unless that beat fell
     * more than [slackNs] before [nowNs], allowing [leadNs] to play it early.
     *
     * Then the session's beats have jumped (another app joined and its bars won, or this thread
     * stalled), and playing every tick missed, back to back, would be a burst of notes. Dropping
     * them would leave the loop where it was while the bars moved on, out of phase for good. So
     * the tick waits for the next beat with its own phase in the bar: a gap of less than a bar,
     * then the loop carries on in step with everyone else.
     */
    fun catchUp(timeline: LinkTimeline, nextBeat: Double, nowNs: Long, leadNs: Long, slackNs: Long): Double {
        val due = timeline.timeAtBeat(nextBeat) - leadNs
        if (nowNs - due <= slackNs) return nextBeat
        return nextInPhase(timeline.beatAt(nowNs + leadNs), nextBeat.mod(QUANTUM))
    }

    /**
     * The beat a loop's next tick goes on when Link takes over a sequence already [ticks] ticks
     * in at [speed]: the first beat from [nowBeat] in the same place in the bar as that tick, so a
     * loop on its fifth step goes on to the sixth on a bar's second beat.
     */
    fun resumeBeat(nowBeat: Double, ticks: Long, speed: Float): Double =
        nextInPhase(nowBeat, (ticks * beatsPerTick(speed)).mod(QUANTUM))

    /** The project's tempo for a session at [tempo]: whole beats per minute, inside [min] to [max]. */
    fun projectBpm(tempo: Double, min: Int, max: Int): Int =
        if (!tempo.isFinite()) min else tempo.roundToInt().coerceIn(min, max)

    /**
     * Whether the project's tempo [bpm] is news to a session at [tempo], to be sent to it.
     *
     * The project keeps a whole number, so a session at 121.4 shows as 121. Comparing that
     * rounding, not the numbers, is what keeps the two from correcting each other: the session's
     * 121.4 makes the project 121, which is what 121.4 rounds to, so nothing goes back. Only a
     * tempo the session could not have given the project (one set here, or loaded) is sent.
     */
    fun shareTempo(bpm: Int, tempo: Double, min: Int, max: Int): Boolean =
        bpm != projectBpm(tempo, min, max)
}
