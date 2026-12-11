package com.atomoutput.kollatz.ui.panel

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import com.atomoutput.kollatz.data.ClockDivision
import com.atomoutput.kollatz.data.ScalePreset
import com.atomoutput.kollatz.param.Domain
import com.atomoutput.kollatz.param.MixParams
import com.atomoutput.kollatz.param.NoteParams
import com.atomoutput.kollatz.param.ParamId
import com.atomoutput.kollatz.param.Params
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * A picture of a parameter's value, redrawn as the value changes. It is never a symbol for the
 * parameter's name: the name lives in the readout, the legend and TalkBack.
 *
 * @param value the value in the parameter's own units.
 * @param fraction the same value from 0 to 1 across its range.
 * @param read another parameter's value at the same address, for a picture that depends on it
 *   (an offset is drawn against the loop's length, a scale against its root).
 */
fun interface Glyph {
    fun DrawScope.draw(value: Float, fraction: Float, ink: Color, dim: Color, read: (ParamId) -> Float)
}

object Glyphs {

    private fun DrawScope.hair() = 1.5f * density

    private fun DrawScope.ticks(xs: List<Float>, ink: Color, top: Float = 0f) {
        xs.forEach { x -> drawLine(ink, Offset(x, size.height * top), Offset(x, size.height), hair()) }
    }

    /** Evenly spaced positions across the width, inset so the first and last are not on the edge. */
    private fun DrawScope.across(n: Int): List<Float> {
        if (n <= 0) return emptyList()
        val inset = size.width * 0.06f
        val span = size.width - 2 * inset
        return List(n) { i -> inset + if (n == 1) span / 2 else span * i / (n - 1) }
    }

    /** A fixed scatter, so "how many" reads as a density rather than a different pattern each time. */
    private val ORDER = listOf(13, 2, 9, 17, 5, 0, 11, 19, 7, 15, 3, 10, 18, 6, 1, 14, 8, 16, 4, 12)

    private val LENGTH = Glyph { value, _, ink, dim, _ ->
        val r = min(size.width, size.height) / 2 - hair()
        val tl = Offset(center.x - r, center.y - r)
        drawCircle(dim, r, center, style = Stroke(hair()))
        drawArc(ink, -90f, 360f * value / 64f, false, tl, Size(r * 2, r * 2), style = Stroke(hair() * 2))
    }

    private val DIVISION = Glyph { value, _, ink, _, _ ->
        val division = ClockDivision.entries[value.roundToInt().coerceIn(0, ClockDivision.entries.size - 1)]
        ticks(across((4f / division.multiplier).roundToInt().coerceIn(1, 32)), ink, top = 0.25f)
    }

    private val DIRECTION = Glyph { value, _, ink, _, _ ->
        val y = center.y
        val l = size.width * 0.15f
        val r = size.width * 0.85f
        val head = size.height * 0.28f
        fun head(at: Float, toward: Float) {
            drawLine(ink, Offset(at, y), Offset(at + toward * head, y - head), hair())
            drawLine(ink, Offset(at, y), Offset(at + toward * head, y + head), hair())
        }
        when (value.roundToInt()) {
            0 -> { drawLine(ink, Offset(l, y), Offset(r, y), hair()); head(r, -1f) }
            1 -> { drawLine(ink, Offset(l, y), Offset(r, y), hair()); head(l, 1f) }
            2 -> { drawLine(ink, Offset(l, y), Offset(r, y), hair()); head(r, -1f); head(l, 1f) }
            else -> ORDER.take(7).forEachIndexed { i, k ->
                drawCircle(ink, hair() * 1.4f, Offset(l + (r - l) * i / 6f, size.height * (0.15f + 0.7f * (k % 5) / 4f)))
            }
        }
    }

    private val OFFSET = Glyph { value, _, ink, dim, read ->
        val r = min(size.width, size.height) / 2 - hair()
        drawCircle(dim, r, center, style = Stroke(hair()))
        val angle = 2 * PI * value / read(Params.TRACK_LENGTH.id).coerceAtLeast(1f) - PI / 2
        drawLine(ink, center, center + Offset((r * cos(angle)).toFloat(), (r * sin(angle)).toFloat()), hair() * 2)
    }

    /** Eight ticks; the off-beats slide later as swing rises, two thirds of the way at most. */
    private val SWING = Glyph { _, fraction, ink, _, _ ->
        val xs = across(8)
        val gap = xs[1] - xs[0]
        ticks(xs.mapIndexed { i, x -> if (i % 2 == 1) x + gap * 0.66f * fraction else x }, ink, top = 0.2f)
    }

    /** Eight bars; as many as the mask takes out are drawn hollow, always in the same places. */
    private val MASK = Glyph { _, fraction, ink, _, _ ->
        val hollow = (fraction * 8).roundToInt()
        val masked = listOf(6, 2, 4, 0, 7, 3, 5, 1).take(hollow).toSet()
        val xs = across(8)
        val w = (xs[1] - xs[0]) * 0.5f
        xs.forEachIndexed { i, x ->
            val tl = Offset(x - w / 2, size.height * 0.15f)
            val s = Size(w, size.height * 0.85f)
            if (i in masked) drawRect(ink, tl, s, style = Stroke(hair())) else drawRect(ink, tl, s)
        }
    }

    /** A note across the end of the loop: carried on past it when on, cut at it when off. */
    private val HOLD_ACROSS = Glyph { value, _, ink, dim, _ ->
        val end = size.width * 0.62f
        drawLine(dim, Offset(end, 0f), Offset(end, size.height), hair())
        val y = center.y
        val stop = if (value >= 1f) size.width * 0.95f else end
        drawLine(ink, Offset(size.width * 0.15f, y), Offset(stop, y), hair() * 4)
    }

    private val VELOCITY = Glyph { _, fraction, ink, dim, _ ->
        val x = center.x
        drawLine(dim, Offset(x, 0f), Offset(x, size.height), hair())
        val w = size.width * 0.18f
        drawRect(ink, Offset(x - w / 2, size.height * (1 - fraction)), Size(w, size.height * fraction))
    }

    /** Twenty dots; the chance lights as many, in a fixed scatter. */
    private val CHANCE = Glyph { _, fraction, ink, dim, _ ->
        val lit = ORDER.take((fraction * 20).roundToInt()).toSet()
        for (k in 0 until 20) {
            val col = k % 5
            val row = k / 5
            val p = Offset(size.width * (0.2f + 0.15f * col), size.height * (0.12f + 0.25f * row))
            drawCircle(if (k in lit) ink else dim, hair() * 1.3f, p)
        }
    }

    /** The step's own time as a grey line; the hit early or late of it. */
    private val TIMING = Glyph { value, _, ink, dim, _ ->
        val x = center.x
        drawLine(dim, Offset(x, 0f), Offset(x, size.height), hair())
        val at = x + value / 50f * size.width * 0.4f
        drawLine(ink, Offset(at, size.height * 0.15f), Offset(at, size.height), hair() * 3)
    }

    /** Two steps' width; the note sounds across this much of it. */
    private val GATE = Glyph { value, _, ink, dim, _ ->
        val step = size.width * 0.45f
        val x0 = size.width * 0.05f
        drawLine(dim, Offset(x0 + step, 0f), Offset(x0 + step, size.height), hair())
        drawLine(dim, Offset(x0 + 2 * step, 0f), Offset(x0 + 2 * step, size.height), hair())
        drawLine(ink, Offset(x0, center.y), Offset(x0 + step * value, center.y), hair() * 4)
    }

    /** Eight steps; the note held across its own and as many more as the tie. */
    private val TIE = Glyph { value, _, ink, dim, _ ->
        val cell = size.width / 8
        for (i in 1 until 8) drawLine(dim, Offset(cell * i, size.height * 0.3f), Offset(cell * i, size.height * 0.7f), hair())
        val held = (value.roundToInt() + 1).coerceAtMost(8)
        drawLine(ink, Offset(cell * 0.15f, center.y), Offset(cell * (held - 0.15f), center.y), hair() * 4)
    }

    private val RETRIG = Glyph { value, _, ink, _, _ ->
        ticks(across(value.roundToInt().coerceIn(1, 8)), ink, top = 0.2f)
    }

    /** Eight points on a line, each pushed off it further as scatter rises. */
    private val SCATTER = Glyph { _, fraction, ink, _, _ ->
        across(8).forEachIndexed { i, x ->
            val push = ((ORDER[i] % 7) - 3) / 3f
            drawCircle(ink, hair() * 1.4f, Offset(x, center.y + push * fraction * size.height * 0.45f))
        }
    }

    /** Twelve semitones from C, [lit] filled. */
    private fun DrawScope.semitones(lit: Set<Int>, ink: Color, dim: Color) {
        val w = size.width / 12
        val s = min(w * 0.7f, size.height * 0.7f)
        for (k in 0 until 12) {
            val tl = Offset(w * k + (w - s) / 2, center.y - s / 2)
            if (k in lit) drawRect(ink, tl, Size(s, s)) else drawRect(dim, tl, Size(s, s), style = Stroke(hair()))
        }
    }

    private val ROOT = Glyph { value, _, ink, dim, _ -> semitones(setOf(value.roundToInt()), ink, dim) }

    private val SCALE = Glyph { value, _, ink, dim, read ->
        val preset = ScalePreset.entries[value.roundToInt().coerceIn(0, ScalePreset.entries.size - 1)]
        val root = read(Params.PATCH_ROOT.id).roundToInt()
        semitones(preset.intervals.map { (it + root) % 12 }.toSet(), ink, dim)
    }

    // ---- families: one picture for every parameter of a kind ---------------------------------

    /** How much: a hairline the full width, filled in the track's colour as far as the value. */
    private val AMOUNT = Glyph { _, fraction, ink, dim, _ ->
        val y = center.y
        val h = size.height * 0.3f
        drawRect(dim, Offset(0f, y - h / 2), Size(size.width, h), style = Stroke(hair()))
        drawRect(ink, Offset(0f, y - h / 2), Size(size.width * fraction, h))
    }

    /** How many: that many ticks, up to thirty-two; none is a bare hairline. */
    private val COUNT = Glyph { value, _, ink, dim, _ ->
        val n = value.roundToInt().coerceIn(0, 32)
        if (n == 0) drawLine(dim, Offset(0f, size.height), Offset(size.width, size.height), hair())
        else ticks(across(n), ink, top = 0.2f)
    }

    /** Either side of zero: a centre line, and a bar out from it as far and as which way as the value. */
    private val BIPOLAR = Glyph { _, fraction, ink, dim, _ ->
        val x = center.x
        drawLine(dim, Offset(x, 0f), Offset(x, size.height), hair())
        val to = size.width * fraction
        val h = size.height * 0.3f
        drawRect(ink, Offset(minOf(x, to), center.y - h / 2), Size(kotlin.math.abs(to - x), h))
    }

    /** The loop's steps round a circle, the hits spread as evenly as they go. */
    private val PULSES = Glyph { value, _, ink, dim, read ->
        val n = read(Params.TRACK_LENGTH.id).roundToInt().coerceIn(1, 64)
        val k = value.roundToInt().coerceIn(0, n)
        val r = min(size.width, size.height) / 2 - hair() * 2
        for (i in 0 until n) {
            val hit = ((i + 1) * k) / n > (i * k) / n
            val a = 2 * PI * i / n - PI / 2
            drawCircle(if (hit) ink else dim, hair() * if (hit) 1.6f else 0.9f, center + Offset((r * cos(a)).toFloat(), (r * sin(a)).toFloat()))
        }
    }

    /** A rotation against the loop: a circle with its mark turned that far. */
    private val ROTATE = Glyph { value, _, ink, dim, read ->
        val r = min(size.width, size.height) / 2 - hair()
        drawCircle(dim, r, center, style = Stroke(hair()))
        val angle = 2 * PI * value / read(Params.TRACK_LENGTH.id).coerceAtLeast(1f) - PI / 2
        drawLine(ink, center, center + Offset((r * cos(angle)).toFloat(), (r * sin(angle)).toFloat()), hair() * 2)
    }

    /** That many points on a line that wanders between them. */
    private val POINTS = Glyph { value, _, ink, _, _ ->
        val n = value.roundToInt().coerceIn(2, 24)
        val xs = across(n)
        val ys = List(n) { i -> size.height * (0.15f + 0.7f * ((ORDER[i % ORDER.size] % 7) / 6f)) }
        for (i in 0 until n - 1) drawLine(ink, Offset(xs[i], ys[i]), Offset(xs[i + 1], ys[i + 1]), hair())
        for (i in 0 until n) drawCircle(ink, hair() * 1.2f, Offset(xs[i], ys[i]))
    }

    /**
     * The echo's routing as its repeats: one row in mono, a row for each side in stereo, and in
     * ping-pong the repeats taking turns between the rows, as the echo picture above draws them.
     */
    private val ECHO_MODE = Glyph { value, _, ink, dim, _ ->
        val xs = across(5).drop(1)
        val top = size.height * 0.28f
        val bottom = size.height * 0.72f
        val tick = size.height * 0.18f
        drawLine(dim, Offset(xs.first() - (xs[1] - xs[0]), 0f), Offset(xs.first() - (xs[1] - xs[0]), size.height), hair())
        fun at(x: Float, y: Float) = drawLine(ink, Offset(x, y - tick), Offset(x, y + tick), hair() * 2)
        when (value.roundToInt()) {
            0 -> xs.forEach { at(it, center.y) }
            1 -> xs.forEach { at(it, top); at(it, bottom) }
            else -> xs.forEachIndexed { i, x -> at(x, if (i % 2 == 0) top else bottom) }
        }
    }

    private val byId: Map<ParamId, Glyph> = mapOf(
        MixParams.MODE.id to ECHO_MODE,
        Params.TRACK_LENGTH.id to LENGTH,
        Params.TRACK_DIVISION.id to DIVISION,
        Params.TRACK_DIRECTION.id to DIRECTION,
        Params.TRACK_OFFSET.id to OFFSET,
        Params.TRACK_SWING.id to SWING,
        Params.TRACK_MASK.id to MASK,
        Params.TRACK_HOLD_ACROSS_LOOP.id to HOLD_ACROSS,
        Params.STEP_VELOCITY.id to VELOCITY,
        Params.STEP_CHANCE.id to CHANCE,
        Params.STEP_TIMING.id to TIMING,
        Params.STEP_GATE.id to GATE,
        Params.STEP_TIE.id to TIE,
        Params.STEP_RETRIG.id to RETRIG,
        Params.PATCH_SWING.id to SWING,
        Params.PATCH_SCATTER.id to SCATTER,
        Params.PATCH_ROOT.id to ROOT,
        Params.PATCH_SCALE.id to SCALE,
        NoteParams.EUCLID_PULSES.id to PULSES,
        NoteParams.EUCLID_ROTATION.id to ROTATE,
        NoteParams.TURING_LENGTH.id to COUNT,
        NoteParams.WALK_POINTS.id to POINTS,
        NoteParams.DYN_VELOCITY_MIN.id to VELOCITY,
        NoteParams.DYN_VELOCITY_MAX.id to VELOCITY
    )

    /**
     * The picture for [id], or null where the value's own text is the picture: a condition
     * (`3:4`), a tempo, a speed.
     */
    operator fun get(id: ParamId): Glyph? = byId[id] ?: Params[id]?.let { spec ->
        when (val d = spec.domain) {
            is Domain.Choice -> null
            is Domain.Continuous -> if (d.min < 0f) BIPOLAR else AMOUNT
            is Domain.Log -> AMOUNT
            is Domain.Whole -> when {
                d.first < 0 -> BIPOLAR
                d.last - d.first <= 16 -> COUNT
                else -> AMOUNT
            }
        }
    }

    /** Parameters whose number is the picture, so they need no glyph. */
    val textOnly: Set<ParamId> = setOf(Params.STEP_CONDITION.id, Params.PATCH_BPM.id, Params.PATCH_SPEED.id)
}
