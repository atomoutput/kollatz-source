package com.atomoutput.kollatz.ui.panel

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PointMode
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import kotlin.math.cos
import kotlin.math.sin

/**
 * The strokes every ring is drawn with, shared by the step ring and the lane ring so the two move
 * alike. Angles are degrees clockwise from three o'clock, as Compose draws arcs; the rings start
 * theirs at -90, noon.
 */

/** An arc [width] wide centred on [radius], from [startDeg] round [sweepDeg]. */
internal fun DrawScope.ringArc(c: Offset, color: Color, startDeg: Float, sweepDeg: Float, radius: Float, width: Float) {
    if (width <= 0f || radius <= 0f || sweepDeg <= 0f) return
    drawArc(color, startDeg, sweepDeg, false, Offset(c.x - radius, c.y - radius), Size(radius * 2, radius * 2), style = Stroke(width))
}

/** A whole circle, [width] wide. */
internal fun DrawScope.ringCircle(c: Offset, color: Color, radius: Float, width: Float) {
    if (width <= 0f || radius <= 0f) return
    drawCircle(color, radius, c, style = Stroke(width))
}

/** A line out from the centre at [deg], from radius [from] to [to]. */
internal fun DrawScope.ringRadial(c: Offset, deg: Float, from: Float, to: Float, color: Color, width: Float) {
    val a = Math.toRadians(deg.toDouble())
    val dx = cos(a).toFloat()
    val dy = sin(a).toFloat()
    drawLine(color, Offset(c.x + dx * from, c.y + dy * from), Offset(c.x + dx * to, c.y + dy * to), width)
}

/**
 * The playhead: a line across the band where the loop is now, and behind it, the way it is going,
 * a short trail in a few steps of brightness rather than a gradient, so the scan reads as a raster.
 * [direction] 0 draws no trail: the head jumped there.
 */
internal fun DrawScope.scanner(
    c: Offset, deg: Float, direction: Int, trailDeg: Float,
    inner: Float, outer: Float, overshoot: Float, line: Float, alpha: Float, ink: Color = Panel.Ink
) {
    if (alpha <= 0f) return
    if (direction != 0 && trailDeg > 0f) {
        val each = trailDeg / TRAIL_STEPS
        val mid = (inner + outer) / 2
        for (k in 0 until TRAIL_STEPS) {
            val a = TRAIL_TOP * (1f - k.toFloat() / TRAIL_STEPS) * alpha
            val from = if (direction > 0) deg - (k + 1) * each else deg + k * each
            ringArc(c, ink.copy(alpha = a), from, each, mid, outer - inner)
        }
    }
    ringRadial(c, deg, inner - overshoot, outer + overshoot * 2, ink.copy(alpha = alpha), line)
}

private const val TRAIL_STEPS = 6
private const val TRAIL_TOP = 0.26f

/** The off band's dots: where a stroke that lands erases. [color] turns red while one does. */
internal fun DrawScope.offBandDots(c: Offset, radius: Float, color: Color, dot: Float) {
    val points = ArrayList<Offset>(OFF_DOTS)
    for (k in 0 until OFF_DOTS) {
        val a = Math.toRadians(k * 360.0 / OFF_DOTS)
        points.add(Offset(c.x + radius * cos(a).toFloat(), c.y + radius * sin(a).toFloat()))
    }
    drawPoints(points, PointMode.Points, color, strokeWidth = dot, cap = StrokeCap.Round)
}

private const val OFF_DOTS = 90

/**
 * A hit's ripple: an arc over the struck wedge travelling out from [from], [reach] at most, thinning
 * to nothing as it goes. [e] is how far through it is, 0..1.
 */
internal fun DrawScope.ripple(c: Offset, startDeg: Float, sweepDeg: Float, from: Float, reach: Float, width: Float, hue: Color, e: Float) {
    if (e !in 0f..1f) return
    val r = from + reach * RingMotion.outward(e)
    ringArc(c, androidx.compose.ui.graphics.lerp(Panel.Ink, hue, e), startDeg, sweepDeg, r, width * (1f - e))
}

/**
 * A step's wedge, from [inner] out [depth]: solid for a step that always plays once. A step that
 * plays only by [chance] is a comb, its teeth as wide as the chance, so an unlikely step looks thin
 * and broken; a step that retriggers is split into one band per hit, [rolls] of them, so a roll
 * looks like one. Raster, not tint: the values are seen on every layer without switching to theirs.
 */
internal fun DrawScope.wedge(c: Offset, color: Color, startDeg: Float, sweepDeg: Float, inner: Float, depth: Float, chance: Float, rolls: Int, gap: Float) {
    if (depth <= 0f || sweepDeg <= 0f) return
    val bands = rolls.coerceIn(1, 8).let { n -> if (n > 1 && depth / n < gap * 3) 1 else n }
    val each = (depth - gap * (bands - 1)) / bands
    val teeth = if (chance < 0.995f) COMB_TEETH else 1
    val pitch = sweepDeg / teeth
    val tooth = if (teeth == 1) sweepDeg else pitch * chance.coerceIn(0.12f, 1f)
    for (b in 0 until bands) {
        val r = inner + b * (each + gap) + each / 2
        for (k in 0 until teeth) ringArc(c, color, startDeg + k * pitch + (pitch - tooth) / 2, tooth, r, each)
    }
}

private const val COMB_TEETH = 6

/** The point [radius] out from [c] at [deg]. */
internal fun polar(c: Offset, deg: Float, radius: Float): Offset {
    val a = Math.toRadians(deg.toDouble())
    return Offset(c.x + radius * cos(a).toFloat(), c.y + radius * sin(a).toFloat())
}

/** Draws [label] centred on [at]; [color] overrides its style's, for a flash. */
internal fun DrawScope.centredText(label: TextLayoutResult, at: Offset, color: Color = Color.Unspecified) {
    drawText(label, color = color, topLeft = Offset(at.x - label.size.width / 2f, at.y - label.size.height / 2f))
}

/**
 * Text the ring draws on every frame, measured once: measuring sixteen step numbers sixty times a
 * second is most of a frame's work on a slow phone.
 */
internal class LabelCache(private val measurer: TextMeasurer) {
    private val cache = HashMap<Pair<String, TextStyle>, TextLayoutResult>()

    fun get(text: String, style: TextStyle): TextLayoutResult {
        if (cache.size > 512) cache.clear()
        return cache.getOrPut(text to style) { measurer.measure(text, style) }
    }
}

@Composable
internal fun rememberLabelCache(): LabelCache {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    return remember(measurer, density) { LabelCache(measurer) }
}

/** The step numbers round a ring: two digits, made once. */
internal val STEP_NUMBERS: List<String> = List(64) { "%02d".format(it + 1) }
