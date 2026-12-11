package com.atomoutput.kollatz.viewmodel

import com.atomoutput.kollatz.logic.GridLens
import com.atomoutput.kollatz.logic.RollGeometry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The piano roll inspector's tabs, in the order they are shown. */
enum class RollTab { NOTE, STEP, EDIT, VIEW }

/**
 * Where the user is standing in the piano roll: what is selected and how it is being looked at.
 *
 * Kept here rather than in the roll's composition for the same reason as [SequenceSession]: a
 * selection and a choice of view should survive a rotation, a trip to another workspace and
 * back, and the roll closing and opening again. Not part of the project and never saved.
 */
class RollSession {

    private val _selection = MutableStateFlow<Set<Pair<Int, Int>>>(emptySet())

    /** The notes selected on the focused track, keyed `(step, pitch)`. */
    val selection: StateFlow<Set<Pair<Int, Int>>> = _selection.asStateFlow()

    private val _tab = MutableStateFlow(RollTab.NOTE)
    val tab: StateFlow<RollTab> = _tab.asStateFlow()

    private val _detent = MutableStateFlow(InspectorDetent.PEEK)
    val detent: StateFlow<InspectorDetent> = _detent.asStateFlow()

    private val _fold = MutableStateFlow(false)

    /** Whether only the scale's pitches are shown. */
    val fold: StateFlow<Boolean> = _fold.asStateFlow()

    private val _snap = MutableStateFlow(RollGeometry.Snap.STEP)

    /** The grid drawn, moved and resized notes land on. */
    val snap: StateFlow<RollGeometry.Snap> = _snap.asStateFlow()

    private val _ghost = MutableStateFlow(-1)

    /** Another track whose notes are drawn faintly behind this one's, or -1 for none. */
    val ghost: StateFlow<Int> = _ghost.asStateFlow()

    private val _follow = MutableStateFlow(true)

    /** Whether the roll scrolls to keep the playhead in view while playing. */
    val follow: StateFlow<Boolean> = _follow.asStateFlow()

    private val _audition = MutableStateFlow(true)

    /** Whether a note sounds when it is placed, moved to a new pitch, or its key is tapped. */
    val audition: StateFlow<Boolean> = _audition.asStateFlow()

    private val _lane = MutableStateFlow<GridLens?>(GridLens.VELOCITY)

    /** The value drawn in the lane under the roll, or null to hide it. */
    val lane: StateFlow<GridLens?> = _lane.asStateFlow()

    fun select(notes: Set<Pair<Int, Int>>) {
        _selection.value = notes
        if (notes.isNotEmpty() && _detent.value == InspectorDetent.PEEK) _detent.value = InspectorDetent.HALF
    }

    fun clearSelection() {
        _selection.value = emptySet()
    }

    fun showTab(tab: RollTab) {
        _tab.value = tab
        if (_detent.value == InspectorDetent.PEEK) _detent.value = InspectorDetent.HALF
    }

    fun setDetent(detent: InspectorDetent) {
        _detent.value = detent
    }

    fun setLane(lens: GridLens?) {
        _lane.value = lens
    }
}
