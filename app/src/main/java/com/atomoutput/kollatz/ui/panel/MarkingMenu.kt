package com.atomoutput.kollatz.ui.panel

import androidx.compose.runtime.Immutable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import com.atomoutput.kollatz.data.SequencerStep
import com.atomoutput.kollatz.data.StepCondition
import com.atomoutput.kollatz.data.Track
import com.atomoutput.kollatz.logic.GridLens
import com.atomoutput.kollatz.logic.LockTarget
import com.atomoutput.kollatz.logic.StepLens
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * A step's six most-edited values around the finger that held it.
 *
 * Hold a step and the ring opens under the finger; flick towards a value and it is chosen;
 * slide up or down to set it; lift to keep it. One gesture, nothing opened or closed, and the
 * grid never moves — the inspector is still there for everything else, and for anyone who would
 * rather not learn directions. Once learned, the ring is not even looked at: a flick up-and-drag
 * is velocity the way a keyboard shortcut is a command.
 */
object MarkingMenu {

    /** Clockwise from straight up, one lens per sixty degrees. */
    val SECTORS: List<GridLens> = listOf(
        GridLens.VELOCITY,
        GridLens.CHANCE,
        GridLens.RETRIG,
        GridLens.TIMING,
        GridLens.CONDITION,
        GridLens.LOCK
    )

    /**
     * Which sector a finger [dx], [dy] from the centre has moved into, or null while it is
     * still inside the [deadZone]. Screen coordinates: y grows downwards.
     */
    fun sectorAt(dx: Float, dy: Float, deadZone: Float): Int? {
        if (hypot(dx, dy) < deadZone) return null
        // Angle clockwise from straight up, 0..360.
        val deg = (Math.toDegrees(atan2(dx.toDouble(), -dy.toDouble())) + 360.0) % 360.0
        return (((deg + 30.0) % 360.0) / 60.0).toInt()
    }

    /**
     * The fraction of a row's height [lens] would draw [step] at — where a slide starts from,
     * so choosing a value does not jump it.
     */
    fun startFraction(lens: GridLens, step: SequencerStep, track: Track, lock: LockTarget?): Float =
        when (lens) {
            // Timing is bipolar: the lens value is -1..1, the stroke fraction 0..1 with 0.5 on the grid.
            GridLens.TIMING -> 0.5f + (StepLens.value(lens, step, track, lock) ?: 0f) / 2f
            else -> StepLens.value(lens, step, track, lock) ?: 0f
        }

    /** The condition a slide of [notches] from [start] lands on, stepping through the lens's cycle. */
    fun conditionAfter(start: StepCondition, notches: Int): StepCondition {
        val cycle = StepLens.conditionCycle
        val i = cycle.indexOf(start).coerceAtLeast(0)
        return cycle[(i + notches).mod(cycle.size)]
    }
}

/** What the ring shows while it is open. Positions are in the grid's coordinates. */
@Immutable
data class MarkingMenuState(
    val center: Offset,
    val sector: Int?,
    val disabled: Set<Int>,
    val readout: String
)

/** A unit for turning a slide into a value: the whole range is this far. */
internal val MENU_RANGE = 180.dp

/** Travel per condition step when sliding in the Condition sector. */
internal val MENU_NOTCH = 28.dp
