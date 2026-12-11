package com.atomoutput.kollatz.viewmodel

import android.content.SharedPreferences
import androidx.core.content.edit
import com.atomoutput.kollatz.param.ParamAddress
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** The frame's four modes, in the order of their keys. */
enum class PanelMode(val word: String) {
    PATTERN("pattern"), SOUND("sound"), MIX("mix"), PLAY("play"),

    /** Reached from the ⋮ menu, not a mode key; tapping any mode key leaves it. */
    SETUP("setup"),

    /** The project and the library, also from the ⋮ menu. */
    PROJECT("project");

    companion object {
        /** The four with keys of their own. */
        val keyed: List<PanelMode> = listOf(PATTERN, SOUND, MIX, PLAY)
    }
}

/**
 * Where the user is standing in the frame: mode, page, the last thing touched.
 *
 * Like [SequenceSession], this is not part of the project and is never saved with it. Two
 * things are kept across launches because they are preferences rather than position: whether
 * the legend is on, and whether the ring fills the screen.
 */
class PanelSession(private val prefs: SharedPreferences?) {

    private val _legend = MutableStateFlow(prefs?.getBoolean(KEY_LEGEND, true) ?: true)

    /** Whether every cell carries its name. On for a new install; then as the user leaves it. */
    val legend: StateFlow<Boolean> = _legend.asStateFlow()

    fun toggleLegend() {
        val on = !_legend.value
        _legend.value = on
        prefs?.edit { putBoolean(KEY_LEGEND, on) }
    }

    private val _full = MutableStateFlow(prefs?.getBoolean(KEY_FULL, false) ?: false)

    /**
     * Whether the ring fills the screen: the frame's bank, pages and modes put away, and in their
     * place what playing and fast edits need (see `ui/panel/FullRing.kt`). A way of working rather
     * than a place, so it is kept across launches like the legend.
     */
    val full: StateFlow<Boolean> = _full.asStateFlow()

    /** Fill the screen with the ring, or give the frame back. Filling it is in pattern mode. */
    fun setFull(on: Boolean) {
        if (on) setMode(PanelMode.PATTERN)
        if (_full.value == on) return
        _full.value = on
        _touched.value = null
        prefs?.edit { putBoolean(KEY_FULL, on) }
    }

    private val _mode = MutableStateFlow(PanelMode.PATTERN)
    val mode: StateFlow<PanelMode> = _mode.asStateFlow()

    private val _pages = MutableStateFlow(mapOf(PanelMode.PATTERN to "loop"))

    /** The page each mode was last left on, by its key's word. */
    val pages: StateFlow<Map<PanelMode, String>> = _pages.asStateFlow()

    private val _head = MutableStateFlow(0)

    /** Which of the focused track's four playheads the heads page edits. */
    val head: StateFlow<Int> = _head.asStateFlow()

    fun setHead(index: Int) { _head.value = index.coerceIn(0, 3) }

    private val _lane = MutableStateFlow(0)

    /** Which of the focused track's lanes the lanes page edits, and the ring shows while it is open. */
    val lane: StateFlow<Int> = _lane.asStateFlow()

    fun setLane(index: Int) { _lane.value = index.coerceIn(0, 3); _pick.value = null }

    private val _pick = MutableStateFlow<Pick?>(null)

    /**
     * What the target map in the display is choosing a target for, while it is open: a lane's or an
     * LFO's. Any move elsewhere in the frame closes it, as it puts away the readout's last touch.
     */
    val pick: StateFlow<Pick?> = _pick.asStateFlow()

    /** Open the target map for [what], or close it with null. */
    fun pick(what: Pick?) { _pick.value = what }

    private val _trig = MutableStateFlow(0)

    /** Which trigger lane the trigs page edits and the ring shows: skip, accent, gate or slide, by ordinal. */
    val trig: StateFlow<Int> = _trig.asStateFlow()

    fun setTrig(index: Int) { _trig.value = index.coerceIn(0, com.atomoutput.kollatz.data.TriggerLaneType.entries.size - 1) }

    private val _trackBank = MutableStateFlow(0)

    /** Which eight tracks the track keys show, when a project has more than eight. */
    val trackBank: StateFlow<Int> = _trackBank.asStateFlow()

    fun setTrackBank(bank: Int) { _trackBank.value = bank.coerceIn(0, 1) }

    private val _lfo = MutableStateFlow(0)

    /** Which of the focused track's LFOs the lfo page edits. */
    val lfo: StateFlow<Int> = _lfo.asStateFlow()

    fun setLfo(index: Int) { _lfo.value = index.coerceIn(0, 7); _pick.value = null }

    private val _sceneBank = MutableStateFlow(0)

    /** Which sixteen scenes the scenes page shows: four banks. */
    val sceneBank: StateFlow<Int> = _sceneBank.asStateFlow()

    fun setSceneBank(bank: Int) { _sceneBank.value = bank.coerceIn(0, 3) }

    private val _rule = MutableStateFlow(0)

    /** Which conditional rule the rules page edits, by its place in the list. */
    val rule: StateFlow<Int> = _rule.asStateFlow()

    fun setRule(index: Int) { _rule.value = index.coerceAtLeast(0) }

    private val _slider = MutableStateFlow(0)

    /** Which of the focused track's CC sliders the sliders page sets up, by its place in the list. */
    val slider: StateFlow<Int> = _slider.asStateFlow()

    fun setSlider(index: Int) { _slider.value = index.coerceIn(0, 15) }

    private val _mapping = MutableStateFlow(0)

    /** Which of the XY pad's CC mappings the xy page edits, by its place in the list. */
    val mapping: StateFlow<Int> = _mapping.asStateFlow()

    fun setMapping(index: Int) { _mapping.value = index.coerceIn(0, 7) }

    private val _rollOctave = MutableStateFlow(4)

    /** The octave the roll shows: 4 is C4 to B4, MIDI 60 to 71; -1 to 8 reach MIDI 0 to 119, as before. */
    val rollOctave: StateFlow<Int> = _rollOctave.asStateFlow()

    fun setRollOctave(octave: Int) { _rollOctave.value = octave.coerceIn(-1, 8) }

    private val _rollPage = MutableStateFlow(0)

    /** Which sixteen steps the roll shows. */
    val rollPage: StateFlow<Int> = _rollPage.asStateFlow()

    /** The roll's page. The ring has none: it is always the whole loop. */
    fun setRollPage(page: Int) { _rollPage.value = page.coerceAtLeast(0) }

    private val _rollNote = MutableStateFlow<Pair<Int, Int>?>(null)

    /** The note the roll page's bank edits, as (step, pitch); null for none. */
    val rollNote: StateFlow<Pair<Int, Int>?> = _rollNote.asStateFlow()

    fun setRollNote(note: Pair<Int, Int>?) { _rollNote.value = note }

    private val _libraryRow = MutableStateFlow(-1)

    /** The row chosen in the library's list, by its place in the list; -1 for none. */
    val libraryRow: StateFlow<Int> = _libraryRow.asStateFlow()

    fun setLibraryRow(row: Int) { _libraryRow.value = row }

    private val _libraryPage = MutableStateFlow(0)

    /** Which eight rows of the library's list the display shows. */
    val libraryPage: StateFlow<Int> = _libraryPage.asStateFlow()

    fun setLibraryPage(page: Int) { _libraryPage.value = page.coerceAtLeast(0) }

    private val _subPages = MutableStateFlow(emptyMap<String, Int>())

    /** Which numbered sub-page each page key is on, by the key's word. */
    val subPages: StateFlow<Map<String, Int>> = _subPages.asStateFlow()

    fun setSubPage(page: String, index: Int) {
        _subPages.update { it + (page to index) }
        // A different bank: what was touched last is no longer in view, so the readout names
        // where the user now stands rather than a control they cannot see.
        _touched.value = null
        _pick.value = null
    }

    private val _tempo = MutableStateFlow(false)

    /** Whether the bank shows the tempo page, until a page key or mode key is pressed. */
    val tempo: StateFlow<Boolean> = _tempo.asStateFlow()

    private val _touched = MutableStateFlow<ParamAddress?>(null)

    /** What the readout row names: the parameter touched last. */
    val touched: StateFlow<ParamAddress?> = _touched.asStateFlow()

    /** The mode with a key the user was last in, for leaving setup or the project. */
    private var lastKeyed = PanelMode.PATTERN

    fun setMode(mode: PanelMode) {
        if (_mode.value != mode) { _touched.value = null; _pick.value = null }
        if (_mode.value in PanelMode.keyed) lastKeyed = _mode.value
        _mode.value = mode
        _tempo.value = false
    }

    /**
     * Back: leave setup or the project for the mode the user came from, or put the tempo page
     * away. False when there is nowhere to go back to inside the frame.
     */
    fun back(): Boolean = when {
        _pick.value != null -> { _pick.value = null; true }
        _tempo.value -> { _tempo.value = false; true }
        _mode.value !in PanelMode.keyed -> { setMode(lastKeyed); true }
        else -> false
    }

    fun setPage(mode: PanelMode, page: String) {
        if (mode == PanelMode.PROJECT && _pages.value[mode] != page) { _libraryRow.value = -1; _libraryPage.value = 0 }
        if (_pages.value[mode] != page) { _touched.value = null; _pick.value = null }
        _pages.update { it + (mode to page) }
        _tempo.value = false
    }

    fun toggleTempo() { _tempo.update { !it }; _pick.value = null }

    fun touch(address: ParamAddress) { _touched.value = address }

    companion object {
        /** Steps the roll shows at once: a page. */
        const val ROLL_PAGE = 16

        private const val KEY_LEGEND = "frame.legend"
        private const val KEY_FULL = "frame.fullRing"
    }
}

/**
 * What the target map can choose a target for: lane or LFO [index] of the focused track, or the
 * modulator of the voice's part on channel [index] (the mod page's destination).
 */
sealed interface Pick {
    val index: Int
    data class Lane(override val index: Int) : Pick
    data class Lfo(override val index: Int) : Pick
    data class Mod(override val index: Int) : Pick
}
