package com.atomoutput.kollatz.viewmodel

import com.atomoutput.kollatz.logic.GridLens
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The inspector's tabs, in the order they are shown. */
enum class InspectorTab(val label: String) {
    STEP("Step"),
    PATTERN("Pattern"),
    TIMING("Timing"),
    MOD("Mod"),
    SOUND("Sound"),
    BREED("Breed")
}

/**
 * How much of a narrow window the inspector takes.
 *
 * At [FULL] the grid does not scroll away — it shrinks into a mini-map, so the pattern being
 * edited stays in view whatever the inspector is showing.
 */
enum class InspectorDetent {
    PEEK, HALF, FULL;

    fun next(): InspectorDetent = entries[(ordinal + 1) % entries.size]
}

/** What a tap on a step does in the Trig lens. */
enum class StepMode { DRAW, SELECT }

/**
 * Where the user is standing in the Sequence workspace.
 *
 * The same kind of state as [SequencerViewModel.focusedTrack], and kept beside it for the
 * same reason: it has to survive the workspace leaving composition, a row scrolling out of a
 * list, and a rotation. The old track rows kept all of this in `remember`, so scrolling a row
 * away and back closed its step editor and collapsed its sections. Not part of the project and
 * never saved — it is where the user is, not what the music is.
 */
class SequenceSession {

    private val _selectedStep = MutableStateFlow(-1)

    /** The step the inspector's Step tab is editing on the focused track, or -1 for none. */
    val selectedStep: StateFlow<Int> = _selectedStep.asStateFlow()

    private val _tab = MutableStateFlow(InspectorTab.PATTERN)
    val tab: StateFlow<InspectorTab> = _tab.asStateFlow()

    private val _detent = MutableStateFlow(InspectorDetent.PEEK)
    val detent: StateFlow<InspectorDetent> = _detent.asStateFlow()

    private val _lens = MutableStateFlow(GridLens.TRIG)
    val lens: StateFlow<GridLens> = _lens.asStateFlow()

    private val _mode = MutableStateFlow(StepMode.DRAW)
    val mode: StateFlow<StepMode> = _mode.asStateFlow()

    private val _lockKey = MutableStateFlow<String?>(null)

    /**
     * Which lock the Lock lens draws, by [com.atomoutput.kollatz.logic.LockTarget.key]: a name,
     * not a place in the list, because the list moves under it (a machine changes the voice's
     * controls; a slider is added). Null, or a key the track does not offer, draws its first.
     */
    val lockKey: StateFlow<String?> = _lockKey.asStateFlow()

    private val _zoom = MutableStateFlow(8)

    /** How many steps the grid shows across: 4, 8, 16, 32 or 64. */
    val zoom: StateFlow<Int> = _zoom.asStateFlow()

    private val _page = MutableStateFlow(0)

    /** Which window of [zoom] steps the grid shows. */
    val page: StateFlow<Int> = _page.asStateFlow()

    private val _orbit = MutableStateFlow(true)

    /** Whether the grid shows its tracks as concentric rings instead of rows. */
    val orbit: StateFlow<Boolean> = _orbit.asStateFlow()

    fun selectStep(step: Int) {
        _selectedStep.value = step.coerceAtLeast(-1)
    }

    /** A tab asked for while the inspector is only peeking is a request to see it. */
    fun showTab(tab: InspectorTab) {
        _tab.value = tab
        if (_detent.value == InspectorDetent.PEEK) _detent.value = InspectorDetent.HALF
    }

    fun setDetent(detent: InspectorDetent) {
        _detent.value = detent
    }

    fun setLens(lens: GridLens) {
        _lens.value = lens
    }

    /** The ring draws [key]'s lock: touched on the step page, or stepped to on the full ring. */
    fun showLock(key: String) {
        _lockKey.value = key
        _lens.value = GridLens.LOCK
    }

    /** The lock after [current] in [targets], round to the first. */
    fun nextLock(targets: List<com.atomoutput.kollatz.logic.LockTarget>, current: com.atomoutput.kollatz.logic.LockTarget?) {
        if (targets.isEmpty()) return
        val at = targets.indexOfFirst { it.key == current?.key }
        _lockKey.value = targets[(at + 1).mod(targets.size)].key
    }

    fun setMode(mode: StepMode) {
        _mode.value = mode
    }

    private var initialZoomConfigured = false

    fun setZoom(steps: Int) {
        initialZoomConfigured = true
        val z = ZOOMS.firstOrNull { it >= steps } ?: ZOOMS.last()
        if (z == _zoom.value) return
        // Keep the first visible step visible: zooming is looking wider, not moving elsewhere.
        val first = _page.value * _zoom.value
        _zoom.value = z
        _page.value = first / z
    }

    fun setPage(page: Int, pageCount: Int) {
        _page.value = page.coerceIn(0, (pageCount - 1).coerceAtLeast(0))
    }

    companion object {
        val ZOOMS = listOf(4, 8, 16, 32, 64)
    }
}
