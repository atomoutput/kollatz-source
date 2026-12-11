package com.atomoutput.kollatz.ui.panel

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** One action on a hold ring: its word, and what it does when the finger lifts on it. */
@Immutable
class RingAction(val word: String, val destructive: Boolean = false, val run: () -> Unit)

/**
 * The one hidden gesture: hold anything and a ring of its actions opens under the finger.
 * Slide toward one and lift to run it; lift in the middle to run nothing.
 *
 * A control drives the ring through its own pointer input, which keeps receiving the finger
 * after the ring opens, so the ring itself takes no touches. The frame draws it over
 * everything, in the frame's coordinates.
 */
@Stable
class ActionRingHost {
    /** The frame's own layout, which [open] maps a control's positions into. */
    var frame: LayoutCoordinates? = null

    var open: Open? by mutableStateOf(null)
        private set

    @Immutable
    data class Open(val center: Offset, val actions: List<RingAction>, val chosen: Int?)

    /** Opens [actions] at [position] in [from]'s coordinates. */
    fun open(from: LayoutCoordinates, position: Offset, actions: List<RingAction>) {
        if (actions.isEmpty()) return
        val at = frame?.takeIf { it.isAttached && from.isAttached }?.localPositionOf(from, position) ?: position
        open = Open(at, actions, null)
    }

    /** The finger is at [position] in [from]'s coordinates; [deadZone] in px. */
    fun move(from: LayoutCoordinates, position: Offset, deadZone: Float) {
        val current = open ?: return
        val at = frame?.takeIf { it.isAttached && from.isAttached }?.localPositionOf(from, position) ?: position
        open = current.copy(chosen = sectorAt(at - current.center, current.actions.size, deadZone))
    }

    /** The finger lifted: run what it was on, and close. */
    fun release() {
        val current = open ?: return
        open = null
        current.chosen?.let { current.actions.getOrNull(it)?.run?.invoke() }
    }

    fun cancel() { open = null }

    companion object {
        /**
         * Which of [count] sectors, clockwise from straight up, a finger [delta] from the centre
         * is in; null inside the [deadZone].
         */
        fun sectorAt(delta: Offset, count: Int, deadZone: Float): Int? {
            if (count <= 0 || hypot(delta.x, delta.y) < deadZone) return null
            val degrees = (Math.toDegrees(atan2(delta.x.toDouble(), -delta.y.toDouble())) + 360.0) % 360.0
            val width = 360.0 / count
            return (((degrees + width / 2) % 360.0) / width).toInt() % count
        }
    }
}

val LocalActionRing = staticCompositionLocalOf { ActionRingHost() }

/** Draws the open ring, if any. Takes no touches. */
@Composable
fun ActionRingOverlay(host: ActionRingHost, modifier: Modifier = Modifier) {
    val open = host.open ?: return
    val measurer = rememberTextMeasurer()
    Canvas(modifier.fillMaxSize()) {
        val outer = 84.dp.toPx()
        val inner = 26.dp.toPx()
        val c = Offset(
            open.center.x.coerceIn(outer, (size.width - outer).coerceAtLeast(outer)),
            open.center.y.coerceIn(outer, (size.height - outer).coerceAtLeast(outer))
        )
        val n = open.actions.size
        val sweep = 360f / n
        drawCircle(Panel.Ground, outer + 2.dp.toPx(), c)
        open.actions.forEachIndexed { k, action ->
            val start = -90f - sweep / 2 + k * sweep
            val chosen = open.chosen == k
            val path = Path().apply {
                arcTo(Rect(c - Offset(outer, outer), Size(outer * 2, outer * 2)), start, sweep, true)
                arcTo(Rect(c - Offset(inner, inner), Size(inner * 2, inner * 2)), start + sweep, -sweep, false)
                close()
            }
            if (chosen) drawPath(path, if (action.destructive) Panel.Signal else Panel.Ink)
            drawPath(path, Panel.Hairline, style = Stroke(1.dp.toPx()))
            val mid = Math.toRadians((start + sweep / 2).toDouble())
            val r = (outer + inner) / 2
            val text = measurer.measure(action.word, Panel.Small.copy(color = if (chosen) Panel.Ground else Panel.Ink))
            drawText(text, topLeft = Offset(
                c.x + (r * cos(mid)).toFloat() - text.size.width / 2f,
                c.y + (r * sin(mid)).toFloat() - text.size.height / 2f
            ))
        }
    }
}
