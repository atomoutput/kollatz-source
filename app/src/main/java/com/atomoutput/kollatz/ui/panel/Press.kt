package com.atomoutput.kollatz.ui.panel

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp

/** A holder that layout writes and a gesture reads, without recomposing anything. */
private class CoordsHolder { var coords: LayoutCoordinates? = null }

/**
 * What a finger does on a control, decided in the first moment and kept until it lifts:
 *
 * - **Lifts without moving:** a tap.
 * - **Moves past the touch slop:** a drag, reported as the distance travelled upward from where
 *   it crossed the slop, so the value never jumps when the drag begins. Only when [onDrag] is
 *   given. On a key that does not drag it is still a tap if the finger lifts on the key, as a
 *   platform button counts one, and only sliding off cancels. A thumb's quick jab easily moves
 *   its point of contact past the slop (about a millimetre) between landing and lifting, and
 *   those taps used to vanish without a sign. Having moved, it no longer opens the hold ring.
 * - **Stays still for the long-press time:** the hold ring opens with [actions] under the finger,
 *   and the same finger chooses one.
 *
 * @param key restarts the gesture when it changes, as for `pointerInput`.
 */
internal fun Modifier.panelPress(
    key: Any?,
    actions: () -> List<RingAction>,
    onDown: () -> Unit = {},
    onTap: () -> Unit = {},
    onDrag: ((upwardPx: Float) -> Unit)? = null,
    onDragEnd: () -> Unit = {}
): Modifier = composed {
    val host = LocalActionRing.current
    val haptics = LocalHapticFeedback.current
    val holder = remember { CoordsHolder() }
    val latestActions by rememberUpdatedState(actions)
    val latestDown by rememberUpdatedState(onDown)
    val latestTap by rememberUpdatedState(onTap)
    val latestDrag by rememberUpdatedState(onDrag)
    val latestDragEnd by rememberUpdatedState(onDragEnd)
    val draggable = onDrag != null

    onGloballyPositioned { holder.coords = it }.pointerInput(key, draggable) {
        val deadZone = 24.dp.toPx()
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            latestDown()
            val slop = viewConfiguration.touchSlop
            var crossed = down.position
            val outcome = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                firstMove(down.id, down.position, slop, draggable) { crossed = it }
            } ?: HELD

            when (outcome) {
                LIFTED -> latestTap()
                WANDERED -> if (liftsOnKey(down.id, crossed, slop)) latestTap()
                DRAGGED -> {
                    while (true) {
                        val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) break
                        change.consume()
                        latestDrag?.invoke(crossed.y - change.position.y)
                    }
                    latestDragEnd()
                }
                HELD -> {
                    val list = latestActions()
                    val coords = holder.coords
                    if (list.isEmpty() || coords == null) {
                        // Nothing to offer: a long press is a slow tap.
                        while (true) {
                            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
                            if (!change.pressed) { latestTap(); return@awaitEachGesture }
                        }
                        @Suppress("UNREACHABLE_CODE")
                        return@awaitEachGesture
                    }
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    host.open(coords, down.position, list)
                    var last: Int? = null
                    while (true) {
                        val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id }
                        if (change == null) { host.cancel(); break }
                        change.consume()
                        if (!change.pressed) { host.release(); break }
                        host.move(coords, change.position, deadZone)
                        val chosen = host.open?.chosen
                        if (chosen != null && chosen != last) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        last = chosen
                    }
                }
                else -> Unit
            }
        }
    }
}

internal const val HELD = 0
internal const val LIFTED = 1
internal const val DRAGGED = 2
internal const val LEFT = 3
internal const val WANDERED = 4

/**
 * Waits for the finger [id] to lift or move past [slop] from [start]: [LIFTED], [DRAGGED] (after
 * telling [crossed] where) on a control that drags, [WANDERED] on one that does not, or [LEFT]
 * when the touch was taken by something above or the pointer went away.
 */
internal suspend fun AwaitPointerEventScope.firstMove(
    id: PointerId, start: Offset, slop: Float, draggable: Boolean, crossed: (Offset) -> Unit
): Int {
    while (true) {
        val change = awaitPointerEvent().changes.firstOrNull { it.id == id } ?: return LEFT
        // Taken by something above, such as a pinch on the ring: no longer this gesture's.
        if (change.isConsumed) return LEFT
        if (!change.pressed) return LIFTED
        if ((change.position - start).getDistance() > slop) {
            crossed(change.position)
            return if (draggable) DRAGGED else WANDERED
        }
    }
}

/**
 * After the finger [id] has [WANDERED] on a key, crossing the slop at [crossed]: true if it lifts
 * still on the key, within [margin] of its edges; false as soon as it slides off (the move that
 * crossed the slop included), or the touch is taken by something above.
 */
internal suspend fun AwaitPointerEventScope.liftsOnKey(id: PointerId, crossed: Offset, margin: Float): Boolean {
    fun onKey(p: Offset) =
        p.x >= -margin && p.y >= -margin && p.x <= size.width + margin && p.y <= size.height + margin
    if (!onKey(crossed)) return false
    while (true) {
        val change = awaitPointerEvent().changes.firstOrNull { it.id == id } ?: return false
        if (change.isConsumed || !onKey(change.position)) return false
        if (!change.pressed) return true
    }
}
