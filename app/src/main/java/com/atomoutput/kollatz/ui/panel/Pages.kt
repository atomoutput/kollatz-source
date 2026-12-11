package com.atomoutput.kollatz.ui.panel

import androidx.compose.runtime.Immutable
import com.atomoutput.kollatz.data.CompositionEngineType
import com.atomoutput.kollatz.data.TrackRole
import com.atomoutput.kollatz.data.Track
import com.atomoutput.kollatz.logic.PatternSource
import com.atomoutput.kollatz.param.HeadParams
import com.atomoutput.kollatz.param.MidiParams
import com.atomoutput.kollatz.param.MixParams
import com.atomoutput.kollatz.param.PlayParams
import com.atomoutput.kollatz.param.RollParams
import com.atomoutput.kollatz.param.SetupParams
import com.atomoutput.kollatz.param.VoiceParams
import com.atomoutput.kollatz.param.LaneParams
import com.atomoutput.kollatz.param.TrigParams
import com.atomoutput.kollatz.param.VaryParams
import com.atomoutput.kollatz.param.LockParams
import com.atomoutput.kollatz.param.VoiceLockParams
import com.atomoutput.kollatz.param.NoteParams
import com.atomoutput.kollatz.param.ParamId
import com.atomoutput.kollatz.param.ParamSpec
import com.atomoutput.kollatz.param.Params
import com.atomoutput.kollatz.viewmodel.PanelMode

/**
 * One cell of the bank, and how much of it the cell takes.
 *
 * `span` is units wide, 1 to 4, in a bank four units across; `tall` is two rows high.
 */
@Immutable
sealed interface Slot {
    val span: Int
    val tall: Boolean
    val units: Int get() = span * (if (tall) 2 else 1)

    /** A parameter. [segments] lays a choice out with every option visible, one touch each. */
    data class Param(val id: ParamId, override val span: Int = 1, override val tall: Boolean = false, val segments: Boolean = false) : Slot

    /** An action, run by a tap. */
    data class Key(val key: PanelKey, override val span: Int = 1, override val tall: Boolean = false) : Slot

    /** Which one of several the page's other cells edit: a playhead, say. A place, not a value. */
    data class Choose(val chooser: Chooser, override val span: Int = 1, override val tall: Boolean = false) : Slot

    /** Something played, not set: engaged while a finger is on one of its options, released when it lifts. */
    data class Strip(val strip: StripKind, override val span: Int = 4, override val tall: Boolean = false) : Slot
}

/** What a [Slot.Strip] plays, and its options. */
enum class StripKind(val word: String, val options: List<Int>) { BEAT_REPEAT("repeat", listOf(1, 2, 3, 4, 6, 8)) }

/** What a [Slot.Choose] picks between: numbered, or named where [names] are given. */
enum class Chooser(val word: String, val count: Int, val names: List<String>? = null) {
    HEAD("head", 4), LANE("lane", 4), LFO("lfo", 8), SCENE_BANK("bank", 4), MAPPING("map", 8), SLIDER("slider", 16),
    TRIG("trig", 4, com.atomoutput.kollatz.data.TriggerLaneType.entries.map { it.name.lowercase() })
}

fun Slot(spec: ParamSpec, span: Int = 1, tall: Boolean = false, segments: Boolean = false): Slot =
    Slot.Param(spec.id, span, tall, segments)

/** The actions a bank can hold. The frame carries each one out; see `Frame.kt`. */
enum class PanelKey(val word: String, val destructive: Boolean = false) {
    SHIFT_EARLIER("shift"),
    SHIFT_LATER("shift"),
    ROLL("random"),
    CLEAR("clear", destructive = true),
    ACID_GENERATE("generate"),
    LANE_ADD("add"),
    LFO_ADD("add"),
    LFO_REMOVE("remove", destructive = true),
    LANE_REMOVE("remove", destructive = true),
    TRIG_CLEAR("clear", destructive = true),
    OCTAVE_DOWN("octave"),
    OCTAVE_UP("octave"),
    TRANSPOSE_DOWN("down"),
    TRANSPOSE_UP("up"),
    CAPTURE("capture"),
    CHAIN("chain"),
    RETURN("return"),
    MAPPING_ADD("add"),
    SLIDER_ADD("add"),
    SLIDER_NAME("name"),
    SLIDER_REMOVE("remove", destructive = true),
    MAPPING_REMOVE("remove", destructive = true),
    NEW_SEED("new"),
    ITERATE("iterate"),
    GEN_BACK("back"),
    GEN_FORWARD("forward"),
    SNAP_A("a"), SNAP_B("b"), SNAP_C("c"), SNAP_D("d"),
    OUTPUT("output"),
    INPUT("input"),
    INPUT_OFF("unplug", destructive = true),
    SCAN("scan"),
    RESET_DEVICE("reset", destructive = true),
    FORGET_LEARNT("forget", destructive = true),
    ALL_EXTERNAL("midi"),
    ALL_INTERNAL("voice"),
    ALL_BOTH("both"),
    // Not "bypass" and "send": beside midi, voice and both they read as two more places for notes
    // to go, and "send" is what mix mode's faders do. These hold or release the automatic CC sends.
    BYPASS_ON("cc-off"),
    BYPASS_OFF("cc-on"),
    BACKUP("backup"),
    RESTORE("restore", destructive = true),
    IMPORT("import"),
    SAVE("save"),
    LOAD("load"),
    DELETE("delete", destructive = true),
    EXPORT("export"),
    NEW("new", destructive = true),
    QUIT("quit", destructive = true),
    PAGE_BACK("‹"),
    PAGE_ON("›"),
    BREED("breed"),
    KEEP("keep"),
    DISCARD("discard")
}

/**
 * A page key and what the bank shows under it: a list of sub-pages, each filling the bank
 * exactly. Notes depends on the track — on what writes its notes — so its sub-pages come from
 * [subPagesFor]; every other page's are fixed. No sub-pages is a page not built yet.
 */
@Immutable
class Page(
    val word: String,
    private val fixed: List<List<Slot>>,
    private val variable: ((track: Track) -> List<List<Slot>>)? = null
) {
    /** The sub-pages for [track]. */
    fun subPagesFor(track: Track?): List<List<Slot>> =
        variable?.let { f -> track?.let { f(it) } } ?: fixed
    val built: Boolean get() = fixed.isNotEmpty() || variable != null
}

/** Every page the frame has, by mode. Pages are data: one composable draws all of them. */
object Pages {

    private val STEP_VALUES = listOf(
        Slot(Params.STEP_VELOCITY), Slot(Params.STEP_CHANCE), Slot(Params.STEP_TIMING), Slot(Params.STEP_GATE),
        Slot(Params.STEP_TIE), Slot(Params.STEP_RETRIG), Slot(Params.STEP_CONDITION, span = 2)
    )

    /**
     * Eight cells from [cells], filling the bank: up to four stand two rows tall, more fill the
     * first row and close the second by widening its last cell.
     */
    private fun fill(cells: List<Slot>): List<Slot> {
        fun close(row: List<Slot>, tall: Boolean): List<Slot> {
            val short = BankLayout.COLUMNS - row.sumOf { it.span }
            return row.mapIndexed { i, c ->
                val wide = if (i == row.lastIndex) c.span + short else c.span
                when (c) {
                    is Slot.Param -> c.copy(span = wide, tall = tall)
                    is Slot.Key -> c.copy(span = wide, tall = tall)
                    is Slot.Choose -> c.copy(span = wide, tall = tall)
                    is Slot.Strip -> c.copy(span = wide, tall = tall)
                }
            }
        }
        return if (cells.size <= BankLayout.COLUMNS) close(cells, tall = true)
        else cells.take(BankLayout.COLUMNS) + close(cells.drop(BankLayout.COLUMNS), tall = false)
    }

    /** The step's values, then its locks, eight to a sub-page: as many as the track has targets. */
    fun stepFor(lockCount: Int): List<List<Slot>> =
        listOf(STEP_VALUES) + LockParams.all.take(lockCount.coerceIn(0, LockParams.COUNT)).map { Slot(it) }.chunked(8).map(::fill)

    val STEP = Page("step", emptyList()) { track -> stepFor(com.atomoutput.kollatz.logic.StepLens.lockTargets(track).size) }

    /**
     * The internal voice's locks, a sub-page to each of [VoiceLockParams.pages]. The frame adds them
     * to the step page, after the slider locks, for a track the internal voice plays: whether it
     * does is the rig's, not the track's (see `Frame.kt`).
     */
    val VOICE_LOCKS: List<List<Slot>> = VoiceLockParams.pages.map { page -> fill(page.map { Slot(it) }) }

    val LOOP = Page("loop", listOf(listOf(
        Slot(Params.TRACK_LENGTH), Slot(Params.TRACK_DIVISION, span = 2), Slot(Params.TRACK_DIRECTION),
        Slot(Params.TRACK_OFFSET), Slot(Params.TRACK_SWING), Slot(Params.TRACK_MASK), Slot(Params.TRACK_HOLD_ACROSS_LOOP)
    )))

    /** Not under a page key: the bank shows it while the tempo in the transport is selected. */
    val TEMPO = Page("tempo", listOf(listOf(
        Slot(Params.PATCH_BPM, span = 2), Slot(Params.PATCH_SPEED), Slot(Params.PATCH_SWING),
        Slot(Params.PATCH_SCATTER), Slot(Params.PATCH_ROOT), Slot(Params.PATCH_SCALE, span = 2)
    )))

    // ---- notes ---------------------------------------------------------------------------

    /** The top row of every notes sub-page: which writer owns the track, all five visible. */
    private val SOURCE_ROW = listOf(Slot(NoteParams.SOURCE, span = 4, segments = true))

    /**
     * Fills bank rows four units at a time, the last cell of a short row widened to close it,
     * each row under the source row.
     */
    private fun underSource(cells: List<Slot>): List<List<Slot>> {
        val rows = mutableListOf<MutableList<Slot>>()
        for (cell in cells) {
            val row = rows.lastOrNull()
            if (row == null || row.sumOf { it.span } + cell.span > BankLayout.COLUMNS) rows += mutableListOf(cell) else row += cell
        }
        return rows.map { row ->
            val short = BankLayout.COLUMNS - row.sumOf { it.span }
            SOURCE_ROW + if (short > 0) row.dropLast(1) + row.last().widened(row.last().span + short) else row
        }
    }

    private fun Slot.widened(span: Int): Slot = when (this) {
        is Slot.Param -> copy(span = span)
        is Slot.Key -> copy(span = span)
        is Slot.Choose -> copy(span = span)
        is Slot.Strip -> copy(span = span)
    }

    private fun p(spec: ParamSpec) = Slot(spec)

    private val MANUAL = underSource(listOf(Slot.Key(PanelKey.SHIFT_EARLIER), Slot.Key(PanelKey.SHIFT_LATER), Slot.Key(PanelKey.ROLL), Slot.Key(PanelKey.CLEAR)))

    private val EUCLID = underSource(listOf(p(NoteParams.EUCLID_PULSES), p(NoteParams.EUCLID_ROTATION), Slot(NoteParams.EUCLID_PRESET, span = 2),
        Slot(NoteParams.EUCLID_RATIO_TOP, span = 2), Slot(NoteParams.EUCLID_RATIO_BOTTOM, span = 2)))

    private val LOGIC = underSource(listOf(p(NoteParams.LOGIC_A), Slot(NoteParams.LOGIC_OP, span = 2), p(NoteParams.LOGIC_B)))

    private val ACID = underSource(listOf(p(NoteParams.ACID_DENSITY), p(NoteParams.ACID_ACCENT), p(NoteParams.ACID_SLIDE), Slot.Key(PanelKey.ACID_GENERATE),
        p(NoteParams.ACID_MODE), p(NoteParams.ACID_STEPWISE), p(NoteParams.ACID_RATCHET), p(NoteParams.ACID_GATE)))

    /** Each engine's own settings, most used first: the first two share a row with role and engine. */
    private fun engineParams(engine: CompositionEngineType): List<ParamSpec> = when (engine) {
        CompositionEngineType.TURING -> listOf(NoteParams.TURING_MUTATE, NoteParams.TURING_LENGTH, NoteParams.TURING_DENSITY, NoteParams.TURING_RANGE)
        CompositionEngineType.GHOST -> listOf(NoteParams.LISTENS, NoteParams.GHOST_SPEED, NoteParams.GHOST_PHASE, NoteParams.GHOST_TRANSPOSE,
            NoteParams.GHOST_INVERT, NoteParams.GHOST_VELOCITY, NoteParams.GHOST_GATE)
        CompositionEngineType.COUNTERPOINT -> listOf(NoteParams.LISTENS, NoteParams.CTP_MOTION, NoteParams.CTP_INTERVAL, NoteParams.CTP_REPULSION,
            NoteParams.CTP_HOCKET, NoteParams.CTP_PHRASE, NoteParams.CTP_THRESHOLD, NoteParams.CTP_SHIFT)
        CompositionEngineType.ATTRACTOR -> listOf(NoteParams.ATTRACTOR_SPEED, NoteParams.ATTRACTOR_CHAOS, NoteParams.ATTRACTOR_SHAPE,
            NoteParams.ATTRACTOR_Z, NoteParams.ATTRACTOR_RANGE)
        CompositionEngineType.WALK -> listOf(NoteParams.WALK_VALUE_DRIFT, NoteParams.WALK_TIME_DRIFT, NoteParams.WALK_POINTS,
            NoteParams.WALK_CROSSINGS, NoteParams.WALK_LAW, NoteParams.WALK_GRAVITY)
        CompositionEngineType.NONE -> emptyList()
    }

    /** Shared by every engine, after its own settings: holding it still, and the dynamics it prints with. */
    private val ENGINE_TAIL = listOf(NoteParams.FREEZE, NoteParams.DYN_VELOCITY_MIN, NoteParams.DYN_VELOCITY_MAX,
        NoteParams.DYN_HUMANIZE, NoteParams.DYN_ACCENT, NoteParams.DYN_GATE)

    private val MODULATOR = listOf(NoteParams.MOD_TARGET, NoteParams.MOD_PARAM, NoteParams.MOD_DEPTH)

    private fun engine(engine: CompositionEngineType, role: TrackRole): List<List<Slot>> {
        val own = engineParams(engine) + (if (role == TrackRole.MODULATOR) MODULATOR else emptyList()) + ENGINE_TAIL
        return underSource(listOf(p(NoteParams.ROLE), p(NoteParams.ENGINE)) + own.map(::p))
    }

    /** Every arrangement the notes page can take, by name: what the tests walk. */
    val notesVariants: Map<String, List<List<Slot>>> =
        mapOf("manual" to MANUAL, "euclid" to EUCLID, "logic" to LOGIC, "acid" to ACID) +
            CompositionEngineType.entries.flatMap { e ->
                listOf(TrackRole.NONE, TrackRole.MODULATOR).map { r -> listOf("engine", e.name, r.name).joinToString(".").lowercase() to engine(e, r) }
            }

    fun notesFor(track: Track): List<List<Slot>> = when (PatternSource.of(track)) {
        PatternSource.MANUAL -> MANUAL
        PatternSource.EUCLID -> EUCLID
        PatternSource.LOGIC -> LOGIC
        PatternSource.ACID -> ACID
        PatternSource.ENGINE -> engine(track.compositionConfig.engine, track.compositionConfig.role)
    }

    val NOTES = Page("notes", emptyList()) { track -> notesFor(track) }

    /** The roll is in the display; the bank is the chosen note, and the octave and page. */
    val ROLL = Page("roll", listOf(listOf(
        p(RollParams.VELOCITY), p(RollParams.LENGTH), p(RollParams.OFFSET), p(RollParams.CHANCE),
        Slot.Key(PanelKey.OCTAVE_DOWN), Slot.Key(PanelKey.OCTAVE_UP), Slot.Key(PanelKey.PAGE_BACK), Slot.Key(PanelKey.PAGE_ON)
    )))

    // ---- lanes ---------------------------------------------------------------------------

    /** Which lane, and what it is pointed at, above every lanes sub-page. */
    private val LANE_ROW = listOf(Slot.Choose(Chooser.LANE, span = 2), Slot(LaneParams.TARGET, span = 2))

    /** No lanes yet: the empty chooser and the key that adds one. */
    private val NO_LANES = listOf(listOf(Slot.Choose(Chooser.LANE, span = 2, tall = true), Slot.Key(PanelKey.LANE_ADD, span = 2, tall = true)))

    private val WITH_LANES = listOf(
        LANE_ROW + listOf(p(LaneParams.LENGTH), p(LaneParams.RATE), p(LaneParams.DIRECTION), p(LaneParams.MUTE)),
        LANE_ROW + listOf(p(LaneParams.ON), Slot.Key(PanelKey.LANE_ADD), Slot.Key(PanelKey.LANE_REMOVE, span = 2))
    )

    val LANES = Page("lanes", emptyList()) { track -> if (track.modulationLanes.isEmpty()) NO_LANES else WITH_LANES }

    // ---- trigs ---------------------------------------------------------------------------

    /**
     * Which trigger lane, and clearing it; then whether it follows the track, its length, and
     * its own rate and direction. Its steps are painted on the ring, which makes the lane.
     */
    val TRIGS = Page("trigs", listOf(listOf(
        Slot.Choose(Chooser.TRIG, span = 3), Slot.Key(PanelKey.TRIG_CLEAR),
        p(TrigParams.FOLLOW), p(TrigParams.LENGTH), p(TrigParams.RATE), p(TrigParams.DIRECTION)
    )))

    // ---- vary ----------------------------------------------------------------------------

    /** Breed, keep or discard a round, how far it strays and what it may change; then evolving and rolling. */
    val VARY = Page("vary", listOf(
        listOf(Slot.Key(PanelKey.BREED), Slot.Key(PanelKey.KEEP), Slot.Key(PanelKey.DISCARD), p(VaryParams.STRENGTH)) +
            VaryParams.MUTATES.take(4).map(::p),
        listOf(Slot(VaryParams.SCOPE, span = 2, segments = true), p(VaryParams.MUTATES[4]), p(VaryParams.EVOLVE),
            p(VaryParams.EVERY), p(VaryParams.ROLL_DENSITY), Slot(VaryParams.ROLL_INTENSITY, span = 2))
    ))

    // ---- heads ---------------------------------------------------------------------------

    /** Heads mode, which head, and whether that head plays; then that head's settings. */
    private val HEADS_ROW = listOf(Slot(HeadParams.HEADS), Slot.Choose(Chooser.HEAD, span = 2), Slot(HeadParams.ON))

    val HEADS = Page("heads", listOf(
        HEADS_ROW + listOf(Slot(HeadParams.LEVEL), Slot(HeadParams.OCTAVE), Slot(HeadParams.SEMITONE), Slot(HeadParams.RATE)),
        HEADS_ROW + listOf(Slot(HeadParams.DIRECTION), Slot(HeadParams.DELAY), Slot(HeadParams.INVERT), Slot(HeadParams.OVERLAP))
    ))

    // ---- sound ---------------------------------------------------------------------------

    /**
     * What makes a track's sound, which decides sound mode's pages. The two DRUM kinds are the
     * internal voice playing a drum machine with nothing of its source heard (see `sourceHeard`):
     * the machine replaces the source and the contour, so their pages go and the few settings of
     * theirs a machine still reads move onto the engine page.
     */
    enum class SoundKind { INTERNAL, INTERNAL_AND_MIDI, MIDI, DRUM, DRUM_AND_MIDI }

    /**
     * What a part of the internal voice plays, chosen in one place: the display lays out the voice's
     * own sources and the drum machines together, so either is one touch from the other. Choosing a
     * source used to mean choosing "off" on a machine page, then finding the source on a page of its
     * own, which only appeared once the machine was off.
     *
     * The bank is the source's own settings; tap the page key again for a machine's eight controls
     * and then how much of each control's hit-to-hit variation is heard (M6), there while a step
     * locks a machine on (see `sourceHeard`). A part whose machine replaces the source has
     * [DRUM_MACHINE] instead.
     */
    val MACHINE = Page("engine", listOf(
        listOf(
            p(VoiceParams.SOURCE), p(VoiceParams.TUNING), p(VoiceParams.RATE), p(VoiceParams.POINTS),
            p(VoiceParams.VALUE_DRIFT), p(VoiceParams.TIME_DRIFT), p(VoiceParams.GRAVITY), p(VoiceParams.LAW)
        ),
        fill(VoiceParams.MACHINE_CONTROLS.map { p(it) }),
        fill(VoiceParams.MACHINE_VARY.map { p(it) })
    ))

    /**
     * The engine page of a part that plays a drum machine, chosen in the same display: its controls; then the hit, which is
     * what a machine still reads of the source and the contour (tuning; vary, pitch vary and home,
     * which Walk A's drifts become on a machine; their law; the envelope, which on sustain lets a
     * Note Off choke the hit; and whether controls reach a sounding hit), and the choke group;
     * then how much of each control's variation is heard.
     */
    val DRUM_MACHINE = Page("engine", listOf(
        fill(VoiceParams.MACHINE_CONTROLS.map { p(it) }),
        fill(listOf(VoiceParams.TUNING, VoiceParams.VALUE_DRIFT, VoiceParams.TIME_DRIFT, VoiceParams.GRAVITY,
            VoiceParams.LAW, VoiceParams.ENVELOPE, VoiceParams.CONTROLS, VoiceParams.CHOKE).map { p(it) }),
        fill(VoiceParams.MACHINE_VARY.map { p(it) })
    ))

    val CONTOUR = Page("contour", listOf(listOf(
        p(VoiceParams.ENVELOPE), p(VoiceParams.LENGTH), p(VoiceParams.AMP_POINTS), p(VoiceParams.CONTROLS),
        p(VoiceParams.AMP_VALUE_DRIFT), p(VoiceParams.AMP_TIME_DRIFT), p(VoiceParams.AMP_GRAVITY), p(VoiceParams.AMP_LAW)
    )))

    val BODY = Page("body", listOf(listOf(
        Slot(VoiceParams.BODY, span = 2, segments = true), p(VoiceParams.BODY_TUNE), p(VoiceParams.BODY_DECAY),
        Slot(VoiceParams.BODY_DAMP, span = 2), Slot(VoiceParams.BODY_MIX, span = 2)
    )))

    val CHAR = Page("char", listOf(listOf(
        Slot(VoiceParams.WAVESET, span = 2), p(VoiceParams.WAVESET_AMOUNT), p(VoiceParams.WAVESET_MIX),
        Slot(VoiceParams.FOLD, span = 2), Slot(VoiceParams.DECIMATE, span = 2)
    )))

    private val MOD_ROW = listOf(Slot(VoiceParams.MOD_DESTINATION, span = 2), p(VoiceParams.MOD_SOURCE), p(VoiceParams.MOD_STRIKES))

    val MOD = Page("mod", listOf(
        MOD_ROW + listOf(p(VoiceParams.MOD_RATE), p(VoiceParams.MOD_DEPTH), p(VoiceParams.MOD_POINTS), p(VoiceParams.MOD_LAW)),
        MOD_ROW + listOf(p(VoiceParams.MOD_VALUE_DRIFT), p(VoiceParams.MOD_TIME_DRIFT), Slot(VoiceParams.MOD_GRAVITY, span = 2))
    ))

    private val LFO_ROW = listOf(Slot.Choose(Chooser.LFO, span = 2), p(MidiParams.LFO_ON), p(MidiParams.LFO_SHAPE))
    private val LFO_VALUES = LFO_ROW + listOf(p(MidiParams.LFO_TARGET), p(MidiParams.LFO_RATE), p(MidiParams.LFO_DEPTH), p(MidiParams.LFO_PHASE))

    private val NO_LFOS = listOf(listOf(Slot.Choose(Chooser.LFO, span = 2, tall = true), Slot.Key(PanelKey.LFO_ADD, span = 2, tall = true)))

    private val WITH_LFOS = listOf(LFO_VALUES,
        listOf(Slot.Choose(Chooser.LFO, span = 2, tall = true), Slot(MidiParams.LFO_SYNC, tall = true),
            Slot.Key(PanelKey.LFO_ADD), Slot.Key(PanelKey.LFO_REMOVE)))

    val MIDI_LFO = Page("lfo", emptyList()) { track -> if (track.genericLfos.isEmpty()) NO_LFOS else WITH_LFOS }

    /** The track's own CC sliders, eight to a sub-page, named after them. */
    fun ccFor(sliders: Int): List<List<Slot>> =
        MidiParams.CC.take(sliders.coerceIn(0, MidiParams.SLIDERS)).map { Slot(it) }.chunked(8).map(::fill)

    /** A track with no sliders yet: the cc page offers to add one rather than showing nothing. */
    private val NO_SLIDERS = listOf(listOf(Slot.Key(PanelKey.SLIDER_ADD, span = 4, tall = true)))

    val CC = Page("cc", emptyList()) { track ->
        track.genericConfig.ccSliders.size.let { if (it == 0) NO_SLIDERS else ccFor(it) }
    }

    /**
     * Setting the sliders up: which one, what controller and channel it sends on; add and
     * remove; and, on the second bank, its name. Sixteen to choose from, as many as a track
     * can have.
     */
    private val SLIDER_SETUP = listOf(
        listOf(Slot.Choose(Chooser.SLIDER, span = 4),
            Slot(MidiParams.SLIDER_CC), Slot(MidiParams.SLIDER_CHANNEL), Slot.Key(PanelKey.SLIDER_ADD), Slot.Key(PanelKey.SLIDER_REMOVE)),
        listOf(Slot.Choose(Chooser.SLIDER, span = 4), Slot.Key(PanelKey.SLIDER_NAME, span = 4))
    )
    val SLIDERS = Page("sliders", SLIDER_SETUP)

    val ROUTE = Page("route", listOf(listOf(Slot(MidiParams.CHANNEL, span = 2, tall = true), Slot(MidiParams.NOTE, span = 2, tall = true))))

    /** The MIDI half of a track that plays the internal voice and gear too. */
    val MIDI_HALF = Page("midi", emptyList()) { track -> ccFor(track.genericConfig.ccSliders.size) + SLIDER_SETUP + ROUTE.subPagesFor(null) }

    fun sound(kind: SoundKind): List<Page> = when (kind) {
        // The LFOs move the voice's settings too where the voice plays the track (param.Rig).
        SoundKind.INTERNAL -> listOf(MACHINE, CONTOUR, BODY, CHAR, MOD, MIDI_LFO)
        SoundKind.INTERNAL_AND_MIDI -> listOf(MACHINE, CONTOUR, BODY, CHAR, MOD, MIDI_LFO, MIDI_HALF)
        SoundKind.MIDI -> listOf(CC, SLIDERS, MIDI_LFO, ROUTE)
        SoundKind.DRUM -> listOf(DRUM_MACHINE, BODY, CHAR, MOD, MIDI_LFO)
        SoundKind.DRUM_AND_MIDI -> listOf(DRUM_MACHINE, BODY, CHAR, MOD, MIDI_LFO, MIDI_HALF)
    }

    // ---- mix -----------------------------------------------------------------------------

    /**
     * The faders are in the display. Under level and pan the bank is what comes back — both
     * effects' returns, the echo's feed into the space — and the master: the same on both pages.
     */
    private val MIX_BANK = listOf(listOf(
        Slot(MixParams.RETURN, tall = true), Slot(MixParams.ECHO_RETURN, tall = true),
        Slot(MixParams.TO_SPACE, tall = true), Slot(MixParams.MASTER, tall = true)
    ))

    val LEVEL = Page("level", MIX_BANK)
    val PAN = Page("pan", MIX_BANK)

    /** The space's shape, on top of both of its sub-pages: how long, how big, how soon, how dark. */
    private val SPACE_ROW = listOf(Slot(MixParams.DECAY), Slot(MixParams.SIZE), Slot(MixParams.PREDELAY), Slot(MixParams.DAMPING))

    /** Each track's send to the space in the display; the space itself in the bank (docs/effects.md). */
    val SPACE = Page("space", listOf(
        SPACE_ROW + listOf(Slot(MixParams.SPACE_LOW_CUT), Slot(MixParams.DIFFUSION), Slot(MixParams.WIDTH), Slot(MixParams.SPACE_FREEZE)),
        SPACE_ROW + listOf(Slot(MixParams.SHIMMER), Slot(MixParams.INTERVAL), Slot(MixParams.MOTION), Slot(MixParams.SPACE_DUCK))
    ))

    /** The echo's time and loop, on top of both of its sub-pages. */
    private val ECHO_ROW = listOf(Slot(MixParams.TIME), Slot(MixParams.SYNC), Slot(MixParams.FEEDBACK), Slot(MixParams.MODE))

    /** Each track's send to the echo in the display; the echo itself in the bank. */
    val ECHO = Page("echo", listOf(
        ECHO_ROW + listOf(Slot(MixParams.HIGH_CUT), Slot(MixParams.ECHO_LOW_CUT), Slot(MixParams.DRIVE), Slot(MixParams.ECHO_FREEZE)),
        ECHO_ROW + listOf(Slot(MixParams.SPREAD), Slot(MixParams.WOW), Slot(MixParams.SMEAR), Slot(MixParams.ECHO_DUCK))
    ))

    // ---- play ----------------------------------------------------------------------------

    /** The pads are in the display; the bank plays across every track. */
    val PADS = Page("pads", listOf(listOf(
        Slot.Strip(StripKind.BEAT_REPEAT),
        Slot.Key(PanelKey.TRANSPOSE_DOWN), Slot.Key(PanelKey.TRANSPOSE_UP), p(PlayParams.ALL_MASK), p(PlayParams.ALL_OFFSET)
    )))

    /**
     * Sixteen scenes to a bank in the display; capture, go back to the live pattern, play the
     * chain and how long each of its places lasts; and the bank.
     */
    val SCENES = Page("scenes", listOf(listOf(
        Slot.Key(PanelKey.CAPTURE), Slot.Key(PanelKey.RETURN), Slot.Key(PanelKey.CHAIN), Slot(PlayParams.CHAIN_BARS),
        Slot.Choose(Chooser.SCENE_BANK, span = 4)
    )))

    /**
     * The pad fills the display. The bank is the CC mappings it sends: which one, its CC and
     * channel, how far X and Y move it, and its centre; then how the pad plays.
     */
    val XY = Page("xy", listOf(
        listOf(Slot.Choose(Chooser.MAPPING, span = 2), p(PlayParams.MAP_CC), p(PlayParams.MAP_CHANNEL),
            p(PlayParams.MAP_X), p(PlayParams.MAP_Y), p(PlayParams.MAP_CENTRE), Slot.Key(PanelKey.MAPPING_ADD)),
        listOf(Slot(PlayParams.XY_FREEZE, tall = true), Slot(PlayParams.XY_HUMANIZE, tall = true),
            Slot(PlayParams.XY_MOTION, tall = true), Slot.Key(PanelKey.MAPPING_REMOVE, tall = true))
    ))

    private val GEN_ROW = listOf(Slot.Key(PanelKey.NEW_SEED), Slot.Key(PanelKey.ITERATE), Slot.Key(PanelKey.GEN_BACK), Slot.Key(PanelKey.GEN_FORWARD))

    /** The generators together: a new seed, a step on, back and forward through history; snapshots; the organism. */
    val GEN = Page("gen", listOf(
        GEN_ROW + listOf(Slot.Key(PanelKey.SNAP_A), Slot.Key(PanelKey.SNAP_B), Slot.Key(PanelKey.SNAP_C), Slot.Key(PanelKey.SNAP_D)),
        GEN_ROW + listOf(p(PlayParams.ORGANISM), p(PlayParams.ORGANISM_BARS), Slot(PlayParams.ORGANISM_DRIFT, span = 2))
    ))

    /** The rule chosen in the display: when it fires, and what it does. */
    val RULES = Page("rules", listOf(PlayParams.rules.map { p(it) }))

    // ---- setup ---------------------------------------------------------------------------

    val SETUP_MIDI = Page("ports", listOf(listOf(
        Slot.Key(PanelKey.OUTPUT), Slot.Key(PanelKey.INPUT), Slot.Key(PanelKey.SCAN), Slot.Key(PanelKey.INPUT_OFF),
        p(SetupParams.SEND_CLOCK), p(SetupParams.FOLLOW_CLOCK), Slot(SetupParams.THROTTLE, span = 2)
    )))

    /**
     * Ableton Link: enabled or disabled, starting and stopping with the other apps, and how much
     * later or earlier to play than the beat. The display shows the session.
     */
    val SETUP_LINK = Page("link", listOf(fill(listOf(
        Slot(SetupParams.LINK, span = 2), Slot(SetupParams.LINK_START_STOP), Slot(SetupParams.LINK_OFFSET)
    ))))

    /** The display lists the device profiles: tap one to apply it. */
    val SETUP_INSTRUMENT = Page("device", listOf(listOf(
        Slot(SetupParams.TRACKS, span = 2, tall = true), Slot.Key(PanelKey.RESET_DEVICE, span = 2, tall = true)
    )))

    /**
     * MIDI Learn: the display lists the controls learnt, each held to forget it; the bank chooses the
     * input they arrive on and forgets them all. Learning itself is a hold on any control.
     */
    val SETUP_LEARN = Page("learn", listOf(listOf(
        Slot.Key(PanelKey.INPUT, span = 2, tall = true), Slot.Key(PanelKey.FORGET_LEARNT, span = 2, tall = true)
    )))

    /**
     * Where each channel's notes go: tapped in the display; all at once here. A key is lit while what
     * it sets is what every channel (or every track's CC sends) already has.
     */
    val SETUP_ROUTING = Page("routing", listOf(listOf(
        Slot.Key(PanelKey.ALL_EXTERNAL), Slot.Key(PanelKey.ALL_INTERNAL), Slot.Key(PanelKey.ALL_BOTH), Slot.Key(PanelKey.BYPASS_ON),
        Slot.Key(PanelKey.BYPASS_OFF, span = 4)
    )))

    val SETUP_RANDOM = Page("random", SetupParams.RANDOM.map { Slot(it) }.chunked(8).map(::fill))

    /**
     * The whole library to a file and back, above; leaving the app, below. One item in and out
     * is the library's own import and export, beside its list.
     */
    val SETUP_APP = Page("app", listOf(listOf(
        Slot.Key(PanelKey.BACKUP, span = 2), Slot.Key(PanelKey.RESTORE, span = 2),
        Slot.Key(PanelKey.QUIT, span = 4)
    )))

    // ---- project -------------------------------------------------------------------------

    /**
     * The list is in the display; the bank acts on the row chosen there. Import sits beside
     * export: a file in and a file out are one idea, and they were a mode apart.
     */
    private val LIBRARY = listOf(listOf(
        Slot.Key(PanelKey.SAVE), Slot.Key(PanelKey.LOAD), Slot.Key(PanelKey.IMPORT), Slot.Key(PanelKey.EXPORT),
        Slot.Key(PanelKey.DELETE), Slot.Key(PanelKey.PAGE_BACK), Slot.Key(PanelKey.PAGE_ON), Slot.Key(PanelKey.NEW)
    ))

    val PRESETS = Page("presets", LIBRARY)
    val SOUNDS = Page("sounds", LIBRARY)
    val KITS = Page("kits", LIBRARY)

    val byMode: Map<PanelMode, List<Page>> = mapOf(
        PanelMode.PATTERN to listOf(STEP, LOOP, NOTES, ROLL, LANES, TRIGS, HEADS, VARY),
        PanelMode.SOUND to sound(SoundKind.INTERNAL),
        PanelMode.MIX to listOf(LEVEL, PAN, SPACE, ECHO),
        PanelMode.PLAY to listOf(PADS, SCENES, XY, GEN, RULES),
        PanelMode.SETUP to listOf(SETUP_MIDI, SETUP_LINK, SETUP_LEARN, SETUP_INSTRUMENT, SETUP_ROUTING, SETUP_RANDOM, SETUP_APP),
        PanelMode.PROJECT to listOf(PRESETS, SOUNDS, KITS)
    )

    /** Every page, including those not under a key and every sound kind's. */
    val all: List<Page> get() = (byMode.values.flatten() + SoundKind.entries.flatMap(::sound) + TEMPO).distinct()

    /** The pages a track of [kind] can see, all modes together. */
    fun pagesFor(kind: SoundKind): List<Page> =
        (byMode.filterKeys { it != PanelMode.SOUND }.values.flatten() + sound(kind) + TEMPO).distinct()

    /** Every sub-page of every page in every arrangement, with the page it belongs to. */
    val everySubPage: List<Pair<String, List<Slot>>> get() =
        all.filter { it !== NOTES && it !== STEP && it !== LANES && it !== CC && it !== MIDI_LFO && it !== MIDI_HALF }
            .flatMap { page -> page.subPagesFor(null).map { page.word to it } } +
            (NO_SLIDERS + (0..MidiParams.SLIDERS).flatMap(::ccFor)).map { CC.word to it } +
            ((0..MidiParams.SLIDERS).flatMap(::ccFor) + SLIDER_SETUP + ROUTE.subPagesFor(null)).map { MIDI_HALF.word to it } +
            (NO_LFOS + WITH_LFOS).map { MIDI_LFO.word to it } +
            (NO_LANES + WITH_LANES).map { LANES.word to it } +
            notesVariants.values.flatten().map { NOTES.word to it } +
            (0..LockParams.COUNT).flatMap(::stepFor).map { STEP.word to it } +
            VOICE_LOCKS.map { STEP.word to it }

    /**
     * Parameters whose home is a display, not a bank: the waveform's seed, flicked on the voice;
     * the drum machine, picked on the machine page; and level, pan and both sends, which are mix
     * mode's faders.
     */
    val inDisplay: Set<com.atomoutput.kollatz.param.ParamId> = setOf(
        VoiceParams.SEED.id, VoiceParams.MACHINE.id, VoiceParams.LEVEL.id, VoiceParams.PAN.id, VoiceParams.SEND.id,
        VoiceParams.ECHO.id
    )

    /** The page words a track of [kind] can see, all modes together: where its parameters have to have one home. */
    fun wordsFor(kind: SoundKind): Set<String> = pagesFor(kind).map { it.word }.toSet()

    /** The page a mode opens on when it has none remembered. */
    fun first(mode: PanelMode): Page = byMode.getValue(mode).let { pages -> pages.firstOrNull { it.built } ?: pages.first() }
}

/** Where a slot lands in the four-by-two bank: column, row, and its size in cells. */
data class Placement(val slot: Slot, val column: Int, val row: Int, val columns: Int, val rows: Int)

object BankLayout {
    const val COLUMNS = 4
    const val ROWS = 2

    /**
     * Places [slots] in order, each at the first free position from the top left that fits it.
     * Null when they do not fit, overlap, or leave a cell empty: a page fills the bank exactly.
     */
    fun place(slots: List<Slot>): List<Placement>? {
        val taken = Array(ROWS) { BooleanArray(COLUMNS) }
        val placed = mutableListOf<Placement>()
        for (slot in slots) {
            val rows = if (slot.tall) 2 else 1
            val columns = slot.span
            if (columns !in 1..COLUMNS || rows > ROWS) return null
            val at = (0 until ROWS).asSequence().flatMap { r -> (0 until COLUMNS).asSequence().map { c -> r to c } }
                .firstOrNull { (r, c) ->
                    r + rows <= ROWS && c + columns <= COLUMNS &&
                        (r until r + rows).all { rr -> (c until c + columns).all { cc -> !taken[rr][cc] } }
                } ?: return null
            for (rr in at.first until at.first + rows) for (cc in at.second until at.second + columns) taken[rr][cc] = true
            placed += Placement(slot, at.second, at.first, columns, rows)
        }
        return placed.takeIf { taken.all { row -> row.all { it } } }
    }
}
