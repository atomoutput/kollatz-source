package com.atomoutput.kollatz.logic

import com.atomoutput.kollatz.data.SequencerStep
import com.atomoutput.kollatz.data.Track
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Geometry is shared by drawing, pointer input and accessibility placement. Clockwise from noon. */
object CircularSequencer {
    data class Band(val track: Int, val inner: Float, val outer: Float) {
        val width: Float get() = outer - inner
        fun fraction(radius: Float): Float = ((radius - inner) / width.coerceAtLeast(1f)).coerceIn(0f, 1f)
    }

    /** Keep the edited loop at the outside, where a phone has enough circumference for fingers. */
    fun bands(radius: Float, count: Int, focused: Int, gap: Float = 2f, minimumCore: Float = 0f): List<Band> {
        if (radius <= 0f || count <= 0) return emptyList()
        val focus = focused.coerceIn(0, count - 1)
        val core = maxOf(radius * 0.19f, minimumCore).coerceAtMost(radius * 0.6f)
        val spacing = gap.coerceIn(0f, (radius - core) / (count * 2))
        val available = radius - core - spacing * (count - 1)
        val selected = if (count == 1) available else available * 0.56f
        val small = if (count <= 1) 0f else (available - selected) / (count - 1)
        var edge = radius
        val ordered = listOf(focus) + (0 until count).filter { it != focus }
        return ordered.map { index ->
            val width = if (index == focus) selected else small
            Band(index, (edge - width).coerceAtLeast(0f), edge).also { edge -= width + spacing }
        }.sortedBy { it.track }
    }

    fun hit(bands: List<Band>, x: Float, y: Float): Band? {
        if (!x.isFinite() || !y.isFinite()) return null
        val r = hypot(x, y)
        return bands.firstOrNull { r >= it.inner && r <= it.outer }
    }

    /** Finger-sized slack belongs to the focused ring, never to a neighbouring preview. */
    fun editHit(bands: List<Band>, focused: Int, x: Float, y: Float,
                innerTolerance: Float, outerTolerance: Float): Band? {
        if (!x.isFinite() || !y.isFinite()) return null
        val band = bands.firstOrNull { it.track == focused } ?: return null
        val radius = hypot(x, y)
        val inner = (band.inner - innerTolerance.coerceAtLeast(0f)).coerceAtLeast(band.inner * 0.75f)
        return band.takeIf { radius >= inner && radius <= band.outer + outerTolerance.coerceAtLeast(0f) }
    }

    fun stepAt(x: Float, y: Float, slots: Int): Int {
        if (slots <= 0 || !x.isFinite() || !y.isFinite()) return -1
        val angle = (atan2(y.toDouble(), x.toDouble()) + PI / 2 + 2 * PI) % (2 * PI)
        return floor(angle / (2 * PI) * slots).toInt().coerceIn(0, slots - 1)
    }

    /** Fill the short arc between samples, including the seam at twelve o'clock. */
    fun stroke(from: Int, to: Int, fromValue: Float, toValue: Float, slots: Int): Map<Int, Float> {
        if (slots <= 0 || from !in 0 until slots || to !in 0 until slots) return emptyMap()
        var delta = (to - from).mod(slots)
        if (delta > slots / 2) delta -= slots
        val distance = kotlin.math.abs(delta)
        if (distance == 0) return mapOf(to to toValue.coerceIn(0f, 1f))
        val direction = if (delta > 0) 1 else -1
        return (0..distance).associate { i ->
            (from + i * direction).mod(slots) to
                (fromValue + (toValue - fromValue) * i / distance).coerceIn(0f, 1f)
        }
    }
}

/** A radial note stroke creates real notes, preserves chords, and never rewrites a generator. */
object CircularStepEdit {
    fun apply(track: Track, values: Map<Int, Float>, erase: Boolean): Track {
        if (PatternSource.of(track) != PatternSource.MANUAL) return track
        val steps = track.steps.toMutableList()
        values.forEach { (i, raw) ->
            if (i !in steps.indices || i >= track.stepCount || !raw.isFinite()) return@forEach
            val f = raw.coerceIn(0f, 1f)
            val previous = steps[i]
            steps[i] = if (erase) previous.copy(isActive = false, notes = emptyList()) else {
                val sounding = if (previous.notes.isEmpty()) {
                    previous.copy(isActive = true, notes = listOf(previous.fallbackNote(track.genericConfig.noteNumber)))
                } else previous.copy(isActive = true)
                sounding.withVelocity((f * 127).roundToInt().coerceIn(1, 127))
            }
        }
        return track.copy(steps = steps)
    }
}
