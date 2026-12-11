package com.atomoutput.kollatz.data

import kotlinx.serialization.Serializable

/**
 * Which effect setting a value sent to the engine is for. **Mirrors `FxParam` in `cpp/fx.h`**; the
 * mirror test holds the two together. Crosses JNI and is never saved, so only agreement matters.
 */
object FxParam {
    const val SPACE_DECAY = 0
    const val SPACE_DAMPING = 1
    const val SPACE_RETURN = 2
    const val SPACE_SIZE = 3
    const val SPACE_PREDELAY = 4
    const val SPACE_DIFFUSION = 5
    const val SPACE_LOW_CUT = 6
    const val SPACE_WIDTH = 7
    const val SPACE_MOTION = 8
    const val SPACE_SHIMMER = 9
    const val SPACE_INTERVAL = 10
    const val SPACE_FREEZE = 11
    const val SPACE_DUCK = 12
    const val ECHO_TIME = 13
    const val ECHO_FEEDBACK = 14
    const val ECHO_MODE = 15
    const val ECHO_HIGH_CUT = 16
    const val ECHO_LOW_CUT = 17
    const val ECHO_DRIVE = 18
    const val ECHO_SPREAD = 19
    const val ECHO_WOW = 20
    const val ECHO_SMEAR = 21
    const val ECHO_FREEZE = 22
    const val ECHO_DUCK = 23
    const val ECHO_RETURN = 24
    const val ECHO_TO_SPACE = 25
    const val COUNT = 26
}

/**
 * The space: a reverb on the send bus, returned into both speakers (docs/effects.md). **Mirrors the
 * space's bounds in `cpp/fx.h`** — `kDefaultDecaySeconds` and the rest; the mirror test holds them
 * together.
 *
 * Nothing is sent to it by default — every part's send starts at zero — and every setting added
 * after the first three starts where it changes nothing, so a project saved before they existed
 * reads them as their defaults and sounds exactly as it did. The engine is held to that sample for
 * sample (`checkSpaceIsTheOldSpace`).
 */
@Serializable
data class SpaceSettings(
    /** Seconds for the tail to fall 60 dB. */
    val decaySeconds: Float = DEFAULT_DECAY_SECONDS,
    /** How much each pass round the network darkens, 0..1. */
    val damping: Float = DEFAULT_DAMPING,
    /** The level the space comes back at, in dB. */
    val returnDb: Float = DEFAULT_RETURN_DB,
    /** How long the network's lines are, against the shipped ones: a quarter is a box, two a hall. */
    val size: Float = 1f,
    /** Silence before the space answers, in milliseconds. */
    val predelayMs: Float = 0f,
    /** How much a hit is smeared before it reaches the network, 0..1. */
    val diffusion: Float = 0f,
    /** Below this the send is cut before the network; at [MIN_LOW_CUT_HZ] nothing is. */
    val lowCutHz: Float = MIN_LOW_CUT_HZ,
    /** How far apart the two sides are, 0 (one) to 1 (as wide as the network makes them). */
    val width: Float = 1f,
    /** How much each line's length wobbles, 0..1: a chorus on the tail. */
    val motion: Float = 0f,
    /** How much of the tail is pitch-shifted round the loop each pass, 0..1. */
    val shimmer: Float = 0f,
    /** What the shimmer shifts by: an index into [INTERVALS]. */
    val interval: Int = 0,
    /** Hold the tail: no loss, and nothing more let in. */
    val freeze: Boolean = false,
    /** How far the space dips while its send is busy, 0..1. */
    val duck: Float = 0f
) {
    fun bounded(): SpaceSettings = SpaceSettings(
        decaySeconds = decaySeconds.finiteIn(MIN_DECAY_SECONDS, MAX_DECAY_SECONDS, DEFAULT_DECAY_SECONDS),
        damping = damping.finiteIn(0f, 1f, DEFAULT_DAMPING),
        returnDb = returnDb.finiteIn(MIN_RETURN_DB, MAX_RETURN_DB, DEFAULT_RETURN_DB),
        size = size.finiteIn(MIN_SIZE, MAX_SIZE, 1f),
        predelayMs = predelayMs.finiteIn(0f, MAX_PREDELAY_MS, 0f),
        diffusion = diffusion.finiteIn(0f, 1f, 0f),
        lowCutHz = lowCutHz.finiteIn(MIN_LOW_CUT_HZ, MAX_LOW_CUT_HZ, MIN_LOW_CUT_HZ),
        width = width.finiteIn(0f, 1f, 1f),
        motion = motion.finiteIn(0f, 1f, 0f),
        shimmer = shimmer.finiteIn(0f, 1f, 0f),
        interval = if (interval in INTERVALS.indices) interval else 0,
        freeze = freeze,
        duck = duck.finiteIn(0f, 1f, 0f)
    )

    /** Every setting as the engine takes it: [FxParam] to value. */
    fun engineValues(): List<Pair<Int, Float>> = listOf(
        FxParam.SPACE_DECAY to decaySeconds,
        FxParam.SPACE_DAMPING to damping,
        FxParam.SPACE_RETURN to returnDb,
        FxParam.SPACE_SIZE to size,
        FxParam.SPACE_PREDELAY to predelayMs,
        FxParam.SPACE_DIFFUSION to diffusion,
        FxParam.SPACE_LOW_CUT to lowCutHz,
        FxParam.SPACE_WIDTH to width,
        FxParam.SPACE_MOTION to motion,
        FxParam.SPACE_SHIMMER to shimmer,
        FxParam.SPACE_INTERVAL to interval.toFloat(),
        FxParam.SPACE_FREEZE to if (freeze) 1f else 0f,
        FxParam.SPACE_DUCK to duck
    )

    companion object {
        const val DEFAULT_DECAY_SECONDS = 2.5f
        const val MIN_DECAY_SECONDS = 0.2f
        const val MAX_DECAY_SECONDS = 20f
        const val DEFAULT_DAMPING = 0.35f
        const val DEFAULT_RETURN_DB = -6f
        const val MIN_RETURN_DB = -40f
        const val MAX_RETURN_DB = 6f
        const val MIN_SIZE = 0.25f
        const val MAX_SIZE = 2f
        const val MAX_PREDELAY_MS = 300f
        const val MIN_LOW_CUT_HZ = 20f
        const val MAX_LOW_CUT_HZ = 1000f

        /** Semitones, by [interval]: `kShimmerIntervals`. */
        val INTERVALS = listOf(12, 7, 5, -12, 24)
    }
}

/**
 * The echo: a stereo tape-like delay on its own send bus (docs/effects.md). **Mirrors the echo's
 * bounds in `cpp/fx.h`.**
 *
 * Its time is either a division of the beat, which follows the tempo — a new tempo glides the
 * tape, as a turned knob does — or free, in milliseconds. Both are kept, so switching between them
 * comes back to where each was. The engine is only ever told seconds: [seconds].
 *
 * Nothing is sent to it by default, as with the space.
 */
@Serializable
data class EchoSettings(
    /** Whether the time is [division] of the beat (true) or [timeMs] (false). */
    val sync: Boolean = true,
    /** An index into [DIVISIONS]. */
    val division: Int = DEFAULT_DIVISION,
    /** The time when free, in milliseconds. */
    val timeMs: Float = DEFAULT_TIME_MS,
    /** How much of each repeat comes round again. Past one, it runs away into the saturator. */
    val feedback: Float = DEFAULT_FEEDBACK,
    /** An index into [MODES]. */
    val mode: Int = DEFAULT_MODE,
    /** The loop's high cut: each repeat a little darker. At [MAX_HIGH_CUT_HZ] it is open. */
    val highCutHz: Float = DEFAULT_HIGH_CUT_HZ,
    /** The loop's low cut: each repeat a little thinner. At [MIN_LOW_CUT_HZ] it is open. */
    val lowCutHz: Float = DEFAULT_LOW_CUT_HZ,
    /** How early the tape saturates, 0..1. */
    val drive: Float = 0f,
    /** How much later the right side repeats, 0..1 of 30 ms. */
    val spread: Float = 0f,
    /** Tape wobble and flutter on the read, 0..1. */
    val wow: Float = 0f,
    /** How much each repeat is diffused against the last, 0..1. */
    val smear: Float = 0f,
    /** Hold what is in the loop: feedback one, nothing let in. */
    val freeze: Boolean = false,
    /** How far the repeats dip while the send is busy, 0..1. */
    val duck: Float = 0f,
    /** The level the echo comes back at, in dB. */
    val returnDb: Float = SpaceSettings.DEFAULT_RETURN_DB,
    /** How much of the echo goes on into the space, 0..1, whatever its own return. */
    val toSpace: Float = 0f
) {
    fun bounded(): EchoSettings = EchoSettings(
        sync = sync,
        division = if (division in DIVISIONS.indices) division else DEFAULT_DIVISION,
        timeMs = timeMs.finiteIn(MIN_TIME_MS, MAX_TIME_MS, DEFAULT_TIME_MS),
        feedback = feedback.finiteIn(0f, MAX_FEEDBACK, DEFAULT_FEEDBACK),
        mode = if (mode in MODES.indices) mode else DEFAULT_MODE,
        highCutHz = highCutHz.finiteIn(MIN_HIGH_CUT_HZ, MAX_HIGH_CUT_HZ, DEFAULT_HIGH_CUT_HZ),
        lowCutHz = lowCutHz.finiteIn(MIN_LOW_CUT_HZ, MAX_LOW_CUT_HZ, DEFAULT_LOW_CUT_HZ),
        drive = drive.finiteIn(0f, 1f, 0f),
        spread = spread.finiteIn(0f, 1f, 0f),
        wow = wow.finiteIn(0f, 1f, 0f),
        smear = smear.finiteIn(0f, 1f, 0f),
        freeze = freeze,
        duck = duck.finiteIn(0f, 1f, 0f),
        returnDb = returnDb.finiteIn(SpaceSettings.MIN_RETURN_DB, SpaceSettings.MAX_RETURN_DB, SpaceSettings.DEFAULT_RETURN_DB),
        toSpace = toSpace.finiteIn(0f, 1f, 0f)
    )

    /**
     * The time in seconds at [bpm]: the division's share of a beat, or the free time. A division
     * longer than the line holds at a slow tempo is halved until it fits, so it stays on the grid
     * rather than being cut to an arbitrary length.
     */
    fun seconds(bpm: Float): Float {
        if (!sync) return timeMs.finiteIn(MIN_TIME_MS, MAX_TIME_MS, DEFAULT_TIME_MS) / 1000f
        val tempo = if (bpm.isFinite() && bpm > 0f) bpm else 120f
        var s = DIVISIONS[division.coerceIn(0, DIVISIONS.lastIndex)].beats * 60f / tempo
        while (s > MAX_TIME_MS / 1000f) s /= 2f
        return s.coerceIn(MIN_TIME_MS / 1000f, MAX_TIME_MS / 1000f)
    }

    /** Every setting as the engine takes it at [bpm]: [FxParam] to value. */
    fun engineValues(bpm: Float): List<Pair<Int, Float>> = listOf(
        FxParam.ECHO_TIME to seconds(bpm),
        FxParam.ECHO_FEEDBACK to feedback,
        FxParam.ECHO_MODE to mode.toFloat(),
        FxParam.ECHO_HIGH_CUT to highCutHz,
        FxParam.ECHO_LOW_CUT to lowCutHz,
        FxParam.ECHO_DRIVE to drive,
        FxParam.ECHO_SPREAD to spread,
        FxParam.ECHO_WOW to wow,
        FxParam.ECHO_SMEAR to smear,
        FxParam.ECHO_FREEZE to if (freeze) 1f else 0f,
        FxParam.ECHO_DUCK to duck,
        FxParam.ECHO_RETURN to returnDb,
        FxParam.ECHO_TO_SPACE to toSpace
    )

    /** A division of the beat: how it is written, and how many quarter notes it lasts. */
    data class Division(val label: String, val beats: Float)

    companion object {
        const val MIN_TIME_MS = 20f
        const val MAX_TIME_MS = 2000f
        const val DEFAULT_TIME_MS = 375f
        const val MAX_FEEDBACK = 1.1f
        const val DEFAULT_FEEDBACK = 0.45f
        const val MIN_HIGH_CUT_HZ = 500f
        const val MAX_HIGH_CUT_HZ = 20000f
        const val DEFAULT_HIGH_CUT_HZ = 6000f
        const val MIN_LOW_CUT_HZ = SpaceSettings.MIN_LOW_CUT_HZ
        const val MAX_LOW_CUT_HZ = 2000f
        const val DEFAULT_LOW_CUT_HZ = 80f
        const val MAX_SPREAD_MS = 30f

        /** Mono, stereo, ping-pong: `kEchoModes`, in the engine's order. */
        val MODES = listOf("mono", "stereo", "ping-pong")
        const val DEFAULT_MODE = 2

        /** Shortest first, so a drag runs through them in order of length. "t" triplet, "d" dotted. */
        val DIVISIONS = listOf(
            Division("1/32", 0.125f), Division("1/16t", 1f / 6f), Division("1/16", 0.25f),
            Division("1/8t", 1f / 3f), Division("1/16d", 0.375f), Division("1/8", 0.5f),
            Division("1/4t", 2f / 3f), Division("1/8d", 0.75f), Division("1/4", 1f),
            Division("1/2t", 4f / 3f), Division("1/4d", 1.5f), Division("1/2", 2f),
            Division("1/2d", 3f), Division("1/1", 4f)
        )

        /** The dotted eighth: the echo everybody reaches for first. */
        val DEFAULT_DIVISION = DIVISIONS.indexOfFirst { it.label == "1/8d" }

        /** The division nearest [seconds] at [bpm]: what a free time becomes when it is synced. */
        fun nearestDivision(seconds: Float, bpm: Float): Int {
            val beats = seconds * (if (bpm > 0f) bpm else 120f) / 60f
            return DIVISIONS.indices.minByOrNull { kotlin.math.abs(kotlin.math.ln(DIVISIONS[it].beats / beats)) } ?: DEFAULT_DIVISION
        }
    }
}

/** [this] inside [lo]..[hi], or [fallback] if it is not a number at all. */
private fun Float.finiteIn(lo: Float, hi: Float, fallback: Float): Float =
    if (isFinite()) coerceIn(lo, hi) else fallback

/** Every effect setting the engine needs, at the project's tempo [bpm]. */
fun InternalParts.fxValues(bpm: Float): List<Pair<Int, Float>> = space.engineValues() + echo.engineValues(bpm)
