package com.atomoutput.kollatz.ui.panel

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.atomoutput.kollatz.R
import com.atomoutput.kollatz.data.EchoSettings
import com.atomoutput.kollatz.data.SpaceSettings
import kotlin.math.pow

/**
 * The pictures above the send faders on mix mode's space and echo pages: each effect drawn from
 * its own settings, so a turned knob is seen as well as heard (the look's "pictures for values").
 * Hairlines on the ground in ink, as everything in the frame is; an effect belongs to no track, so
 * it takes no track's hue.
 */
internal object FxPictures {

    /** How much time both pictures span, in seconds: the echo's longest time. */
    const val ECHO_WINDOW = 2f

    /** The space's window: long enough that the default tail is half of it. */
    const val SPACE_WINDOW = 5f

    /** One repeat of the echo: when, on which side (-1 left, 1 right, 0 both), and how loud, 0..1. */
    data class Tap(val seconds: Float, val side: Int, val height: Float)

    /**
     * The echo's repeats of one hit at the start, as it routes them: every side at once in mono and
     * stereo, alternating in ping-pong, the right later by the spread. Until they fall below a
     * hundredth or leave the window; frozen, they never fall.
     */
    fun echoTaps(echo: EchoSettings, bpm: Float, window: Float = ECHO_WINDOW): List<Tap> {
        val t = echo.seconds(bpm)
        val spread = echo.spread * EchoSettings.MAX_SPREAD_MS / 1000f
        val gain = if (echo.freeze) 1f else echo.feedback.coerceIn(0f, 1f)
        val taps = ArrayList<Tap>()
        var height = 1f
        var left = 0f
        var right = 0f
        for (n in 1..64) {
            if (height < 0.01f) break
            when (echo.mode) {
                2 -> {
                    // Ping-pong: the left hears the send, then the sides take turns.
                    if (n % 2 == 1) { left = (if (n == 1) 0f else right) + t; if (left > window) break; taps += Tap(left, -1, height) }
                    else { right = left + t + spread; if (right > window) break; taps += Tap(right, 1, height) }
                }
                else -> {
                    left += t
                    right += t + spread
                    if (left > window) break
                    if (spread == 0f) taps += Tap(left, 0, height)
                    else {
                        taps += Tap(left, -1, height)
                        if (right <= window) taps += Tap(right, 1, height)
                    }
                }
            }
            height *= gain
        }
        return taps
    }

    /**
     * The space's tail at [seconds] after a hit, 0..1, on a decibel scale so it reads as the straight
     * line a T60 is: full at the end of the pre-delay, nothing at the decay time. Frozen, it holds.
     */
    fun spaceLevel(space: SpaceSettings, seconds: Float): Float {
        val start = space.predelayMs / 1000f
        if (seconds < start) return 0f
        if (space.freeze) return 0.85f
        return (1f - (seconds - start) / space.decaySeconds).coerceIn(0f, 1f)
    }
}

/**
 * The echo as a row of repeats: a hairline at the hit, then a bar at each repeat, the left above the
 * centre and the right below, as tall as it is loud. The beat grid behind them shows what a synced
 * time divides; smear widens each repeat more than the last, and a frozen loop stands at full height.
 */
@Composable
internal fun EchoPicture(echo: EchoSettings, bpm: Float, modifier: Modifier = Modifier) {
    val taps = FxPictures.echoTaps(echo, bpm)
    val description = stringResource(R.string.fx_echo_picture, taps.size)
    Canvas(modifier.semantics { contentDescription = description }) {
        val hair = 1.dp.toPx()
        val w = size.width
        val mid = size.height / 2f
        val half = mid - hair
        fun x(seconds: Float) = seconds / FxPictures.ECHO_WINDOW * w
        // The beat, where it is wide enough apart to read.
        val beat = 60f / (if (bpm > 0f) bpm else 120f)
        if (x(beat) > 6.dp.toPx()) {
            var b = beat
            while (b < FxPictures.ECHO_WINDOW) {
                drawRect(Panel.Hairline, Offset(x(b), 0f), Size(hair, size.height))
                b += beat
            }
        }
        drawRect(Panel.Hairline, Offset(0f, mid), Size(w, hair))
        drawRect(Panel.Secondary, Offset(0f, 0f), Size(hair * 2, size.height))
        taps.forEachIndexed { i, tap ->
            val bw = hair * 2 + echo.smear * (i + 1) * 2.dp.toPx()
            val h = half * tap.height
            val left = (x(tap.seconds) - bw / 2).coerceIn(0f, w - bw)
            if (tap.side <= 0) drawRect(Panel.Ink, Offset(left, mid - h), Size(bw, h))
            if (tap.side >= 0) drawRect(Panel.Ink, Offset(left, mid + hair), Size(bw, h))
        }
    }
}

/**
 * The space as its tail: a raster of hairlines, one every few milliseconds, mirrored about the
 * centre, falling in a straight line to nothing at the decay time after the pre-delay's gap. Size
 * spaces the first of them out, diffusion evens them, and freeze holds the field level.
 */
@Composable
internal fun SpacePicture(space: SpaceSettings, modifier: Modifier = Modifier) {
    val description = stringResource(R.string.fx_space_picture, space.decaySeconds)
    Canvas(modifier.semantics { contentDescription = description }) {
        val hair = 1.dp.toPx()
        val w = size.width
        val mid = size.height / 2f
        val half = mid - hair
        val lines = (w / (3.dp.toPx())).toInt().coerceAtLeast(16)
        // One second a hairline along the floor, as the echo's beat is.
        for (s in 1 until FxPictures.SPACE_WINDOW.toInt()) {
            drawRect(Panel.Hairline, Offset(s / FxPictures.SPACE_WINDOW * w, 0f), Size(hair, size.height))
        }
        drawRect(Panel.Hairline, Offset(0f, mid), Size(w, hair))
        drawRect(Panel.Secondary, Offset(0f, 0f), Size(hair * 2, size.height))
        val early = 0.08f * space.size
        for (i in 0 until lines) {
            val t = (i + 0.5f) / lines * FxPictures.SPACE_WINDOW
            val level = FxPictures.spaceLevel(space, t)
            if (level <= 0f) continue
            // A fixed scatter per line, smoothed by diffusion, and sparser while the tail is young
            // in a big room.
            val scatter = ((i * 2654435761L) ushr 7 and 1023L).toFloat() / 1023f
            val since = t - space.predelayMs / 1000f
            val sparse = if (since < early && scatter > 0.35f + 0.65f * since / early) 0.15f else 1f
            val jitter = 1f - (1f - space.diffusion) * 0.6f * scatter
            val h = half * level * jitter * sparse
            val x = i.toFloat() / lines * w
            drawRect(Panel.Ink, Offset(x, mid - h), Size(hair, h))
            drawRect(Panel.Ink, Offset(x, mid + hair), Size(hair, h * (0.4f + 0.6f * space.width)))
        }
        // Shimmer: the tail climbing, a dotted rise as strong as the shimmer is.
        if (space.shimmer > 0f) {
            val dots = 24
            for (d in 0 until dots) {
                val f = d / (dots - 1f)
                val y = mid - half * f.pow(1.5f) * space.shimmer
                drawRect(Panel.Secondary, Offset(f * w * 0.9f + w * 0.05f, y), Size(hair * 2, hair * 2))
            }
        }
    }
}
