package com.atomoutput.kollatz.audio

import com.atomoutput.kollatz.data.InternalPart
import com.atomoutput.kollatz.data.WalkParams
import com.atomoutput.kollatz.logic.Walk

/**
 * One Walk as the screen draws it: breakpoints, where each one started, how long each lasts, and
 * where the read head is.
 *
 * The origin is what gravity pulls toward, so drawing value *and* origin is what turns drift and
 * gravity from two sliders into something seen — the list wandering and leaning home.
 *
 * @param durations in nominal breakpoints, so 1.0 is undrifted
 * @param headFraction how far through breakpoint [headIndex] the head is, 0..1
 */
class WalkPicture(
    val points: Int,
    val headIndex: Int,
    val headFraction: Float,
    val values: FloatArray,
    val origins: FloatArray,
    val durations: FloatArray
) {
    /** Where the head is across the whole cycle, 0..1, weighting each breakpoint by its duration. */
    val headPosition: Float
        get() {
            val total = (0 until points).sumOf { durations[it].toDouble() }
            if (total <= 0.0) return 0f
            var before = 0.0
            for (i in 0 until headIndex.coerceIn(0, points - 1)) before += durations[i]
            val at = before + durations[headIndex.coerceIn(0, points - 1)] * headFraction
            return (at / total).toFloat().coerceIn(0f, 1f)
        }

    companion object {
        /**
         * The picture of [params] before anything has drifted — what the engine will start from.
         *
         * Built from the Kotlin [Walk], which is bit-exact with the engine's for the initial list
         * (D9), so the shape on screen before a note is played is the shape the note will have.
         * [anchored] pins breakpoint zero to silence, as the engine does for a contour.
         */
        fun offline(params: WalkParams, anchored: Boolean = false): WalkPicture {
            val bounded = params.bounded()
            val list = Walk(bounded).snapshot()
            val n = list.size
            val values = FloatArray(n) { list[it].first }
            if (anchored && n > 0) values[0] = 0f
            return WalkPicture(
                points = n,
                headIndex = 0,
                headFraction = 0f,
                values = values,
                origins = values.copyOf(),
                durations = FloatArray(n) {
                    (list[it].second.toDouble() / Walk.UNITS_PER_POINT.toDouble()).toFloat()
                }
            )
        }

        internal fun parse(from: FloatArray, at: Int): WalkPicture {
            val n = from[at].toInt().coerceIn(WalkParams.MIN_POINTS, WalkParams.MAX_POINTS)
            val values = at + HEADER
            val origins = values + WalkParams.MAX_POINTS
            val durations = origins + WalkParams.MAX_POINTS
            return WalkPicture(
                points = n,
                headIndex = from[at + 1].toInt().coerceIn(0, n - 1),
                headFraction = from[at + 2].coerceIn(0f, 1f),
                values = from.copyOfRange(values, values + n),
                origins = from.copyOfRange(origins, origins + n),
                durations = from.copyOfRange(durations, durations + n)
            )
        }

        /** Floats before the three lists: points, head index, head fraction, current output. */
        private const val HEADER = 4
    }
}

/**
 * A part's three Walks as the engine last published them, or as they will start when it has not.
 *
 * **Mirrors `kSnapshotFloats` and `writeWalkSnapshot` in `cpp/parts.h`**; `WalkSnapshotTest` reads
 * the header and asserts the layout.
 */
class PartPicture(
    /** True when this came from the engine; false when it was derived from the patch. */
    val live: Boolean,
    /** True when a note is sounding on the part and this is that note. */
    val sounding: Boolean,
    val voices: Int,
    val waveform: WalkPicture,
    val contour: WalkPicture,
    val modulator: WalkPicture
) {
    companion object {
        const val WALK_FLOATS = 4 + 3 * WalkParams.MAX_POINTS
        const val FLOATS = 2 + 3 * WALK_FLOATS

        fun parse(from: FloatArray): PartPicture = PartPicture(
            live = true,
            sounding = from[0] != 0f,
            voices = from[1].toInt(),
            waveform = WalkPicture.parse(from, 2),
            contour = WalkPicture.parse(from, 2 + WALK_FLOATS),
            modulator = WalkPicture.parse(from, 2 + 2 * WALK_FLOATS)
        )

        fun offline(part: InternalPart): PartPicture = PartPicture(
            live = false,
            sounding = false,
            voices = 0,
            waveform = WalkPicture.offline(part.walk),
            contour = WalkPicture.offline(part.amp, anchored = true),
            modulator = WalkPicture.offline(part.mod)
        )
    }
}
