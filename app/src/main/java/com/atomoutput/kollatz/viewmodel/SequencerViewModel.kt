package com.atomoutput.kollatz.viewmodel

import android.app.Application
import androidx.core.content.edit
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.atomoutput.kollatz.MidiPlaybackService
import com.atomoutput.kollatz.acid.AcidGenerator
import com.atomoutput.kollatz.acid.AcidScales
import com.atomoutput.kollatz.audio.AudioEngine
import com.atomoutput.kollatz.data.LinkSettings
import com.atomoutput.kollatz.data.*
import com.atomoutput.kollatz.engine.ExternalClock
import com.atomoutput.kollatz.engine.LinkGrid
import com.atomoutput.kollatz.engine.LinkSession
import com.atomoutput.kollatz.engine.LockSlide
import com.atomoutput.kollatz.engine.LoopClock
import com.atomoutput.kollatz.logic.HeadPitch
import com.atomoutput.kollatz.logic.HeadGate
import com.atomoutput.kollatz.engine.LoopHit
import com.atomoutput.kollatz.engine.PendingRevision
import com.atomoutput.kollatz.engine.PlaybackEngine
import com.atomoutput.kollatz.engine.StepClock
import com.atomoutput.kollatz.engine.StepTiming
import com.atomoutput.kollatz.engine.TieHolds
import com.atomoutput.kollatz.engine.TransportCommand
import com.atomoutput.kollatz.engine.TransportGate
import com.atomoutput.kollatz.logic.CompositionAdvance
import com.atomoutput.kollatz.logic.CompositionArrangement
import com.atomoutput.kollatz.logic.CompositionEngine
import com.atomoutput.kollatz.logic.CompositionPatchEditor
import com.atomoutput.kollatz.logic.ConditionalEvaluator
import com.atomoutput.kollatz.logic.GhostEngine
import com.atomoutput.kollatz.logic.ClipLauncher
import com.atomoutput.kollatz.logic.ClipOverlay
import com.atomoutput.kollatz.logic.GlitchEngine
import com.atomoutput.kollatz.logic.NoteEdits
import com.atomoutput.kollatz.logic.NoteRecorder
import com.atomoutput.kollatz.logic.LfoProcessor
import com.atomoutput.kollatz.logic.LfoOutput
import com.atomoutput.kollatz.logic.ScaleContext
import com.atomoutput.kollatz.midi.AudioEngineSinkProvider
import com.atomoutput.kollatz.midi.MidiController
import com.atomoutput.kollatz.midi.NoteOwner
import com.atomoutput.kollatz.midi.MidiDeviceManager
import com.atomoutput.kollatz.midi.MidiPortSink
import com.atomoutput.kollatz.midi.MidiInputParser
import com.atomoutput.kollatz.param.HeadParams
import com.atomoutput.kollatz.param.NoteParams
import com.atomoutput.kollatz.param.ParamAddress
import com.atomoutput.kollatz.param.ParamId
import com.atomoutput.kollatz.param.ParamScope
import com.atomoutput.kollatz.data.LearnedControl
import com.atomoutput.kollatz.param.MidiParams
import com.atomoutput.kollatz.param.VoiceParams
import com.atomoutput.kollatz.param.Params
import com.atomoutput.kollatz.param.SetupParams
import com.atomoutput.kollatz.param.PlayParams
import com.atomoutput.kollatz.param.VaryParams
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.random.Random

enum class AppScreen { SEQUENCER, SOUND_DESIGN, VECTOR_PAD, PERFORMANCE, CLIP_LAUNCHER, COMPOSITION, MIXER, SETTINGS }

/** How long before the target to stop suspending and start the blocking approach. */
private const val COARSE_MARGIN_NS = 500_000L

/** Final busy-spin window. Long enough to absorb park's wakeup jitter, short
 *  enough that concurrent retrig bursts barely contend for a thread. */
private const val SPIN_WINDOW_NS = 200_000L

/** Upper bound on how much work a sudden process death can cost. */
private const val DRAFT_AUTOSAVE_MS = 5_000L

/** How far ahead of now a Link start is asked for, so that alone its first step is not late. */
private const val LINK_START_AHEAD_NS = 5_000_000L

/** How often, in base ticks, the voice's latency is measured again while Link steps: a bar. */
private const val LINK_LATENCY_TICKS = 16L

/** How often a long wait for a Link beat asks the session again. */
private const val LINK_REREAD_MS = 20L

/** How many tempos sent to Link are remembered, to know their echo, and for how long. */
private const val TEMPO_SENT_KEPT = 8
private const val TEMPO_ECHO_NS = 2_000_000_000L

/** The factory content version last written into the library, in the "library" preferences. */
private const val KEY_FACTORY = "factory.version"

class SequencerViewModel(application: Application) : AndroidViewModel(application) {

    val deviceManager = MidiDeviceManager(application)

    /**
     * The internal engine's end of the same fan-out the MIDI port sits on.
     *
     * Held here rather than inside the controller because opening and closing the audio
     * stream follows a *setting* — which channels are routed inward — and the controller
     * has no business knowing when a user changed one. See [adoptDestinations].
     */
    private val audioSinkProvider = AudioEngineSinkProvider()
    private val midiController = MidiController(deviceManager, audioSinkProvider)
    private val presetRepository = PresetRepository(application)
    private val motionSensor = com.atomoutput.kollatz.sensor.MotionSensorManager(application)
    private val lfoProcessor = LfoProcessor()

    /** What lanes and LFOs hold the internal voice's settings at, put back over every part sent. */
    private val voiceModulation = com.atomoutput.kollatz.engine.VoiceModulation()

    /**
     * The project, and everything true about it: whether a name holds it, what can be
     * taken back, and what a sudden death would leave behind.
     *
     * Reached through [project] rather than held here, so that no path through this class
     * can change the project without the save marker and the undo history hearing about
     * it. [updatePatch] and [updatePatchWithUndo] are the two ways an edit gets in.
     */
    private val project = ProjectStore(
        DraftStore(java.io.File(application.filesDir, "session-draft.json")),
        initial = GlitchPatch.starter()
    )

    /**
     * How this rig is set up, as opposed to what is being played on it. Outlives every
     * project loaded over it, because the cable does not change when the music does.
     */
    private val deviceSettingsStore =
        DeviceSettingsStore(java.io.File(application.filesDir, "device-settings.json"))

    val patch = project.state

    // ==================== SESSION RECOVERY ====================

    /** Whether there are edits that no preset holds. Drives the NEW confirmation. */
    val isDirty = project.isDirty

    /** Set once if this session came back from a draft rather than starting empty. */
    val sessionRestored = project.sessionRestored

    // Piano roll clipboard (transient, not saved)
    var pianoRollClipboard: List<ClipboardEntry> = emptyList()
        private set

    val canUndo = project.canUndo
    val canRedo = project.canRedo

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying = _isPlaying.asStateFlow()

    // One per track, up to 16. The seventeenth was the Volca resonator's; it is never written now.
    private val _currentSteps = MutableStateFlow(IntArray(17) { -1 })
    val currentSteps = _currentSteps.asStateFlow()

    // Per-track derived flows — only recomposes the track whose step actually changed
    private val perTrackStepFlows = Array(17) { idx ->
        _currentSteps.map { it.getOrElse(idx) { -1 } }
            .distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(), -1)
    }
    fun currentStepForTrack(trackIdx: Int): StateFlow<Int> = perTrackStepFlows.getOrElse(trackIdx) { perTrackStepFlows[0] }

    private val _presetList = MutableStateFlow<List<PresetInfo>>(emptyList())
    val presetList = _presetList.asStateFlow()

    /**
     * Which channels reach the port, the internal engine, or both.
     *
     * One value, written only through [adoptDestinations], which is also what hands it to the controller and opens or
     * closes the audio stream. Defaults to every channel external, so a rig that has never
     * been told about the engine behaves exactly as it did before the engine existed.
     */
    private val _channelDestinations = MutableStateFlow(ChannelDestinations.ALL_EXTERNAL)
    val channelDestinations = _channelDestinations.asStateFlow()

    // --- Derived StateFlows for granular UI subscription ---

    /**
     * The sixteen internal voices.
     *
     * Derived rather than read off [patch] at the point of use, for the reason this whole block
     * exists: the sound design screen would otherwise recompose on every step edit, every
     * playhead-driven regeneration and every knob on any other screen.
     */
    val internalParts: StateFlow<InternalParts> = patch.map { it.internalParts }
        .stateIn(viewModelScope, SharingStarted.Eagerly, InternalParts())

    val tracksFlow: StateFlow<List<Track>> = patch.map { it.tracks }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), project.current.tracks)

    val compositionConfig: StateFlow<CompositionUiState> = patch.map {
        CompositionUiState(it.compositionSeed, it.conditionalRules, it.compositionSnapshots,
            it.activeSnapshotKey, it.compositionLiveMode, it.compositionLiveBars,
            it.compositionDrift, it.morphTargetKey, it.morphBars, it.morphProgress)
    }.distinctUntilChanged()
     .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000),
         CompositionUiState(project.current.compositionSeed, project.current.conditionalRules,
             project.current.compositionSnapshots, project.current.activeSnapshotKey,
             project.current.compositionLiveMode, project.current.compositionLiveBars,
             project.current.compositionDrift, project.current.morphTargetKey,
             project.current.morphBars, project.current.morphProgress))

    val clipScenesFlow: StateFlow<List<ClipScene>> = patch.map { it.clipScenes }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), project.current.clipScenes)

    val vectorPadFlow: StateFlow<VectorPadState> = patch.map { it.vectorPad }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), project.current.vectorPad)

    private val _currentScreen = MutableStateFlow(AppScreen.SEQUENCER)
    val currentScreen = _currentScreen.asStateFlow()

    private val _showHelp = MutableStateFlow(false)
    val showHelp = _showHelp.asStateFlow()
    fun openHelp() { _showHelp.value = true }
    fun closeHelp() { _showHelp.value = false }

    // Clip launcher: tracks which clip is active per track (trackIdx → sceneId)
    private val _activeClips = MutableStateFlow<Map<Int, Long>>(emptyMap())
    val activeClips = _activeClips.asStateFlow()

    /**
     * What each launched clip is covering, so stopping it can put the track back.
     *
     * Performance state, not project state: it is not persisted, and it is dropped
     * wherever the active markers are.
     */
    private val clipUnderlays = java.util.concurrent.ConcurrentHashMap<Int, ClipOverlay>()

    private val _soundList = MutableStateFlow<List<PresetInfo>>(emptyList())
    val soundList = _soundList.asStateFlow()

    private val _kitList = MutableStateFlow<List<KitInfo>>(emptyList())
    val kitList = _kitList.asStateFlow()

    // Motion sensor cursor position (for UI display when motion mode active)
    private val _motionX = MutableStateFlow(0.5f)
    val motionX = _motionX.asStateFlow()
    private val _motionY = MutableStateFlow(0.5f)
    val motionY = _motionY.asStateFlow()

    // "Control All" state for shared params - links params across all 6 tracks

    // ==================== FOCUS: what the user is working on, across workspaces ====================

    // ---- MIDI learn state (see the MIDI LEARN section). Declared before init, which restores it. ----

    private val _learned = MutableStateFlow<List<LearnedControl>>(emptyList())

    /** The hardware controls learnt for parameters. The rig's, so they outlive every project. */
    val learned: StateFlow<List<LearnedControl>> = _learned.asStateFlow()

    private val _learning = MutableStateFlow<LearnTarget?>(null)

    /** The parameter waiting for a control to be moved, or null. */
    val learning: StateFlow<LearnTarget?> = _learning.asStateFlow()

    private val pendingControls = java.util.concurrent.ConcurrentHashMap<Int, Int>()
    private val controlsPosted = java.util.concurrent.atomic.AtomicBoolean(false)

    private val _focusedTrack = MutableStateFlow(0)

    /**
     * The track the user is working on, shared by the workspaces for the session.
     *
     * Each screen used to keep its own selection in local state, so SND always opened on track 1
     * whichever track had just been opened in the sequencer, and forgot its own choice the moment
     * the user looked anywhere else. Not part of the project and not saved: it is where the user
     * is standing, not what the music is.
     */
    val focusedTrack = _focusedTrack.asStateFlow()

    fun focusTrack(trackIdx: Int) {
        val track = trackIdx.coerceAtLeast(0)
        // A selection is of one track's notes; carried to another it would name notes that
        // happen to share their steps and pitches.
        if (track != _focusedTrack.value) roll.clearSelection()
        _focusedTrack.value = track
    }

    // ==================== SEQUENCE WORKSPACE ====================

    /** Selection, inspector, lens and zoom for the Sequence workspace. See [SequenceSession]. */
    val sequence = SequenceSession()

    /** Mode, page and readout for the fixed frame, and the switch that turns it on. See [PanelSession]. */
    val panel = PanelSession(application.getSharedPreferences("panel", android.content.Context.MODE_PRIVATE))

    /** Selection and view for the piano roll. See [RollSession]. */
    val roll = RollSession()

    /**
     * Draw [values] (step index → fraction of the row's height) with [lens] on one track.
     *
     * One stroke is one undo entry: every call carrying the same [strokeId] coalesces into the
     * state before the stroke began, however many frames the finger took to cross the row.
     */
    fun drawLens(
        trackIdx: Int,
        strokeId: Long,
        lens: com.atomoutput.kollatz.logic.GridLens,
        values: Map<Int, Float>,
        lock: com.atomoutput.kollatz.logic.LockTarget? = null,
        condition: StepCondition? = null
    ) {
        if (values.isEmpty()) return
        project.editCoalesced(key = "lens" to strokeId, nowNs = strokeId) { patch ->
            val track = patch.tracks.getOrNull(trackIdx) ?: return@editCoalesced patch
            val engine = com.atomoutput.kollatz.logic.PatternSource.of(track) != com.atomoutput.kollatz.logic.PatternSource.MANUAL
            // Velocity is reprinted by an engine every bar; everything else a lens draws is
            // part of the overlay the engine merges back (see [updateOverlay]).
            if (engine && lens == com.atomoutput.kollatz.logic.GridLens.VELOCITY) return@editCoalesced patch
            val steps = track.steps.toMutableList()
            for ((i, f) in values) {
                if (i !in steps.indices || i >= track.stepCount) continue
                val s = steps[i]
                // A generated track's own steps can be only the overlay, so whether one is "on"
                // says nothing — the engine decides that. Draw on it as if it were.
                steps[i] = if (engine) {
                    com.atomoutput.kollatz.logic.StepLens.apply(lens, s.copy(isActive = true), f, track, lock, condition)
                        .copy(isActive = s.isActive)
                } else {
                    com.atomoutput.kollatz.logic.StepLens.apply(lens, s, f, track, lock, condition)
                }
            }
            val tracks = patch.tracks.toMutableList()
            tracks[trackIdx] = track.copy(steps = steps)
            patch.copy(tracks = tracks)
        }
    }

    /** The entire radial stroke, including note activation and velocity, is one undo operation. */
    fun paintCircularSteps(trackIdx: Int, strokeId: Long, values: Map<Int, Float>, erase: Boolean = false) {
        project.editCoalesced(key = "circular-stroke" to strokeId, nowNs = strokeId) { patch ->
            val before = patch.tracks.getOrNull(trackIdx) ?: return@editCoalesced patch
            val after = com.atomoutput.kollatz.logic.CircularStepEdit.apply(
                before, values, erase = erase
            )
            if (before == after) patch else patch.copy(tracks = patch.tracks.toMutableList().also { it[trackIdx] = after })
        }
    }

    /**
     * Make [source] the one thing writing this track's notes.
     *
     * Composed from the existing switches, which already exclude each other, behind one
     * checkpoint so that changing a track's source is one undo step however many switches it
     * took. Choosing an engine makes the track an anchor; leaving one for any other source
     * clears it.
     */
    fun setPatternSource(trackIdx: Int, source: com.atomoutput.kollatz.logic.PatternSource) {
        val track = project.current.tracks.getOrNull(trackIdx) ?: return
        val current = com.atomoutput.kollatz.logic.PatternSource.of(track)
        if (current == source) return
        project.checkpoint()
        if (current == com.atomoutput.kollatz.logic.PatternSource.ENGINE) {
            setTrackEngine(trackIdx, CompositionEngineType.NONE)
        }
        val now = project.current.tracks[trackIdx]
        when (source) {
            com.atomoutput.kollatz.logic.PatternSource.MANUAL -> when {
                now.euclidean.enabled -> toggleEuclideanMode(trackIdx)
                now.logic.enabled -> toggleLogicMode(trackIdx)
                now.genericConfig.acidEnabled -> toggleAcidMode(trackIdx)
            }
            com.atomoutput.kollatz.logic.PatternSource.EUCLID -> if (!now.euclidean.enabled) toggleEuclideanMode(trackIdx)
            com.atomoutput.kollatz.logic.PatternSource.LOGIC -> if (!now.logic.enabled) toggleLogicMode(trackIdx)
            com.atomoutput.kollatz.logic.PatternSource.ACID -> if (!now.genericConfig.acidEnabled) toggleAcidMode(trackIdx)
            // Through the role, as the Algorithms tab does: an engine without a role is a track
            // that tab shows no parameters for. An anchor starts on Turing.
            com.atomoutput.kollatz.logic.PatternSource.ENGINE -> setTrackRole(trackIdx, TrackRole.ANCHOR)
        }
    }

    // ==================== BREEDING ====================

    private val breedRng = Random(System.nanoTime())

    private val _breedSettings = MutableStateFlow(BreedSettings())
    val breedSettings: StateFlow<BreedSettings> = _breedSettings.asStateFlow()

    private val _breed = MutableStateFlow(BreedState())
    val breed: StateFlow<BreedState> = _breed.asStateFlow()

    private val _lineage = MutableStateFlow<List<LineageNode>>(emptyList())

    /** Every pattern kept this session, as a tree through [LineageNode.parentId]. */
    val lineage: StateFlow<List<LineageNode>> = _lineage.asStateFlow()

    private val _lineageHead = MutableStateFlow(-1)

    /** The node the current pattern descends from; new picks branch from here. */
    val lineageHead: StateFlow<Int> = _lineageHead.asStateFlow()

    /** Base ticks since the transport started, for landing an audition on a bar line. */
    @Volatile private var breedBarTick = 0

    /** The lineage beside the session draft; see [LineageStore] for why it is not inside it. */
    private val lineageStore = LineageStore(java.io.File(application.filesDir, "session-lineage.json"))

    init {
        // Written whenever the lineage or its head changes, latest state only. The first value
        // is the empty lineage the view model starts with, and is skipped: writing it would
        // delete the file before [restoreSession] has had the chance to read it.
        viewModelScope.launch(Dispatchers.IO) {
            kotlinx.coroutines.flow.combine(_lineage, _lineageHead) { nodes, head -> nodes to head }
                .drop(1)
                .collectLatest { (nodes, head) ->
                    lineageStore.save(
                        StoredLineage(
                            head = head,
                            nodes = nodes.map { n ->
                                StoredLineageNode(n.id, n.parentId, n.label, n.tracks.map(LineagePattern::of))
                            }
                        )
                    )
                }
        }
    }

    /**
     * Bring back the lineage of the session [restoreSession] just adopted, laid over its tracks.
     * The generation count resumes after the highest one kept, so labels do not repeat.
     */
    private suspend fun restoreLineage(tracks: List<Track>) {
        val stored = withContext(Dispatchers.IO) { lineageStore.load(tracks) } ?: return
        _lineage.value = stored.nodes.map { n ->
            LineageNode(n.id, n.parentId, n.label, tracks.mapIndexed { i, t -> n.patterns[i].applyTo(t) })
        }
        _lineageHead.value = stored.head
        val generation = stored.nodes.mapNotNull { Regex("""^G(\d+)""").find(it.label)?.groupValues?.get(1)?.toIntOrNull() }
            .maxOrNull() ?: 0
        _breed.value = BreedState(generation = generation)
    }

    fun setBreedAllTracks(all: Boolean) = _breedSettings.update { it.copy(allTracks = all) }

    fun setBreedStrength(strength: Int) = _breedSettings.update { it.copy(strength = strength.coerceIn(1, 100)) }

    /**
     * Four offspring of what is playing now.
     *
     * Breeding again while one is being auditioned keeps it first — the round continues from
     * what the user is hearing. [reroll] instead goes back to the parent and draws four new ones.
     */
    fun breedOffspring(reroll: Boolean = false) {
        val settings = _breedSettings.value
        if (settings.targets.isEmpty()) {
            showStatus("Pick at least one thing that can mutate")
            return
        }
        val st = _breed.value
        if (st.active) {
            if (st.auditioning >= 0 && !reroll) keepOffspring(silent = true) else restoreParentPattern(st)
        }
        val patch = project.current
        val scope = breedScope(patch, settings)
        if (scope.isEmpty()) {
            showStatus(
                if (settings.allTracks) "Every track is protected or run by an engine — nothing to breed"
                else "This track is written by an engine — breed it on the Algorithms tab"
            )
            return
        }
        ensureLineageRoot(patch.tracks)
        val kids = com.atomoutput.kollatz.logic.PatternBreeder.breed(
            patch.tracks, scope, settings.targets, settings.strength,
            rng = breedRng
        )
        val generation = _breed.value.generation + 1
        _breed.value = BreedState(generation = generation, parent = patch.tracks, scope = scope, offspring = kids)
        showStatus("Generation $generation — four offspring, gentlest first. Tap one to hear it")
    }

    /**
     * Hear offspring [index], or the parent with -1.
     *
     * While the transport runs, the swap waits for the next bar line so the groove is not cut
     * mid-bar; stopped, it happens at once.
     */
    fun auditionOffspring(index: Int) {
        val st = _breed.value
        if (!st.active || index >= st.offspring.size) return
        if (_isPlaying.value) {
            _breed.value = st.copy(pending = index)
        } else {
            applyAudition(index)
        }
    }

    private fun applyAudition(index: Int) {
        val st = _breed.value
        val parent = st.parent ?: return
        val source = if (index < 0) parent else st.offspring.getOrNull(index)?.tracks ?: return
        updatePatch { mergePattern(it, source, st.scope) }
        _breed.value = st.copy(auditioning = index, pending = null)
    }

    /**
     * Keep what is being auditioned: it becomes the parent of the next round and a node in the
     * lineage, and is recorded as one undoable change from the parent.
     *
     * What is kept is what is playing, including anything edited while it played — not the
     * offspring as it was bred.
     */
    fun keepOffspring(silent: Boolean = false) {
        val st = _breed.value
        if (st.auditioning < 0) return
        val parent = st.parent ?: return
        val kept = project.current.tracks
        val label = "G${st.generation}·${st.offspring[st.auditioning].label}"
        updatePatch { mergePattern(it, parent, st.scope) }
        updatePatchWithUndo { mergePattern(it, kept, st.scope) }
        addLineage(label, project.current.tracks)
        _breed.value = BreedState(generation = st.generation)
        if (!silent) showStatus("Kept $label — it is the new parent")
    }

    /** Throw the round away and go back to the parent. */
    fun discardOffspring() {
        val st = _breed.value
        if (!st.active) return
        restoreParentPattern(st)
        _breed.value = BreedState(generation = st.generation)
        showStatus("Offspring discarded — back to the parent")
    }

    fun toggleCrossMark(index: Int) = _breed.update { st ->
        val marked = if (index in st.marked) st.marked - index else (st.marked + index).takeLast(2)
        st.copy(marked = marked)
    }

    /** Four children of the two marked offspring. */
    fun crossMarked() {
        val st = _breed.value
        if (st.marked.size != 2) return
        val parent = st.parent ?: return
        val settings = _breedSettings.value
        val a = st.offspring[st.marked[0]]
        val b = st.offspring[st.marked[1]]
        restoreParentPattern(st)
        val children = com.atomoutput.kollatz.logic.PatternBreeder.cross(
            a, b, parent, st.scope, settings.targets, settings.strength,
            rng = breedRng
        )
        _breed.value = BreedState(generation = st.generation + 1, parent = parent, scope = st.scope, offspring = children)
        showStatus("Crossed ${a.label} × ${b.label} — four children")
    }

    /** Go back to a kept pattern; breeding from here starts a new branch. */
    fun restoreLineage(id: Int) {
        val node = _lineage.value.firstOrNull { it.id == id } ?: return
        if (node.tracks.size != project.current.tracks.size) {
            showStatus("Cannot restore ${node.label} — the project has a different number of tracks now")
            return
        }
        val st = _breed.value
        if (st.active) restoreParentPattern(st)
        _breed.value = BreedState(generation = st.generation)
        updatePatchWithUndo { patch ->
            mergePattern(patch, node.tracks, node.tracks.indices.toSet())
        }
        _lineageHead.value = id
        showStatus("Back to ${node.label} — new picks branch from here")
    }

    private fun breedScope(patch: GlitchPatch, settings: BreedSettings): Set<Int> {
        val breedable = { i: Int -> patch.tracks.getOrNull(i)?.let(com.atomoutput.kollatz.logic.PatternBreeder::canBreed) == true }
        return if (settings.allTracks) {
            val count = patch.tracks.size
            (0 until count).filter { it !in patch.randProtectedTracks && breedable(it) }.toSet()
        } else {
            setOf(_focusedTrack.value).filter(breedable).toSet()
        }
    }

    private fun restoreParentPattern(st: BreedState) {
        val parent = st.parent ?: return
        updatePatch { mergePattern(it, parent, st.scope) }
    }

    private fun mergePattern(patch: GlitchPatch, source: List<Track>, scope: Set<Int>): GlitchPatch =
        patch.copy(tracks = patch.tracks.mapIndexed { i, t ->
            val from = source.getOrNull(i)
            if (i in scope && from != null && com.atomoutput.kollatz.logic.PatternBreeder.canBreed(t)) {
                com.atomoutput.kollatz.logic.PatternBreeder.withPatternOf(t, from)
            } else t
        })

    private fun ensureLineageRoot(tracks: List<Track>) {
        if (_lineage.value.isEmpty()) addLineage("Origin", tracks, root = true)
    }

    private fun addLineage(label: String, tracks: List<Track>, root: Boolean = false) {
        val nodes = _lineage.value
        val id = (nodes.maxOfOrNull { it.id } ?: -1) + 1
        val parentId = if (root) null else _lineageHead.value.takeIf { it >= 0 }
        // Bounded: each node is a whole track list. The oldest non-root nodes go first, and a
        // child whose parent has gone keeps its place with the link dropped.
        val kept = (nodes + LineageNode(id, parentId, label, tracks)).let { all ->
            if (all.size <= LINEAGE_LIMIT) all
            else all.filterIndexed { i, _ -> i == 0 || i > all.size - LINEAGE_LIMIT }
        }
        val ids = kept.map { it.id }.toSet()
        _lineage.value = kept.map { if (it.parentId != null && it.parentId !in ids) it.copy(parentId = null) else it }
        _lineageHead.value = id
    }

    /** Called on the tick thread at each base tick: lands a pending audition on a bar line. */
    private fun breedTick() {
        if (breedBarTick % 16 == 0) {
            val pending = _breed.value.pending
            if (pending != null) applyAudition(pending)
        }
        breedBarTick++
    }

    /** A new or loaded project is not a descendant of anything bred this session. */
    private fun clearBreeding() {
        _breed.value = BreedState()
        _lineage.value = emptyList()
        _lineageHead.value = -1
    }

    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage = _statusMessage.asStateFlow()

    // Declared here, above the init block that calls restoreDeviceSettings, which writes it.
    private val _askSoundDestination = MutableStateFlow(false)

    /**
     * True on a first run: no device settings have ever been saved, so the user has not been asked
     * where notes should go and has no reason to look for the DESTINATION section in Settings.
     */
    val askSoundDestination = _askSoundDestination.asStateFlow()

    // Declared above the init block for the same reason: restoreDeviceSettings writes them.
    private val _outputChoice = MutableStateFlow(PortChoice.UNSET)
    private val _inputChoice = MutableStateFlow(PortChoice.UNSET)

    /** The output the user chose: a device, none, or nothing yet. See [PortChoice]. */
    val outputChoice = _outputChoice.asStateFlow()

    /** The input the user chose. */
    val inputChoice = _inputChoice.asStateFlow()

    private var sequencerJob: Job?
        get() = PlaybackEngine.sequencerJob
        set(v) { PlaybackEngine.sequencerJob = v }
    private var clockJob: Job?
        get() = PlaybackEngine.clockJob
        set(v) { PlaybackEngine.clockJob = v }

    private data class TrackPlayState(
        var stepIndex: Int = 0,
        var pendulumForward: Boolean = true,
        var stepPosition: Long = 0L,
        var patternLoopCount: Int = 0,
        var stepsPlayedInLoop: Int = 0,       // counts steps since last loop start
        var generativeLoopCounter: Int = 0,   // counts completed loops for generative mode
        /**
         * How far this track's composition engine has travelled, in patterns.
         *
         * Playback state rather than patch state on purpose. Writing it into the project
         * would mean the patch changed on every loop — dirtying the save state and
         * filling the undo history with bars nobody asked for — and a project reopened
         * later starting from the top of its seed is the behaviour you want anyway.
         */
        var compositionGeneration: Int = 0,
        var lastStepHadLock: Boolean = false,  // true if previous step sent motion lock CCs
        var lastStepHadVoiceLock: Boolean = false,  // true if previous step locked the internal voice
        var cachedEuclideanPattern: List<Boolean> = emptyList(),
        var cachedEuclideanSettings: EuclideanSettings? = null,
        var cachedProbMaskAmount: Int = -1,
        var cachedProbMaskStepCount: Int = -1,
        var cachedProbMaskPattern: List<Boolean> = emptyList(),
        val ties: TieHolds = TieHolds(),
        /** The result of the last remembered condition on this track — what PRE and NEI read. */
        var lastCondition: Boolean = false
    )

    // Modulation lane playback state
    private data class LanePlayState(
        var stepIndex: Int = 0,
        var stepPosition: Long = 0L,
        var lastValue: Int = 64,  // Last CC value sent
        var pendulumForward: Boolean = true
    )

    // Trigger lane (skip/accent/gate/slide) playback state
    private data class TriggerLanePlayState(
        var stepIndex: Int = 0,
        var stepPosition: Long = 0L,
        var pendulumForward: Boolean = true
    )

    // Acid 303-style slide: track currently held note per acid track for overlapping note-off
    private val acidSlideNotes = java.util.concurrent.ConcurrentHashMap<Int, Triple<Int, Int, Long>>()  // trackIdx -> (channel, note, generation)

    // Gate-off scheduler: dedicated thread for precise note-off timing without coroutine overhead
    private val gateOffScheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "GateOff").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY - 2
        }
    }
    private val pendingGateOffs = java.util.concurrent.ConcurrentHashMap<Long, java.util.concurrent.ScheduledFuture<*>>()
    private fun gateKey(trackChannel: Int, note: Int): Long = (trackChannel.toLong() shl 8) or note.toLong()

    /**
     * Guards swing- and microtiming-delayed triggers against Stop and Panic.
     *
     * Unlike [pendingGateOffs] those schedule Note *Ons*, so an uncancelled one fires
     * into the silence the sweep just created. See [TransportGate] for why cancelling
     * the future is not sufficient on its own.
     */
    private val transportGate = TransportGate()

    /**
     * Counts each track's lock applications, so a glide into one step's locks stops sending
     * once a later step has applied its own (see [LockSlide]).
     */
    private val lockGlides = java.util.concurrent.atomic.AtomicLongArray(17)

    /**
     * Whether [track]'s probability mask lets [stepIdx] through: the steps a Euclidean spread of
     * the track's length keeps, built again only when the mask or the length changes. Shared by
     * the track's own playhead and its other heads, which used to play the steps it thins out.
     */
    private fun probabilityMaskPasses(track: Track, state: TrackPlayState, stepIdx: Int): Boolean {
        if (track.probabilityMask <= 0) return true
        if (track.probabilityMask != state.cachedProbMaskAmount || track.stepCount != state.cachedProbMaskStepCount) {
            val stepsToKeep = ((track.stepCount * (100 - track.probabilityMask)) / 100f)
                .toInt().coerceIn(0, track.stepCount)
            state.cachedProbMaskPattern = if (stepsToKeep == 0) List(track.stepCount) { false }
                else com.atomoutput.kollatz.logic.EuclideanRhythm.generate(
                    EuclideanSettings(steps = track.stepCount, pulses = stepsToKeep))
            state.cachedProbMaskAmount = track.probabilityMask
            state.cachedProbMaskStepCount = track.stepCount
        }
        return stepIdx < state.cachedProbMaskPattern.size && state.cachedProbMaskPattern[stepIdx]
    }

    /**
     * Check if a source track's current step is active (for Logic Sequencing).
     *
     * Reads through [effectiveSteps] so that a Logic track fed by an engine track follows
     * what that engine is playing now, rather than the overlay left behind in its steps.
     */
    private fun getSourceStepActive(trackIdx: Int, track: Track, state: TrackPlayState): Boolean {
        val idx = (state.stepIndex + track.offset) % track.stepCount
        return if (track.euclidean.enabled) {
            if (track.euclidean != state.cachedEuclideanSettings) {
                state.cachedEuclideanPattern = com.atomoutput.kollatz.logic.EuclideanRhythm.generate(track.euclidean)
                state.cachedEuclideanSettings = track.euclidean
            }
            idx < state.cachedEuclideanPattern.size && state.cachedEuclideanPattern[idx]
        } else {
            val steps = effectiveSteps(trackIdx, track)
            idx < steps.size && steps[idx].isActive
        }
    }

    // HEADS multi-playhead state per track (indices 1-3, index 0 is the main TrackPlayState)
    private data class PlayheadPlayState(
        var stepIndex: Int = 0,
        var pendulumForward: Boolean = true,
        var stepPosition: Long = 0L,
        var visualStepIndex: Int = 0 // the step currently being played (before advance)
    )
    @Volatile private var headsPlayStates = Array(17) { Array(4) { PlayheadPlayState() } }

    // HEADS playhead step positions for UI overlay
    private val _headsCurrentSteps = MutableStateFlow(mapOf<Pair<Int, Int>, Int>())  // (trackIdx, playheadIdx) -> stepIdx

    // One per track, up to 16; the seventeenth, the Volca resonator's, is unused.
    @Volatile private var trackStates = Array(17) { TrackPlayState() }
    // Lane states: map of (trackId, laneId) to LanePlayState
    private var laneStates = java.util.concurrent.ConcurrentHashMap<Pair<Int, Int>, LanePlayState>()
    // Trigger lane states: map of (trackIdx, TriggerLaneType) to TriggerLanePlayState
    private var triggerLaneStates = java.util.concurrent.ConcurrentHashMap<Pair<Int, TriggerLaneType>, TriggerLanePlayState>()

    // Lane UI state: current page for each lane (for pagination)
    @Volatile private var frozenCounters = IntArray(16) { 0 }
    @Volatile private var perTrackFrozenStarts = IntArray(16) { -1 }
    /**
     * What the composition engines are currently playing, by track index.
     *
     * Playback state, deliberately not part of the project. An anchor advances a
     * generation every bar, and imprinting that into the patch marked the project unsaved
     * every bar — `SaveState.isDirty` compares by identity, so any write counts — while
     * saving a pattern that stops describing the track the moment the process continues
     * past it. What the project keeps is the engine, its parameters and its seed, which is
     * everything needed to produce the pattern again.
     *
     * `track.steps` stays behind as the **user overlay**: p-locks, conditions,
     * probability, retrig and micro-timing are the user's per-step work and are merged
     * over every generation. A track with no engine is unaffected and reads its own steps.
     *
     * Written from a regeneration coroutine and read on the tick thread. The value is an
     * immutable map swapped whole, so a reader sees one generation or the next, never a
     * mixture; @Volatile is what makes the swap visible across those threads.
     */
    @Volatile private var compositionSteps: Map<Int, List<SequencerStep>> = emptyMap()
    /** Runtime control values printed by composition modulators, keyed by track and slider. */
    @Volatile private var compositionCcValues: Map<Pair<Int, Int>, Int> = emptyMap()
    private val _compositionOutput = MutableStateFlow<Map<Int, List<SequencerStep>>>(emptyMap())

    /** The same, for the sequencer row to draw. */
    val compositionOutput: StateFlow<Map<Int, List<SequencerStep>>> = _compositionOutput.asStateFlow()

    // Pre-allocated tick buffers to avoid per-tick allocations
    private val stepVisualsBuffer = IntArray(17) { -1 }
    private val headsStepsBuffer = mutableMapOf<Pair<Int, Int>, Int>()
    private val playbackRng = Random(System.nanoTime())
    private var masterTickCounter = 0         // counts base ticks for master generative
    private var masterBarCounter = 0          // counts completed bars
    private var condTickCounter = 0           // ticks for conditional logic bar counting
    private var condBarCounter = 0            // bars elapsed for conditional rules
    private var liveTickCounter = 0           // ticks for composition live mode
    private var liveBarCounter = 0            // bars elapsed for live evolution
    private var liveIterCount = 0             // iteration count for live drift
    private var morphTickCounter = 0          // ticks for snapshot morphing
    private var morphBarCounter = 0           // bars elapsed for morphing
    private var morphSourceSnapshot: CompositionArrangement.MorphSource? = null
    @Volatile private var lastStepTimestampNs = 0L  // for clock-sequencer phase sync
    @Volatile private var lastBaseTickNs = 0L       // wall time of the previous base tick, for free-running LFOs

    // Generation history ring buffer for undo/redo
    private data class GenerationSnapshot(
        val trackSteps: List<List<SequencerStep>>,
        val trackConfigs: List<CompositionConfig>,
        val compositionSeed: Long
    )
    private val _generationHistory = mutableListOf<GenerationSnapshot>()
    private var _generationHistoryIndex = -1
    private val _canUndoGeneration = MutableStateFlow(false)
    private val _canRedoGeneration = MutableStateFlow(false)

    // ---- Ableton Link state: up here, before init, which restores it -------------------

    private val _linkSettings = MutableStateFlow(LinkSettings())

    /** How this device takes part in a Link session: the rig's, saved with the device settings. */
    val linkSettings: StateFlow<LinkSettings> = _linkSettings.asStateFlow()

    /** The session as Link last reported it. */
    val linkStatus: StateFlow<LinkSession.Status> = LinkSession.status

    /** Whether the running sequence steps by Link's beats: chosen when it starts, as the clock is. */
    @Volatile private var steppingByLink = false

    /** The voice's output latency, smoothed: see [measureVoiceLatency]. */
    @Volatile private var voiceLatencyNs = 0L

    private val bpmRange = (Params.PATCH_BPM.domain as com.atomoutput.kollatz.param.Domain.Whole).let { it.first..it.last }

    /** The session as last seen here, so only what changed is acted on. */
    private var linkTempoSeen = Double.NaN
    private var linkPeersSeen = 0
    private var linkPlayingSeen = false

    /**
     * The project tempo the session already has: the one Link started with, the last sent, or the
     * last taken from it. Only a project tempo other than this goes out (see [shareTempoWithLink]),
     * so a tempo the session gave is not sent back, and neither is a project tempo the tempo watcher
     * only sees after Link has started with it: joining takes about 20 ms, and the watcher's
     * stale value then went to the whole session as if it were a change made here.
     */
    private var bpmLinkHas = -1

    /**
     * Tempos lately sent to the session, with when, so their echo is not taken for another app's
     * change. Each is let pass once, and only for [TEMPO_ECHO_NS]: after that the same tempo is
     * another app's again.
     */
    private val tempoSent = java.util.concurrent.ConcurrentLinkedDeque<Pair<Double, Long>>()

    /** Whether [tempo] is the echo of one this app sent, forgetting it if so. */
    private fun sentHere(tempo: Double): Boolean {
        val now = System.nanoTime()
        tempoSent.removeIf { now - it.second > TEMPO_ECHO_NS }
        val echo = tempoSent.firstOrNull { kotlin.math.abs(it.first - tempo) < 1e-6 } ?: return false
        tempoSent.remove(echo)
        return true
    }

    /**
     * This view model's [stop] as the process-wide stop protocol.
     *
     * Held as a field so [onCleared] can withdraw exactly the instance it registered.
     * The registry outlives the view model, so failing to withdraw it would leak a
     * cleared owner and route the next Stop into dead state.
     */
    private val transportCommand = TransportCommand { stop() }

    init {
        PlaybackEngine.registerTransport(transportCommand)
        // One collector rather than a call at each site that can change a part. There are a
        // great many ways a patch is replaced here — an edit, undo, redo, a preset, NEW, the
        // restored draft — and the field that has to reach the engine is the same one in all of
        // them. Watching the flow means a future path cannot forget.
        viewModelScope.launch {
            patch.map { it.internalParts }
                .distinctUntilChanged()
                .collect { publishInternalParts(it) }
        }
        // The effects apart from the parts, because they hang on the tempo too: a synced echo's
        // seconds move with it, and a tempo change must not republish sixteen parts to say so.
        viewModelScope.launch {
            patch.map { FxState(it.internalParts.space, it.internalParts.echo, it.bpm * it.speedMultiplier) }
                .distinctUntilChanged()
                .collect { publishFx(it) }
        }
        // Before the device is opened: the destinations decide where anything sent through it
        // goes, so they have to be in force before there is anything to send it to.
        restoreDeviceSettings()
        restoreSession()
        project.startAutosave(viewModelScope, DRAFT_AUTOSAVE_MS)
        // Once, for good. Each handler asks whether the project follows the clock, so a project
        // loaded with follow on is followed: these used to be attached only by the follow switch
        // and by choosing an input, and a preset or draft that arrived with follow on waited for
        // ticks nobody was listening for.
        deviceManager.onMidiClockTick = { onExternalClockTick() }
        deviceManager.onMidiStart = { onExternalStart() }
        deviceManager.onMidiStop = { onExternalStop() }
        deviceManager.onMidiContinue = { onExternalContinue() }
        // The list now and every time gear comes or goes: open what was chosen, when it is there.
        viewModelScope.launch {
            var launching = true
            deviceManager.availableDevices.collect { devices ->
                openChosenPorts(devices, atLaunch = launching)
                launching = false
            }
        }
        listenForNotes()
        seedFactoryContent()
        refreshSoundList()
    }

    /**
     * Put the factory patterns and kits in the library once per [FactoryContent.VERSION], then
     * list it. Off the main thread: building them and writing them is real work.
     */
    private fun seedFactoryContent() {
        val prefs = getApplication<Application>().getSharedPreferences("library", android.content.Context.MODE_PRIVATE)
        viewModelScope.launch {
            if (prefs.getInt(KEY_FACTORY, 0) < FactoryContent.VERSION) {
                withContext(Dispatchers.Default) {
                    presetRepository.seedFactory(FactoryContent.presets(), FactoryContent.kits())
                }
                prefs.edit { putInt(KEY_FACTORY, FactoryContent.VERSION) }
            }
            refreshPresetList()
            refreshKitList()
        }
    }

    /**
     * Bring back the session the last run left behind.
     *
     * Off the main thread, so a large project does not hold up the first frame. That
     * opens a window where the user could edit the empty project before the draft
     * arrives, which is why [ProjectStore.adoptDraft] can refuse — everything after it
     * here is a consequence of the project having actually changed.
     */
    private fun restoreSession() {
        viewModelScope.launch {
            val draft = withContext(Dispatchers.IO) { project.loadDraft() }
            if (draft == null || !project.adoptDraft(draft)) {
                // No session to restore, or one the user has already moved on from: a
                // lineage left on disk describes a project that is not open.
                withContext(Dispatchers.IO) { lineageStore.clear() }
                joinLinkAsLeft()
                return@launch
            }
            joinLinkAsLeft()
            restoreLineage(project.current.tracks)
            midiController.setThrottleProfile(draft.patch.midiThrottleProfile)
            // The restored project describes its engines but no longer carries their
            // output, so print it before anything asks to play it.
            regenerateCompositionOutput()
            _statusMessage.value =
                if (draft.unsaved) "Session restored — unsaved changes" else "Session restored"
        }
    }

    // ==================== TRANSPORT ====================

    // Channel for external clock to directly drive the sequencer
    private val externalTickChannel = Channel<Long>(capacity = 24, onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST)

    fun togglePlay() {
        if (_isPlaying.value) stop() else play()
    }

    /**
     * Every loop back to its first step, and every bar count back to the first bar: what a start
     * means, from Play or from an external Start while already playing. Tracks, their extra
     * playheads, lanes and trigger lanes together, so none of them restarts out of step.
     */
    private fun resetPlayPositions() {
        trackStates = Array(17) { TrackPlayState() }
        headsPlayStates = Array(17) { Array(4) { PlayheadPlayState() } }
        laneStates = java.util.concurrent.ConcurrentHashMap()
        triggerLaneStates = java.util.concurrent.ConcurrentHashMap()
        stepVisualsBuffer.fill(-1)
        for (i in 0 until 17) { trackClocks.set(i, null); trackHits.set(i, null) }
        for (i in 0 until 17 * 4) { headClocks.set(i, null); headHits.set(i, null) }
        laneClocks.clear()
        trigClocks.clear()
        breedBarTick = 0
        sceneBarTick = 0
        if (_chainOn.value) { _chainAt.value = -1; chainBarsLeft = 0 }
        masterTickCounter = 0
        masterBarCounter = 0
        condTickCounter = 0
        condBarCounter = 0
        liveTickCounter = 0
        liveBarCounter = 0
        liveIterCount = 0
        morphTickCounter = 0
        morphBarCounter = 0
    }

    /** Start the transport; [joinLink] when another app in a Link session started it. */
    private fun play(joinLink: Boolean = false) {
        // Cancel any existing sequencer/clock jobs to prevent double-running
        sequencerJob?.cancel()
        clockJob?.cancel()
        _isPlaying.value = true
        resetPlayPositions()
        externalClock.reset()
        lastExternalTickNs = 0L
        externalStepNs = 0L
        lfoProcessor.reset()
        lastBaseTickNs = 0L
        midiController.resetCCFilter()
        midiController.setThrottleProfile(project.current.midiThrottleProfile)

        // Start foreground service to keep playback alive when screen is off
        try {
            val context = getApplication<Application>()
            val serviceIntent = Intent(context, MidiPlaybackService::class.java)
            context.startForegroundService(serviceIntent)
        } catch (e: Exception) {
            // Service start may fail on Android 14+ when backgrounded or if notifications not permitted
            // Playback continues but without wake lock protection
            Log.w("SequencerVM", "Foreground service start failed", e)
            _statusMessage.value = "Background playback may stop (service error)"
        }

        val currentPatch = project.current
        // A composition may have been generated while stopped. Reassert its runtime CC
        // frame when transport begins, after the controller's delivery cache was reset.
        resendCompositionCcValues()
        // Under Link the first step can wait for the bar, so Start goes out with it (see
        // [startLinkClockSequencer]): sent now, the gear would start up to a bar early.
        val byLink = !currentPatch.useExternalClock && LinkSession.enabled
        if (currentPatch.sendMidiClock && !currentPatch.useExternalClock && !byLink) {
            midiController.sendStart()
            startClockSender()
        }

        if (currentPatch.useExternalClock) {
            if (!deviceManager.clockSourceState.value.startsWith("Listening")) {
                _statusMessage.value = "Waiting for MIDI clock, but no input is connected: choose one, or turn follow clock off, in setup › ports"
            }
            startExternalClockSequencer()
        } else if (byLink) {
            startLinkClockSequencer(if (joinLink) LinkEntry.JOIN else LinkEntry.START)
        } else {
            startInternalClockSequencer()
        }
    }

    // ==================== INTERNAL CLOCK SEQUENCER ====================

    /** Step by the project's own tempo, the first step at [firstNs]: at once, unless Link has just let go. */
    private fun startInternalClockSequencer(firstNs: Long = System.nanoTime()) {
        steppingByLink = false
        sequencerJob = PlaybackEngine.scope.launch {
            var nextStepNs = firstNs
            waitUntilNs(nextStepNs)
            while (isActive) {
                val p = project.current
                val stepNs = StepTiming.tickNs(p.bpm, p.speedMultiplier)

                lastStepTimestampNs = System.nanoTime()
                processBaseTick(stepNs)

                // Precise step timing: schedule next step relative to the last,
                // resyncing instead of catching up if the tick overran (see docs).
                nextStepNs = PlaybackEngine.nextDeadlineNs(
                    nextStepNs + stepNs, stepNs, System.nanoTime()
                )
                waitUntilNs(nextStepNs)
            }
        }
    }

    /**
     * Wait on the sequencer thread until [deadlineNs]: a coroutine delay for most of it (ms
     * granularity), a park for most of the rest, and a spin for the last 0.2 ms, which is where
     * the precision comes from.
     */
    private suspend fun waitUntilNs(deadlineNs: Long) {
        val remaining = deadlineNs - System.nanoTime()
        if (remaining > 2_000_000L) delay((remaining / 1_000_000L) - 1)
        val parkRemaining = deadlineNs - System.nanoTime() - 200_000L
        if (parkRemaining > 0) java.util.concurrent.locks.LockSupport.parkNanos(parkRemaining)
        @Suppress("ControlFlowWithEmptyBody")
        while (System.nanoTime() < deadlineNs) { }
    }

    // ==================== ABLETON LINK SEQUENCER ====================

    /** How a sequence comes to step by a Link session's beats. */
    private enum class LinkEntry {
        /** Play pressed here: the first step on the next bar, or at once when alone. */
        START,
        /** Another app started the session, with start/stop sync: the first step where it started. */
        JOIN,
        /** Link switched on while playing: the next step where it falls in the bar. */
        RESUME
    }

    /**
     * Step by a Link session's beats: each base tick has a beat, a sixteenth after the last at
     * 1x, and is played when the session says that beat falls, less the time it takes to be heard
     * ([linkLeadNs]). The session is read afresh for every tick, so a tempo change from any app
     * moves the next one. See [LinkGrid].
     */
    private fun startLinkClockSequencer(entry: LinkEntry) {
        steppingByLink = true
        val sendsClock = entry != LinkEntry.RESUME && project.current.sendMidiClock
        sequencerJob = PlaybackEngine.scope.launch {
            measureVoiceLatency()
            var nextBeat = when (entry) {
                LinkEntry.START -> {
                    // A little ahead, so that alone the first step is not late before it is asked for.
                    LinkSession.startAt(0.0, System.nanoTime() + linkLeadNs() + LINK_START_AHEAD_NS)
                    0.0
                }
                LinkEntry.JOIN -> {
                    LinkSession.joinStart(0.0)
                    0.0
                }
                // sceneBarTick, which counts every tick; masterTickCounter only counts with master
                // generative on, and resumed every other loop on the bar's first beat.
                LinkEntry.RESUME -> LinkGrid.resumeBeat(
                    LinkSession.beatAt(System.nanoTime() + linkLeadNs()),
                    sceneBarTick.toLong(), project.current.speedMultiplier
                )
            }
            var ticks = 0L
            while (isActive) {
                val speed = project.current.speedMultiplier
                val stepNs = LinkGrid.tickNs(LinkSession.tempo, speed)
                if (ticks > 0 && ticks % LINK_LATENCY_TICKS == 0L) measureVoiceLatency()
                val lead = linkLeadNs()
                nextBeat = LinkGrid.catchUp(LinkSession, nextBeat, System.nanoTime(), lead, stepNs)
                waitForBeat(nextBeat, lead)
                if (ticks == 0L && sendsClock) {
                    midiController.sendStart()
                    startClockSender()
                }
                lastStepTimestampNs = System.nanoTime()
                processBaseTick(stepNs)
                nextBeat += LinkGrid.beatsPerTick(speed)
                ticks++
            }
        }
    }

    /**
     * Wait for [beat] to fall, [leadNs] early. A long wait (a start waiting for the bar) asks the
     * session again every [LINK_REREAD_MS], because a tempo change meanwhile moves the beat.
     */
    private suspend fun waitForBeat(beat: Double, leadNs: Long) {
        while (true) {
            val due = LinkSession.timeAtBeat(beat) - leadNs
            if (due - System.nanoTime() <= 2 * LINK_REREAD_MS * 1_000_000L) {
                waitUntilNs(due)
                return
            }
            delay(LINK_REREAD_MS)
        }
    }

    /** The voice's output latency, measured now and smoothed: what [linkLeadNs] leads by. */
    private fun measureVoiceLatency() {
        val measured = AudioEngine.outputLatencyNs
        if (measured <= 0L) return
        val last = voiceLatencyNs
        voiceLatencyNs = if (last <= 0L) measured else (last * 3 + measured) / 4
    }

    /** Whether the internal voice plays anything, so its latency is what is heard. */
    private fun voiceHeard(): Boolean = _channelDestinations.value.anyInternal && AudioEngine.isRunning

    /**
     * How early a beat is played so it is heard on the beat: the voice's latency when the voice
     * plays, less the offset in setup › link. MIDI gear's latency cannot be measured from here;
     * the offset is for that.
     */
    private fun linkLeadNs(): Long {
        val voice = if (voiceHeard()) voiceLatencyNs else 0L
        return voice - _linkSettings.value.offsetMs * 1_000_000L
    }

    // ==================== EXTERNAL CLOCK SEQUENCER ====================

    private fun startExternalClockSequencer() {
        // Drain any stale ticks from previous session
        while (externalTickChannel.tryReceive().isSuccess) { }

        sequencerJob = PlaybackEngine.scope.launch {
            // Wait for ticks from the external clock callback — zero independent timing
            for (stepNs in externalTickChannel) {
                if (!isActive) break
                processBaseTick(stepNs)
            }
        }
    }

    // ==================== SHARED TICK PROCESSING ====================

    /**
     * Process one base tick (sixteenth note) of the sequencer.
     * Called from either the internal timer or the external clock channel.
     * All track advancement, MIDI output, generative logic, and LFO processing happens here.
     */
    private suspend fun processBaseTick(stepNs: Long) {
        // The grid time every step due this tick is placed from, for the loops' clocks.
        val tickStartNs = System.nanoTime()
        breedTick()
        sceneTick()
        var p = project.current
        val newStepVisuals = stepVisualsBuffer

        // Apply pending CMP regen at bar boundary (any track at step 0)
        if (pendingRegen.isPending) {
            val activeCount = p.tracks.size.coerceAtMost(16)
            val anyAtBarStart = (0 until activeCount).any { trackStates[it].stepIndex == 0 }
            if (anyAtBarStart) {
                // Only if the project is still the one this was generated from. Up to a
                // bar passes between the two, and an edit made in that window used to be
                // overwritten by a project generated before it existed.
                if (pendingRegen.commit { expect, update -> project.replaceIf(expect, update) }) {
                    p = project.current
                }
            }
        }

        // --- LFO processing (before tracks so motion locks can override) ---
        // A free-running LFO's rate is in Hz, so it needs the time this tick really took
        // rather than the nominal sixteenth: the base tick's period moves with the speed
        // modifier, and under external clock with the master's tempo. Clamped so a tick
        // delayed by a stall or a backgrounded process cannot jump the phase somewhere
        // unrecognisable.
        val nowNs = System.nanoTime()
        val elapsedMs = if (lastBaseTickNs == 0L) stepNs / 1_000_000.0
            else ((nowNs - lastBaseTickNs) / 1_000_000.0).coerceIn(0.0, stepNs / 250_000.0)
        lastBaseTickNs = nowNs
        voiceModulation.beginTick()
        lfoProcessor.tick(p, elapsedMs).forEach { output ->
            sendLfoCC(output)
        }
        // An LFO on the voice that sent nothing this tick still holds its setting.
        for (trackIdx in 0 until p.tracks.size.coerceAtMost(16)) {
            val lfos = p.tracks[trackIdx].genericLfos
            if (lfos.isEmpty()) continue
            val ch = voiceChannelFor(trackIdx, p)
            if (!_channelDestinations.value.forChannel(ch).toInternal) continue
            for (lfo in lfos) {
                val param = lfo.voiceParam ?: continue
                if (lfo.enabled && lfo.genericCCSliderId == null) voiceModulation.keep(ch, param)
            }
        }

        // --- Tracks: every one the project has, up to sixteen ---
        val activeTrackCount = p.tracks.size.coerceAtMost(16)
        val hasSolo = p.tracks.any { it.solo }

        // Set by any composition track that finished a pattern on this tick. Regenerating
        // the graph is launched once at the end rather than per track: generateAll
        // resolves every track in dependency order regardless of which one asked, so N
        // tracks looping together would otherwise buy N identical rebuilds.
        var compositionAdvanced = false

        for (trackIdx in 0 until activeTrackCount) {
            val track = p.tracks[trackIdx]
            val state = trackStates[trackIdx]

            // ── HEADS multi-playhead processing FIRST (must run every tick, independent of primary track division) ──
            // Heads switched off have no playhead on the ring.
            if (!track.headsConfig.enabled) for (h in 1..3) { headClocks.set(trackIdx * 4 + h, null) }
            if (track.headsConfig.enabled) {
                val headsStates = headsPlayStates[trackIdx]
                val config = track.genericConfig
                val ch = config.midiChannel
                val overlapProtection = track.headsConfig.overlapProtection
                // The track's mute and solo hold for every head, as they do for its own. The heads
                // still move while it is silent, so they are where they should be when it is not.
                val headsAudible = HeadGate.audible(track, hasSolo)
                val headsSteps = effectiveSteps(trackIdx, track)
                // Compute midNote without allocating a list — scan steps inline
                var minNote = Int.MAX_VALUE; var maxNote = Int.MIN_VALUE
                for (i in 0 until track.stepCount) {
                    for (n in headsSteps[i].notes) {
                        if (n.pitch < minNote) minNote = n.pitch
                        if (n.pitch > maxNote) maxNote = n.pitch
                    }
                }
                val midNote = if (minNote <= maxNote) (minNote + maxNote) / 2 else 60

                for (phIdx in 1..3) {
                    val phConfig = track.headsConfig.playheads.getOrNull(phIdx)
                    if (phConfig == null || !phConfig.enabled) { headClocks.set(trackIdx * 4 + phIdx, null); continue }
                    val phState = headsStates[phIdx]

                    val phSubUnits = phConfig.clockDivision.subUnits
                    val phStart = phState.stepPosition
                    val phStepsDue = StepClock.stepsDue(phStart, phSubUnits)
                    phState.stepPosition += phSubUnits

                    // Each due step at its own place in the tick, as the primary track's are:
                    // emitting them together at the tick made a 1/32 head play in pairs and a
                    // triplet one in clumps.
                    for (phSubStep in 0 until phStepsDue) {
                        val phDelayNs = (StepClock.subTickFraction(phStart, phSubUnits, phSubStep) * stepNs).toLong()

                        // Apply delay offset (floorMod handles negative values)
                        val rawIdx = ((phState.stepIndex + phConfig.delaySteps) % track.stepCount + track.stepCount) % track.stepCount
                        // Where this head is, for its playhead on the ring.
                        headClocks.set(trackIdx * 4 + phIdx, LoopClock(
                            rawIdx, tickStartNs + phDelayNs, phConfig.clockDivision.stepNs(stepNs),
                            LoopClock.travel(phConfig.direction, phState.stepIndex, phState.pendulumForward, track.stepCount), track.stepCount
                        ))
                        val stepData = headsSteps[rawIdx]

                        // Respect Euclidean/Logic mode (same check as primary track)
                        val isPhStepActive = if (track.euclidean.enabled) {
                            val eucPattern = state.cachedEuclideanPattern
                            rawIdx < eucPattern.size && eucPattern[rawIdx]
                        } else {
                            stepData.isActive
                        }

                        // The track's gates, then the head's own level: a head at 0 moves silently.
                        if (isPhStepActive && headsAudible && phConfig.level > 0 &&
                            probabilityMaskPasses(track, state, rawIdx)) {
                            val fillActive = p.isFillActive || track.perTrackFillActive
                            // A playhead reads the track's record of conditions but does not add to
                            // it: PRE on the track means the track's own last condition.
                            val condMet = GlitchEngine.evaluateCondition(
                                stepData.condition, state.patternLoopCount, fillActive, playbackRng,
                                previous = state.lastCondition,
                                neighbour = trackStates.getOrNull(trackIdx - 1)?.lastCondition ?: false
                            )
                            val probPass = when (stepData.condition) {
                                StepCondition.PERCENT_50, StepCondition.PERCENT_25, StepCondition.PERCENT_75 -> true
                                else -> playbackRng.nextFloat() < stepData.probability
                            }

                            // Each note's own chance too, as the track's playhead rolls it.
                            val notesToPlay = if (!condMet || !probPass) emptyList() else
                                stepData.notes.ifEmpty { listOf(stepData.fallbackNote(config.noteNumber)) }
                                    .filter { it.chance >= 1f || playbackRng.nextFloat() < it.chance }
                            if (notesToPlay.isNotEmpty()) {

                                // What the track plays, unless the head transposes or inverts it; then
                                // on the scale in the register it lands in (HeadPitch). Snapping every
                                // note into the scale pool played a drum's kick an octave up.
                                val scale = p.scaleConfig
                                val transformedNotes = notesToPlay.map { note ->
                                    HeadPitch.of(note.pitch, phConfig.octaveOffset, phConfig.semitoneOffset, phConfig.invert,
                                        midNote, scale.rootNote, scale.includedSemitones)
                                }

                                val headLevel = phConfig.level
                                val chordNotes = transformedNotes.mapIndexed { idx, tNote ->
                                    Triple(ch, tNote, HeadGate.velocity(notesToPlay[idx].velocity, headLevel) ?: 1)
                                }

                                val capturedPhIdx = phIdx
                                val phStepNs = phConfig.clockDivision.stepNs(stepNs)
                                // A playhead plays each note for its gate and does not tie.
                                val gateNsOf = notesToPlay.map { n ->
                                    StepTiming.gateNs(phStepNs, n.gate).coerceAtMost(StepTiming.maxGateNs(phStepNs))
                                }
                                val capturedOverlap = overlapProtection
                                val capturedTrackIdx = trackIdx
                                // Cancel pending gate-offs, trigger chord, schedule gate-offs
                                val headTrigger = Runnable {
                                    for (note in transformedNotes) {
                                        pendingGateOffs.remove(gateKey(capturedTrackIdx * 256 + ch, note))?.cancel(false)
                                    }
                                    val headsGen = midiController.triggerGenericChord(chordNotes, NoteOwner.track(capturedTrackIdx, capturedPhIdx))
                                    for ((idx, note) in transformedNotes.withIndex()) {
                                        val gk = gateKey(capturedTrackIdx * 256 + ch, note)
                                        pendingGateOffs[gk] = gateOffScheduler.schedule({
                                            if (capturedOverlap) {
                                                midiController.sendGenericNoteOffSafe(ch, note, NoteOwner.track(capturedTrackIdx, capturedPhIdx), headsGen)
                                            } else {
                                                midiController.sendGenericNoteOff(ch, note, NoteOwner.track(capturedTrackIdx, capturedPhIdx), headsGen)
                                            }
                                        }, gateNsOf[idx], java.util.concurrent.TimeUnit.NANOSECONDS)
                                    }
                                }
                                if (phDelayNs > 0) transportGate.schedule(gateOffScheduler, phDelayNs, headTrigger) else headTrigger.run()
                                // What this head plays, for the ring to flash when it is heard.
                                headHits.set(trackIdx * 4 + phIdx, LoopHit(
                                    hitIds.incrementAndGet(), rawIdx, tickStartNs + phDelayNs,
                                    ((chordNotes.maxOfOrNull { it.third } ?: stepData.velocity) / 127f).coerceIn(0f, 1f), 1
                                ))
                            }
                        }

                        // Store visual position before advancing
                        phState.visualStepIndex = ((phState.stepIndex + phConfig.delaySteps) % track.stepCount + track.stepCount) % track.stepCount

                        // Advance playhead step
                        val (nextIdx, nextFwd) = GlitchEngine.nextStepIndex(
                            phState.stepIndex, track.stepCount, phConfig.direction, phState.pendulumForward, playbackRng
                        )
                        phState.stepIndex = nextIdx
                        phState.pendulumForward = nextFwd
                    }
                }
            }

            // ── Primary track step advancement ──
            val subUnits = track.clockDivision.subUnits
            val tickStartPosition = state.stepPosition
            val stepsDueThisTick = StepClock.stepsDue(tickStartPosition, subUnits)
            state.stepPosition += subUnits

            // No step falls in this tick: the track is still on the step it last played, which the
            // buffer already holds. Writing stepIndex here reported the step still to come, without
            // the offset, so a slow track's playhead ran ahead and an offset one showed another step.
            if (stepsDueThisTick == 0) continue

            // Divisions faster than 1/16 owe more than one step per base tick. Each is
            // offset to its own place inside the tick — emitting them together is what
            // made 1/32 fire in pairs and triplets land in clumps.
            for (subStepIdx in 0 until stepsDueThisTick) {
                val subTickDelayNs = StepClock.subTickFraction(
                    tickStartPosition, subUnits, subStepIdx
                ) * stepNs

                val stepIdx = when {
                    p.isBeatRepeat -> frozenCounters[trackIdx] + (state.stepIndex % p.beatRepeatLength)
                    track.perTrackBeatRepeatLength > 0 && perTrackFrozenStarts[trackIdx] >= 0 ->
                        perTrackFrozenStarts[trackIdx] + (state.stepIndex % track.perTrackBeatRepeatLength)
                    else -> state.stepIndex
                }

                val safeStepIdx = (stepIdx + track.offset) % track.stepCount
                // When and which step this is, for placing notes played on a MIDI keyboard.
                stepClockAt.set(trackIdx, System.nanoTime() + subTickDelayNs.toLong())
                stepClockIdx.set(trackIdx, safeStepIdx)
                stepClockNs.set(trackIdx, track.clockDivision.stepNs(stepNs))
                trackClocks.set(trackIdx, LoopClock(
                    safeStepIdx, tickStartNs + subTickDelayNs.toLong(), track.clockDivision.stepNs(stepNs),
                    LoopClock.travel(track.direction, state.stepIndex, state.pendulumForward, track.stepCount), track.stepCount
                ))
                newStepVisuals[trackIdx] = safeStepIdx
                val stepData = effectiveSteps(trackIdx, track)[safeStepIdx]

                val shouldPlay = HeadGate.audible(track, hasSolo)
                // Heads on with the track's own playhead switched off: it keeps time and keeps the
                // record of conditions the other heads read, and sounds nothing.
                val mainSounds = HeadGate.mainSounds(track.headsConfig)

                // Check if step should be active (considering Logic / Euclidean mode)
                val isStepActive = if (track.logic.enabled &&
                    track.logic.sourceA in p.tracks.indices &&
                    track.logic.sourceB in p.tracks.indices) {
                    // Logic mode: derive trigger from two source tracks
                    val srcAActive = getSourceStepActive(
                        track.logic.sourceA, p.tracks[track.logic.sourceA], trackStates[track.logic.sourceA]
                    )
                    val srcBActive = getSourceStepActive(
                        track.logic.sourceB, p.tracks[track.logic.sourceB], trackStates[track.logic.sourceB]
                    )
                    val logicResult = when (track.logic.operation) {
                        LogicOp.AND -> srcAActive && srcBActive
                        LogicOp.OR -> srcAActive || srcBActive
                        LogicOp.XOR -> srcAActive xor srcBActive
                        LogicOp.NAND -> !(srcAActive && srcBActive)
                        LogicOp.A_NOT_B -> srcAActive && !srcBActive
                        LogicOp.B_NOT_A -> srcBActive && !srcAActive
                    }
                    logicResult  // Logic result drives triggers directly — no step mask needed
                } else if (track.logic.enabled) {
                    false // Sources out of range — skip trigger
                } else if (track.euclidean.enabled) {
                    // In Euclidean mode, use cached pattern (regenerate only when settings change)
                    if (track.euclidean != state.cachedEuclideanSettings) {
                        state.cachedEuclideanPattern = com.atomoutput.kollatz.logic.EuclideanRhythm.generate(track.euclidean)
                        state.cachedEuclideanSettings = track.euclidean
                    }
                    safeStepIdx < state.cachedEuclideanPattern.size && state.cachedEuclideanPattern[safeStepIdx]
                } else {
                    stepData.isActive
                }

                // Apply probability mask (Euclidean-based step thinning)
                val passedMask = !isStepActive || probabilityMaskPasses(track, state, safeStepIdx)

                // --- Resolve trigger lane step indices ---
                fun getTriggerLaneStepIdx(lane: TriggerLane): Int {
                    return if (lane.isCoupled) safeStepIdx % lane.stepCount
                    else triggerLaneStates[trackIdx to lane.type]?.stepIndex?.let { it % lane.stepCount } ?: 0
                }
                // Cache trigger lane lookups — once per track instead of per-tick find()
                val skipLane = track.triggerLanes.find { it.type == TriggerLaneType.SKIP }
                val accentLane = track.triggerLanes.find { it.type == TriggerLaneType.ACCENT }
                val gateLane = track.triggerLanes.find { it.type == TriggerLaneType.GATE }
                val slideLane = track.triggerLanes.find { it.type == TriggerLaneType.SLIDE }

                val isSkipped = skipLane != null && skipLane.steps.getOrNull(getTriggerLaneStepIdx(skipLane))?.active == true

                // A tie holds its pitches, not the track (see TieHolds): a note a tie is already
                // holding is not struck again, and a step whose every note is held has nothing
                // left to play.
                state.ties.advance()
                val stepNotes = stepData.notes.ifEmpty { listOf(stepData.fallbackNote(track.genericConfig.noteNumber)) }
                val struckNotes: List<StepNote>? =
                    if (state.ties.anyHeld()) state.ties.strikeNotes(stepNotes) else null
                val isTied = struckNotes?.isEmpty() == true

                if (isStepActive && passedMask && shouldPlay && !isSkipped && !isTied) {
                    val fillActive = p.isFillActive || track.perTrackFillActive
                    val conditionMet = GlitchEngine.evaluateCondition(
                        stepData.condition, state.patternLoopCount, fillActive, playbackRng,
                        previous = state.lastCondition,
                        // Tracks are ticked in order, so the one before has already had its turn.
                        neighbour = trackStates.getOrNull(trackIdx - 1)?.lastCondition ?: false
                    )
                    if (stepData.condition.remembered) state.lastCondition = conditionMet
                    val probPass = when (stepData.condition) {
                        StepCondition.PERCENT_50, StepCondition.PERCENT_25, StepCondition.PERCENT_75 -> true
                        else -> playbackRng.nextFloat() < stepData.probability
                    }

                    if (conditionMet && probPass && mainSounds) {

                        val isAccented = accentLane != null &&
                            accentLane.steps.getOrNull(getTriggerLaneStepIdx(accentLane))?.active == true
                        val effectiveGateLane = if (gateLane != null) {
                            val gateValue = gateLane.steps.getOrNull(getTriggerLaneStepIdx(gateLane))?.value ?: 64
                            (gateValue / 127f).coerceIn(0.1f, 1.0f)
                        } else null
                        val isSliding = slideLane != null &&
                            slideLane.steps.getOrNull(getTriggerLaneStepIdx(slideLane))?.active == true

                        // Swing and microtiming shift a step by a proportion of its own
                        // length, so they scale with the track's division rather than the
                        // sixteenth-note base tick. Gates and retrigs below use it too.
                        val trackStepNs = track.clockDivision.stepNs(stepNs)
                        val effectiveSwing = if (track.swing != 50) track.swing else p.masterSwing
                        val totalDelayNs = StepTiming.triggerOffsetNs(
                            subTickDelayNs, trackStepNs, safeStepIdx, effectiveSwing, stepData.microTiming
                        )

                        // Capture previous p-lock state BEFORE updating it
                        val prevHadLock = state.lastStepHadLock

                        // Update p-lock state synchronously so next tick reads it correctly
                        state.lastStepHadLock = stepData.motionLock?.genericCCOverrides != null
                        val prevHadVoiceLock = state.lastStepHadVoiceLock
                        state.lastStepHadVoiceLock = !stepData.motionLock?.voiceOverrides.isNullOrEmpty()

                        // Capture values for trigger processing
                        val triggerTrackIdx = trackIdx
                        val triggerTrack = track
                        val triggerStep = stepData
                        val capturedAccent = isAccented
                        val capturedGate = effectiveGateLane
                        val capturedSlide = isSliding
                        val isAcidTrack = triggerTrack.genericConfig.acidEnabled
                        val capturedStepNs = trackStepNs
                        // The step this track plays next, for an acid slide to hand its note on to:
                        // the next one in the direction the track is going. In random order it
                        // cannot be known, so a slide there holds for its own step and a half.
                        val capturedNextIdx: Int? = if (track.direction == PlayDirection.RANDOM) null else {
                            val travel = LoopClock.travel(track.direction, state.stepIndex, state.pendulumForward, track.stepCount)
                            ((state.stepIndex + travel).mod(track.stepCount) + track.offset) % track.stepCount
                        }
                        // Each note's own chance, rolled here on the tick thread like the step's.
                        // A note that does not play neither sounds nor holds its pitch.
                        val capturedNotes = (struckNotes ?: stepNotes).let { notes ->
                            if (notes.all { it.chance >= 1f }) notes
                            else notes.filter { it.chance >= 1f || playbackRng.nextFloat() < it.chance }
                        }
                        // Read now, not when the trigger fires: a swung or nudged trigger fires
                        // after this tick has counted the step as played, which cut its tie one
                        // step short, and on the last step of a pass let it run into the next.
                        val capturedStepsLeft = if (track.holdAcrossLoop) track.stepCount - 1
                            else (track.stepCount - state.stepsPlayedInLoop - 1).coerceAtLeast(0)
                        if (!isAcidTrack) {
                            for (note in capturedNotes) {
                                val held = note.withLaneGate(effectiveGateLane).heldSteps
                                state.ties.hold(note.pitch, held.coerceIn(0, capturedStepsLeft))
                            }
                        }

                        // Timed on the scheduled executor, not in coroutines.
                        val config = triggerTrack.genericConfig
                        val ch = config.midiChannel
                        val playsVoice = _channelDestinations.value.forChannel(ch).toInternal
                        // Exact step duration for this clock division (e.g. 1/32 = half of 1/16)
                        val actualStepNs = capturedStepNs

                        // P-LOCK CCs shape the note they precede, so each branch below
                        // emits them inside the same transaction as its trigger — see
                        // MidiController.transaction for why order is not otherwise kept.
                        val applyGenericLocks: () -> Unit = {
                            // Whatever this track's last glide has still to send is stale now:
                            // left to run, it could land after the values set here.
                            val glide = lockGlides.incrementAndGet(triggerTrackIdx)
                            // Restore base CCs if previous step had generic P-LOCK overrides
                            if (prevHadLock && triggerStep.motionLock?.genericCCOverrides == null) {
                                // Forced: this undoes a P-LOCK the app just applied.
                                // Skipping it would strand the parameter at the locked value.
                                sendEffectiveGenericCCs(triggerTrackIdx, config, force = true)
                            }

                            // Locks on the internal voice go straight to the engine, whose queue then
                            // holds them ahead of this step's notes, which are still to be sent. The
                            // part is put back first when the track's last step locked it, so a
                            // value this step does not lock is the project's again.
                            if (playsVoice) {
                                if (prevHadVoiceLock) publishPart(ch, project.current.internalParts.bounded().forChannel(ch))
                                triggerStep.motionLock?.voiceOverrides?.forEach { (param, v) ->
                                    AudioEngine.setPartParam(ch, param, v / 127f)
                                }
                            }

                            // Apply generic P-LOCK CC overrides — at once, or gliding in over
                            // the step from where each controller was when the step slides.
                            val genericOverrides = triggerStep.motionLock?.genericCCOverrides
                            if (genericOverrides != null) {
                                for ((sliderId, value) in genericOverrides) {
                                    val slider = config.ccSliders.find { it.id == sliderId } ?: continue
                                    val lockCh = slider.channel ?: ch
                                    val from = if (triggerStep.slide) midiController.lastCC(lockCh, slider.ccNumber) else null
                                    val points = if (from != null) LockSlide.points(from, value, actualStepNs) else emptyList()
                                    if (points.isEmpty()) {
                                        midiController.sendCC(lockCh, slider.ccNumber, value)
                                    } else {
                                        for ((atNs, v) in points) {
                                            transportGate.schedule(gateOffScheduler, atNs, Runnable {
                                                if (lockGlides.get(triggerTrackIdx) == glide) midiController.sendCC(lockCh, slider.ccNumber, v)
                                            })
                                        }
                                    }
                                }
                            }
                        }

                        // One chord per offset, each at its own time. The step's locks
                        // shape every note on it, so they go with the chord at the step's
                        // own time or, when every note starts late, on their own then.
                        val playChord = { group: List<StepNote>, withLocks: Boolean ->
                            val chordNotes = group.map { note ->
                                Triple(ch, note.pitch, if (capturedAccent) 127 else note.velocity)
                            }
                            if (triggerStep.retrigCount <= 1) {
                                for (note in group) {
                                    pendingGateOffs.remove(gateKey(triggerTrackIdx * 256 + ch, note.pitch))?.cancel(false)
                                }
                                val triggerGen = midiController.transaction {
                                    if (withLocks) applyGenericLocks()
                                    midiController.triggerGenericChord(chordNotes, NoteOwner.track(triggerTrackIdx))
                                }
                                for (note in group) {
                                    val noteGateNs = StepTiming.noteGateNs(
                                        actualStepNs, note.withLaneGate(capturedGate), capturedStepsLeft
                                    )
                                    val gk = gateKey(triggerTrackIdx * 256 + ch, note.pitch)
                                    pendingGateOffs[gk] = gateOffScheduler.schedule({
                                        midiController.sendGenericNoteOff(ch, note.pitch, NoteOwner.track(triggerTrackIdx), triggerGen)
                                    }, noteGateNs, java.util.concurrent.TimeUnit.NANOSECONDS)
                                }
                            } else {
                                // Retrigs still need sequential timing — dedicated thread to avoid blocking sequencer.
                                // The burst spans delays, so the locks go out as their own unit ahead of it.
                                if (withLocks) midiController.transaction { applyGenericLocks() }
                                val burstGate = capturedGate ?: group.first().gate
                                PlaybackEngine.retrigScope.launch {
                                    fireRetrigsGenericBatched(
                                        chordNotes, triggerStep.copy(gateLength = burstGate), actualStepNs,
                                        NoteOwner.track(triggerTrackIdx)
                                    )
                                }
                            }
                        }
                        val chords = if (isAcidTrack) emptyMap() else capturedNotes.groupBy { it.offset }

                        // What is heard, for the ring to flash: the step, when (swing and micro-timing
                        // included), how hard, how many times. Not when every note failed its chance.
                        if (isAcidTrack || capturedNotes.isNotEmpty()) {
                            val heard = when {
                                isAcidTrack -> if (capturedAccent) config.acidConfig.accentVelocity else config.acidConfig.baseVelocity
                                capturedAccent -> 127
                                else -> capturedNotes.maxOf { it.velocity }
                            }
                            trackHits.set(triggerTrackIdx, LoopHit(
                                hitIds.incrementAndGet(), safeStepIdx, tickStartNs + totalDelayNs.coerceAtLeast(0L),
                                (heard / 127f).coerceIn(0f, 1f), triggerStep.retrigCount.coerceIn(1, 8)
                            ))
                        }

                        // Build trigger action as a Runnable (captures all needed state)
                        val triggerAction = Runnable {
                            if (isAcidTrack) {
                                // ── 303-style acid playback ──
                                val acidCfg = config.acidConfig
                                val note = triggerStep.notes.firstOrNull()?.pitch ?: config.noteNumber
                                val vel = (if (capturedAccent) acidCfg.accentVelocity
                                           else acidCfg.baseVelocity).coerceIn(1, 127)

                                // Mirror accent to a CC for synths that ignore
                                // velocity — sent before the note so the target
                                // parameter is in place when the envelope fires.
                                val acidSetup: () -> Unit = {
                                    applyGenericLocks()
                                    acidCfg.accentCcNumber?.let { cc ->
                                        midiController.sendCC(ch, cc.coerceIn(0, 127), vel)
                                    }
                                }

                                // Ratchets re-articulate the note, so they are
                                // incompatible with the slide hand-off below;
                                // the generator never sets both on one step.
                                val ratchets = triggerStep.retrigCount.coerceIn(1, 8)
                                if (ratchets > 1 && !capturedSlide) {
                                    // The burst spans delays, so setup goes out as its
                                    // own unit ahead of it rather than inside one.
                                    midiController.transaction { acidSetup() }
                                    val prev = acidSlideNotes.remove(triggerTrackIdx)
                                    if (prev != null) {
                                        midiController.sendGenericNoteOff(prev.first, prev.second, NoteOwner.track(triggerTrackIdx), prev.third)
                                    }
                                    PlaybackEngine.retrigScope.launch {
                                        fireRetrigsGenericBatched(
                                            listOf(Triple(ch, note, vel)),
                                            triggerStep.copy(
                                                gateLength = triggerStep.gateLength.coerceIn(0.1f, 1.0f)
                                            ),
                                            actualStepNs,
                                            NoteOwner.track(triggerTrackIdx)
                                        )
                                    }
                                    return@Runnable
                                }

                                val acidGen = midiController.transaction {
                                    acidSetup()
                                    midiController.triggerGeneric(ch, note, vel, NoteOwner.track(triggerTrackIdx))
                                }

                                val prevSlideNote = acidSlideNotes.remove(triggerTrackIdx)
                                if (prevSlideNote != null) {
                                    val prevGen = prevSlideNote.third
                                    gateOffScheduler.schedule({
                                        midiController.sendGenericNoteOff(prevSlideNote.first, prevSlideNote.second, NoteOwner.track(triggerTrackIdx), prevGen)
                                    }, 10L, java.util.concurrent.TimeUnit.MILLISECONDS)
                                }

                                if (capturedSlide) {
                                    val nextStep = capturedNextIdx?.let { triggerTrack.steps.getOrNull(it) }
                                    val nextHasNote = nextStep?.isActive == true && nextStep.notes.isNotEmpty()
                                    if (nextHasNote) {
                                        acidSlideNotes[triggerTrackIdx] = Triple(ch, note, acidGen)
                                    } else {
                                        val sustainNs = (actualStepNs * 1.5).toLong()
                                        gateOffScheduler.schedule({
                                            midiController.sendGenericNoteOff(ch, note, NoteOwner.track(triggerTrackIdx), acidGen)
                                            acidSlideNotes.remove(triggerTrackIdx)
                                        }, sustainNs, java.util.concurrent.TimeUnit.NANOSECONDS)
                                    }
                                } else {
                                    val gateNs = (actualStepNs * 0.5).toLong()
                                    gateOffScheduler.schedule({
                                        midiController.sendGenericNoteOff(ch, note, NoteOwner.track(triggerTrackIdx), acidGen)
                                    }, gateNs, java.util.concurrent.TimeUnit.NANOSECONDS)
                                }
                            } else {
                                // ── Standard generic track playback ──
                                // Every note of this step failed its own chance: nothing plays,
                                // as when the step fails its chance.
                                if (capturedNotes.isEmpty()) return@Runnable

                                val onTime = chords[0]
                                if (onTime != null) playChord(onTime, true)
                                else midiController.transaction { applyGenericLocks() }
                            }
                        }

                        // Schedule trigger with swing/micro-timing delay, or fire inline
                        if (totalDelayNs > 0) {
                            transportGate.schedule(gateOffScheduler, totalDelayNs, triggerAction)
                        } else {
                            triggerAction.run()
                        }
                        // Chords that start part-way into the step are scheduled here, beside
                        // the step's own trigger rather than from inside it, so a Stop landing
                        // between the two cannot let a late chord through.
                        for ((offset, group) in chords) {
                            if (offset == 0) continue
                            transportGate.schedule(
                                gateOffScheduler,
                                totalDelayNs.coerceAtLeast(0L) + StepTiming.noteOffsetNs(actualStepNs, offset),
                                Runnable { playChord(group, false) }
                            )
                        }
                    }
                }

                // Advance step
                val (nextIdx, nextForward) = GlitchEngine.nextStepIndex(
                    state.stepIndex, track.stepCount, track.direction, state.pendulumForward, playbackRng
                )
                state.stepIndex = nextIdx
                state.pendulumForward = nextForward

                // Loop detection: count steps played, trigger loop when we've played stepCount steps
                state.stepsPlayedInLoop++
                if (state.stepsPlayedInLoop >= track.stepCount) {
                    state.stepsPlayedInLoop = 0
                    state.patternLoopCount++
                    if (!track.holdAcrossLoop) state.ties.clear() // a tie ends with its pass
                    // The last step's locks are not forgotten at the loop: the next pass's first
                    // step has to put back what they set, or an unlocked step plays the locked value.

                    when (CompositionAdvance.onLoop(
                        track.compositionConfig, track.isGenerative, p.masterGenerative
                    )) {
                        CompositionAdvance.OnLoop.CONTINUE_ENGINE -> {
                            state.compositionGeneration++
                            // Coalesced: several tracks can finish a pattern on the same
                            // tick, and each one used to launch a regeneration of the
                            // whole graph. One per tick is enough — generateAll resolves
                            // every track anyway.
                            compositionAdvanced = true
                        }

                        CompositionAdvance.OnLoop.RANDOMIZE -> {
                            state.generativeLoopCounter++
                            if (state.generativeLoopCounter >= track.generativeBars) {
                                state.generativeLoopCounter = 0
                                generativeRandomizeTrack(trackIdx)
                            }
                        }

                        CompositionAdvance.OnLoop.NOTHING -> {}
                    }
                }
            }

            // (HEADS processing moved above primary track accumulator — runs every tick independently)
        }

        // One rebuild for however many anchors came round on this tick.
        if (compositionAdvanced) advanceCompositionGenerations()

        // --- Modulation lanes playback ---
        for (trackIdx in 0 until activeTrackCount) {
            val track = p.tracks[trackIdx]
            for (lane in track.modulationLanes) {
                val laneKey = trackIdx to lane.id
                // Muted or switched off, it has no playhead: left in place, its clock froze the
                // lane ring's head at the step it stopped on.
                if (!lane.isActive || lane.isMuted) { laneClocks.remove(laneKey); continue }
                val laneState = laneStates.getOrPut(laneKey) { LanePlayState() }
                // A lane on the voice, where the rig sends this track there. It sends every one of
                // its steps rather than each change: the part can be sent again between them.
                val voiceTarget = lane.targetParam as? ModTarget.Voice
                val voiceChannel = voiceChannelFor(trackIdx, p)
                val reachesVoice = voiceTarget != null && _channelDestinations.value.forChannel(voiceChannel).toInternal
                if (reachesVoice) voiceModulation.keep(voiceChannel, voiceTarget!!.param)

                // Advance the lane by its own clock division
                val laneSubUnits = lane.clockDivision.subUnits
                val laneStart = laneState.stepPosition
                val laneStepsDue = StepClock.stepsDue(laneStart, laneSubUnits)
                laneState.stepPosition += laneSubUnits

                for (laneSubStep in 0 until laneStepsDue) {

                    val stepIdx = laneState.stepIndex % lane.stepCount
                    val stepValue = lane.steps.getOrElse(stepIdx) { LaneStep() }.value

                    if (voiceTarget != null) {
                        if (reachesVoice) {
                            voiceModulation.hold(voiceChannel, voiceTarget.param, stepValue)
                            AudioEngine.setPartParam(voiceChannel, voiceTarget.param, stepValue / 127f)
                            laneState.lastValue = stepValue
                        }
                    } else if (stepValue != laneState.lastValue) {
                        // Send CC if value changed. Generic mode: look up CC from generic config
                        val laneTrack = p.tracks[trackIdx]
                        if (midiController.isVelocityTarget(lane.targetParam)) {
                            // Velocity lane handled at trigger time
                        } else {
                            val result = midiController.getGenericCCForParam(lane.targetParam, laneTrack.genericConfig)
                            if (result != null) {
                                val (ccNumber, channel) = result
                                midiController.sendCC(channel, ccNumber, stepValue)
                                laneState.lastValue = stepValue
                            }
                        }
                    }

                    // Where the lane is, for its ring's playhead.
                    laneClocks[laneKey] = LoopClock(
                        stepIdx, tickStartNs + (StepClock.subTickFraction(laneStart, laneSubUnits, laneSubStep) * stepNs).toLong(),
                        lane.clockDivision.stepNs(stepNs),
                        LoopClock.travel(lane.direction, laneState.stepIndex, laneState.pendulumForward, lane.stepCount), lane.stepCount
                    )

                    // Advance lane step (direction-aware)
                    val (nextIdx, nextFwd) = GlitchEngine.nextStepIndex(
                        laneState.stepIndex, lane.stepCount, lane.direction, laneState.pendulumForward, playbackRng
                    )
                    laneState.stepIndex = nextIdx
                    laneState.pendulumForward = nextFwd
                }
            }
        }
        // A voice setting no lane or LFO drove this tick goes back to the part's.
        voiceModulation.endTick { ch -> publishPart(ch, project.current.internalParts.bounded().forChannel(ch)) }

        // --- Trigger lane tick advancement (decoupled lanes only) ---
        for (trackIdx in 0 until activeTrackCount) {
            val track = p.tracks[trackIdx]
            for (lane in track.triggerLanes) {
                val key = trackIdx to lane.type
                // A coupled lane reads the track's own step: its clock is the track's (trigClock).
                if (lane.isCoupled) continue
                val tlState = triggerLaneStates.getOrPut(key) { TriggerLanePlayState() }

                // Trigger lanes are sampled by the track that reads them rather than
                // scheduled, so they only need to advance at the right rate.
                val tlSubUnits = lane.clockDivision.subUnits
                val tlStart = tlState.stepPosition
                val tlStepsDue = StepClock.stepsDue(tlStart, tlSubUnits)
                tlState.stepPosition += tlSubUnits

                for (tlSubStep in 0 until tlStepsDue) {
                    // The step a track reads from this boundary on is the one the lane is on
                    // before it advances: tracks read the lane earlier in the tick than this.
                    // Publishing the advanced step put the lane's playhead a step ahead of
                    // what was played.
                    trigClocks[key] = LoopClock(
                        tlState.stepIndex % lane.stepCount, tickStartNs + (StepClock.subTickFraction(tlStart, tlSubUnits, tlSubStep) * stepNs).toLong(),
                        lane.clockDivision.stepNs(stepNs),
                        LoopClock.travel(lane.direction, tlState.stepIndex % lane.stepCount, tlState.pendulumForward, lane.stepCount), lane.stepCount
                    )
                    val (nextIdx, nextFwd) = GlitchEngine.nextStepIndex(
                        tlState.stepIndex, lane.stepCount, lane.direction, tlState.pendulumForward, playbackRng
                    )
                    tlState.stepIndex = nextIdx
                    tlState.pendulumForward = nextFwd
                }
            }
        }

        // --- Master generative ---
        if (p.masterGenerative) {
            masterTickCounter++
            if (masterTickCounter >= 16) {
                masterTickCounter = 0
                masterBarCounter++
                if (masterBarCounter >= p.masterGenerativeBars) {
                    masterBarCounter = 0
                    masterGenerativeRandomize()
                    // Auto-evolve is breeding with the app making the pick, so its picks
                    // belong in the lineage beside the user's — but only once there is one.
                    if (_lineage.value.isNotEmpty() && !_breed.value.active) {
                        addLineage("auto", project.current.tracks)
                    }
                }
            }
        }

        // --- Conditional logic evaluation ---
        if (p.conditionalRules.isNotEmpty()) {
            condTickCounter++
            if (condTickCounter >= 16) { // 16 ticks = 1 bar
                condTickCounter = 0
                condBarCounter++
                val trackLoops = (0 until p.tracks.size).associateWith { trackStates.getOrElse(it) { TrackPlayState() }.patternLoopCount }
                val rng = Random(System.nanoTime())
                val firedRules = ConditionalEvaluator.evaluate(
                    p.conditionalRules, condBarCounter, trackLoops, p.tracks,
                    { idx -> effectiveSteps(idx, p.tracks[idx]) },
                    rng
                )
                if (firedRules.isNotEmpty()) {
                    val startingOutput = compositionSteps
                    // Applied here rather than inside the action, because the counters are
                    // playback state and this thread owns them. Read after, so the
                    // regeneration below prints the generation the jump landed on.
                    for ((idx, jump) in ConditionalEvaluator.generationJumps(firedRules, p.tracks.size)) {
                        trackStates.getOrNull(idx)?.let { it.compositionGeneration += jump }
                    }
                    val generations = compositionGenerations()
                    PlaybackEngine.scope.launch {
                        val baseline = project.current
                        var current = baseline
                        var output = startingOutput
                        for (rule in firedRules) {
                            val applied = ConditionalEvaluator.applyAction(rule, current, output, rng)
                            current = applied.patch
                            output = applied.steps
                        }
                        // Reprint so parameter changes an action made take effect.
                        val hasCompositionTracks = current.tracks.any {
                            it.compositionConfig.engine != CompositionEngineType.NONE
                        }
                        if (hasCompositionTracks) {
                            noteEngines { CompositionEngine.generate(current, generations, output) }?.let { result ->
                                current = result.patch
                                output = output + result.steps
                                replaceCompositionCcValues(result.ccValues)
                            }
                        }
                        publishCompositionOutput(output)
                        if (current != baseline) project.replaceIf(baseline, current)
                    }
                }
            }
        }

        // Composition live evolution mode
        if (p.compositionLiveMode) {
            liveTickCounter++
            if (liveTickCounter >= 16) {
                liveTickCounter = 0
                liveBarCounter++
                if (liveBarCounter >= p.compositionLiveBars.coerceAtLeast(1)) {
                    liveBarCounter = 0
                    liveIterCount++
                    val liveIter = liveIterCount
                    autoRegenJob?.cancel()
                    // Read on the tick thread, which owns trackStates, rather than inside
                    // the coroutine — the counters move on every loop.
                    val generations = compositionGenerations()
                    val held = compositionSteps
                    PlaybackEngine.scope.launch {
                        val baseline = project.current
                        val result = noteEngines {
                            CompositionEngine.iterate(baseline, liveIter, baseline.compositionDrift, generations, held)
                        } ?: return@launch
                        publishCompositionResult(result)
                        // The seed jump and any perturbed engine parameters are real
                        // edits to the project, so they still wait for a bar boundary and
                        // still drop if the project moved on underneath them.
                        pendingRegen.stage(baseline, result.patch)
                    }
                }
            }
        }

        // Snapshot morphing — advance morph progress every bar
        if (p.morphTargetKey.isNotEmpty()) {
            morphTickCounter++
            if (morphTickCounter >= 16) {
                morphTickCounter = 0
                morphBarCounter++
                val totalBars = p.morphBars.coerceAtLeast(1)
                val newProgress = (morphBarCounter.toFloat() / totalBars).coerceIn(0f, 1f)
                // These counters belong to the tick thread. Capture them before the
                // asynchronous graph pass rather than reading moving state inside it.
                val generations = compositionGenerations()
                val previous = compositionSteps
                val source = morphSourceSnapshot
                PlaybackEngine.scope.launch {
                    val baseline = project.current
                    val frame = CompositionArrangement.advanceMorph(
                        baseline, source, newProgress, previous
                    )
                    if (frame.complete) {
                        if (frame.patch == baseline || project.replaceIf(baseline, frame.patch)) {
                            frame.restoredSteps?.let {
                                publishCompositionOutput(it)
                                replaceCompositionCcValues(emptyList())
                            }
                            morphSourceSnapshot = null
                        }
                    } else {
                        val result = noteEngines {
                            CompositionEngine.generate(frame.patch, generations, previous)
                        } ?: return@launch
                        if (project.replaceIf(baseline, result.patch)) {
                            publishCompositionResult(result)
                        }
                    }
                }
            }
        }

        if (p.isBeatRepeat && frozenCounters.all { it == 0 }) {
            frozenCounters = IntArray(16) { trackStates.getOrElse(it) { TrackPlayState() }.stepIndex }
        }

        // Emit HEADS playhead positions (reuse buffer to avoid per-tick allocation)
        headsStepsBuffer.clear()
        for (trackIdx in 0 until activeTrackCount) {
            val track = p.tracks[trackIdx]
            if (track.headsConfig.enabled) {
                for (phIdx in 1..3) {
                    val phConfig = track.headsConfig.playheads.getOrNull(phIdx) ?: continue
                    if (!phConfig.enabled) continue
                    val phState = headsPlayStates[trackIdx][phIdx]
                    headsStepsBuffer[trackIdx to phIdx] = phState.visualStepIndex
                }
            }
        }
        if (headsStepsBuffer != _headsCurrentSteps.value) _headsCurrentSteps.value = HashMap(headsStepsBuffer)

        // Only emit when step visuals actually changed (IntArray uses reference equality,
        // so we must compare content manually to avoid unnecessary StateFlow emissions)
        val oldSteps = _currentSteps.value
        var stepsChanged = false
        for (i in 0 until 17) {
            if (newStepVisuals[i] != oldSteps[i]) { stepsChanged = true; break }
        }
        if (stepsChanged) _currentSteps.value = newStepVisuals.clone()
    }

    /** Master generative: randomize everything but preserve master/generative settings, respecting density + intensity */
    private fun masterGenerativeRandomize() {
        val rng = Random(System.nanoTime())
        updatePatch { patch ->
            val sc = patch.scaleConfig
            val masterIntensity = patch.randIntensity
            val newPatch = GlitchEngine.generatePatchFromSeed(rng.nextLong(), sc, masterIntensity)
            val masterDens = patch.masterDensity
            // Blend each track using per-track or master intensity/density
            val blendedTracks = patch.tracks.mapIndexed { idx, current ->
                if (current.compositionConfig.engine != CompositionEngineType.NONE) return@mapIndexed current
                if (idx in patch.randProtectedTracks) return@mapIndexed current
                val intensity = if (current.randIntensity != 100) current.randIntensity else masterIntensity
                val density = if (current.density != 35) current.density else masterDens
                val randomized = newPatch.tracks.getOrElse(idx) { GlitchEngine.generateRandomTrack(idx, rng, sc, intensity) }
                val blended = if (intensity < 100) {
                    GlitchEngine.blendTrack(current, randomized, intensity)
                } else randomized
                val withTriggers = GlitchEngine.randomizeTriggers(blended, rng, density, sc)
                val newConfig = randomizeGenericCCs(current.genericConfig, rng, intensity)
                // Preserve per-track settings
                withTriggers.copy(
                    isGenerative = current.isGenerative,
                    generativeBars = current.generativeBars,
                    mute = current.mute,
                    solo = current.solo,
                    density = current.density,
                    offset = current.offset,
                    randIntensity = current.randIntensity,
                    modulationLanes = current.modulationLanes,
                    triggerLanes = current.triggerLanes,
                    euclidean = current.euclidean,
                    logic = current.logic,
                    genericLfos = current.genericLfos,
                    genericConfig = newConfig,
                    acidPattern = current.acidPattern,
                    compositionConfig = current.compositionConfig,
                    headsConfig = current.headsConfig
                )
            }
            patch.copy(
                tracks = blendedTracks,
                masterSeed = newPatch.masterSeed,
                masterGenerative = true,
                masterGenerativeBars = patch.masterGenerativeBars,
                sendMidiClock = patch.sendMidiClock,
                useExternalClock = patch.useExternalClock,
                isFillActive = patch.isFillActive,
                isHalfTime = patch.isHalfTime,
                isBeatRepeat = patch.isBeatRepeat,
                beatRepeatLength = patch.beatRepeatLength,
                masterSwing = patch.masterSwing,
                paramScatter = patch.paramScatter,
                masterDensity = patch.masterDensity,
                randIntensity = patch.randIntensity,
                scaleConfig = patch.scaleConfig,
                compositionSeed = patch.compositionSeed,
                conditionalRules = patch.conditionalRules,
                compositionSnapshots = patch.compositionSnapshots,
                activeSnapshotKey = patch.activeSnapshotKey,
                morphTargetKey = patch.morphTargetKey,
                morphBars = patch.morphBars,
                morphProgress = patch.morphProgress,
                compositionDrift = patch.compositionDrift
            )
        }
        val p = project.current
        p.tracks.forEach { midiController.sendGenericCCs(it.genericConfig) }
    }

    /** Per-track generative: respect per-track density + intensity */
    /**
     * Re-print every composition track at whatever generation it has reached.
     *
     * The whole graph is regenerated rather than the one track that just looped, because
     * Ghost and Counterpoint derive their patterns from a source: advancing an anchor and
     * leaving its listeners alone would leave them harmonising with a bar that is no
     * longer playing. [CompositionEngine.generateAll] already resolves that ordering.
     *
     * Launched rather than run here. The caller is `processBaseTick`, which owes the next
     * step on time and does nothing else synchronously; continuing an attractor's orbit
     * or fast-forwarding a Walk is real arithmetic, and doing it inline would land as a
     * timing glitch on the one beat the listener is waiting for. This mirrors how the
     * conditional-rule path regenerates.
     */
    private fun advanceCompositionGenerations() {
        val generations = compositionGenerations()
        PlaybackEngine.scope.launch {
            val baseline = project.current
            val result = noteEngines { CompositionEngine.generate(baseline, generations, compositionSteps) } ?: return@launch
            publishCompositionResult(result)
            // Pattern and modulation output are runtime state, so an ordinary generation
            // leaves the project alone. Explicit ORGANISM edits can still arrive here.
            if (result.patch != baseline) project.replaceIf(baseline, result.patch)
        }
    }

    /**
     * How far each track's engine has travelled, by track index.
     *
     * Read from the tick thread, which owns [trackStates]; every caller hands the result
     * to a coroutine rather than reaching for the counters from inside one.
     */
    private fun compositionGenerations(): Map<Int, Int> =
        trackStates.indices.associateWith { trackStates[it].compositionGeneration }

    /**
     * The steps [trackIdx] should actually play and draw.
     *
     * An engine track reads what its engine last printed; every other track reads its own.
     * The single place that decides, so that no caller has to remember which kind of track
     * it is holding.
     *
     * The engine is checked on the track rather than trusted from the map, and that guard
     * is load-bearing. Anything that takes an engine off a track — stopping a clip and
     * revealing what it covered, a clip whose config has none, an undo, the picker set to
     * NONE — leaves the last pattern sitting in the output under that index until
     * something reprints. Keyed on the map alone, the track would go on playing an engine
     * it no longer has, and "Stop reveals the track it covered" would be false again.
     */
    private fun effectiveSteps(trackIdx: Int, track: Track): List<SequencerStep> =
        if (track.compositionConfig.engine == CompositionEngineType.NONE) track.steps
        else compositionSteps[trackIdx] ?: track.steps

    /**
     * Hand a freshly generated pattern to playback and to the UI.
     *
     * Swapped rather than staged to a bar boundary, which is what the project-level
     * regeneration has to do. That machinery exists because regeneration *overwrote the
     * project*, so an edit made while it was in flight was lost; output that lives outside
     * the project cannot overwrite anything, so there is nothing to protect against and a
     * pattern that arrives a step into the bar is better than one that waits a whole bar.
     */
    private fun publishCompositionOutput(steps: Map<Int, List<SequencerStep>>) {
        compositionSteps = steps
        _compositionOutput.value = steps
    }

    /** Publish both products of one graph pass without letting either enter the project. */
    private fun publishCompositionResult(result: CompositionEngine.CompositionResult) {
        publishCompositionOutput(result.steps)
        replaceCompositionCcValues(result.ccValues)
    }

    /**
     * Replace the current runtime CC frame and send each changed or removed destination.
     *
     * A removed route restores the slider's saved base. Values are resolved here because
     * only the output boundary knows which channel and CC number a slider id represents.
     */
    private fun replaceCompositionCcValues(values: List<CompositionEngine.ModulatedCc>) {
        val previous = compositionCcValues
        val next = values.associate { (it.trackIndex to it.sliderId) to it.value }
        compositionCcValues = next

        val p = project.current
        for ((trackIdx, sliderId) in previous.keys + next.keys) {
            val config = p.tracks.getOrNull(trackIdx)?.genericConfig ?: continue
            if (config.ccBypass) continue
            val slider = config.ccSliders.find { it.id == sliderId } ?: continue
            val value = next[trackIdx to sliderId] ?: slider.value
            val channel = slider.channel ?: config.midiChannel
            midiController.sendCCFiltered(channel, slider.ccNumber, value)
        }
    }

    /** Reassert the current control frame after transport resets MIDI delivery state. */
    private fun resendCompositionCcValues() {
        val p = project.current
        for ((key, value) in compositionCcValues) {
            val (trackIdx, sliderId) = key
            val config = p.tracks.getOrNull(trackIdx)?.genericConfig ?: continue
            if (config.ccBypass) continue
            val slider = config.ccSliders.find { it.id == sliderId } ?: continue
            val channel = slider.channel ?: config.midiChannel
            midiController.sendCCFiltered(channel, slider.ccNumber, value)
        }
    }

    /** Restore a P-LOCK to the audible base, including any active runtime modulation. */
    private fun sendEffectiveGenericCCs(
        trackIdx: Int,
        config: GenericTrackConfig,
        force: Boolean = false
    ) {
        if (config.ccBypass && !force) return
        val runtime = compositionCcValues
        for (slider in config.ccSliders) {
            val channel = slider.channel ?: config.midiChannel
            val value = runtime[trackIdx to slider.id] ?: slider.value
            midiController.sendCC(channel, slider.ccNumber, value)
        }
    }

    /**
     * Forget what the engines printed, so nothing from the old project is played under a
     * new one. Called wherever the project is replaced wholesale.
     */
    private fun clearCompositionOutput() {
        compositionSteps = emptyMap()
        _compositionOutput.value = emptyMap()
        replaceCompositionCcValues(emptyList())
        for (state in trackStates) state.compositionGeneration = 0
    }

    /**
     * Print the current project's engines at the generation each track has reached.
     *
     * Used after the project is replaced — loaded, undone, restored — where the pattern
     * has to exist before the first tick asks for it.
     */
    private fun regenerateCompositionOutput() {
        val patch = project.current
        if (patch.tracks.none { it.compositionConfig.engine != CompositionEngineType.NONE }) {
            publishCompositionOutput(emptyMap())
            replaceCompositionCcValues(emptyList())
            return
        }
        noteEngines { CompositionEngine.generate(patch, compositionGenerations(), compositionSteps) }
            ?.let(::publishCompositionResult)
    }

    /**
     * [run], one pass of the note engines, or null if it threw: logged, and said in the readout,
     * where a failure stays until it is tapped away. The pattern they printed last plays on.
     *
     * The engines run at launch on the restored session, so one that throws on a setting closed
     * the app at every start, until its data was cleared. An attractor at a fast orbit speed did
     * just that (AttractorRangeTest); this is so the next such fault costs a pattern, not the app.
     */
    private inline fun <T> noteEngines(run: () -> T): T? = try {
        run()
    } catch (e: RuntimeException) {
        Log.e("SequencerVM", "Note engines failed", e)
        _statusMessage.value = "engines failed: ${e.javaClass.simpleName}"
        null
    }

    private fun generativeRandomizeTrack(trackIdx: Int) {
        val rng = Random(System.nanoTime())
        updatePatch { patch ->
            val tracks = patch.tracks.toMutableList()
            val old = tracks[trackIdx]
            val intensity = if (old.randIntensity != 100) old.randIntensity else patch.randIntensity
            val density = if (old.density != 35) old.density else patch.masterDensity
            val sc = patch.scaleConfig
            // Generate fresh track params + randomize steps
            val randomized = GlitchEngine.generateRandomTrack(trackIdx, rng, sc, intensity)
            val blended = if (intensity < 100) {
                GlitchEngine.blendTrack(old, randomized, intensity)
            } else randomized
            var newTrack = GlitchEngine.randomizeTrackSteps(blended, rng, sc, intensity)
            newTrack = GlitchEngine.randomizeTriggers(newTrack, rng, density, sc)
            val newConfig = randomizeGenericCCs(old.genericConfig, rng, intensity)
            // Preserve generative settings + mute/solo state + per-track settings
            tracks[trackIdx] = newTrack.copy(
                isGenerative = old.isGenerative,
                generativeBars = old.generativeBars,
                mute = old.mute,
                solo = old.solo,
                density = old.density,
                offset = old.offset,
                randIntensity = old.randIntensity,
                modulationLanes = old.modulationLanes,
                triggerLanes = old.triggerLanes,
                euclidean = old.euclidean,
                logic = old.logic,
                genericLfos = old.genericLfos,
                genericConfig = newConfig,
                acidPattern = old.acidPattern,
                compositionConfig = old.compositionConfig,
                headsConfig = old.headsConfig
            )
            patch.copy(tracks = tracks)
        }
        // Reset motion lock state to avoid stale restore on new pattern
        trackStates[trackIdx].lastStepHadLock = false
        val updatedTrack = project.current.tracks[trackIdx]
        midiController.sendGenericCCs(updatedTrack.genericConfig)
    }

    /**
     * Precision delay using hybrid coarse-sleep + spin-wait.
     * Same strategy as the main sequencer loop for sub-millisecond accuracy.
     */
    private suspend fun precisionDelayNs(durationNs: Long) {
        if (durationNs <= 0) return
        val targetNs = System.nanoTime() + durationNs

        // Stage 1 — coarse suspend. The only stage that releases the dispatcher
        // thread, so it covers as much of the wait as delay()'s ~1ms resolution
        // safely allows. Bursts on other tracks run during it.
        val coarseMs = (durationNs - COARSE_MARGIN_NS) / 1_000_000L
        if (coarseMs > 1) delay(coarseMs - 1)

        // Stage 2 — park the remainder minus a short spin window. Blocks the thread
        // like the spin it replaces, but burns no CPU doing it. This is the same
        // approach the main clock loop uses.
        val parkNs = targetNs - System.nanoTime() - SPIN_WINDOW_NS
        if (parkNs > 0) java.util.concurrent.locks.LockSupport.parkNanos(parkNs)

        // Stage 3 — spin the last ~200us, where park's wakeup jitter would show.
        @Suppress("ControlFlowWithEmptyBody")
        while (System.nanoTime() < targetNs) { }
    }

    /**
     * Consolidated retrig for polyphonic notes: single coroutine interleaves
     * all notes instead of spawning one coroutine per note.
     */
    private suspend fun fireRetrigsGenericBatched(
        notes: List<Triple<Int, Int, Int>>,  // (channel, note, velocity)
        step: SequencerStep, stepNs: Long, owner: Int
    ) {
        val count = step.retrigCount.coerceIn(1, StepTiming.MAX_RETRIG_COUNT)
        val intervalNs = StepTiming.retrigIntervalNs(stepNs, count)
        val gateNs = StepTiming.retrigGateNs(intervalNs, step.gateLength)
        var nextRetrigNs = System.nanoTime()

        // Generation of the chord currently sounding, or -1 when nothing is held.
        var heldGen = -1L
        // The notes of the hit sounding now: each hit can move in pitch, and releases the
        // pitch it struck, not the step's.
        var sounding = notes
        try {
            for (r in 0 until count) {
                if (!currentCoroutineContext().isActive) return
                sounding = notes.map { (ch, note, baseVel) ->
                    Triple(
                        ch, StepTiming.retrigPitch(note, r, step.retrigPitch),
                        StepTiming.retrigVelocity(baseVel, r, count, step.retrigDecay)
                    )
                }
                heldGen = midiController.triggerGenericChord(sounding, owner)

                if (r < count - 1) {
                    precisionDelayNs(StepTiming.retrigReleaseOffsetNs(intervalNs, step.gateLength))
                    for ((ch, note, _) in sounding) {
                        midiController.sendGenericNoteOff(ch, note, owner, heldGen)
                    }
                    heldGen = -1L
                    nextRetrigNs += intervalNs
                    precisionDelayNs(nextRetrigNs - System.nanoTime())
                } else {
                    val finalGen = heldGen
                    val last = sounding
                    heldGen = -1L
                    PlaybackEngine.retrigScope.launch {
                        precisionDelayNs(gateNs)
                        for ((ch, note, _) in last) {
                            midiController.sendGenericNoteOff(ch, note, owner, finalGen)
                        }
                    }
                }
            }
        } finally {
            if (heldGen >= 0) {
                for ((ch, note, _) in sounding) {
                    midiController.sendGenericNoteOff(ch, note, owner, heldGen)
                }
            }
        }
    }

    private fun startClockSender() {
        clockJob = PlaybackEngine.scope.launch {
            var nextTickNs = System.nanoTime()
            var clockTickCount = 0
            while (isActive) {
                midiController.sendClock()
                clockTickCount++
                // A Link session's own tempo, which a whole-number project tempo only rounds.
                val bpm = if (steppingByLink) LinkSession.tempo else project.current.bpm.toDouble()
                val clockIntervalNs = (60_000_000_000.0 / bpm / 24.0).toLong()
                nextTickNs += clockIntervalNs

                // Re-anchor clock phase to sequencer step boundary every 6 ticks (1 sixteenth)
                // to prevent independent drift between clock and note timing
                if (clockTickCount % 6 == 0) {
                    val stepTs = lastStepTimestampNs
                    if (stepTs > 0) {
                        val stepIntervalNs = (60_000_000_000.0 / bpm / 4.0).toLong()
                        // Snap nextTickNs to the next expected step boundary
                        val expectedNextStep = stepTs + stepIntervalNs
                        val drift = nextTickNs - expectedNextStep
                        // Only correct if drift is within one clock interval (avoid jumps on tempo change)
                        if (drift in -clockIntervalNs..clockIntervalNs) {
                            nextTickNs = expectedNextStep
                        }
                    }
                }

                // Precise wait: coarse sleep then spin-wait for the remainder
                val sleepUntil = nextTickNs - 500_000L
                val coarseMs = (sleepUntil - System.nanoTime()) / 1_000_000L
                if (coarseMs > 1) delay(coarseMs - 1)
                @Suppress("ControlFlowWithEmptyBody")
                while (System.nanoTime() < nextTickNs) { }
            }
        }
    }

    /**
     * Cut every source of future MIDI events, without touching the hardware.
     *
     * Shared by [stop] and [panicNoteOff]. Both have to silence the sources —
     * sequencer, clock, retrigs, swing-delayed triggers, gate-offs — before releasing
     * notes, or the releases race against events still being scheduled behind them.
     *
     * Idempotent: safe to call twice, and safe when already stopped.
     */
    private fun cancelScheduledWork() {
        _isPlaying.value = false
        sequencerJob?.cancel()
        clockJob?.cancel()
        // Retrigs live in their own scope, so cancelling sequencerJob does not touch
        // them — they would keep firing Note Ons after the sweep had already run.
        PlaybackEngine.stopRetrigs()
        transportGate.invalidate()
        pendingGateOffs.values.forEach { it.cancel(false) }
        pendingGateOffs.clear()
        // A tick already running when Stop came keeps the sequencer thread until it ends, and can
        // still schedule a swung note, launch a retrig burst or hold an acid slide after the sweep
        // above: the gate admits what is scheduled after it is invalidated. That thread runs one
        // thing at a time, so this runs after that tick and before any tick of a new start.
        PlaybackEngine.scope.launch { sweepAfterStop() }
    }

    /** What a tick that was running when the transport stopped may have left: see [cancelScheduledWork]. */
    private fun sweepAfterStop() {
        transportGate.invalidate()
        PlaybackEngine.stopRetrigs()
        for ((trackIdx, held) in acidSlideNotes) {
            midiController.sendGenericNoteOff(held.first, held.second, NoteOwner.track(trackIdx), held.third)
        }
        acidSlideNotes.clear()
        midiController.releaseAllGenericNotes()
    }

    fun stop() {
        // With start/stop sync, the session stops with this app. A stop that came from the session
        // says so again, which changes nothing.
        if (steppingByLink) {
            LinkSession.stopAt(System.nanoTime())
            steppingByLink = false
        }
        cancelScheduledWork()
        // An audition waiting for a bar line that will not come now: land it.
        _breed.value.pending?.let { applyAudition(it) }
        breedBarTick = 0
        sceneBarTick = 0
        _chainAt.value = -1
        chainBarsLeft = 0
        // A launch waiting for a bar line that will not come now: land it, as breeding does.
        _queuedScene.getAndUpdate { null }?.let { loadClipScene(it) }
        _currentSteps.value = IntArray(17) { -1 }
        stepVisualsBuffer.fill(-1)
        for (i in 0 until 17) { trackClocks.set(i, null); trackHits.set(i, null) }
        for (i in 0 until 17 * 4) { headClocks.set(i, null); headHits.set(i, null) }
        laneClocks.clear()
        trigClocks.clear()
        frozenCounters = IntArray(16) { 0 }
        perTrackFrozenStarts = IntArray(16) { -1 }
        // Trigger lanes keep their places, as tracks do, so an external Continue resumes them
        // together; a start resets both (resetPlayPositions).
        masterTickCounter = 0
        masterBarCounter = 0
        condTickCounter = 0
        condBarCounter = 0
        liveTickCounter = 0
        liveBarCounter = 0
        liveIterCount = 0
        morphTickCounter = 0
        morphBarCounter = 0
        if (project.current.sendMidiClock) midiController.sendStop()
        midiController.releaseAllGenericNotes()
        // Release acid slide notes before clearing
        for ((slideTrackIdx, slideInfo) in acidSlideNotes) {
            val (ch, note, gen) = slideInfo
            midiController.sendGenericNoteOff(ch, note, NoteOwner.track(slideTrackIdx), gen)
        }
        acidSlideNotes.clear()
        // A voice lock outlives the step only until the next one, and a lane or an LFO on the
        // voice only while the transport runs; with neither running, undo them now.
        val modulated = voiceModulation.clear()
        if (modulated || trackStates.any { it.lastStepHadVoiceLock }) {
            for (state in trackStates) state.lastStepHadVoiceLock = false
            publishInternalParts(project.current.internalParts)
        }

        // Stop foreground service
        try {
            val context = getApplication<Application>()
            context.stopService(Intent(context, MidiPlaybackService::class.java))
        } catch (e: Exception) {
            Log.w("SequencerVM", "Service stop failed", e)
        }
    }

    fun panicNoteOff() {
        // Panic has to halt the transport, not just silence it. Sweeping a running
        // sequencer only buys a gap until the next tick retriggers every voice.
        cancelScheduledWork()

        // Flush and sweep before stop(): panicAllNotesOff() clears the send queue, so
        // running it afterwards would discard the note releases stop() enqueues.
        // Flushing is the point — a backlog of CCs ahead of the sweep is exactly what
        // makes panic feel unresponsive.
        midiController.panicAllNotesOff()
        acidSlideNotes.clear()

        // Everything stop() sends is enqueued after the flush, so it survives: MIDI
        // Stop, note releases, and the transport/service teardown.
        stop()
        _statusMessage.value = "PANIC: All notes off"
    }

    // ==================== LIVE KEYBOARD ====================

    fun genericNoteOn(trackIdx: Int, note: Int, velocity: Int) {
        val config = project.current.tracks.getOrNull(trackIdx)?.genericConfig ?: return
        midiController.triggerGeneric(config.midiChannel, note, velocity, NoteOwner.manual(trackIdx))
    }

    fun genericNoteOff(trackIdx: Int, note: Int) {
        val config = project.current.tracks.getOrNull(trackIdx)?.genericConfig ?: return
        midiController.sendGenericNoteOff(config.midiChannel, note, NoteOwner.manual(trackIdx))
    }

    // ==================== DESTINATIONS ====================

    /**
     * The answer to the first-run question: every channel to [destination], recorded so it is not
     * asked again. Recorded even when the answer is the default EXTERNAL, which changes nothing
     * else — the file existing is what "asked" means.
     */
    fun chooseSoundDestination(destination: MidiDestination) {
        _askSoundDestination.value = false
        setAllChannelDestinations(destination)
        saveDeviceSettings()
    }

    /**
     * Send [channel] to the port, to the internal engine, or to both.
     *
     * The one thing a user does that can open an audio stream, which is why it goes
     * through an adopt-then-save path rather than reaching the controller directly.
     */
    fun setChannelDestination(channel: Int, destination: MidiDestination) {
        val before = _channelDestinations.value
        val next = before.with(channel, destination)
        if (next == before) return
        adoptDestinations(next)
        saveDeviceSettings()
    }

    /** Send every channel the same way. The "all internal" / "all external" shortcut. */
    fun setAllChannelDestinations(destination: MidiDestination) {
        val next = ChannelDestinations.allTo(destination)
        if (next == _channelDestinations.value) return
        adoptDestinations(next)
        saveDeviceSettings()
    }

    /**
     * Publish the destinations, hand them to the controller, and open or close the engine
     * to match — together, so no caller can do one and forget another.
     *
     * The stream follows `anyInternal` and nothing else. That is the mechanism behind the
     * promise that silence is free: with no channel routed inward there is no stream, no
     * audio thread and no wakelock, and a user sequencing only hardware pays nothing for
     * an engine they are not using.
     *
     * Opening happens on the caller's thread on purpose. It is a few milliseconds inside a
     * settings toggle, and the alternative — opening in the background — means the first
     * notes after the toggle arrive before there is anywhere to put them.
     */
    private fun adoptDestinations(destinations: ChannelDestinations) {
        _channelDestinations.value = destinations
        // What lanes and LFOs are offered depends on it (see param.Rig).
        com.atomoutput.kollatz.param.Rig.destinations = destinations
        midiController.applyDestinations(destinations)
        audioSinkProvider.setEnabled(destinations.anyInternal)
        // The stream has just opened and the parts did not change when it did, so the collector
        // in [init] has nothing to report. Publish here or the engine plays its defaults until
        // something happens to edit a part.
        if (destinations.anyInternal) {
            publishInternalParts(project.current.internalParts)
            val p = project.current
            publishFx(FxState(p.internalParts.space, p.internalParts.echo, p.bpm * p.speedMultiplier))
        }
    }

    /** What the effects are told: their settings, and the tempo a synced echo divides. */
    private data class FxState(val space: SpaceSettings, val echo: EchoSettings, val bpm: Float)

    /**
     * Hand both effects every setting. Skipped, like [publishInternalParts], when nothing plays
     * inward; the native side keeps what it was last told across a closed stream, so the next open
     * hears the same effects.
     */
    private fun publishFx(fx: FxState) {
        if (!_channelDestinations.value.anyInternal) return
        for ((id, value) in fx.space.bounded().engineValues() + fx.echo.bounded().engineValues(fx.bpm)) {
            AudioEngine.setFx(id, value)
        }
    }

    /**
     * Hand every part to the engine.
     *
     * Skipped entirely when no channel is routed inward, which is the same promise
     * [adoptDestinations] keeps about the stream: a session driving only hardware makes no JNI
     * calls on this path at all, rather than making sixteen that the native side then discards.
     *
     * Bounded on the way out. These values come from a preset file the user can reach and land
     * in an audio callback, where a zero breakpoint count is a hang rather than a wrong sound —
     * the native side bounds them again, and neither place is trusting the other.
     */
    private fun publishInternalParts(parts: InternalParts) {
        if (!_channelDestinations.value.anyInternal) return
        val bounded = parts.bounded()
        AudioEngine.setOutputDb(bounded.outputDb)
        for (channel in 0 until InternalParts.CHANNELS) publishPart(channel, bounded.forChannel(channel))
    }

    /**
     * One channel's part, as the project has it. Re-sending a part unchanged leaves its Walks where
     * they are (a Walk restarts only when its points or seed change), which is what lets this undo a
     * voice lock: see the trigger's lock setup.
     */
    private fun publishPart(channel: Int, part: InternalPart) {
        audioSinkProvider.setChokeGroup(channel, part.chokeGroup)
        AudioEngine.setPart(
            part = channel,
            points = part.walk.points,
            rateHz = part.walk.rateHz,
            valueDrift = part.walk.valueDrift,
            durationDrift = part.walk.durationDrift,
            distribution = part.walk.distribution.ordinal,
            gravity = part.walk.gravity,
            seed = part.walk.seed,
            level = part.level,
            freeRate = part.rateMode == RateMode.FREE,
            pan = part.pan,
            send = part.send,
            echoSend = part.echoSend
        )
        // The rest of the same part. Three calls because a part is three Walks, and a fourth for
        // what reads them — a part is not published until all four have gone.
        AudioEngine.setPartShape(
            part = channel,
            points = part.amp.points,
            rateHz = part.amp.rateHz,
            valueDrift = part.amp.valueDrift,
            durationDrift = part.amp.durationDrift,
            distribution = part.amp.distribution.ordinal,
            gravity = part.amp.gravity,
            seed = part.amp.seed,
            sustain = part.envelope == EnvelopeMode.SUSTAIN,
            fold = part.fold,
            decimate = part.decimate,
            live = part.controls == ControlScope.LIVE
        )
        AudioEngine.setPartMod(
            part = channel,
            points = part.mod.points,
            rateHz = part.mod.rateHz,
            valueDrift = part.mod.valueDrift,
            durationDrift = part.mod.durationDrift,
            distribution = part.mod.distribution.ordinal,
            gravity = part.mod.gravity,
            seed = part.mod.seed,
            target = part.modDestination.ordinal,
            depth = part.modDepth,
            strikes = part.modStrikes,
            source = part.modSource
        )
        AudioEngine.setPartVoice(
            part = channel,
            source = part.source.ordinal,
            body = part.body.ordinal,
            tune = part.bodyTune,
            decay = part.bodyDecay,
            damp = part.bodyDamp,
            mix = part.bodyMix,
            morphSeed = part.morphSeed
        )
        AudioEngine.setPartWaveset(channel, part.wavesetMode.ordinal, part.wavesetAmount, part.wavesetMix)
        // And a fifth for the drum machine that plays instead of the source and the contour.
        AudioEngine.setPartMachine(channel, part.machine.ordinal, part.machineParams.toFloatArray(), part.machineVary.toFloatArray())
        // Whatever a lane or an LFO holds on this part stays held (see VoiceModulation).
        voiceModulation.forEachHeld(channel) { param, v -> AudioEngine.setPartParam(channel, param, v / 127f) }
    }

    /**
     * Record how the rig is set up, off the thread the user is holding.
     *
     * Writes the settings as they are *when the write runs*, not a value captured when this
     * was called. Writes can finish in any order, and writing the current state means
     * whichever finishes last still leaves the file agreeing with the app, rather than
     * leaving whichever coroutine happened to be slowest to decide.
     */
    private fun saveDeviceSettings() {
        viewModelScope.launch(Dispatchers.IO) { deviceSettingsStore.save(currentDeviceSettings()) }
    }

    /** The rig as it stands, in one place, so no save site can leave a field out. */
    private fun currentDeviceSettings() = DeviceSettings(
        destinations = _channelDestinations.value,
        learned = _learned.value,
        output = _outputChoice.value,
        input = _inputChoice.value,
        link = _linkSettings.value
    )

    /**
     * Put the rig back the way the user left it.
     *
     * Nothing is sent here. Adopting destinations changes where the *next* message goes and
     * emits none of its own, which is what makes this safe to do at startup and is the
     * distinction from putting them in the project: a preset load would then repatch the
     * instrument mid-session.
     */
    private fun restoreDeviceSettings() {
        val stored = deviceSettingsStore.load()
        if (stored == null) {
            // Nothing has ever been recorded about this rig, so nobody has been told the app has
            // a voice of its own. Ask once; see [chooseSoundDestination].
            _askSoundDestination.value = true
            return
        }
        adoptDestinations(stored.destinations)
        _learned.value = stored.learned
        _outputChoice.value = stored.output
        _inputChoice.value = stored.input
        // Link as it was left, but not joined yet: that waits for the project (see joinLinkAsLeft).
        _linkSettings.value = stored.link
        LinkSession.setStartStopSync(stored.link.startStop)
    }

    /**
     * Join Link as the last run left it, once [restoreSession] has the project in.
     *
     * Not before: a session joined while the draft was still loading gave its tempo to the empty
     * project, which then counted as edited, so the draft was refused and the session lost (seen
     * on a phone, 2026-12-11). And a session joined at the empty project's tempo offered other
     * apps that instead of the project's.
     */
    private fun joinLinkAsLeft() {
        if (!_linkSettings.value.enabled || LinkSession.enabled) return
        if (!enableLink()) _linkSettings.update { it.copy(enabled = false) }
    }

    /**
     * Start Link at the project's tempo, which the session then has; whether it started. Said
     * before it starts: Link's first status can reach [onLinkStatus] before this returns.
     */
    private fun enableLink(): Boolean {
        bpmLinkHas = project.current.bpm
        return LinkSession.setEnabled(getApplication(), true, bpmLinkHas.toDouble())
    }

    fun setMidiThrottleProfile(profile: MidiThrottleProfile) {
        midiController.setThrottleProfile(profile)
        updatePatch { it.copy(midiThrottleProfile = profile) }
    }

    // ==================== SCALE CONFIG ====================

    /**
     * Apply a hardware profile: switch to GENERIC mode, size the track list to
     * the profile, and replace each mapped track's channel, note and CC sliders.
     *
     * Only the tracks the profile defines are touched — any tracks beyond it keep
     * their configuration, as do sequencer steps, so an existing pattern survives
     * a re-map. Undo is available through the normal generation history.
     *
     * @param sendValues push the profile's default CC values to the device.
     *   Off by default: the sliders would otherwise overwrite the sound currently
     *   loaded on the hardware the moment the map is applied. Left off, the
     *   mapping is silent until a slider is moved.
     */
    fun applyDeviceProfile(
        profile: DeviceProfile,
        sendValues: Boolean = false,
        ccBypass: Boolean = profile.ccBypassDefault
    ) {
        if (profile.tracks.isEmpty()) return
        pushGenerationHistory(project.current)

        if (project.current.tracks.size < profile.tracks.size) {
            setGenericTrackCount(profile.tracks.size)
        }

        updatePatch { patch ->
            val tracks = patch.tracks.toMutableList()
            profile.tracks.forEachIndexed { idx, template ->
                val track = tracks.getOrNull(idx) ?: return@forEachIndexed
                val sliders = template.ccSliders.mapIndexed { sliderIdx, cc ->
                    GenericCCSlider(
                        id = sliderIdx,
                        ccNumber = cc.cc.coerceIn(0, 127),
                        label = cc.label,
                        value = cc.default.coerceIn(0, 127),
                        channel = null  // follow the track's channel
                    )
                }
                tracks[idx] = track.copy(
                    genericConfig = track.genericConfig.copy(
                        midiChannel = template.midiChannel.coerceIn(0, 15),
                        noteNumber = template.noteNumber.coerceIn(0, 127),
                        label = template.label,
                        ccSliders = sliders.take(16),
                        ccBypass = ccBypass
                    )
                )
            }
            patch.copy(tracks = tracks)
        }

        if (sendValues) {
            // Explicit one-off request, so it overrides the bypass it just set.
            val p = project.current
            for (i in profile.tracks.indices) {
                p.tracks.getOrNull(i)?.let {
                    midiController.sendGenericCCs(it.genericConfig, force = true)
                }
            }
        }
    }

    /** Set automatic CC output for every generic track at once. */
    fun setCcBypassAll(bypass: Boolean) {
        updatePatch { patch ->
            patch.copy(tracks = patch.tracks.map {
                it.copy(genericConfig = it.genericConfig.copy(ccBypass = bypass))
            })
        }
    }

    /**
     * Clear the device auto-map and return to the default Volca Drum setup.
     *
     * The counterpart to [initializeNewPatch]: that resets the music but
     * deliberately keeps the rig, so on its own there is no way back to a clean
     * device config short of restarting the app. This does the inverse — patterns,
     * steps and sounds survive, while everything a device profile writes is reset:
     * CC maps, labels, channels, note numbers, bypass flags, and the generic LFOs
     * that target those now-deleted CC sliders.
     *
     * Deliberately sends no MIDI. The mapping being cleared is the app's model of
     * the instrument, and pushing a fresh set of Volca CCs at whatever is still
     * plugged in would rewrite a sound the user never asked to change.
     */
    fun resetDeviceConfig() {
        if (_isPlaying.value) stop()
        pushGenerationHistory(project.current)
        updatePatch { patch -> patch.withDeviceConfigCleared() }
        // The filter's model of the hardware describes a device we are no longer
        // mapped to; keeping it would suppress the first send on each controller.
        midiController.resetCCFilter()
        _statusMessage.value = "Device config reset"
    }

    fun setGenericTrackCount(count: Int) {
        val newCount = count.coerceIn(1, 16)
        updatePatch { patch ->
            val currentTracks = patch.tracks
            val tracks = when {
                newCount > currentTracks.size -> {
                    // Add new tracks with auto-populated generic configs
                    currentTracks + List(newCount - currentTracks.size) { offset ->
                        val idx = currentTracks.size + offset
                        Track(
                            id = idx,
                            genericConfig = GenericTrackConfig(
                                midiChannel = idx.coerceAtMost(15),
                                noteNumber = 36 + idx
                            )
                        )
                    }
                }
                newCount < currentTracks.size -> {
                    val taken = currentTracks.take(newCount)
                    val maxIdx = taken.size - 1
                    taken.map { t ->
                        t.copy(
                            logic = if (t.logic.enabled && (t.logic.sourceA > maxIdx || t.logic.sourceB > maxIdx))
                                t.logic.copy(enabled = false) else t.logic,
                            compositionConfig = if (t.compositionConfig.sourceTrackIndex > maxIdx)
                                t.compositionConfig.copy(sourceTrackIndex = -1) else t.compositionConfig
                        )
                    }
                }
                else -> currentTracks
            }
            patch.copy(tracks = tracks)
        }
    }

    fun addGenericCCSlider(trackIdx: Int, ccNumber: Int, label: String = "CC $ccNumber") {
        updatePatch { patch ->
            val tracks = patch.tracks.toMutableList()
            val track = tracks[trackIdx]
            val config = track.genericConfig
            if (config.ccSliders.size >= 16) return@updatePatch patch
            val newId = (config.ccSliders.maxOfOrNull { it.id } ?: -1) + 1
            val newSlider = GenericCCSlider(id = newId, ccNumber = ccNumber, label = label)
            tracks[trackIdx] = track.copy(genericConfig = config.copy(
                ccSliders = config.ccSliders + newSlider
            ))
            patch.copy(tracks = tracks)
        }
    }

    fun removeGenericCCSlider(trackIdx: Int, sliderId: Int) {
        updatePatchWithUndo { patch ->
            val tracks = patch.tracks.toMutableList()
            val track = tracks[trackIdx]
            val config = track.genericConfig
            tracks[trackIdx] = track.copy(genericConfig = config.copy(
                ccSliders = config.ccSliders.filter { it.id != sliderId }
            ))
            patch.copy(tracks = tracks)
        }
    }

    fun updateGenericCCSliderValue(trackIdx: Int, sliderId: Int, value: Int) {
        updatePatch { patch ->
            val tracks = patch.tracks.toMutableList()
            val track = tracks[trackIdx]
            val config = track.genericConfig
            val sliders = config.ccSliders.map {
                if (it.id == sliderId) it.copy(value = value.coerceIn(0, 127)) else it
            }
            tracks[trackIdx] = track.copy(genericConfig = config.copy(ccSliders = sliders))
            patch.copy(tracks = tracks)
        }
        // Send CC immediately
        val track = project.current.tracks[trackIdx]
        val slider = track.genericConfig.ccSliders.find { it.id == sliderId } ?: return
        midiController.sendGenericCC(track.genericConfig, slider)
    }

    fun updateGenericCCSliderConfig(trackIdx: Int, sliderId: Int, ccNumber: Int, label: String, channel: Int?) {
        updatePatch { patch ->
            val tracks = patch.tracks.toMutableList()
            val track = tracks[trackIdx]
            val config = track.genericConfig
            val sliders = config.ccSliders.map {
                if (it.id == sliderId) it.copy(
                    ccNumber = ccNumber.coerceIn(0, 127),
                    label = label.take(16),
                    channel = channel?.coerceIn(0, 15)
                ) else it
            }
            tracks[trackIdx] = track.copy(genericConfig = config.copy(ccSliders = sliders))
            patch.copy(tracks = tracks)
        }
    }

    // ==================== ACID PATTERN ====================

    fun toggleAcidMode(trackIdx: Int) {
        updatePatch { patch ->
            val tracks = patch.tracks.toMutableList()
            val track = tracks[trackIdx]
            val willEnable = !track.genericConfig.acidEnabled
            // When disabling acid, drop the ties that drew its slides, so standard playback does
            // not hold through the next step — the notes, velocity, gate and isActive stay as
            // editable data
            val steps = if (!willEnable) {
                track.steps.map { s -> s.copy(notes = s.notes.map { it.withTie(0) }) }
            } else {
                track.steps
            }
            tracks[trackIdx] = track.copy(
                steps = steps,
                genericConfig = track.genericConfig.copy(acidEnabled = willEnable),
                // Mutual exclusion: disable EUCL/LOGIC/CMP when enabling acid
                euclidean = if (willEnable) track.euclidean.copy(enabled = false) else track.euclidean,
                logic = if (willEnable) track.logic.copy(enabled = false) else track.logic,
                compositionConfig = if (willEnable) track.compositionConfig.copy(
                    engine = CompositionEngineType.NONE, role = TrackRole.NONE
                ) else track.compositionConfig
            )
            patch.copy(tracks = tracks)
        }
    }

    /**
     * Pitch context for an acid track.
     *
     * In master-scale mode the patch scale wins — same root, same semitone set,
     * same register as every other track — and the acid OCTAVE slider selects
     * the starting octave within the patch's range. Otherwise the track uses
     * its own scale, with a two-octave span so octave jumps have room.
     */
    private fun acidScaleContext(patch: GlitchPatch, config: AcidPatternConfig): ScaleContext {
        if (!config.useMasterScale) {
            return ScaleContext.of(
                rootPitchClass = config.rootNote,
                degrees = AcidScales.getScale(config.scaleIndex),
                octaveMin = config.baseOctave,
                octaveMax = config.baseOctave + 1
            )
        }
        val sc = patch.scaleConfig
        return ScaleContext.of(
            rootPitchClass = sc.rootNote,
            degrees = sc.includedSemitones,
            octaveMin = config.baseOctave.coerceIn(sc.octaveMin, sc.octaveMax),
            octaveMax = sc.octaveMax
        )
    }

    /**
     * Reconstruct the acid pattern from what the track actually plays.
     *
     * [imprintAcidPattern] writes into `steps` + trigger lanes and keeps
     * `acidPattern` only as a snapshot for the UI. Everything else that edits a
     * track — transpose, sequence shift, the piano roll — writes to `steps`
     * alone, so that snapshot goes stale. Reading back here means EVOLVE and
     * step locks build on what you hear rather than silently reverting to the
     * last generated state.
     */
    private fun readAcidPattern(track: Track): AcidPattern? {
        if (track.steps.isEmpty()) return track.acidPattern

        // Only a coupled lane has a fixed alignment to the notes — it is read at
        // `stepIndex % lane.stepCount`. An uncoupled lane runs its own playhead,
        // so no per-step value can be recovered from it; fall back to the step's
        // own data in that case.
        fun laneValueAt(type: TriggerLaneType, i: Int): Boolean? {
            val lane = track.triggerLanes.firstOrNull { it.type == type } ?: return null
            if (!lane.isCoupled || lane.stepCount <= 0) return null
            return lane.steps.getOrNull(i % lane.stepCount)?.active
        }

        val steps = (0 until track.stepCount).map { i ->
            val step = track.steps.getOrNull(i)
            val first = step?.notes?.firstOrNull()
            val note = first?.pitch?.takeIf { step.isActive }
            AcidStep(
                note = note,
                accent = laneValueAt(TriggerLaneType.ACCENT, i) ?: ((step?.velocity ?: 0) >= 110),
                slide = laneValueAt(TriggerLaneType.SLIDE, i) ?: ((first?.tie ?: 0) > 0),
                gateLength = ((first?.gate ?: step?.gateLength ?: 0.5f) * 100).toInt().coerceIn(10, 100),
                ratchets = (step?.retrigCount ?: 1).coerceIn(1, 8)
            )
        }
        return AcidPattern(steps = steps, generatedWithSeed = track.acidPattern?.generatedWithSeed ?: 0)
    }

    fun generateAcidPattern(trackIdx: Int) {
        val patch = project.current
        val track = patch.tracks.getOrNull(trackIdx) ?: return
        val stored = track.genericConfig.acidConfig
        // A locked seed reproduces the same line, so parameter tweaks can be
        // auditioned against fixed material instead of a fresh pattern each time.
        val config = if (stored.seedLocked) {
            stored.copy(seed = stored.seed ?: track.acidPattern?.generatedWithSeed
                ?: System.currentTimeMillis())
        } else {
            stored.copy(seed = null)
        }
        val pattern = AcidGenerator.generate(
            config, track.stepCount, acidScaleContext(patch, config),
            existingPattern = readAcidPattern(track),
            lockedSteps = track.genericConfig.lockedSteps
        )
        imprintAcidPattern(trackIdx, pattern)
    }

    /**
     * Pin the current pattern's seed, or release it. Locking captures whatever
     * seed produced the pattern on screen so GENERATE reproduces it.
     */
    fun toggleAcidSeedLock(trackIdx: Int) {
        updatePatch { patch ->
            val tracks = patch.tracks.toMutableList()
            val track = tracks.getOrNull(trackIdx) ?: return@updatePatch patch
            val cfg = track.genericConfig.acidConfig
            val nowLocked = !cfg.seedLocked
            val newCfg = cfg.copy(
                seedLocked = nowLocked,
                seed = if (nowLocked) (track.acidPattern?.generatedWithSeed ?: cfg.seed) else null
            )
            tracks[trackIdx] = track.copy(
                genericConfig = track.genericConfig.copy(acidConfig = newCfg)
            )
            patch.copy(tracks = tracks)
        }
    }

    fun evolveAcidPattern(trackIdx: Int) {
        val patch = project.current
        val track = patch.tracks.getOrNull(trackIdx) ?: return
        val config = track.genericConfig.acidConfig.copy(seed = System.currentTimeMillis())
        val pattern = AcidGenerator.generate(
            config.copy(mode = AcidGenerationMode.EVOLVE),
            track.stepCount,
            acidScaleContext(patch, config),
            existingPattern = readAcidPattern(track),
            lockedSteps = track.genericConfig.lockedSteps
        )
        imprintAcidPattern(trackIdx, pattern)
    }

    /** Pin or release a step so generate/evolve leave it alone. */
    fun toggleAcidStepLock(trackIdx: Int, stepIdx: Int) {
        updatePatch { patch ->
            val tracks = patch.tracks.toMutableList()
            val track = tracks.getOrNull(trackIdx) ?: return@updatePatch patch
            val locked = track.genericConfig.lockedSteps.toMutableSet()
            if (!locked.add(stepIdx)) locked.remove(stepIdx)
            tracks[trackIdx] = track.copy(genericConfig = track.genericConfig.copy(lockedSteps = locked))
            patch.copy(tracks = tracks)
        }
    }

    fun clearAcidStepLocks(trackIdx: Int) {
        updatePatchWithUndo { patch ->
            val tracks = patch.tracks.toMutableList()
            val track = tracks.getOrNull(trackIdx) ?: return@updatePatchWithUndo patch
            tracks[trackIdx] = track.copy(
                genericConfig = track.genericConfig.copy(lockedSteps = emptySet())
            )
            patch.copy(tracks = tracks)
        }
    }

    /**
     * Re-generate every acid track against the current scale.
     *
     * Acid tracks are excluded from CompositionEngine.generateAll (they're
     * mutually exclusive with CMP roles), so a master-scale change used to leave
     * them on the old scale while every other track followed along.
     */
    private fun regenerateAcidTracksForScale() {
        val patch = project.current
        patch.tracks.forEachIndexed { idx, track ->
            val config = track.genericConfig.acidConfig
            if (!track.genericConfig.acidEnabled || !config.useMasterScale) return@forEachIndexed
            // Reuse the pattern's own seed so the line keeps its character and
            // only its pitch material moves to the new scale.
            val seeded = config.copy(seed = track.acidPattern?.generatedWithSeed ?: config.seed)
            val pattern = AcidGenerator.generate(
                seeded, track.stepCount, acidScaleContext(patch, seeded)
            )
            imprintAcidPattern(idx, pattern)
        }
    }

    /**
     * Imprint acid pattern into regular SequencerStep data + trigger lanes.
     * After this, the step grid, keyboard, and all playback logic use the
     * imprinted data directly — no runtime acid overlay needed.
     */
    private fun imprintAcidPattern(trackIdx: Int, pattern: AcidPattern) {
        updatePatch { p ->
            val tracks = p.tracks.toMutableList()
            val track = tracks[trackIdx]
            val steps = track.steps.toMutableList()

            // Ensure we have enough steps
            while (steps.size < track.stepCount) {
                steps.add(com.atomoutput.kollatz.data.SequencerStep())
            }

            // Imprint acid notes/velocity/gate into SequencerStep
            pattern.steps.forEachIndexed { i, acidStep ->
                if (i < steps.size) {
                    // Slide notes are tied into the next step so the piano roll shows the overlap
                    val tieForSlide = if (acidStep.slide && acidStep.note != null) 1 else 0
                    val acidCfg = track.genericConfig.acidConfig
                    val vel = (if (acidStep.accent) acidCfg.accentVelocity else acidCfg.baseVelocity)
                        .coerceIn(1, 127)
                    val gate = (acidStep.gateLength / 100f).coerceIn(0.1f, 1.0f)
                    steps[i] = steps[i].copy(
                        isActive = acidStep.note != null,
                        notes = if (acidStep.note != null) {
                            listOf(StepNote(acidStep.note, vel, StepNote.lengthOf(gate, tieForSlide)))
                        } else emptyList(),
                        velocity = vel,
                        gateLength = gate,
                        retrigCount = acidStep.ratchets.coerceIn(1, 8)
                    )
                }
            }
            // Clear any steps beyond the pattern length
            for (i in pattern.steps.size until steps.size) {
                steps[i] = steps[i].copy(isActive = false, notes = emptyList())
            }

            // Imprint slide and accent into trigger lanes
            val triggerLanes = track.triggerLanes.toMutableList()

            // Ensure the SLIDE and ACCENT lanes exist and are coupled at the
            // track's length. Acid articulation is per-note: a slide belongs to
            // the note it glides from. A decoupled or shorter lane drifts against
            // the notes, so the imprint below would land on the wrong steps.
            fun ensureAcidLane(type: TriggerLaneType): Int {
                val idx = triggerLanes.indexOfFirst { it.type == type }
                if (idx < 0) {
                    triggerLanes.add(TriggerLane(type = type, isCoupled = true,
                        steps = List(track.stepCount) { TriggerLaneStep() },
                        stepCount = track.stepCount, isCollapsed = false))
                    return triggerLanes.size - 1
                }
                triggerLanes[idx] = triggerLanes[idx].copy(isCoupled = true, stepCount = track.stepCount)
                return idx
            }
            val slideLane = ensureAcidLane(TriggerLaneType.SLIDE)
            val accentLane = ensureAcidLane(TriggerLaneType.ACCENT)

            // Write slide/accent data into trigger lane steps
            val slideSteps = triggerLanes[slideLane].steps.toMutableList()
            while (slideSteps.size < track.stepCount) slideSteps.add(TriggerLaneStep())
            val accentSteps = triggerLanes[accentLane].steps.toMutableList()
            while (accentSteps.size < track.stepCount) accentSteps.add(TriggerLaneStep())

            pattern.steps.forEachIndexed { i, acidStep ->
                if (i < slideSteps.size) slideSteps[i] = slideSteps[i].copy(active = acidStep.slide)
                if (i < accentSteps.size) accentSteps[i] = accentSteps[i].copy(active = acidStep.accent)
            }
            // Clear beyond pattern length
            for (i in pattern.steps.size until slideSteps.size) {
                slideSteps[i] = slideSteps[i].copy(active = false)
            }
            for (i in pattern.steps.size until accentSteps.size) {
                accentSteps[i] = accentSteps[i].copy(active = false)
            }

            triggerLanes[slideLane] = triggerLanes[slideLane].copy(steps = slideSteps)
            triggerLanes[accentLane] = triggerLanes[accentLane].copy(steps = accentSteps)

            tracks[trackIdx] = track.copy(
                steps = steps,
                acidPattern = pattern,  // keep as reference for UI stats
                triggerLanes = triggerLanes
            )
            p.copy(tracks = tracks)
        }
    }

    fun clearAcidPattern(trackIdx: Int) {
        updatePatchWithUndo { patch ->
            val tracks = patch.tracks.toMutableList()
            val track = tracks[trackIdx]
            // Clear steps
            val steps = track.steps.map { it.copy(isActive = false, notes = emptyList()) }
            // Clear slide/accent lanes
            val triggerLanes = track.triggerLanes.map { lane ->
                if (lane.type == TriggerLaneType.SLIDE || lane.type == TriggerLaneType.ACCENT) {
                    lane.copy(steps = lane.steps.map { it.copy(active = false) })
                } else lane
            }
            tracks[trackIdx] = track.copy(steps = steps, acidPattern = null, triggerLanes = triggerLanes)
            patch.copy(tracks = tracks)
        }
    }

    // ==================== POLYPHONY ====================

    fun transposeTrack(trackId: Int, semitones: Int) {
        updatePatch { patch ->
            val tracks = patch.tracks.toMutableList()
            val track = tracks[trackId]
            if (track.compositionConfig.engine != CompositionEngineType.NONE) return@updatePatch patch
            val config = track.genericConfig
            val newNote = (config.noteNumber + semitones).coerceIn(0, 127)

            // An acid track is scale-constrained by definition, so a raw
            // chromatic shift would walk it off its scale. Snap back afterwards.
            val acidScale = if (config.acidEnabled) {
                acidScaleContext(patch, config.acidConfig)
            } else null
            fun shift(note: Int): Int {
                val moved = (note + semitones).coerceIn(0, 127)
                return acidScale?.quantize(moved) ?: moved
            }

            val steps = track.steps.map { step ->
                if (step.notes.isEmpty()) return@map step
                // Two notes the scale snaps onto one pitch become one: a step holds each pitch once.
                step.copy(notes = step.notes.map { it.copy(pitch = shift(it.pitch)) }.distinctBy { it.pitch })
            }
            tracks[trackId] = track.copy(
                steps = steps,
                genericConfig = config.copy(noteNumber = newNote)
            )
            patch.copy(tracks = tracks)
        }
    }

    fun copyNotesToClipboard(trackId: Int, notes: Set<Pair<Int, Int>>) {
        if (notes.isEmpty()) return
        val track = project.current.tracks.getOrNull(trackId) ?: return
        pianoRollClipboard = NoteEdits.copy(track, notes)
    }

    fun pasteNotes(trackId: Int, anchorStep: Int, anchorNote: Int) {
        val clipboard = pianoRollClipboard
        if (clipboard.isEmpty()) return
        updatePatchWithUndo { patch ->
            val track = patch.tracks.getOrNull(trackId) ?: return@updatePatchWithUndo patch
            if (track.compositionConfig.engine != CompositionEngineType.NONE) return@updatePatchWithUndo patch
            patch.withTrack(trackId, NoteEdits.paste(track, clipboard, anchorStep, anchorNote))
        }
    }

    // ==================== RECORDING FROM A MIDI KEYBOARD ====================

    private val _recordArmed = MutableStateFlow(false)

    /** Whether notes arriving on the MIDI input are recorded into the focused track. */
    val recordArmed: StateFlow<Boolean> = _recordArmed.asStateFlow()

    private val _recordSnap = MutableStateFlow(true)

    /** Whether recorded notes snap to the nearer step, or keep where they were played. */
    val recordSnap: StateFlow<Boolean> = _recordSnap.asStateFlow()

    private val _recordCursor = MutableStateFlow(0)

    /** The step the next note goes on while recording with the sequence stopped. */
    val recordCursor: StateFlow<Int> = _recordCursor.asStateFlow()

    /** When each track's current step began, which step it is, and how long its steps are. */
    private val stepClockAt = java.util.concurrent.atomic.AtomicLongArray(17)
    private val stepClockIdx = java.util.concurrent.atomic.AtomicIntegerArray(17)
    private val stepClockNs = java.util.concurrent.atomic.AtomicLongArray(17)

    /**
     * Each loop's clock, for the ring's playheads to glide by (see [LoopClock]): tracks by index,
     * lanes and trigger lanes by key. Written by the playback thread at each step, read by the
     * screen on its frames; emptied when playback stops.
     */
    private val trackClocks = java.util.concurrent.atomic.AtomicReferenceArray<LoopClock?>(17)
    private val laneClocks = java.util.concurrent.ConcurrentHashMap<Pair<Int, Int>, LoopClock>()
    private val trigClocks = java.util.concurrent.ConcurrentHashMap<Pair<Int, TriggerLaneType>, LoopClock>()

    /** Where track [trackIdx] is in time, or null while it is not playing. */
    fun trackClock(trackIdx: Int): LoopClock? = if (trackIdx in 0 until 17) trackClocks.get(trackIdx) else null

    /** The step each track last really played (see [LoopHit]), for the ring's flashes. */
    private val trackHits = java.util.concurrent.atomic.AtomicReferenceArray<LoopHit?>(17)
    private val hitIds = java.util.concurrent.atomic.AtomicLong(0L)

    /** The step track [trackIdx] last really played, or null since the transport started. */
    fun trackHit(trackIdx: Int): LoopHit? = if (trackIdx in 0 until 17) trackHits.get(trackIdx) else null

    /** Each track's extra playheads (HEADS 1–3), by `track * 4 + head`: where each is, and what it last played. */
    private val headClocks = java.util.concurrent.atomic.AtomicReferenceArray<LoopClock?>(17 * 4)
    private val headHits = java.util.concurrent.atomic.AtomicReferenceArray<LoopHit?>(17 * 4)

    /** Where track [trackIdx]'s extra playhead [head] (1–3) is, or null while it is off or not playing. */
    fun headClock(trackIdx: Int, head: Int): LoopClock? =
        if (trackIdx in 0 until 17 && head in 1..3) headClocks.get(trackIdx * 4 + head) else null

    /** The step track [trackIdx]'s extra playhead [head] (1–3) last really played. */
    fun headHit(trackIdx: Int, head: Int): LoopHit? =
        if (trackIdx in 0 until 17 && head in 1..3) headHits.get(trackIdx * 4 + head) else null

    /** Where track [trackIdx]'s lane [laneId] is in time, or null while it is not playing, muted or off. */
    fun laneClock(trackIdx: Int, laneId: Int): LoopClock? {
        val lane = project.current.tracks.getOrNull(trackIdx)?.modulationLanes?.firstOrNull { it.id == laneId } ?: return null
        return if (lane.isActive && !lane.isMuted) laneClocks[trackIdx to laneId] else null
    }

    /**
     * Where track [trackIdx]'s trigger lane of [type] is in time, or null while it is not playing
     * or does not exist. A coupled lane is the track's own steps counted round its length.
     */
    fun trigClock(trackIdx: Int, type: TriggerLaneType): LoopClock? {
        val lane = project.current.tracks.getOrNull(trackIdx)?.triggerLanes?.firstOrNull { it.type == type } ?: return null
        if (!lane.isCoupled) return trigClocks[trackIdx to type]
        val clock = trackClock(trackIdx) ?: return null
        val n = lane.stepCount.coerceAtLeast(1)
        return clock.copy(step = clock.step % n, count = n)
    }

    /** A note being held while recording to a playing sequence, placed when it went down. */
    private class Held(val trackIdx: Int, val step: Int, val offset: Int, val velocity: Int, val atNs: Long)

    // Main thread only, like the rest of what a user command touches.
    private val heldLive = HashMap<Int, Held>()
    private val heldStep = HashSet<Int>()
    private var chordStep = 0
    /** The notes sent on to the track as they were played, so each gets its release. */
    private val thru = HashMap<Int, Int>()
    /** Whether this take has its undo entry yet: a take while playing is one entry. */
    private var takeRecorded = false

    fun setRecordArmed(armed: Boolean) {
        _recordArmed.value = armed
        takeRecorded = false
        if (armed) {
            // Step recording starts where the roll's attention is.
            roll.selection.value.minByOrNull { it.first }?.let { _recordCursor.value = it.first }
        } else {
            // A key still down when recording stops is not recorded when it comes up.
            heldLive.clear()
            heldStep.clear()
        }
    }

    fun setRecordSnap(snap: Boolean) {
        _recordSnap.value = snap
    }

    /**
     * A pad played with a finger: the track's sound at once, and, while recording to a running
     * sequence, a hit on the step nearest the moment it was played. Finger drumming, as a drum
     * machine's pads do it; a take is one undo entry, as one from a keyboard is. A track whose
     * notes a generator writes is heard but not written to.
     */
    fun strikePad(trackIdx: Int, velocity: Int = 100) {
        auditionSound(trackIdx)
        if (!_recordArmed.value || !_isPlaying.value) return
        val track = project.current.tracks.getOrNull(trackIdx) ?: return
        if (com.atomoutput.kollatz.logic.PatternSource.of(track) != com.atomoutput.kollatz.logic.PatternSource.MANUAL) return
        val forward = track.direction == PlayDirection.FORWARD
        val now = System.nanoTime()
        val (step, _) = NoteRecorder.place(
            stepClockIdx.get(trackIdx), if (forward) now - stepClockAt.get(trackIdx) else 0L,
            stepClockNs.get(trackIdx), track.stepCount, snap = true
        )
        if (!takeRecorded) {
            project.checkpoint()
            takeRecorded = true
        }
        updatePatch { patch ->
            val t = patch.tracks.getOrNull(trackIdx) ?: return@updatePatch patch
            if (t.steps.getOrNull(step)?.isActive == true) return@updatePatch patch
            val v = velocity.coerceIn(1, 127)
            val written = NoteEdits.add(t, step, StepNote(t.genericConfig.noteNumber, v, StepNote.STEP))
            val steps = written.steps.toMutableList().also { it[step] = it[step].copy(velocity = v) }
            patch.withTrack(trackIdx, written.copy(steps = steps))
        }
    }

    fun setRecordCursor(step: Int) {
        _recordCursor.value = step.coerceAtLeast(0)
    }

    /**
     * Read notes out of whatever the MIDI input sends. The device callback runs on its own
     * thread: the time is taken there, where it is exact, and the note handed to the main
     * thread to change the project.
     */
    private fun listenForNotes() {
        val parser = MidiInputParser(
            onNoteOn = { _, note, velocity ->
                val at = System.nanoTime()
                viewModelScope.launch(Dispatchers.Main) { onInputNoteOn(note, velocity, at) }
            },
            onNoteOff = { _, note ->
                val at = System.nanoTime()
                viewModelScope.launch(Dispatchers.Main) { onInputNoteOff(note, at) }
            },
            onControlChange = { channel, controller, value ->
                // A knob sends a message every few milliseconds. Only the latest position of each
                // control matters, so they wait here and the main thread takes whatever is waiting
                // in one go, rather than one coroutine per message.
                pendingControls[(channel shl 7) or controller] = value
                if (controlsPosted.compareAndSet(false, true)) viewModelScope.launch(Dispatchers.Main) {
                    controlsPosted.set(false)
                    for (key in pendingControls.keys.toList()) {
                        val v = pendingControls.remove(key) ?: continue
                        onInputControl(key shr 7, key and 0x7F, v)
                    }
                }
            }
        )
        deviceManager.onInputBytes = { bytes, offset, count -> parser.feed(bytes, offset, count) }
        // A take is what one run of the transport records.
        viewModelScope.launch { isPlaying.collect { takeRecorded = false } }
    }

    // ==================== MIDI LEARN ====================

    // State in "MIDI learn state" near the top of the class: restoring device settings in init reads it.

    /**
     * Wait for a control to be moved, and learn it for the parameter at [address] (see [MidiLearn]).
     * What a hold on a cell offers; the readout says what it is waiting for until a control moves or
     * the readout is tapped.
     */
    fun startLearning(address: ParamAddress) {
        val spec = Params[address.id] ?: return
        if (!MidiLearn.learnable(spec)) return
        _learning.value = LearnTarget(
            spec.id, MidiLearn.keptIndex(spec.scope, address), spec.label(project.current, address),
            address, MidiLearn.capturesNumber(spec)
        )
    }

    fun cancelLearning() {
        _learning.value = null
    }

    /** Forget the control learnt for the parameter at [address]. */
    fun forgetLearnt(address: ParamAddress) {
        val spec = Params[address.id] ?: return
        val before = _learned.value
        _learned.value = MidiLearn.forget(before, MidiLearn.target(spec, address))
        if (_learned.value.size == before.size) return
        saveDeviceSettings()
        _statusMessage.value = "forgot · " + spec.label(project.current, address)
    }

    /** Forget [control]: what holding it in setup's learn list offers. */
    fun forgetLearnt(control: LearnedControl) {
        if (control !in _learned.value) return
        _learned.value = _learned.value - control
        saveDeviceSettings()
    }

    /** Forget every learnt control. */
    fun forgetAllLearnt() {
        if (_learned.value.isEmpty()) return
        _learned.value = emptyList()
        saveDeviceSettings()
        _statusMessage.value = "forgot every learnt control"
    }

    /**
     * A control moved on the MIDI input: learnt, if the panel is waiting for one; otherwise it moves
     * the parameter it was learnt for, where the panel now stands, and the readout follows it.
     * Each move goes through [setParam], so a turn of a knob is one undo entry, as a drag is.
     */
    private fun onInputControl(channel: Int, controller: Int, value: Int) {
        val waiting = _learning.value
        if (waiting != null) {
            _learning.value = null
            if (waiting.capturesNumber) {
                setParam(waiting.address, controller.toFloat())
                _statusMessage.value = String.format(java.util.Locale.ROOT, "learnt · %s is cc %03d", waiting.label, controller)
            } else {
                _learned.value = MidiLearn.bind(_learned.value, channel, controller, waiting.param.key to waiting.index)
                saveDeviceSettings()
                _statusMessage.value = String.format(java.util.Locale.ROOT, "learnt · %s on cc %03d ch %02d", waiting.label, controller, channel + 1)
            }
            return
        }
        val learnt = MidiLearn.find(_learned.value, channel, controller) ?: return
        val spec = Params[ParamId(learnt.param)] ?: return
        val patch = project.current
        val address = MidiLearn.address(spec, learnt.index, patch, _focusedTrack.value, sequence.selectedStep.value) ?: return
        if (!spec.command && spec.scope != ParamScope.PATCH && !spec.present(patch, address)) return
        val domain = spec.domainAt(patch, address)
        val next = MidiLearn.valueFor(domain, value)
        if (domain.snap(next) == spec.get(patch, address)) return
        setParam(address, next)
        touchControl(address)
    }

    private fun onInputNoteOn(pitch: Int, velocity: Int, atNs: Long) {
        if (!_recordArmed.value) return
        val trackIdx = focusedTrack.value
        val track = project.current.tracks.getOrNull(trackIdx) ?: return
        if (track.compositionConfig.engine != CompositionEngineType.NONE) return
        // Heard as it is played: most keyboards played into a sequencer make no sound themselves.
        genericNoteOn(trackIdx, pitch, velocity)
        thru[pitch] = trackIdx
        if (_isPlaying.value) {
            // Only forwards does a moment inside a step mean a place in it; otherwise the note
            // goes on the step being played.
            val forward = track.direction == PlayDirection.FORWARD
            val (step, offset) = NoteRecorder.place(
                stepClockIdx.get(trackIdx), if (forward) atNs - stepClockAt.get(trackIdx) else 0L,
                stepClockNs.get(trackIdx), track.stepCount, _recordSnap.value || !forward
            )
            heldLive[pitch] = Held(trackIdx, step, offset, velocity, atNs)
        } else {
            // Step recording: notes held together are a chord on the cursor's step.
            if (heldStep.isEmpty()) chordStep = _recordCursor.value.coerceIn(0, track.stepCount - 1)
            heldStep += pitch
            addRollNote(trackIdx, chordStep, StepNote(pitch, velocity.coerceIn(1, 127), StepNote.STEP))
            roll.select(roll.selection.value.filter { it.first == chordStep }.toSet() + (chordStep to pitch))
        }
    }

    private fun onInputNoteOff(pitch: Int, atNs: Long) {
        thru.remove(pitch)?.let { genericNoteOff(it, pitch) }
        heldLive.remove(pitch)?.let { held ->
            val track = project.current.tracks.getOrNull(held.trackIdx) ?: return@let
            val length = NoteRecorder.length(atNs - held.atNs, stepClockNs.get(held.trackIdx), track.stepCount, _recordSnap.value)
            if (!takeRecorded) {
                project.checkpoint()
                takeRecorded = true
            }
            updatePatch { patch ->
                val t = patch.tracks.getOrNull(held.trackIdx) ?: return@updatePatch patch
                patch.withTrack(held.trackIdx, NoteEdits.add(t, held.step, StepNote(pitch, held.velocity, length, held.offset)))
            }
        }
        if (heldStep.remove(pitch) && heldStep.isEmpty()) {
            val count = project.current.tracks.getOrNull(focusedTrack.value)?.stepCount ?: 1
            _recordCursor.value = (chordStep + 1) % count.coerceAtLeast(1)
        }
    }

    /**
     * Whether the sequence follows the MIDI input's clock and its Start and Stop, or keeps its
     * own tempo — a keyboard sends no clock, and following one would never step. The clock a
     * running sequence steps by is chosen when it starts, so changing this stops it.
     */
    fun setFollowExternalClock(follow: Boolean) {
        if (follow == project.current.useExternalClock) return
        // One clock at a time: following MIDI clock leaves the Link session, as joining it stops
        // following (see [setLinkEnabled]).
        if (follow && LinkSession.enabled) setLinkEnabled(false)
        if (_isPlaying.value) stop()
        updatePatch { it.copy(useExternalClock = follow) }
    }

    // ==================== PIANO ROLL ====================

    /** Draw [note] on [stepIdx], in place of any note at its pitch there. */
    fun addRollNote(trackId: Int, stepIdx: Int, note: StepNote) =
        editRollTrack(trackId) { NoteEdits.add(it, stepIdx, note) }

    /**
     * Apply a piano roll edit — a transform, a drawn note, a move — to one track, as one undo
     * entry. Refused on an engine track, which reprints its notes every bar.
     */
    fun editRollTrack(trackId: Int, edit: (Track) -> Track) {
        updatePatchWithUndo { patch ->
            val track = patch.tracks.getOrNull(trackId) ?: return@updatePatchWithUndo patch
            if (track.compositionConfig.engine != CompositionEngineType.NONE) return@updatePatchWithUndo patch
            patch.withTrack(trackId, edit(track))
        }
    }

    /**
     * One drag on the roll — a note moved, stretched or drawn — as one undo entry however far it
     * goes, shown on the roll and the ring as it goes. Each move applies [edit] to [origin], the
     * track as it was when the finger went down, so the drag is redrawn from where it started rather
     * than piled onto its own last step: dragging a note over another and on leaves that one where it
     * was. [gesture] names the drag (the time it began, as a ring stroke's id does) and keeps it in
     * one entry however slowly it moves. Refused on a track an engine writes, as [editRollTrack] is.
     */
    fun dragRollTrack(trackId: Int, gesture: Long, origin: Track, edit: (Track) -> Track) {
        project.editCoalesced(key = "roll-drag" to gesture, nowNs = gesture) { patch ->
            val track = patch.tracks.getOrNull(trackId) ?: return@editCoalesced patch
            if (track.compositionConfig.engine != CompositionEngineType.NONE) return@editCoalesced patch
            val next = edit(origin)
            if (next == track) patch else patch.withTrack(trackId, next)
        }
    }

    /**
     * Apply a whole-selection edit (see [com.atomoutput.kollatz.logic.NoteTransforms]) to the
     * notes keyed in [keys], and return what to select afterwards: every note the edit left or
     * put where [keys] were, which is every note on the track now but those it did not touch.
     */
    fun transformRollNotes(trackId: Int, keys: Set<Pair<Int, Int>>, edit: (Track) -> Track): Set<Pair<Int, Int>> {
        val before = project.current.tracks.getOrNull(trackId) ?: return emptySet()
        if (before.compositionConfig.engine != CompositionEngineType.NONE) return keys
        editRollTrack(trackId, edit)
        val after = project.current.tracks.getOrNull(trackId) ?: return emptySet()
        val untouched = noteKeys(before) - keys
        return noteKeys(after) - untouched
    }

    private fun noteKeys(track: Track): Set<Pair<Int, Int>> =
        (0 until track.stepCount).flatMap { s -> track.steps.getOrNull(s)?.notes.orEmpty().map { s to it.pitch } }.toSet()

    /**
     * Make the notes an engine is playing on [trackIdx] the track's own and stop the engine.
     *
     * The explicit handover the design asks for, rather than freezing the engine and calling
     * what it left manual: the notes it printed — the user's overlay of chance, timing, retrig,
     * condition and locks already merged in — become the steps, and the track leaves its role.
     * One undo entry.
     */
    fun captureEngineNotes(trackIdx: Int) {
        val track = project.current.tracks.getOrNull(trackIdx) ?: return
        if (track.compositionConfig.engine == CompositionEngineType.NONE) return
        val printed = _compositionOutput.value[trackIdx] ?: return
        updatePatchWithUndo { CompositionPatchEditor.capture(it, trackIdx, printed) }
        scheduleAutoRegen()
    }

    /**
     * Sound [pitch] on [trackIdx]'s channel for a moment — a note being placed, moved or its
     * key tapped — so it is heard without starting the sequence.
     */
    fun auditionNote(trackIdx: Int, pitch: Int, velocity: Int = 100) {
        val config = project.current.tracks.getOrNull(trackIdx)?.genericConfig ?: return
        val owner = NoteOwner.manual(trackIdx)
        val gen = midiController.triggerGeneric(config.midiChannel, pitch.coerceIn(0, 127), velocity.coerceIn(1, 127), owner)
        gateOffScheduler.schedule({
            midiController.sendGenericNoteOff(config.midiChannel, pitch.coerceIn(0, 127), owner, gen)
        }, AUDITION_NS, java.util.concurrent.TimeUnit.NANOSECONDS)
    }

    /**
     * Play [trackIdx]'s sound once, as it is now, at the track's own note: what choosing a drum
     * machine, or tapping its picture, does, so a sound is heard as it is picked rather than only
     * once the sequence runs.
     *
     * The track's internal part is published first, here, rather than left to the collector in
     * `init`: that runs later on the same thread, and the note would otherwise strike the machine
     * the part had a moment ago. Re-sending an unchanged part moves nothing (see [publishPart]),
     * and the engine's single queue keeps the part ahead of the note.
     */
    fun auditionSound(trackIdx: Int) {
        val track = project.current.tracks.getOrNull(trackIdx) ?: return
        val ch = track.genericConfig.midiChannel and 0x0F
        if (_channelDestinations.value.forChannel(ch).toInternal) {
            publishPart(ch, project.current.internalParts.bounded().forChannel(ch))
        }
        auditionNote(trackIdx, track.genericConfig.noteNumber)
    }

    // ==================== SEQUENCER ====================

    fun toggleStep(trackIdx: Int, stepIdx: Int) {
        updatePatchWithUndo { patch ->
            val tracks = patch.tracks.toMutableList()
            val track = tracks[trackIdx]
            if (track.compositionConfig.engine != CompositionEngineType.NONE) return@updatePatchWithUndo patch
            val steps = track.steps.toMutableList()
            val step = steps[stepIdx]
            val newActive = !step.isActive
            if (newActive && step.notes.isEmpty()) {
                steps[stepIdx] = step.copy(
                    isActive = true,
                    notes = listOf(step.fallbackNote(track.genericConfig.noteNumber))
                )
            } else if (!newActive) {
                // Deactivating: clear the notes so the piano roll stays in sync
                steps[stepIdx] = step.copy(isActive = false, notes = emptyList())
            } else {
                steps[stepIdx] = step.copy(isActive = newActive)
            }
            tracks[trackIdx] = track.copy(steps = steps)
            patch.copy(tracks = tracks)
        }
    }

    /** One turn of the circle's length handle is one undoable edit of the selected track. */
    fun resizeCircularTrack(trackIdx: Int, strokeId: Long, length: Int) {
        val track = project.current.tracks.getOrNull(trackIdx) ?: return
        if (track.stepCount == length.coerceIn(1, 64)) return
        project.editCoalesced(key = "circle-length" to strokeId, nowNs = strokeId) { patch ->
            val current = patch.tracks.getOrNull(trackIdx) ?: return@editCoalesced patch
            val resized = com.atomoutput.kollatz.logic.CircularLengthEdit.apply(current, length)
            patch.copy(tracks = patch.tracks.toMutableList().also { it[trackIdx] = resized })
        }
        scheduleAutoRegen()
    }

    fun toggleMute(trackIdx: Int) {
        updatePatch { patch ->
            val tracks = patch.tracks.toMutableList()
            tracks[trackIdx] = tracks[trackIdx].copy(mute = !tracks[trackIdx].mute)
            patch.copy(tracks = tracks)
        }
    }

    fun toggleSolo(trackIdx: Int) {
        updatePatch { patch ->
            val tracks = patch.tracks.toMutableList()
            tracks[trackIdx] = tracks[trackIdx].copy(solo = !tracks[trackIdx].solo)
            patch.copy(tracks = tracks)
        }
    }

    fun setClockDivision(trackIdx: Int, division: ClockDivision) {
        updatePatch { patch ->
            val tracks = patch.tracks.toMutableList()
            tracks[trackIdx] = tracks[trackIdx].copy(clockDivision = division)
            patch.copy(tracks = tracks)
        }
        // Reset tick accumulator so the new division takes effect immediately
        trackStates[trackIdx].stepPosition = 0L
    }

    fun toggleTrackGenerative(trackIdx: Int) {
        updatePatch { patch ->
            val tracks = patch.tracks.toMutableList()
            val willEnable = !tracks[trackIdx].isGenerative
            tracks[trackIdx] = tracks[trackIdx].copy(isGenerative = willEnable)
            // If enabling per-track gen, disable master gen
            if (willEnable) {
                patch.copy(tracks = tracks, masterGenerative = false)
            } else {
                patch.copy(tracks = tracks)
            }
        }
        // Reset the track's generative counter
        trackStates[trackIdx].generativeLoopCounter = 0
    }

    // ==================== EUCLIDEAN MODE ====================

    // ==================== MODULATION LANES ====================

    /**
     * Play [machine] on [channel]'s part, or with [machine] NONE the voice's own [source], as the
     * engine selector does: one edit, one undo entry, whichever was playing before. Choosing a
     * source turns the machine off in the same edit, so it is one touch from a machine to a source.
     */
    fun chooseEngine(trackIdx: Int, channel: Int, machine: DrumMachine, source: VoiceSource?) {
        val m = ParamAddress(VoiceParams.MACHINE.id, trackIdx, 0, channel)
        val s = ParamAddress(VoiceParams.SOURCE.id, trackIdx, 0, channel)
        project.editWithUndo(tag = m) { p ->
            val played = VoiceParams.MACHINE.set(p, m, machine.ordinal.toFloat())
            if (source == null) played else VoiceParams.SOURCE.set(played, s, source.ordinal.toFloat())
        }
    }

    /**
     * Point lane [laneIndex] of track [trackIdx] at [target], as the target map does: one edit,
     * undone as any change of the lane's target is. Nothing happens for a target it is not offered.
     */
    fun chooseLaneTarget(trackIdx: Int, laneIndex: Int, target: ModTarget) {
        val p = project.current
        val track = p.tracks.getOrNull(trackIdx) ?: return
        val i = com.atomoutput.kollatz.param.LaneParams.indexOf(p, track, laneIndex, target) ?: return
        setParam(ParamAddress(com.atomoutput.kollatz.param.LaneParams.TARGET.id, trackIdx, index = laneIndex), i.toFloat())
    }

    /** Point LFO [lfoIndex] of track [trackIdx] at [target], as the target map does. */
    /**
     * Point the modulator of [channel]'s part at [destination], from the mod page's map: the same
     * write as dragging the destination cell, so undo names it the same way.
     */
    fun chooseModDestination(trackIdx: Int, channel: Int, destination: com.atomoutput.kollatz.data.ModDestination) {
        val address = ParamAddress(com.atomoutput.kollatz.param.VoiceParams.MOD_DESTINATION.id, trackIdx, index = channel and 0x0F)
        touchControl(address)
        setParam(address, destination.ordinal.toFloat())
    }

    fun chooseLfoTarget(trackIdx: Int, lfoIndex: Int, target: ModTarget) {
        val p = project.current
        val track = p.tracks.getOrNull(trackIdx) ?: return
        val i = com.atomoutput.kollatz.param.MidiParams.lfoIndexOf(p, track, lfoIndex, target) ?: return
        setParam(ParamAddress(com.atomoutput.kollatz.param.MidiParams.LFO_TARGET.id, trackIdx, index = lfoIndex), i.toFloat())
    }

    /**
     * Add a new modulation lane to a track.
     * Max 4 lanes per track.
     */
    fun addModulationLane(trackIdx: Int) {
        val p = project.current
        val track = p.tracks[trackIdx]
        if (track.modulationLanes.size >= 4) return  // Max 4 lanes

        // Default target: the track's first CC slider, or velocity when it has none.
        val firstSlider = track.genericConfig.ccSliders.firstOrNull()
        val (defaultParam: ModTarget, defaultName: String) =
            if (firstSlider != null) ModTarget.GenericCC(firstSlider.id) to firstSlider.label
            else ModTarget.Param.TRIGGER_VELOCITY to ModTarget.Param.TRIGGER_VELOCITY.label

        val newLane = ModulationLane(
            id = (track.modulationLanes.maxOfOrNull { it.id } ?: -1) + 1,
            targetParam = defaultParam,
            targetDisplayName = defaultName,
            steps = List(8) { LaneStep() },
            stepCount = 8,  // Independent from track
            clockDivision = ClockDivision.SIXTEENTH,  // Independent from track
            isActive = true
        )

        // Undoable, as removing one is: undo straight after adding a lane used to take back
        // whatever came before it instead.
        updatePatchWithUndo { patch ->
            val tracks = patch.tracks.toMutableList()
            val t = tracks[trackIdx]
            tracks[trackIdx] = t.copy(modulationLanes = t.modulationLanes + newLane)
            patch.copy(tracks = tracks)
        }
    }

    /**
     * Remove a modulation lane from a track.
     */
    fun removeModulationLane(trackIdx: Int, laneId: Int) {
        updatePatchWithUndo { patch ->
            val tracks = patch.tracks.toMutableList()
            val t = tracks[trackIdx]
            tracks[trackIdx] = t.copy(modulationLanes = t.modulationLanes.filter { it.id != laneId })
            patch.copy(tracks = tracks)
        }
    }

    // ==================== TRIGGER LANES ====================

    // ==================== EUCLIDEAN MODE ====================

    /**
     * Toggle Euclidean rhythm generation mode.
     * When enabling: generates pattern and applies to step grid.
     * When disabling: pattern remains in step grid for manual editing.
     */
    fun toggleEuclideanMode(trackIdx: Int) {
        val willEnable = !project.current.tracks[trackIdx].euclidean.enabled

        updatePatch { patch ->
            val tracks = patch.tracks.toMutableList()
            val track = tracks[trackIdx]
            val newEuclidean = track.euclidean.copy(enabled = willEnable)
            // Mutual exclusion: disable Logic, Acid, and CMP when enabling Euclidean
            val newLogic = if (willEnable) track.logic.copy(enabled = false) else track.logic
            val newGenericConfig = if (willEnable) track.genericConfig.copy(acidEnabled = false) else track.genericConfig
            val newCmpConfig = if (willEnable) track.compositionConfig.copy(engine = CompositionEngineType.NONE, role = TrackRole.NONE) else track.compositionConfig
            tracks[trackIdx] = track.copy(euclidean = newEuclidean, logic = newLogic, genericConfig = newGenericConfig, compositionConfig = newCmpConfig, acidPattern = if (willEnable) null else track.acidPattern)
            patch.copy(tracks = tracks)
        }
        
        // Only regenerate pattern on enable — on disable, step data already reflects last pattern
        if (willEnable) {
            generateEuclideanPattern(trackIdx)
        }
    }

    private fun generateEuclideanPattern(trackIdx: Int) {
        val track = project.current.tracks[trackIdx]
        val settings = track.euclidean

        // Generate the Euclidean pattern (always generate, even if disabling - to bake in pattern)
        val pattern = com.atomoutput.kollatz.logic.EuclideanRhythm.generate(settings)

        // Apply pattern to track steps
        updatePatch { patch ->
            val tracks = patch.tracks.toMutableList()
            val eucTrack = tracks[trackIdx]
            val steps = eucTrack.steps.toMutableList()

            // Ensure steps list is large enough
            while (steps.size < settings.steps) {
                steps.add(com.atomoutput.kollatz.data.SequencerStep())
            }

            // Apply pattern — sync isActive AND notes with Euclidean hits
            val config = eucTrack.genericConfig
            pattern.forEachIndexed { index, isHit ->
                if (index < steps.size) {
                    val s = steps[index]
                    if (isHit) {
                        val notes = s.notes.ifEmpty {
                            listOf(StepNote(config.noteNumber, 100, StepNote.lengthOf(s.gateLength, 0)))
                        }
                        steps[index] = s.copy(isActive = true, notes = notes)
                    } else {
                        steps[index] = s.copy(isActive = false, notes = emptyList())
                    }
                }
            }

            tracks[trackIdx] = eucTrack.copy(steps = steps, stepCount = settings.steps)
            patch.copy(tracks = tracks)
        }
    }

    // ==================== LOGIC SEQUENCING ====================

    fun toggleLogicMode(trackIdx: Int) {
        val willEnable = !project.current.tracks[trackIdx].logic.enabled
        updatePatch { patch ->
            val tracks = patch.tracks.toMutableList()
            val track = tracks[trackIdx]
            val trackCount = tracks.size
            if (willEnable) {
                // Validate sources: can't reference self, must be within track count
                val srcA = track.logic.sourceA.coerceIn(0, trackCount - 1).let {
                    if (it == trackIdx) (trackIdx + 1) % trackCount else it
                }
                val srcB = track.logic.sourceB.coerceIn(0, trackCount - 1).let {
                    if (it == trackIdx || it == srcA) ((srcA + 1) % trackCount).let { b -> if (b == trackIdx) (b + 1) % trackCount else b } else it
                }
                // Non-destructive: steps are untouched. Engine ignores isActive when logic is on.
                tracks[trackIdx] = track.copy(
                    logic = track.logic.copy(enabled = true, sourceA = srcA, sourceB = srcB),
                    euclidean = track.euclidean.copy(enabled = false),  // Mutual exclusion
                    genericConfig = track.genericConfig.copy(acidEnabled = false),  // Mutual exclusion
                    compositionConfig = track.compositionConfig.copy(engine = CompositionEngineType.NONE, role = TrackRole.NONE),  // Mutual exclusion
                    headsConfig = track.headsConfig.copy(enabled = false),  // Mutual exclusion
                    acidPattern = null
                )
            } else {
                tracks[trackIdx] = track.copy(logic = track.logic.copy(enabled = false))
            }
            patch.copy(tracks = tracks)
        }
    }

    // ==================== HEADS MODE ====================

    fun togglePlayhead(trackIdx: Int, playheadIdx: Int) {
        if (playheadIdx !in 1..3) return
        updatePatch { patch ->
            val tracks = patch.tracks.toMutableList()
            val track = tracks[trackIdx]
            val phs = track.headsConfig.playheads.toMutableList()
            val wasEnabled = phs[playheadIdx].enabled
            phs[playheadIdx] = phs[playheadIdx].copy(enabled = !wasEnabled)
            tracks[trackIdx] = track.copy(headsConfig = track.headsConfig.copy(playheads = phs))
            // Sync new playhead to P1's current position
            if (!wasEnabled && _isPlaying.value) {
                val phState = headsPlayStates[trackIdx][playheadIdx]
                phState.stepIndex = trackStates[trackIdx].stepIndex
                phState.visualStepIndex = phState.stepIndex
                phState.stepPosition = 0L
                phState.pendulumForward = true
            }
            patch.copy(tracks = tracks)
        }
    }

    // ==================== PARAMETERS ====================

    /**
     * The locks the ring's lock layer offers on [trackIdx]: its sliders, and the voice's settings
     * when the rig sends the track's channel to the voice (docs/voice-automation.md).
     */
    fun ringLockTargets(trackIdx: Int, patch: GlitchPatch = project.current): List<com.atomoutput.kollatz.logic.LockTarget> =
        com.atomoutput.kollatz.logic.StepLens.lockTargets(
            patch, trackIdx, _channelDestinations.value.forChannel(voiceChannelFor(trackIdx, patch)).toInternal)

    /**
     * A control was touched: the readout names it, and a step page lock cell also puts its lock on
     * the ring, so the step's value is seen against every other step's and a stroke can draw it
     * across them. A lock the ring does not draw (a choice such as the machine, or a setting not
     * heard on this part) leaves the ring as it was.
     */
    fun touchControl(address: ParamAddress) {
        panel.touch(address)
        val patch = project.current
        val key = com.atomoutput.kollatz.param.LockParams.indexOf(address.id)?.let { n ->
            com.atomoutput.kollatz.param.LockParams.targets(patch, address.track).getOrNull(n)?.key
        } ?: com.atomoutput.kollatz.param.VoiceLockParams.engineParamOf(address.id)?.let { "voice.$it" }
        ?: return
        if (ringLockTargets(address.track, patch).any { it.key == key }) sequence.showLock(key)
    }

    /**
     * The frame's one write path: set the parameter at [address] to [value].
     *
     * Every write is one undo entry per gesture (see [paramGesture]), whatever the parameter,
     * so a dragged swing or rate can be taken back like a dragged velocity. The edit itself is
     * the catalogue's ([Params]); what follows it here is what the matching setter does beyond
     * the patch, kept in one `when` so a new parameter's side effect has one place to go.
     */
    fun setParam(address: ParamAddress, value: Float) {
        val spec = Params[address.id] ?: return
        if (spec.command) {
            runParamCommand(spec, address, spec.domain.snap(value))
            return
        }
        // Tagged with the address, so undo can say what it took back (see UndoNames).
        project.editCoalesced(key = paramGesture(spec.scope, address), tag = address) { spec.set(it, address, value) }
        when (spec) {
            // As setClockDivision: the new division takes effect from the next tick.
            Params.TRACK_DIVISION -> trackStates.getOrNull(address.track)?.stepPosition = 0L
            // Head 1's rate is the track's own.
            HeadParams.RATE -> if (address.index == 0) trackStates.getOrNull(address.track)?.stepPosition = 0L
            Params.TRACK_LENGTH, Params.PATCH_ROOT, Params.PATCH_SCALE -> scheduleAutoRegen()
            // As every composition setter: the engines run again. Freeze deliberately does not.
            in NoteParams.composition -> scheduleAutoRegen()
            // As toggleTrackGenerative: the track counts its bars afresh.
            VaryParams.EVOLVE -> trackStates.getOrNull(address.track)?.generativeLoopCounter = 0
            // As togglePlayhead: a head switched on mid-play starts where the track's playhead is.
            HeadParams.ON -> if (value >= 1f && _isPlaying.value && address.index in 1..3) {
                val head = headsPlayStates.getOrNull(address.track)?.getOrNull(address.index)
                val main = trackStates.getOrNull(address.track)
                if (head != null && main != null) {
                    head.stepIndex = main.stepIndex
                    head.visualStepIndex = head.stepIndex
                    head.stepPosition = 0L
                    head.pendulumForward = true
                }
            }
            else -> Unit
        }
    }

    /** The parameters that are more than an edit: see [com.atomoutput.kollatz.param.ParamSpec.command]. */
    private fun runParamCommand(spec: com.atomoutput.kollatz.param.ParamSpec, address: ParamAddress, value: Float) {
        when (spec) {
            NoteParams.SOURCE -> com.atomoutput.kollatz.logic.PatternSource.entries.getOrNull(value.toInt())
                ?.let { setPatternSource(address.track, it) }
            in MidiParams.CC -> project.current.tracks.getOrNull(address.track)?.genericConfig?.ccSliders
                ?.getOrNull(MidiParams.CC.indexOf(spec))?.let { updateGenericCCSliderValue(address.track, it.id, value.toInt()) }
            PlayParams.ALL_MASK -> setAllProbabilityMasks(value.toInt())
            PlayParams.ALL_OFFSET -> setAllTrackOffsets(value.toInt())
            PlayParams.XY_FREEZE -> if (project.current.vectorPad.frozen != (value >= 1f)) toggleVectorFreeze()
            PlayParams.XY_HUMANIZE -> setVectorHumanize(value.toInt())
            PlayParams.XY_MOTION -> if (project.current.vectorPad.motionEnabled != (value >= 1f)) toggleMotionControl()
            PlayParams.ORGANISM -> if (project.current.compositionLiveMode != (value >= 1f)) toggleCompositionLiveMode()
            PlayParams.ORGANISM_BARS -> setCompositionLiveBars(value.toInt())
            PlayParams.ORGANISM_DRIFT -> setCompositionDrift(value)
            SetupParams.TRACKS -> setGenericTrackCount(value.toInt())
            SetupParams.SEND_CLOCK -> if (project.current.sendMidiClock != (value >= 1f)) toggleSendMidiClock()
            SetupParams.FOLLOW_CLOCK -> setFollowExternalClock(value >= 1f)
            SetupParams.LINK -> setLinkEnabled(value >= 1f)
            SetupParams.LINK_START_STOP -> setLinkStartStop(value >= 1f)
            SetupParams.LINK_OFFSET -> setLinkOffset(value.toInt())
            SetupParams.THROTTLE -> MidiThrottleProfile.entries.getOrNull(value.toInt())?.let { setMidiThrottleProfile(it) }
            in SetupParams.RANDOM -> updateRandSetting(SetupParams.RANDOM_FIELDS[SetupParams.RANDOM.indexOf(spec)].first, value >= 1f)
            VaryParams.SCOPE -> setBreedAllTracks(value >= 1f)
            VaryParams.STRENGTH -> setBreedStrength(value.toInt())
            in VaryParams.MUTATES -> {
                val target = com.atomoutput.kollatz.logic.MutationTarget.entries[VaryParams.MUTATES.indexOf(spec)]
                _breedSettings.update { s -> s.copy(targets = if (value >= 1f) s.targets + target else s.targets - target) }
            }
            else -> Unit
        }
    }

    /**
     * The session's values for the parameters it holds rather than the project: see
     * [VaryParams.session].
     */
    fun sessionParamValues(settings: BreedSettings, link: LinkSettings): Map<com.atomoutput.kollatz.param.ParamId, Float> =
        mapOf(
            VaryParams.SCOPE.id to if (settings.allTracks) 1f else 0f,
            VaryParams.STRENGTH.id to settings.strength.toFloat(),
            SetupParams.LINK.id to if (link.enabled) 1f else 0f,
            SetupParams.LINK_START_STOP.id to if (link.startStop) 1f else 0f,
            SetupParams.LINK_OFFSET.id to link.offsetMs.toFloat()
        ) + VaryParams.MUTATES.mapIndexed { i, spec ->
            spec.id to if (com.atomoutput.kollatz.logic.MutationTarget.entries[i] in settings.targets) 1f else 0f
        }

    /**
     * Set [values] (step → 0–127) on lane [laneIndex] of [trackIdx]: the ring's stroke over a lane,
     * one undo entry per stroke, as [paintCircularSteps] is for notes.
     */
    fun paintLaneSteps(trackIdx: Int, laneIndex: Int, strokeId: Long, values: Map<Int, Int>) {
        if (values.isEmpty()) return
        project.editCoalesced(key = "lane-stroke" to strokeId, nowNs = strokeId) { patch ->
            val track = patch.tracks.getOrNull(trackIdx) ?: return@editCoalesced patch
            val lane = track.modulationLanes.getOrNull(laneIndex) ?: return@editCoalesced patch
            val steps = lane.steps.toMutableList()
            for ((i, v) in values) if (i in steps.indices && i < lane.stepCount) steps[i] = steps[i].copy(value = v.coerceIn(0, 127))
            val lanes = track.modulationLanes.toMutableList().also { it[laneIndex] = lane.copy(steps = steps) }
            patch.withTrack(trackIdx, track.copy(modulationLanes = lanes))
        }
    }

    /**
     * [values] (step to 0..127) painted on [trackIdx]'s trigger lane of [type], which is made if
     * the track has none. One stroke is one undo entry, as a lane stroke is.
     */
    fun paintTriggerLaneSteps(trackIdx: Int, type: TriggerLaneType, strokeId: Long, values: Map<Int, Int>) {
        if (values.isEmpty()) return
        project.editCoalesced(key = "trig-stroke" to strokeId, nowNs = strokeId) { patch ->
            val track = patch.tracks.getOrNull(trackIdx) ?: return@editCoalesced patch
            val painted = com.atomoutput.kollatz.logic.TriggerLanes.paint(track, type, values)
            if (painted === track) patch else patch.withTrack(trackIdx, painted)
        }
    }

    /** [trackIdx]'s trigger lane of [type] gone; for gate, the steps' own gates play again. */
    fun clearTriggerLane(trackIdx: Int, type: TriggerLaneType) {
        updatePatchWithUndo { patch ->
            val track = patch.tracks.getOrNull(trackIdx) ?: return@updatePatchWithUndo patch
            val cleared = com.atomoutput.kollatz.logic.TriggerLanes.clear(track, type)
            if (cleared === track) patch else patch.withTrack(trackIdx, cleared)
        }
        triggerLaneStates.remove(trackIdx to type)
    }

    /** The MIDI channel [trackIdx] plays on, and so whose internal voice it plays. */
    fun channelForTrack(trackIdx: Int): Int = voiceChannelFor(trackIdx)

    /** Every step of [trackIdx] off and its notes gone, as one undoable edit. A generator's track is left alone. */
    fun clearTrackSteps(trackIdx: Int) {
        updatePatchWithUndo { patch ->
            val track = patch.tracks.getOrNull(trackIdx) ?: return@updatePatchWithUndo patch
            if (com.atomoutput.kollatz.logic.PatternSource.of(track) != com.atomoutput.kollatz.logic.PatternSource.MANUAL) {
                return@updatePatchWithUndo patch
            }
            patch.withTrack(trackIdx, track.copy(steps = track.steps.map { it.copy(isActive = false, notes = emptyList()) }))
        }
    }

    // ==================== STEP EDITING ====================

    /**
     * [updateStep] for the fields that stay the user's on an engine track.
     *
     * [CompositionEngine] prints its notes over `track.steps` and merges the user's p-locks,
     * condition, probability, retrig and micro-timing back on top at every generation — that is
     * the overlay `cmp_step_engine_owned` promises is "still yours". [updateStep] refused every
     * edit on an engine track, which predates the overlay, so those edits were silently dropped
     * from the step editor and the piano roll alike. Notes, velocity, gate and ties still go
     * through [updateStep], because the engine does reprint those.
     */
    private companion object {
        /** How long an audition sounds: a short note, long enough to hear its pitch. */
        const val AUDITION_NS = 250_000_000L

        /** The extension a library file's name ends in, any case. */
        val JSON_SUFFIX = Regex("\\.json$", RegexOption.IGNORE_CASE)

        /** How many places a chain may have: four banks of sixteen scenes, each once. */
        const val MAX_CHAIN = 64
    }

    private fun updateOverlay(trackIdx: Int, stepIdx: Int, field: String, transform: (SequencerStep) -> SequencerStep) =
        updateOverlays(trackIdx, listOf(stepIdx), field, transform)

    /**
     * [updateOverlay] across several steps as one gesture, for a control that edits a selection.
     *
     * One undo entry per gesture, as for every step edit here: a run of calls for the same
     * [field] on the same steps coalesces into the state before the first (see
     * [ProjectStore.editCoalesced]). These went through [updatePatch] and recorded nothing, so a
     * dragged chance, timing, gate or velocity could not be taken back at all.
     */
    private fun updateOverlays(trackIdx: Int, stepIdxs: Collection<Int>, field: String, transform: (SequencerStep) -> SequencerStep) {
        if (stepIdxs.isEmpty()) return
        project.editCoalesced(key = stepGesture(field, trackIdx, stepIdxs)) { patch ->
            val track = patch.tracks.getOrNull(trackIdx) ?: return@editCoalesced patch
            val steps = track.steps.toMutableList()
            for (i in stepIdxs) if (i in steps.indices) steps[i] = transform(steps[i])
            patch.withTrack(trackIdx, track.copy(steps = steps))
        }
    }

    /** This patch with [track] in place of the one at [trackIdx]; itself, if nothing changed. */
    private fun GlitchPatch.withTrack(trackIdx: Int, track: Track): GlitchPatch =
        if (tracks.getOrNull(trackIdx) == track) this
        else copy(tracks = tracks.toMutableList().also { it[trackIdx] = track })

    /** Edit one step, as one undo entry per gesture on [field] — see [updateOverlays]. */
    private fun updateStep(trackIdx: Int, stepIdx: Int, field: String, transform: (SequencerStep) -> SequencerStep) {
        project.editCoalesced(key = stepGesture(field, trackIdx, listOf(stepIdx))) { patch ->
            val track = patch.tracks.getOrNull(trackIdx) ?: return@editCoalesced patch
            // Block manual edits on CMP-managed tracks
            if (track.compositionConfig.engine != CompositionEngineType.NONE) return@editCoalesced patch
            if (stepIdx !in track.steps.indices) return@editCoalesced patch
            val steps = track.steps.toMutableList()
            steps[stepIdx] = transform(steps[stepIdx])
            patch.withTrack(trackIdx, track.copy(steps = steps))
        }
    }

    // ==================== PERFORMANCE ====================

    fun setBeatRepeatLength(length: Int) {
        if (length == 0) {
            frozenCounters = IntArray(16) { 0 }
            updatePatch { it.copy(isBeatRepeat = false) }
        } else {
            updatePatch { it.copy(isBeatRepeat = true, beatRepeatLength = length) }
        }
    }

    fun toggleFill() { updatePatch { it.copy(isFillActive = !it.isFillActive) } }
    fun togglePerTrackFill(trackIdx: Int) {
        updatePatch { patch ->
            val tracks = patch.tracks.toMutableList()
            tracks[trackIdx] = tracks[trackIdx].copy(perTrackFillActive = !tracks[trackIdx].perTrackFillActive)
            patch.copy(tracks = tracks)
        }
    }

    // ==================== PERFORMANCE TAB ====================

    fun setAllTrackLengths(length: Int) {
        updatePatch { patch ->
            patch.copy(tracks = patch.tracks.map { it.copy(stepCount = length.coerceIn(1, 64)) })
        }
    }

    fun setAllProbabilityMasks(mask: Int) {
        updatePatch { patch ->
            patch.copy(tracks = patch.tracks.map { it.copy(probabilityMask = mask.coerceIn(0, 100)) })
        }
    }

    fun setAllTrackOffsets(offset: Int) {
        updatePatch { patch ->
            patch.copy(tracks = patch.tracks.map { it.copy(offset = offset.coerceIn(0, 63)) })
        }
    }

    fun setAllClockDivisions(division: ClockDivision) {
        updatePatch { patch ->
            patch.copy(tracks = patch.tracks.map { it.copy(clockDivision = division) })
        }
    }

    fun setAllBeatRepeats(length: Int) {
        val clamped = length.coerceIn(0, 8)
        project.current.tracks.forEachIndexed { idx, track ->
            if (clamped > 0 && track.perTrackBeatRepeatLength == 0) {
                perTrackFrozenStarts[idx] = trackStates.getOrElse(idx) { TrackPlayState() }.stepIndex
            } else if (clamped == 0) {
                perTrackFrozenStarts[idx] = -1
            }
        }
        updatePatch { patch ->
            patch.copy(tracks = patch.tracks.map { it.copy(perTrackBeatRepeatLength = clamped) })
        }
    }

    fun randomizeAllTriggers() {
        project.checkpoint()
        val activeCount = project.current.tracks.size.coerceAtMost(16)
        for (i in 0 until activeCount) {
            if (project.current.tracks[i].genericConfig.acidEnabled) continue
            if (project.current.tracks[i].compositionConfig.engine != CompositionEngineType.NONE) continue
            randomizeTrackTriggers(i)
        }
    }

    fun muteAllTracks(mute: Boolean) {
        updatePatch { patch ->
            patch.copy(tracks = patch.tracks.map { it.copy(mute = mute) })
        }
    }

    fun unsoloAllTracks() {
        updatePatch { patch ->
            patch.copy(tracks = patch.tracks.map { it.copy(solo = false) })
        }
    }

    fun toggleMasterGenerative() {
        val willEnable = !project.current.masterGenerative
        updatePatch { patch ->
            if (willEnable) {
                // Disable all per-track generative when enabling master
                val tracks = patch.tracks.map { it.copy(isGenerative = false) }
                patch.copy(masterGenerative = true, tracks = tracks)
            } else {
                patch.copy(masterGenerative = false)
            }
        }
        masterTickCounter = 0
        masterBarCounter = 0
        condTickCounter = 0
        condBarCounter = 0
        liveTickCounter = 0
        liveBarCounter = 0
        liveIterCount = 0
        morphTickCounter = 0
        morphBarCounter = 0
    }

    fun toggleSendMidiClock() {
        val newState = !project.current.sendMidiClock
        updatePatch { it.copy(sendMidiClock = newState) }
        if (_isPlaying.value) {
            if (newState) startClockSender() else clockJob?.cancel()
        }
    }

    // ==================== SOUND DESIGN (LAYER) ====================

    // ==================== SOUND DESIGN (SHARED) ====================

    // ==================== WAVEGUIDE ====================

    // ==================== RESONATOR TRACK ====================

    // ==================== RANDOMIZATION ====================

    fun randomizeGlitch() {
        project.checkpoint()
        val newSeed = Random.nextLong()
        val rng = Random(newSeed)
        val currentPatch = project.current
        val sc = currentPatch.scaleConfig
        val masterIntensity = currentPatch.randIntensity
        val newPatch = GlitchEngine.generatePatchFromSeed(newSeed, sc, masterIntensity)
        val masterDens = currentPatch.masterDensity
        val blendedTracks = currentPatch.tracks.mapIndexed { idx, current ->
            if (current.compositionConfig.engine != CompositionEngineType.NONE) return@mapIndexed current
            if (current.genericConfig.acidEnabled) return@mapIndexed current
            val intensity = if (current.randIntensity != 100) current.randIntensity else masterIntensity
            val density = if (current.density != 35) current.density else masterDens
            val randomized = newPatch.tracks.getOrElse(idx) { GlitchEngine.generateRandomTrack(idx, rng, sc, intensity) }
            val blended = if (intensity >= 100) randomized
            else GlitchEngine.blendTrack(current, randomized, intensity)
            val withTriggers = GlitchEngine.randomizeTriggers(blended, rng, density, sc)
            val newConfig = randomizeGenericCCs(current.genericConfig, rng, intensity)
            withTriggers.copy(
                mute = current.mute, solo = current.solo,
                isGenerative = current.isGenerative, generativeBars = current.generativeBars,
                density = current.density, offset = current.offset, randIntensity = current.randIntensity,
                genericLfos = current.genericLfos,
                modulationLanes = current.modulationLanes, triggerLanes = current.triggerLanes,
                euclidean = current.euclidean, logic = current.logic, genericConfig = newConfig,
                acidPattern = current.acidPattern
            )
        }
        updatePatch {
            newPatch.copy(
                tracks = blendedTracks,
                randIntensity = masterIntensity,
                randSettings = currentPatch.randSettings,
                sendMidiClock = currentPatch.sendMidiClock,
                useExternalClock = currentPatch.useExternalClock,
                masterDensity = masterDens,
                vectorPad = currentPatch.vectorPad,
                scaleConfig = currentPatch.scaleConfig
            )
        }
        val p = project.current
        p.tracks.forEach { midiController.sendGenericCCs(it.genericConfig) }
    }

    fun randomizeTrack(trackIdx: Int) {
        project.checkpoint()
        val rng = Random(System.currentTimeMillis())
        updatePatch { patch ->
            val tracks = patch.tracks.toMutableList()
            val old = tracks[trackIdx]
            val intensity = if (old.randIntensity != 100) old.randIntensity else patch.randIntensity
            val density = if (old.density != 35) old.density else patch.masterDensity
            val sc = patch.scaleConfig
            val randomized = GlitchEngine.generateRandomTrack(trackIdx, rng, sc, intensity)
            val blended = if (intensity >= 100) {
                randomized
            } else {
                GlitchEngine.blendTrack(old, randomized, intensity)
            }
            val withTriggers = GlitchEngine.randomizeTriggers(blended, rng, density, sc)
            val newConfig = randomizeGenericCCs(old.genericConfig, rng, intensity)
            tracks[trackIdx] = withTriggers.copy(
                mute = old.mute, solo = old.solo,
                isGenerative = old.isGenerative, generativeBars = old.generativeBars,
                density = old.density, offset = old.offset, randIntensity = old.randIntensity,
                genericLfos = old.genericLfos,
                modulationLanes = old.modulationLanes, triggerLanes = old.triggerLanes,
                euclidean = old.euclidean, logic = old.logic, genericConfig = newConfig,
                acidPattern = old.acidPattern,
                compositionConfig = old.compositionConfig,
                headsConfig = old.headsConfig
            )
            patch.copy(tracks = tracks)
        }
        val updatedTrack = project.current.tracks[trackIdx]
        midiController.sendGenericCCs(updatedTrack.genericConfig)
    }

    /** Mutate only the sound design of all tracks, controlled by Int%. Triggers/steps untouched. */
    fun mutateSound() {
        val rng = Random(System.nanoTime())
        updatePatch { patch ->
            val masterIntensity = patch.randIntensity
            val tracks = patch.tracks.mapIndexed { idx, current ->
                if (current.genericConfig.acidEnabled) return@mapIndexed current
                if (current.compositionConfig.engine != CompositionEngineType.NONE) return@mapIndexed current
                if (idx in patch.randProtectedTracks) return@mapIndexed current
                val intensity = if (current.randIntensity != 100) current.randIntensity else masterIntensity
                val randomized = GlitchEngine.generateRandomTrack(idx, rng)
                val newConfig = randomizeGenericCCs(current.genericConfig, rng, intensity)
                GlitchEngine.blendTrack(current, randomized, intensity).copy(
                    steps = current.steps,
                    stepCount = current.stepCount,
                    clockDivision = current.clockDivision,
                    direction = current.direction,
                    swing = current.swing,
                    trackScatter = current.trackScatter,
                    modulationLanes = current.modulationLanes,
                    triggerLanes = current.triggerLanes,
                    euclidean = current.euclidean,
                    logic = current.logic,
                    genericConfig = newConfig,
                    acidPattern = current.acidPattern,
                    compositionConfig = current.compositionConfig
                )
            }
            patch.copy(tracks = tracks)
        }
        val p = project.current
        p.tracks.forEach { midiController.sendGenericCCs(it.genericConfig) }
    }

    /** Randomize only the steps (motion locks, velocity, retrig, conditions) of a track */
    fun randomizeTrackSteps(trackIdx: Int) {
        val rng = Random(System.nanoTime())
        updatePatchWithUndo { patch ->
            val tracks = patch.tracks.toMutableList()
            val old = tracks[trackIdx]
            val sc = patch.scaleConfig
            val intensity = if (old.randIntensity != 100) old.randIntensity else patch.randIntensity
            tracks[trackIdx] = GlitchEngine.randomizeTrackSteps(tracks[trackIdx], rng, sc, intensity)
                .copy(modulationLanes = old.modulationLanes, triggerLanes = old.triggerLanes, euclidean = old.euclidean, logic = old.logic, genericConfig = old.genericConfig, acidPattern = old.acidPattern, compositionConfig = old.compositionConfig)
            patch.copy(tracks = tracks)
        }
        midiController.sendGenericCCs(project.current.tracks[trackIdx].genericConfig)
    }

    // ==================== PRESETS ====================

    fun savePreset(name: String) {
        viewModelScope.launch {
            // The project takes the name it was stored under, so the in-memory patch and
            // the preset are the same thing afterwards. Without this the saved snapshot
            // could never match what the user is editing and the project would read as
            // dirty the instant it was saved.
            updatePatch { it.copy(name = name) }
            val saved = project.current
            // A full disk or a revoked directory is a message, not a crash of the whole app.
            val stored = try { presetRepository.savePreset(saved); true } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("SequencerViewModel", "Could not save preset", e); false
            }
            if (stored) project.markStored(saved)
            refreshPresetList()
            _statusMessage.value = if (stored) "saved · $name" else "save failed · $name"
        }
    }

    fun loadPreset(filename: String) {
        clearBreeding()
        viewModelScope.launch {
            presetRepository.loadPreset(filename)?.let { rawPatch ->
                // Migrate old presets with <64 step slots + half-time → speedMultiplier
                val migrated = if (rawPatch.isHalfTime && rawPatch.speedMultiplier == 1.0f) {
                    rawPatch.copy(speedMultiplier = 0.5f, isHalfTime = false)
                } else rawPatch
                val patch = migrated.copy(
                    tracks = migrated.tracks.map { t ->
                        if (t.steps.size < 64) t.copy(steps = t.steps + List(64 - t.steps.size) { SequencerStep() })
                        else t
                    }
                )
                // Loading over unsaved work is recoverable, same as NEW.
                project.checkpoint()
                updatePatch { patch }
                // What is now in force rather than what was loaded: a preset identical to
                // the project already open does not replace it, because the project is
                // conflated on equality, and marking the instance that lost would leave a
                // just-loaded preset reading as unsaved work.
                project.markStored(project.current)
                _statusMessage.value = "loaded · ${patch.name}"
                _activeClips.value = emptyMap()
                clipUnderlays.clear()
                pendingRegen.clear()
                autoRegenJob?.cancel()
                midiController.setThrottleProfile(patch.midiThrottleProfile)
                // Send all params to device with pacing to avoid MIDI overflow.
                launch(Dispatchers.Default) {
                    midiController.bulkMode = true
                    try {
                        for (track in patch.tracks) {
                            midiController.sendGenericCCs(track.genericConfig)
                            delay(5)
                        }
                    } finally {
                        midiController.bulkMode = false
                    }
                }
            }
        }
    }

    fun deletePreset(filename: String) {
        viewModelScope.launch { presetRepository.deletePreset(filename); refreshPresetList() }
    }

    /** Listed off the main thread: a library of whole projects is worth not blocking a frame on. */
    fun refreshPresetList() {
        viewModelScope.launch { _presetList.value = withContext(Dispatchers.IO) { presetRepository.listPresets() } }
    }

    // ==================== MIDI DEVICE ====================

    fun scanMidiDevices() { deviceManager.scan() }

    /**
     * Open [device], chosen in the system's Bluetooth picker, and make it the output or the
     * input. From then on it is remembered like any other choice, and opened again at launch.
     */
    fun connectBluetoothMidi(device: android.bluetooth.BluetoothDevice, output: Boolean) {
        _statusMessage.value = "bluetooth · connecting"
        deviceManager.openBluetooth(device) { info ->
            when {
                info == null -> _statusMessage.value = "bluetooth · connection failed"
                output && MidiDeviceManager.canSendTo(info) -> selectMidiDevice(info)
                !output && MidiDeviceManager.canReceiveFrom(info) -> selectClockSource(info)
                else -> _statusMessage.value =
                    "bluetooth · ${MidiDeviceManager.nameOf(info)} " + if (output) "takes no MIDI in" else "sends no MIDI"
            }
        }
    }

    /**
     * The Bluetooth picker could not be shown or found nothing. Said as a failure, so the readout
     * holds it until it is tapped away rather than letting it fade.
     */
    fun bluetoothPickerFailed(reason: String) {
        _statusMessage.value = "bluetooth failed · $reason"
    }

    /** Send to [info] from now on, and open it again whenever it is there. */
    fun selectMidiDevice(info: android.media.midi.MidiDeviceInfo) {
        _outputChoice.value = PortChoice.device(MidiDeviceManager.nameOf(info))
        saveDeviceSettings()
        releaseOutput()
        deviceManager.connectToDevice(info)
    }

    /**
     * Send to nothing, and keep it that way: no device is opened at the next launch or when gear
     * is plugged in. The internal voice is unaffected; it never went through the port.
     */
    fun selectNoOutput() {
        _outputChoice.value = PortChoice.NONE
        saveDeviceSettings()
        releaseOutput()
        deviceManager.disconnect()
    }

    /** Let go of what the open output holds before it is closed. See [MidiController.releasePort]. */
    private fun releaseOutput() {
        deviceManager.inputPort?.let { midiController.releasePort(MidiPortSink(it)) }
        deviceManager.peripheralSink?.let { midiController.releasePort(it) }
    }

    /**
     * Open the chosen devices that are plugged in and not already open or opening.
     *
     * Run on the device list at launch and on each change to it, which is how a device that was
     * unplugged comes back on its own. Only the output falls back to the first device, and only
     * at launch and only for a user who never chose: that is what earlier builds did every
     * time, and the reason there was no way to send to nothing.
     */
    private fun openChosenPorts(devices: List<android.media.midi.MidiDeviceInfo>, atLaunch: Boolean) {
        // The phone found over Bluetooth is no device in the list: it is opened as itself, once.
        if (_outputChoice.value.peripheral) {
            if (!deviceManager.peripheralOutputOpen) deviceManager.openPeripheralOutput()
        } else {
            val outputs = devices.filter(MidiDeviceManager::canSendTo)
            val output = _outputChoice.value.pick(outputs.map(MidiDeviceManager::nameOf), fallBackToFirst = atLaunch)
            if (output != null && output != deviceManager.outputName.value && output != deviceManager.outputPending) {
                outputs.firstOrNull { MidiDeviceManager.nameOf(it) == output }?.let { deviceManager.connectToDevice(it) }
            }
        }
        if (_inputChoice.value.peripheral) {
            if (!deviceManager.peripheralInputOpen) deviceManager.openPeripheral()
            return
        }
        val inputs = devices.filter(MidiDeviceManager::canReceiveFrom)
        val input = _inputChoice.value.pick(inputs.map(MidiDeviceManager::nameOf), fallBackToFirst = false)
        if (input != null && input != deviceManager.inputName.value && input != deviceManager.inputPending) {
            inputs.firstOrNull { MidiDeviceManager.nameOf(it) == input }?.let { deviceManager.connectClockSource(it) }
        }
    }

    // ==================== EXTERNAL CLOCK ====================

    /**
     * Read clock, notes and learnt knobs from [info] from now on.
     *
     * Following its clock is a separate choice, the **follow clock** switch beside this one. It
     * used to be switched on here, so choosing a controller for MIDI Learn — one that sends no
     * clock — left the sequencer waiting for ticks that never came, and play did nothing.
     */
    fun selectClockSource(info: android.media.midi.MidiDeviceInfo) {
        _inputChoice.value = PortChoice.device(MidiDeviceManager.nameOf(info))
        saveDeviceSettings()
        releaseInput()
        deviceManager.connectClockSource(info)
    }

    /**
     * Read from, or send to, whatever connects to this phone over Bluetooth, from now on and at
     * each launch: the phone waits to be found as MIDI gear, for a device that can only look for
     * gear, as GrainBrick does, or a computer. The caller has already asked for the permission it
     * needs (see [com.atomoutput.kollatz.midi.BluetoothMidiPeripheral]).
     */
    fun selectBluetoothPeripheral(output: Boolean) {
        if (output) {
            _outputChoice.value = PortChoice.PERIPHERAL
            saveDeviceSettings()
            releaseOutput()
            deviceManager.openPeripheralOutput()
        } else {
            _inputChoice.value = PortChoice.PERIPHERAL
            saveDeviceSettings()
            releaseInput()
            deviceManager.openPeripheral()
        }
    }

    /** The permission to be found over Bluetooth was refused: said as a failure, held until tapped. */
    fun bluetoothPeripheralRefused() {
        _statusMessage.value = "bluetooth failed · nearby devices not allowed"
    }

    /** Read from nothing, and keep it that way across launches. */
    fun selectNoInput() {
        _inputChoice.value = PortChoice.NONE
        saveDeviceSettings()
        disconnectClockSource()
    }

    private fun disconnectClockSource() {
        releaseInput()
        deviceManager.disconnectClockSource()
        // Nothing to follow now. Left on, play would wait for a clock that cannot arrive.
        if (project.current.useExternalClock) setFollowExternalClock(false)
    }

    /** The input is changing: the releases of notes it is holding will not come now. */
    private fun releaseInput() {
        for ((pitch, trackIdx) in thru) genericNoteOff(trackIdx, pitch)
        thru.clear()
        heldLive.clear()
        heldStep.clear()
    }

    private val externalClock = ExternalClock()
    @Volatile private var lastExternalTickNs = 0L
    @Volatile private var externalStepNs = 0L  // measured sixteenth note duration from incoming ticks

    /**
     * Called directly from the MIDI receiver thread for each 0xF8 clock tick.
     * This is the heart of external clock sync — the sequencer is driven entirely
     * by these ticks with zero independent timing.
     *
     * 6 MIDI clock ticks = 1 sixteenth note (24 ppqn / 4 = 6 per sixteenth)
     */
    private fun onExternalClockTick() {
        if (!project.current.useExternalClock) return

        // Forward clock to Volca Drum immediately (lowest possible latency)
        if (project.current.sendMidiClock) {
            midiController.sendClock()
        }

        // Measure clock tick interval for accurate step duration
        val now = System.nanoTime()
        if (lastExternalTickNs > 0) {
            val tickIntervalNs = now - lastExternalTickNs
            // Exponential moving average for smooth step duration (alpha = 0.15)
            val sixteenthNs = tickIntervalNs * 6L
            externalStepNs = if (externalStepNs == 0L) sixteenthNs
            else ((externalStepNs * 85L + sixteenthNs * 15L) / 100L)
        }
        lastExternalTickNs = now

        // Update displayed BPM from detected clock
        val detected = deviceManager.detectedBpm.value
        if (detected in 30..300 && detected != project.current.bpm) {
            updatePatch { it.copy(bpm = detected) }
        }

        // Six ticks per sixteenth at 1x, scaled by the speed modifier. Exact integer
        // units rather than a truncated tick count, so a ratio that is not a divisor of
        // six still lands its steps evenly instead of rounding to the next faster speed.
        val speedUnits = ExternalClock.speedUnits(project.current.speedMultiplier)
        val stepsDue = externalClock.onTick(speedUnits)
        if (stepsDue > 0 && _isPlaying.value) {
            // Derive the step duration from the measured clock interval (not from the BPM
            // display), scaled to this speed: at 0.5x a step spans two of the master's
            // sixteenths, and gates, swing and microtiming all size themselves from it.
            val sixteenthNs = if (externalStepNs > 0) {
                externalStepNs
            } else {
                // Fallback to BPM-derived value until first measurement. Through
                // StepTiming rather than written out here, which is where this had its
                // own copy of the millisecond rounding the model no longer does.
                StepTiming.baseStepNs(project.current.bpm.coerceIn(30, 300))
            }
            val stepNs = ExternalClock.stepDurationNs(sixteenthNs, speedUnits)
            // Queue the tick for processing — the sequencer coroutine will pick it up
            repeat(stepsDue) { externalTickChannel.trySend(stepNs) }
        }
    }

    private fun onExternalStart() {
        if (!project.current.useExternalClock) return
        // Passed on with the clock, as Continue and Stop are: gear chained after this app was sent
        // the master's ticks and its Stop but never its Start, so it sat waiting while the clock ran.
        // play() sends Start only for the app's own clock, and not at all while following.
        if (project.current.sendMidiClock) midiController.sendStart()
        // Reset state and start playback aligned to external transport
        externalClock.reset()
        lastExternalTickNs = 0L
        externalStepNs = 0L
        if (!_isPlaying.value) {
            play()
        } else {
            // Already playing: every loop back to its start together. Resetting the tracks alone
            // left lanes, trigger lanes, playheads and bar counts where they were, out of step.
            resetPlayPositions()
        }
    }

    private fun onExternalContinue() {
        if (!project.current.useExternalClock) return
        // Resume playback WITHOUT resetting step positions
        externalClock.reset()
        if (project.current.sendMidiClock) {
            midiController.sendContinue()
        }
        if (!_isPlaying.value) {
            _isPlaying.value = true
            // Don't reset trackStates — continue from where we were
            lfoProcessor.reset()
            lastBaseTickNs = 0L
            try {
                val context = getApplication<Application>()
                context.startForegroundService(Intent(context, MidiPlaybackService::class.java))
            } catch (e: Exception) {
                Log.w("SequencerVM", "Foreground service start failed", e)
                _statusMessage.value = "Background playback may stop (service error)"
            }
            startExternalClockSequencer()
        }
    }

    private fun onExternalStop() {
        if (!project.current.useExternalClock) return
        if (_isPlaying.value) {
            stop()
        }
    }

    // ==================== ABLETON LINK ====================

    /** Where the Link session is in its bar now, 0 until 4 beats. */
    fun linkPhase(): Double = LinkSession.phaseAt(System.nanoTime())

    /**
     * The voice's latency in milliseconds as Link would lead by it, measured now; null while the
     * voice plays nothing or before the platform can say.
     */
    fun voiceLatencyMs(): Int? {
        if (!voiceHeard()) return null
        measureVoiceLatency()
        return voiceLatencyNs.takeIf { it > 0L }?.let { ((it + 500_000L) / 1_000_000L).toInt() }
    }

    /**
     * Switch Ableton Link on or off. Joining stops following MIDI clock: one clock at a time. A
     * sequence that is playing goes on, on the new clock, at its place in the bar.
     */
    fun setLinkEnabled(on: Boolean) {
        if (on == _linkSettings.value.enabled && on == LinkSession.enabled) return
        if (on && project.current.useExternalClock) setFollowExternalClock(false)
        val enabled = if (on) enableLink() else LinkSession.setEnabled(getApplication(), false, project.current.bpm.toDouble())
        if (on && !enabled) _statusMessage.value = "Ableton Link could not start on this device"
        _linkSettings.update { it.copy(enabled = enabled) }
        saveDeviceSettings()
        if (_isPlaying.value && !project.current.useExternalClock && steppingByLink != enabled) {
            sequencerJob?.cancel()
            if (enabled) {
                startLinkClockSequencer(LinkEntry.RESUME)
            } else {
                val p = project.current
                startInternalClockSequencer(maxOf(System.nanoTime(), lastStepTimestampNs + StepTiming.tickNs(p.bpm, p.speedMultiplier)))
            }
        }
    }

    /** Start and stop with the other apps in the Link session that also ask to. */
    fun setLinkStartStop(on: Boolean) {
        LinkSession.setStartStopSync(on)
        _linkSettings.update { it.copy(startStop = on) }
        saveDeviceSettings()
    }

    /** Play [ms] later than Link's beat, or earlier when negative: see [LinkSettings.offsetMs]. */
    fun setLinkOffset(ms: Int) {
        _linkSettings.update { it.copy(offsetMs = ms).bounded() }
        saveDeviceSettings()
    }

    /**
     * What the session did, from Link's own thread by way of [LinkSession.status].
     *
     * Its tempo becomes the project's, whole, while there are other apps to have changed it. Alone,
     * the project's tempo is the session's and only goes the other way. Joining takes the
     * session's tempo at once. A tempo this app sent comes back as a change too, and is let pass.
     *
     * With start/stop sync on, the session starting starts this app on its beat, and stopping stops
     * it. Only changes count, so a transport started here, which starts the session, is not
     * started again.
     */
    private fun onLinkStatus(status: LinkSession.Status) {
        if (!status.enabled) {
            linkTempoSeen = Double.NaN
            linkPeersSeen = 0
            linkPlayingSeen = false
            return
        }
        val joined = status.peers > 0 && linkPeersSeen == 0
        val newTempo = status.tempo != linkTempoSeen
        linkPeersSeen = status.peers
        linkTempoSeen = status.tempo
        if (status.peers > 0 && (joined || newTempo) && !(newTempo && sentHere(status.tempo))) {
            val bpm = LinkGrid.projectBpm(status.tempo, bpmRange.first, bpmRange.last)
            bpmLinkHas = bpm
            if (bpm != project.current.bpm) updatePatch { it.copy(bpm = bpm) }
        }
        if (status.playing != linkPlayingSeen) {
            linkPlayingSeen = status.playing
            if (_linkSettings.value.startStop && !project.current.useExternalClock) {
                if (status.playing && !_isPlaying.value) play(joinLink = true)
                else if (!status.playing && _isPlaying.value && steppingByLink) stop()
            }
        }
    }

    /**
     * The project's tempo, to the session, when it is one the session does not have yet
     * ([bpmLinkHas]): whatever changed it (the tempo key, a scene, a project loaded, undo) changes
     * every app's, as any app in a session may. Read from the project rather than the value that
     * woke this, which may be stale by now. Not one that only rounds what the session already has.
     */
    private fun shareTempoWithLink() {
        if (!LinkSession.enabled) return
        val bpm = project.current.bpm
        if (bpm == bpmLinkHas) return
        bpmLinkHas = bpm
        if (!LinkGrid.shareTempo(bpm, LinkSession.tempo, bpmRange.first, bpmRange.last)) return
        tempoSent.addLast(bpm.toDouble() to System.nanoTime())
        while (tempoSent.size > TEMPO_SENT_KEPT) tempoSent.pollFirst()
        LinkSession.shareTempo(bpm.toDouble())
    }

    // ==================== NAVIGATION ====================

    fun navigateTo(screen: AppScreen) {
        _currentScreen.value = screen
    }

    // ==================== COMPOSITION ENGINE (CMP) ====================

    private var _compositionIterationCount = 0

    private fun pushGenerationHistory(patch: GlitchPatch) {
        val snapshot = GenerationSnapshot(
            // What the engines were playing. Reading `it.steps` here would record the
            // overlay — which regeneration never changes — so every entry in this history
            // would be identical and UNDO GEN would appear to do nothing.
            trackSteps = patch.tracks.mapIndexed { i, t -> effectiveSteps(i, t).toList() },
            trackConfigs = patch.tracks.map { it.compositionConfig },
            compositionSeed = patch.compositionSeed
        )
        // Trim future if we're not at the end
        if (_generationHistoryIndex < _generationHistory.lastIndex) {
            _generationHistory.subList(_generationHistoryIndex + 1, _generationHistory.size).clear()
        }
        _generationHistory.add(snapshot)
        // Keep max 8 entries
        if (_generationHistory.size > 8) _generationHistory.removeAt(0)
        _generationHistoryIndex = _generationHistory.lastIndex
        updateHistoryFlags()
    }

    private fun updateHistoryFlags() {
        _canUndoGeneration.value = _generationHistoryIndex > 0
        _canRedoGeneration.value = _generationHistoryIndex < _generationHistory.lastIndex
    }

    fun undoGeneration() {
        if (_generationHistoryIndex <= 0) return
        _generationHistoryIndex--
        restoreGeneration(_generationHistory[_generationHistoryIndex])
    }

    /**
     * Put a recorded generation back.
     *
     * The engine settings and the seed go to the project, because they are the project's.
     * The pattern goes to playback output, because that is where patterns live now —
     * writing it into `tracks[i].steps` would bury the user's p-locks and conditions under
     * a copy of a pattern.
     */
    private fun restoreGeneration(snapshot: GenerationSnapshot) {
        updatePatch { patch ->
            val tracks = patch.tracks.toMutableList()
            for (i in tracks.indices) {
                // Only restore CMP-managed tracks — leave non-CMP tracks unchanged
                if (tracks[i].compositionConfig.engine == CompositionEngineType.NONE) continue
                val config = snapshot.trackConfigs.getOrElse(i) { tracks[i].compositionConfig }
                tracks[i] = tracks[i].copy(compositionConfig = config)
            }
            patch.copy(tracks = tracks, compositionSeed = snapshot.compositionSeed)
        }
        val restored = mutableMapOf<Int, List<SequencerStep>>()
        val tracks = project.current.tracks
        for (i in tracks.indices) {
            if (tracks[i].compositionConfig.engine == CompositionEngineType.NONE) continue
            snapshot.trackSteps.getOrNull(i)?.let { restored[i] = it }
        }
        publishCompositionOutput(restored)
        // Generation history records patterns and parameters, not a transient control
        // frame. Restore the saved bases until the next graph pass prints a new frame.
        replaceCompositionCcValues(emptyList())
        updateHistoryFlags()
    }

    fun redoGeneration() {
        if (_generationHistoryIndex >= _generationHistory.lastIndex) return
        _generationHistoryIndex++
        restoreGeneration(_generationHistory[_generationHistoryIndex])
    }

    // Debounced auto-regen: fires 300ms after last param change
    // If playing, buffers result for bar-boundary application
    private var autoRegenJob: Job? = null
    private var autoRegenUndoPushed = false
    private val pendingRegen = PendingRevision<GlitchPatch>()

    private fun scheduleAutoRegen() {
        if (!autoRegenUndoPushed) {
            pushGenerationHistory(project.current)
            autoRegenUndoPushed = true
        }
        autoRegenJob?.cancel()
        autoRegenJob = viewModelScope.launch(Dispatchers.Default) {
            delay(300)
            val baseline = project.current
            val result = noteEngines { CompositionEngine.generate(baseline, compositionGenerations(), compositionSteps) }
                ?: run { autoRegenUndoPushed = false; return@launch }
            // The pattern is not part of the project, so it no longer waits for a bar
            // boundary: a knob turned on the CMP screen is heard on the next step rather
            // than up to a bar later, and there is no longer an overwrite to guard against.
            publishCompositionResult(result)
            if (result.patch != baseline) project.replaceIf(baseline, result.patch)
            // Acid tracks aren't reached by CompositionEngine — follow the scale here.
            regenerateAcidTracksForScale()
            autoRegenUndoPushed = false
        }
    }

    fun generateComposition() {
        autoRegenJob?.cancel()
        autoRegenUndoPushed = false
        pushGenerationHistory(project.current)
        // A new seed is a new universe, so every engine starts at the top of it rather
        // than however far the old seed had been carried.
        for (state in trackStates) state.compositionGeneration = 0
        updatePatch { patch -> patch.copy(compositionSeed = System.currentTimeMillis()) }
        regenerateCompositionOutput()
        _compositionIterationCount = 0
    }

    fun iterateComposition() {
        autoRegenJob?.cancel()
        autoRegenUndoPushed = false
        pushGenerationHistory(project.current)
        _compositionIterationCount++
        val baseline = project.current
        val result = noteEngines {
            CompositionEngine.iterate(
                baseline, _compositionIterationCount, baseline.compositionDrift,
                compositionGenerations(), compositionSteps
            )
        } ?: return
        publishCompositionResult(result)
        if (result.patch != baseline) project.replaceIf(baseline, result.patch)
    }

    fun setTrackRole(trackIdx: Int, role: TrackRole) {
        updatePatch { CompositionPatchEditor.setRole(it, trackIdx, role) }
        scheduleAutoRegen()
    }

    fun setTrackEngine(trackIdx: Int, engine: CompositionEngineType) {
        updatePatch { CompositionPatchEditor.setEngine(it, trackIdx, engine) }
        scheduleAutoRegen()
    }

    // --- Counterpoint params ---

    // --- Attractor params ---

    // --- Modulator routing ---

    // ==================== COMPOSITION LIVE MODE ====================

    fun toggleCompositionLiveMode() {
        updatePatch { it.copy(compositionLiveMode = !it.compositionLiveMode) }
    }

    fun setCompositionLiveBars(bars: Int) {
        updatePatch { it.copy(compositionLiveBars = bars.coerceIn(1, 64)) }
    }

    fun setCompositionDrift(drift: Float) {
        updatePatch { it.copy(compositionDrift = drift.coerceIn(0f, 1f)) }
    }

    // ==================== SNAPSHOT MORPHING ====================

    fun startSnapshotMorph(targetKey: String, bars: Int = 4) {
        morphTickCounter = 0
        morphBarCounter = 0
        var source: CompositionArrangement.MorphSource? = null
        updatePatch { patch ->
            CompositionArrangement.startMorph(patch, targetKey, bars).let { start ->
                source = start.source
                start.patch
            }
        }
        morphSourceSnapshot = source
    }

    fun cancelSnapshotMorph() {
        morphTickCounter = 0
        morphBarCounter = 0
        morphSourceSnapshot = null
        updatePatch(CompositionArrangement::cancelMorph)
    }

    // ==================== DYNAMICS ====================

    // ==================== CONDITIONAL RULE MANAGEMENT ====================

    fun addConditionalRule() {
        updatePatch(CompositionArrangement::addRule)
    }

    fun removeConditionalRule(ruleId: Int) {
        updatePatchWithUndo { CompositionArrangement.removeRule(it, ruleId) }
    }

    // ==================== COMPOSITION SNAPSHOTS ====================

    fun saveCompositionSnapshot(key: String) {
        updatePatch { patch ->
            val playing = patch.tracks.indices.associateWith { index ->
                effectiveSteps(index, patch.tracks[index])
            }
            CompositionArrangement.saveSnapshot(patch, key, playing)
        }
    }

    fun loadCompositionSnapshot(key: String) {
        var restored: CompositionArrangement.SnapshotRestore? = null
        updatePatchWithUndo { patch ->
            CompositionArrangement.restoreSnapshot(patch, key, compositionSteps).let { result ->
                restored = result
                result?.patch ?: patch
            }
        }
        restored?.let { result ->
            publishCompositionOutput(result.steps)
            replaceCompositionCcValues(emptyList())
            pendingRegen.clear()
            morphTickCounter = 0
            morphBarCounter = 0
            morphSourceSnapshot = null
        }
    }

    fun deleteCompositionSnapshot(key: String) {
        val wasMorphTarget = project.current.morphTargetKey == key
        updatePatchWithUndo { patch ->
            CompositionArrangement.deleteSnapshot(patch, key)
        }
        if (wasMorphTarget) {
            morphTickCounter = 0
            morphBarCounter = 0
            morphSourceSnapshot = null
        }
    }

    // ==================== GENERIC CC RANDOMIZATION ====================

    /** Randomize CC slider values while preserving CC number, label, channel config */
    private fun randomizeGenericCCs(config: GenericTrackConfig, rng: Random, intensity: Int = 100): GenericTrackConfig {
        if (config.ccSliders.isEmpty()) return config
        if (!project.current.randSettings.randomizeCCs) return config
        // Bypassed tracks keep their values: randomizing them without sending
        // would leave the sliders showing something the device never received.
        if (config.ccBypass) return config
        val newSliders = config.ccSliders.map { slider ->
            val randomVal = rng.nextInt(128)
            val newVal = if (intensity >= 100) {
                randomVal
            } else {
                // Blend: keep (100-intensity)% of current, add intensity% of random
                val blend = slider.value + ((randomVal - slider.value) * intensity / 100)
                blend.coerceIn(0, 127)
            }
            slider.copy(value = newVal)
        }
        return config.copy(ccSliders = newSliders)
    }

    // ==================== INITIALIZE / NEW ====================

    fun initializeNewPatch() {
        if (_isPlaying.value) stop()
        clearBreeding()
        // The most destructive command there is, and until now the only one that could
        // not be taken back. The confirmation dialog asks first; this is what makes
        // answering it wrongly survivable.
        project.checkpoint()
        updatePatch { old ->
            val fresh = GlitchPatch.starter()
            // Preserve only device mode, track count, and generic track configs
            val preservedTracks = (0 until old.tracks.size).map { idx ->
                val base = fresh.tracks.getOrElse(idx) { Track(id = idx) }
                val oldTrack = old.tracks[idx]
                base.copy(genericConfig = oldTrack.genericConfig, headsConfig = oldTrack.headsConfig)
            }
            fresh.copy(
                tracks = preservedTracks
            )
        }
        project.markStored(project.current)
        _statusMessage.value = "new project"
        _activeClips.value = emptyMap()
        clipUnderlays.clear()
        pendingRegen.clear()
        autoRegenJob?.cancel()
        _generationHistory.clear()
        _generationHistoryIndex = -1
        updateHistoryFlags()
        // Nothing is pushed to the hardware here: reset device in setup is the explicit way.
    }

    // ==================== TRIGGER-ONLY RAND ====================

    fun randomizeTriggers() {
        val rng = Random(System.nanoTime())
        updatePatchWithUndo { patch ->
            val sc = patch.scaleConfig
            val tracks = patch.tracks.mapIndexed { idx, track ->
                if (track.genericConfig.acidEnabled) return@mapIndexed track
                if (track.compositionConfig.engine != CompositionEngineType.NONE) return@mapIndexed track
                if (idx in patch.randProtectedTracks) return@mapIndexed track
                val density = if (track.density != 35) track.density else patch.masterDensity
                GlitchEngine.randomizeTriggers(track, rng, density, sc).copy(
                    modulationLanes = track.modulationLanes,
                    triggerLanes = track.triggerLanes,
                    euclidean = track.euclidean,
                    logic = track.logic,
                    genericConfig = track.genericConfig,
                    compositionConfig = track.compositionConfig,
                    headsConfig = track.headsConfig
                )
            }
            patch.copy(tracks = tracks)
        }
    }

    fun randomizeTrackTriggers(trackIdx: Int) {
        val rng = Random(System.nanoTime())
        updatePatchWithUndo { patch ->
            val tracks = patch.tracks.toMutableList()
            val track = tracks[trackIdx]
            if (track.compositionConfig.engine != CompositionEngineType.NONE) return@updatePatchWithUndo patch
            val density = if (track.density != 35) track.density else patch.masterDensity
            val sc = patch.scaleConfig
            val old = tracks[trackIdx]
            tracks[trackIdx] = GlitchEngine.randomizeTriggers(track, rng, density, sc)
                .copy(modulationLanes = old.modulationLanes, triggerLanes = old.triggerLanes, euclidean = old.euclidean, logic = old.logic, genericConfig = old.genericConfig, acidPattern = old.acidPattern, compositionConfig = old.compositionConfig, headsConfig = old.headsConfig)
            patch.copy(tracks = tracks)
        }
    }

    // ==================== FILTERED RAND ====================

    fun randomizeGlitchFiltered() {
        project.checkpoint()
        val rng = Random(System.nanoTime())
        val settings = project.current.randSettings
        val intensity = project.current.randIntensity
        val masterDens = project.current.masterDensity
        updatePatch { patch ->
            val newSeed = rng.nextLong()
            val fullPatch = GlitchEngine.generatePatchFromSeed(newSeed)
            val sc = patch.scaleConfig
            val filteredTracks = patch.tracks.mapIndexed { idx, base ->
                if (base.genericConfig.acidEnabled) return@mapIndexed base
                if (base.compositionConfig.engine != CompositionEngineType.NONE) return@mapIndexed base
                if (idx in patch.randProtectedTracks) return@mapIndexed base
                val filtered = GlitchEngine.generateFilteredTrack(idx, Random(newSeed + idx), settings, base, sc, intensity)
                // Apply intensity blending on sound params
                val blended = if (intensity < 100) {
                    GlitchEngine.blendTrack(base, filtered, intensity)
                } else filtered
                // Apply density to triggers if randomizing triggers
                val withTriggers = if (settings.randomizeTriggers) {
                    val density = if (base.density != 35) base.density else masterDens
                    GlitchEngine.randomizeTriggers(blended, Random(newSeed + idx + 100), density, sc)
                } else blended
                val newConfig = if (settings.randomizeCCs) randomizeGenericCCs(base.genericConfig, Random(newSeed + idx), intensity) else base.genericConfig
                // Preserve modulation lanes and generic config structure
                withTriggers.copy(modulationLanes = base.modulationLanes, triggerLanes = base.triggerLanes, euclidean = base.euclidean, logic = base.logic, genericConfig = newConfig, acidPattern = base.acidPattern, compositionConfig = base.compositionConfig, headsConfig = base.headsConfig)
            }
            patch.copy(
                tracks = filteredTracks,
                masterSeed = newSeed
            )
        }
        val p = project.current
        p.tracks.forEach { midiController.sendGenericCCs(it.genericConfig) }
    }

    fun randomizeTrackFiltered(trackIdx: Int) {
        project.checkpoint()
        val rng = Random(System.nanoTime())
        val settings = project.current.randSettings
        updatePatch { patch ->
            val tracks = patch.tracks.toMutableList()
            val old = tracks[trackIdx]
            val intensity = if (old.randIntensity != 100) old.randIntensity else patch.randIntensity
            val density = if (old.density != 35) old.density else patch.masterDensity
            val sc = patch.scaleConfig
            val filtered = GlitchEngine.generateFilteredTrack(trackIdx, rng, settings, old, sc, intensity)
            val blended = if (intensity < 100) {
                GlitchEngine.blendTrack(old, filtered, intensity)
            } else filtered
            // Preserve modulation lanes and track settings
            tracks[trackIdx] = if (settings.randomizeTriggers) {
                GlitchEngine.randomizeTriggers(blended, rng, density, sc)
            } else blended
            val newConfig = if (settings.randomizeCCs) randomizeGenericCCs(old.genericConfig, rng, intensity) else old.genericConfig
            tracks[trackIdx] = tracks[trackIdx].copy(
                mute = old.mute, solo = old.solo,
                isGenerative = old.isGenerative, generativeBars = old.generativeBars,
                density = old.density, offset = old.offset, randIntensity = old.randIntensity,
                genericLfos = old.genericLfos,
                modulationLanes = old.modulationLanes, triggerLanes = old.triggerLanes,
                euclidean = old.euclidean, logic = old.logic, genericConfig = newConfig,
                acidPattern = old.acidPattern,
                compositionConfig = old.compositionConfig,
                headsConfig = old.headsConfig
            )
            patch.copy(tracks = tracks)
        }
        val updatedTrack = project.current.tracks[trackIdx]
        midiController.sendGenericCCs(updatedTrack.genericConfig)
    }

    // ==================== SEQUENCE SHIFT ====================

    fun shiftSequence(direction: Int) {
        updatePatch { patch ->
            val tracks = patch.tracks.map { track ->
                track.copy(
                    steps = GlitchEngine.shiftSteps(track.steps, track.stepCount, direction),
                    // Articulation must travel with the notes it belongs to.
                    triggerLanes = GlitchEngine.shiftTriggerLanes(track.triggerLanes, direction)
                )
            }
            patch.copy(tracks = tracks)
        }
    }

    /**
     * Turn the track's loop one step later ([direction] > 0) or earlier. A run of shifts on one
     * track a moment apart, as the ring's two-finger twist makes, is one undo entry.
     */
    fun shiftTrackSequence(trackIdx: Int, direction: Int) {
        project.editCoalesced(key = listOf("shift", trackIdx)) { patch ->
            val tracks = patch.tracks.toMutableList()
            val track = tracks.getOrNull(trackIdx) ?: return@editCoalesced patch
            tracks[trackIdx] = track.copy(
                steps = GlitchEngine.shiftSteps(track.steps, track.stepCount, direction),
                triggerLanes = GlitchEngine.shiftTriggerLanes(track.triggerLanes, direction)
            )
            patch.copy(tracks = tracks)
        }
    }

    // ==================== THE FULL-SCREEN RING'S TOOLS ====================

    private val _patternClip = MutableStateFlow<com.atomoutput.kollatz.logic.RingTools.Clip?>(null)

    /** The loop [copyPattern] last copied, for [pastePattern]: the session's, never saved. */
    val patternClip: StateFlow<com.atomoutput.kollatz.logic.RingTools.Clip?> = _patternClip.asStateFlow()

    /**
     * One of the full-screen ring's one-touch edits of the whole loop (see
     * [com.atomoutput.kollatz.logic.RingTools]), counted [from] the chosen step. One undo entry.
     * A generated track's steps are its generator's, so it is left alone, as a tap on its ring is.
     */
    fun applyRingTool(trackIdx: Int, tool: com.atomoutput.kollatz.logic.RingTools.Tool, from: Int) {
        val track = project.current.tracks.getOrNull(trackIdx) ?: return
        if (com.atomoutput.kollatz.logic.PatternSource.of(track) != com.atomoutput.kollatz.logic.PatternSource.MANUAL) return
        updatePatchWithUndo { patch ->
            val t = patch.tracks.getOrNull(trackIdx) ?: return@updatePatchWithUndo patch
            val next = com.atomoutput.kollatz.logic.RingTools.apply(t, tool, from)
            if (next == t) patch else patch.withTrack(trackIdx, next)
        }
        // A new length, as the length handle makes: the engines read every track's.
        if (tool == com.atomoutput.kollatz.logic.RingTools.Tool.DOUBLE) scheduleAutoRegen()
    }

    /** Copy the track's loop, to paste on this track or another. */
    fun copyPattern(trackIdx: Int) {
        val track = project.current.tracks.getOrNull(trackIdx) ?: return
        val clip = com.atomoutput.kollatz.logic.RingTools.copy(track)
        _patternClip.value = clip
        _statusMessage.value = String.format(java.util.Locale.ROOT, "copied · track %02d, %d steps", trackIdx + 1, clip.stepCount)
    }

    /** Put the copied loop on the track: its steps and its length. One undo entry. */
    fun pastePattern(trackIdx: Int) {
        val clip = _patternClip.value ?: return
        val track = project.current.tracks.getOrNull(trackIdx) ?: return
        if (com.atomoutput.kollatz.logic.PatternSource.of(track) != com.atomoutput.kollatz.logic.PatternSource.MANUAL) return
        updatePatchWithUndo { patch ->
            val t = patch.tracks.getOrNull(trackIdx) ?: return@updatePatchWithUndo patch
            val next = com.atomoutput.kollatz.logic.RingTools.paste(t, clip)
            if (next == t) patch else patch.withTrack(trackIdx, next)
        }
        _statusMessage.value = String.format(java.util.Locale.ROOT, "pasted · track %02d", trackIdx + 1)
        scheduleAutoRegen()
    }

    /**
     * Fill for as long as it is held: on at the press, off at the release, the way a drum machine's
     * fill key plays. A performance, not an edit, so it records nothing.
     */
    fun setFill(on: Boolean) {
        if (project.current.isFillActive != on) updatePatch { it.copy(isFillActive = on) }
    }

    // ==================== TRACK RESET ====================

    fun resetTrackSteps(trackIdx: Int) {
        updatePatchWithUndo { patch ->
            val tracks = patch.tracks.toMutableList()
            val old = tracks[trackIdx]
            tracks[trackIdx] = old.copy(steps = List(old.stepCount) { SequencerStep() })
            patch.copy(tracks = tracks)
        }
    }

    fun resetTrackFull(trackIdx: Int) {
        updatePatchWithUndo { patch ->
            val tracks = patch.tracks.toMutableList()
            val old = tracks[trackIdx]
            tracks[trackIdx] = Track(id = trackIdx).copy(genericConfig = old.genericConfig, acidPattern = old.acidPattern, compositionConfig = old.compositionConfig)
            patch.copy(tracks = tracks)
        }
        val updatedTrack = project.current.tracks[trackIdx]
        midiController.sendGenericCCs(updatedTrack.genericConfig)
    }

    fun clearTracksFiltered() {
        updatePatchWithUndo { patch ->
            val tracks = patch.tracks.mapIndexed { idx, track ->
                if (idx in patch.randProtectedTracks) return@mapIndexed track
                if (track.compositionConfig.engine != CompositionEngineType.NONE) return@mapIndexed track
                track.copy(
                    steps = List(track.stepCount) { SequencerStep() },
                    modulationLanes = track.modulationLanes.map { lane ->
                        lane.copy(steps = List(lane.stepCount) { LaneStep() })
                    },
                    triggerLanes = track.triggerLanes.map { lane ->
                        lane.copy(steps = List(lane.stepCount) { TriggerLaneStep() })
                    }
                )
            }
            patch.copy(tracks = tracks)
        }
    }

    // ==================== DENSITY & OFFSET ====================

    // ==================== RANDOMIZATION INTENSITY ====================

    // ==================== SOUND PRESETS ====================

    /** The channel [trackIdx]'s notes land on, and so the internal voice that plays them. */
    private fun voiceChannelFor(trackIdx: Int, patch: GlitchPatch = project.current): Int =
        internalChannelForTrack(trackIdx, patch.tracks)

    fun saveTrackSound(trackIdx: Int, name: String) {
        val patch = project.current
        val sound = patch.tracks[trackIdx].captureSound(
            name,
            patch.internalParts.forChannel(voiceChannelFor(trackIdx, patch))
        )
        viewModelScope.launch {
            // A full disk is a message, not a crash of the whole app.
            val stored = try { presetRepository.saveSound(sound); true } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("SequencerViewModel", "Could not save sound", e); false
            }
            refreshSoundList()
            _statusMessage.value = if (stored) "saved · $name" else "save failed · $name"
        }
    }

    fun loadTrackSound(trackIdx: Int, filename: String) {
        viewModelScope.launch {
            presetRepository.loadSound(filename)?.let { sound ->
                updatePatchWithUndo { patch ->
                    val tracks = patch.tracks.toMutableList()
                    tracks[trackIdx] = tracks[trackIdx].withSound(sound)
                    patch.copy(tracks = tracks).withSoundVoice(sound, voiceChannelFor(trackIdx, patch))
                }
                _statusMessage.value = String.format(java.util.Locale.ROOT, "loaded · %s on track %02d", sound.name, trackIdx + 1)
                // The sound's sliders, as a roll sends them; a track set to bypass sends nothing.
                launch(Dispatchers.Default) {
                    midiController.bulkMode = true
                    try {
                        midiController.sendGenericCCs(project.current.tracks[trackIdx].genericConfig)
                    } finally {
                        midiController.bulkMode = false
                    }
                }
            }
        }
    }

    fun deleteTrackSound(filename: String) {
        viewModelScope.launch { presetRepository.deleteSound(filename); refreshSoundList() }
    }

    fun refreshSoundList() { _soundList.value = presetRepository.listSounds() }

    // ==================== DRUM KIT PRESETS ====================

    fun saveKit(name: String) {
        val kit = project.current.captureKit(name)
        viewModelScope.launch {
            val stored = try { presetRepository.saveKit(kit); true } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("SequencerViewModel", "Could not save kit", e); false
            }
            refreshKitList()
            _statusMessage.value = if (stored) "saved · $name" else "save failed · $name"
        }
    }

    fun loadKit(filename: String) {
        viewModelScope.launch {
            presetRepository.loadKit(filename)?.let { kit ->
                val sounded = project.current.kitTracksApplied(kit)
                val trackCount = project.current.tracks.size
                updatePatchWithUndo { patch -> patch.withKit(kit) }
                // Only worth a word when the kit and the project are different sizes —
                // a Volca kit dropped onto sixteen Generic tracks does not cover them,
                // and finding that out by ear is the worse way to learn it.
                _statusMessage.value = if (sounded < trackCount) "Kit loaded — $sounded of $trackCount tracks"
                    else "loaded · ${kit.name}"
                // The kit's sliders, as a roll sends them; a track set to bypass sends nothing.
                launch(Dispatchers.Default) {
                    midiController.bulkMode = true
                    try {
                        project.current.tracks.forEach { track ->
                            midiController.sendGenericCCs(track.genericConfig)
                        }
                    } finally {
                        midiController.bulkMode = false
                    }
                }
            }
        }
    }

    fun deleteKit(filename: String) {
        viewModelScope.launch {
            presetRepository.deleteKit(filename)
            refreshKitList()
        }
    }

    fun refreshKitList() {
        viewModelScope.launch { _kitList.value = withContext(Dispatchers.IO) { presetRepository.listKits() } }
    }

    // ==================== RAND SETTINGS ====================

    fun updateRandSetting(field: String, value: Boolean) {
        updatePatch { patch ->
            val s = patch.randSettings
            val newSettings = when (field) {
                "randomizeTriggers" -> s.copy(randomizeTriggers = value)
                "randomizeVelocity" -> s.copy(randomizeVelocity = value)
                "randomizeRetrig" -> s.copy(randomizeRetrig = value)
                "randomizeConditions" -> s.copy(randomizeConditions = value)
                "randomizeMicroTiming" -> s.copy(randomizeMicroTiming = value)
                "randomizeMotionLocks" -> s.copy(randomizeMotionLocks = value)
                "randomizeNotes" -> s.copy(randomizeNotes = value)
                "randomizeCCs" -> s.copy(randomizeCCs = value)
                else -> s
            }
            patch.copy(randSettings = newSettings)
        }
    }

    // ==================== LFO ====================

    fun addGenericLfo(trackIdx: Int) {
        // Undoable, as removing one is.
        updatePatchWithUndo { patch ->
            val tracks = patch.tracks.toMutableList()
            val track = tracks[trackIdx]
            if (track.genericLfos.size >= 8) return@updatePatchWithUndo patch
            tracks[trackIdx] = track.copy(genericLfos = track.genericLfos + LfoState())
            patch.copy(tracks = tracks)
        }
    }

    fun removeGenericLfo(trackIdx: Int, lfoIdx: Int) {
        updatePatchWithUndo { patch ->
            val tracks = patch.tracks.toMutableList()
            val track = tracks[trackIdx]
            if (lfoIdx !in track.genericLfos.indices) return@updatePatchWithUndo patch
            tracks[trackIdx] = track.copy(genericLfos = track.genericLfos.toMutableList().apply { removeAt(lfoIdx) })
            patch.copy(tracks = tracks)
        }
    }

    private fun updateLfo(trackIdx: Int, lfoIdx: Int, transform: (LfoState) -> LfoState) {
        updatePatch { patch ->
            val tracks = patch.tracks.toMutableList()
            val track = tracks[trackIdx]
            if (lfoIdx in track.genericLfos.indices) {
                val newLfos = track.genericLfos.toMutableList()
                newLfos[lfoIdx] = transform(newLfos[lfoIdx])
                tracks[trackIdx] = track.copy(genericLfos = newLfos)
            }
            patch.copy(tracks = tracks)
        }
    }

    private fun sendLfoCC(output: LfoOutput) {
        val p = project.current
        // Under queue pressure, use coarser delta filter to shed low-priority LFO CCs
        val sendCC: (Int, Int, Int) -> Boolean = if (midiController.isUnderPressure())
            midiController::sendCCCoarseFiltered else midiController::sendCCFiltered

        val track = p.tracks.getOrNull(output.trackIdx) ?: return
        // To the voice, where the rig sends the track there.
        output.voiceParam?.let { param ->
            val ch = voiceChannelFor(output.trackIdx, p)
            if (!_channelDestinations.value.forChannel(ch).toInternal) return
            voiceModulation.hold(ch, param, output.modulatedValue)
            AudioEngine.setPartParam(ch, param, output.modulatedValue / 127f)
            return
        }
        // To the targeted slider's channel and controller.
        val sliderId = output.genericCCSliderId ?: return
        val slider = track.genericConfig.ccSliders.find { it.id == sliderId } ?: return
        val ch = slider.channel ?: track.genericConfig.midiChannel
        sendCC(ch, slider.ccNumber, output.modulatedValue)
    }

    // ==================== VECTOR PAD ====================

    private var lastVectorSendTime = 0L
    private var lastVectorX = -1f
    private var lastVectorY = -1f
    private val VECTOR_MIN_INTERVAL_MS = 20L
    private val VECTOR_MIN_DELTA = 2f / 127f

    fun toggleVectorFreeze() {
        updatePatch { it.copy(vectorPad = it.vectorPad.copy(frozen = !it.vectorPad.frozen)) }
    }

    fun setVectorHumanize(depth: Int) {
        updatePatch { it.copy(vectorPad = it.vectorPad.copy(humanize = depth.coerceIn(0, 127))) }
    }

    // ==================== MOTION SENSOR ====================

    /** Whether the device has an accelerometer */
    val isMotionAvailable: Boolean get() = motionSensor.isAvailable

    fun toggleMotionControl() {
        val current = project.current.vectorPad.motionEnabled
        if (!current) {
            // Activating: wire sensor output → vector pad, calibrate, start
            motionSensor.sensitivity = project.current.vectorPad.motionSensitivity
            motionSensor.onTiltChanged = { x, y ->
                _motionX.value = x
                _motionY.value = y
                onVectorPadMove(x, y)
            }
            motionSensor.start()
        } else {
            // Deactivating: stop sensor
            motionSensor.stop()
            _motionX.value = 0.5f
            _motionY.value = 0.5f
        }
        updatePatch { it.copy(vectorPad = it.vectorPad.copy(motionEnabled = !current)) }
    }

    fun calibrateMotion() {
        motionSensor.calibrate()
    }

    /** Stop motion sensor when leaving vector pad screen */
    fun stopMotionIfActive() {
        if (project.current.vectorPad.motionEnabled) {
            motionSensor.stop()
            updatePatch { it.copy(vectorPad = it.vectorPad.copy(motionEnabled = false)) }
            _motionX.value = 0.5f
            _motionY.value = 0.5f
        }
    }

    fun onVectorPadMove(x: Float, y: Float) {
        val pad = project.current.vectorPad

        val now = System.currentTimeMillis()
        val dx = kotlin.math.abs(x - lastVectorX)
        val dy = kotlin.math.abs(y - lastVectorY)
        if (now - lastVectorSendTime < VECTOR_MIN_INTERVAL_MS) return
        if (lastVectorX >= 0 && dx < VECTOR_MIN_DELTA && dy < VECTOR_MIN_DELTA) return
        lastVectorSendTime = now
        lastVectorX = x
        lastVectorY = y

        sendGenericVectorCCs(x, y, pad)
    }

    fun onVectorPadRelease() {
        lastVectorX = -1f
        lastVectorY = -1f
    }

    private fun sendGenericVectorCCs(x: Float, y: Float, pad: VectorPadState) {
        for (mapping in pad.ccMappings) {
            val xContrib = (x - 0.5f) * mapping.xAmount * 2.54f
            val yContrib = (y - 0.5f) * mapping.yAmount * 2.54f
            val value = (mapping.centerValue + xContrib + yContrib).toInt().coerceIn(0, 127)
            midiController.sendCC(mapping.channel, mapping.ccNumber, value)
        }
    }

    fun addVectorCCMapping() {
        val pad = project.current.vectorPad
        if (pad.ccMappings.size >= 8) return
        val nextId = (pad.ccMappings.maxOfOrNull { it.id } ?: 0) + 1
        val updated = pad.copy(ccMappings = pad.ccMappings + VectorCCMapping(id = nextId))
        updatePatch { it.copy(vectorPad = updated) }
    }

    fun removeVectorCCMapping(id: Int) {
        val pad = project.current.vectorPad
        val updated = pad.copy(ccMappings = pad.ccMappings.filter { it.id != id })
        updatePatch { it.copy(vectorPad = updated) }
    }

    fun vectorSafeGeneric() {
        val pad = project.current.vectorPad
        for (mapping in pad.ccMappings) {
            midiController.sendCC(mapping.channel, mapping.ccNumber, mapping.centerValue)
        }
    }

    // ==================== BACKUP / EXPORT / IMPORT ====================

    fun clearStatusMessage() { _statusMessage.value = null }

    /**
     * Clear [message] only if it is still the one showing — what a timeout calls, so an old
     * message's timer can never take down a newer one that replaced it.
     */
    fun clearStatusMessage(message: String) {
        _statusMessage.compareAndSet(message, null)
    }

    /**
     * Show [message] on the app's own status line.
     *
     * For things the UI layer learns and the view model cannot — currently the outcome of
     * the notification permission prompt, which only an Activity can ask for.
     */
    fun showStatus(message: String) { _statusMessage.value = message }

    /** "3 presets, 2 sounds, 1 kit" — naming what a backup actually contains. */
    private fun backupCounts(result: BackupResult): String {
        val parts = listOf(
            PresetRepository.FOLDER_PRESETS to "preset",
            PresetRepository.FOLDER_SOUNDS to "sound",
            PresetRepository.FOLDER_KITS to "kit"
        ).map { (folder, noun) ->
            val n = result.count(folder)
            "$n $noun" + if (n == 1) "" else "s"
        }
        return parts.joinToString(", ")
    }

    /**
     * Hand the stream behind [uri] to [write], and report whatever it says.
     *
     * Every export was the same twelve lines with one call and two strings changed:
     * open, refuse a null stream, close, announce, and turn anything thrown into a
     * message. Written out per file type, that is five chances to catch the wrong thing
     * or leave a stream open on the failing path.
     *
     * [write] returns the sentence to show, because what an export has to say is not
     * always fixed — a backup names what it contains.
     *
     * A failure takes away what it left behind. Opening the stream emptied the file, so
     * what is there afterwards is half an export, which only looks like a good one; and
     * one that never opened leaves the empty file the system's picker made for it.
     */
    private suspend fun writeTo(
        uri: Uri,
        failure: String = "Export failed",
        write: suspend (java.io.OutputStream) -> String
    ): String {
        var opened = false
        return try {
            val stream = getApplication<Application>().contentResolver.openOutputStream(uri)
                ?: throw java.io.IOException("Cannot open output stream")
            opened = true
            stream.use { write(it) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("SequencerViewModel", failure, e)
            if (opened) deleteDocument(uri) else discardIfEmpty(uri)
            "$failure: ${plainReason(e, writing = true)}"
        }
    }

    private fun exportTo(
        uri: Uri,
        failure: String = "Export failed",
        write: suspend (java.io.OutputStream) -> String
    ) {
        viewModelScope.launch(Dispatchers.IO) { _statusMessage.value = writeTo(uri, failure, write) }
    }

    /** The reading counterpart of [exportTo]. [read] refreshes whatever list it filled. */
    private fun importFrom(
        uri: Uri,
        failure: String = "Import failed",
        read: suspend (java.io.InputStream) -> String
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            _statusMessage.value = try {
                val stream = getApplication<Application>().contentResolver.openInputStream(uri)
                    ?: throw java.io.IOException("Cannot open input stream")
                stream.use { read(it) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("SequencerViewModel", failure, e)
                "$failure: ${plainReason(e, writing = false)}"
            }
        }
    }

    /**
     * Why a file could not be read or written, said plainly.
     *
     * The exception's own message was shown before, which for a file that did not parse is
     * the JSON library's account of a field path in the app's own class names.
     */
    private fun plainReason(e: Exception, writing: Boolean): String = when (e) {
        is StorageWriteException -> "the app's storage is full or cannot be written"
        is java.util.zip.ZipException -> "not a backup, or a damaged one"
        is java.io.FileNotFoundException -> if (writing) "that place cannot be written to" else "the file is no longer there"
        is SecurityException -> if (writing) "no permission to write there" else "no permission to read that file"
        else -> if (writing) "the file could not be written" else "the file could not be read"
    }

    /**
     * Remove the document at [uri] if nothing is in it.
     *
     * The system's save picker makes the file before the app writes a byte, so an export that
     * never got to write leaves an empty file where the user asked for one. A file with
     * anything in it is left alone: the picker can also hand back a file that already existed.
     */
    private fun discardIfEmpty(uri: Uri) {
        try {
            val size = getApplication<Application>().contentResolver
                .query(uri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)
                ?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null }
            if (size == 0L) deleteDocument(uri)
        } catch (e: Exception) {
            android.util.Log.w("SequencerViewModel", "Could not check what an export left behind", e)
        }
    }

    private fun deleteDocument(uri: Uri) {
        try {
            android.provider.DocumentsContract.deleteDocument(getApplication<Application>().contentResolver, uri)
        } catch (e: Exception) {
            android.util.Log.w("SequencerViewModel", "Could not remove a failed export", e)
        }
    }

    /** The save picker answered when nothing was waiting for it: take away the empty file it made. */
    fun discardUnusedExport(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) { discardIfEmpty(uri) }
    }

    fun exportBackup(uri: Uri) = exportTo(uri, failure = "Backup failed") {
        "Backup exported: " + backupCounts(presetRepository.exportBackupZip(it))
    }

    fun importBackup(uri: Uri) = importFrom(uri, failure = "Restore failed") {
        val restored = presetRepository.importBackupZip(it)
        when {
            // Nothing was written, so there is nothing to re-read. The lists used to be
            // refreshed here anyway, which read three directories to find them unchanged.
            restored.aborted -> "Restore failed: not a backup this app wrote"
            // A zip of something else, or a file that is not a zip at all, restores nothing;
            // "Restored: 0 presets (1 skipped)" read as a success and faded away.
            restored.total == 0 -> "Restore failed: no presets, sounds or kits in that file"
            else -> {
                refreshPresetList()
                refreshSoundList()
                refreshKitList()
                val extra = buildList {
                    if (restored.repaired > 0) add("${restored.repaired} repaired")
                    if (restored.skipped > 0) add("${restored.skipped} skipped")
                }
                "Restored: " + backupCounts(restored) +
                    if (extra.isEmpty()) "" else " (${extra.joinToString(", ")})"
            }
        }
    }

    /**
     * Write the library's [filename] of [kind] to [uri].
     *
     * The item is read before the destination is opened, so a row that is no longer there
     * says so instead of leaving an empty file and announcing an export.
     */
    fun exportItem(kind: LibraryKind, filename: String, uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val bytes = presetRepository.readForExport(kind, filename)
            _statusMessage.value = if (bytes == null) {
                discardIfEmpty(uri)
                "Export failed: that ${kind.noun} is no longer in the library"
            } else {
                writeTo(uri) { it.write(bytes); "Exported ${kind.noun}" }
            }
        }
    }

    /**
     * Write what is open to [uri], with nothing saved first: the project as a preset, track
     * [track]'s sound as a sound, or every track's sound as a kit, as they are now.
     *
     * The item takes the name its file was given in the save picker, so the name typed there
     * is the one an import shows on another device; [suggested] when the picker does not say.
     * The open project keeps its own name, and nothing in the library changes.
     */
    fun exportOpen(kind: LibraryKind, track: Int, suggested: String, uri: Uri) {
        // Taken now, on the main thread: what was open when export was pressed.
        val patch = project.current
        viewModelScope.launch(Dispatchers.IO) {
            val name = displayNameOf(uri)?.replace(JSON_SUFFIX, "")?.trim()?.takeIf { it.isNotEmpty() } ?: suggested
            val text = when (kind) {
                LibraryKind.PRESET -> presetRepository.encode(patch.copy(name = name))
                LibraryKind.SOUND -> patch.tracks.getOrNull(track)?.let { t ->
                    presetRepository.encode(t.captureSound(name, patch.internalParts.forChannel(voiceChannelFor(track, patch))))
                }
                LibraryKind.KIT -> presetRepository.encode(patch.captureKit(name))
            }
            _statusMessage.value = if (text == null) {
                discardIfEmpty(uri)
                "Export failed: that track is no longer there"
            } else {
                writeTo(uri) { it.write(text.toByteArray()); "Exported ${kind.noun}: $name" }
            }
        }
    }

    /** The name the save picker gave the file at [uri], or null when it will not say. */
    private fun displayNameOf(uri: Uri): String? = try {
        getApplication<Application>().contentResolver
            .query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null }
    } catch (e: Exception) {
        android.util.Log.w("SequencerViewModel", "Could not read the name of an export", e)
        null
    }

    /**
     * Import a preset, sound or kit from [uri] into its own list, whichever the file holds.
     *
     * [onImported] hears which list and which file, on the main thread, once the list holds
     * it, so the frame can show it: the user pressed one key and may be looking at another
     * list than the one the file belongs to.
     */
    fun importFile(uri: Uri, onImported: (LibraryKind, String) -> Unit) = importFrom(uri) {
        val result = presetRepository.importFromStream(it)
        val kind = result.kind
        val file = result.filename
        if (kind != null && file != null) {
            when (kind) {
                LibraryKind.PRESET -> _presetList.value = presetRepository.listPresets()
                LibraryKind.SOUND -> _soundList.value = presetRepository.listSounds()
                LibraryKind.KIT -> _kitList.value = presetRepository.listKits()
            }
            withContext(Dispatchers.Main) { onImported(kind, file) }
        }
        importMessage(result)
    }

    /**
     * What to tell the user about an import, including values the file got wrong.
     *
     * A repaired file is still imported — refusing somebody's preset over one bad number
     * would be the worse failure — but saying so is the difference between an import and
     * a silent rewrite.
     */
    private fun importMessage(result: ImportResult): String {
        val kind = result.kind
        val name = result.name
        if (kind == null || name == null) return "Import failed: ${result.error ?: "not a preset, sound or kit"}"
        if (result.alreadyThere) return "Already in the library: ${kind.noun} $name"
        val said = "Imported ${kind.noun}: $name" + (result.renamedFrom?.let { " ($it was taken)" } ?: "")
        return if (result.repairs == 0) said
        else "$said, ${result.repairs} values corrected: " + result.details.take(3).joinToString(", ")
    }

    // ==================== CLIP LAUNCHER ====================

    fun snapshotToClipScene(name: String = "") {
        updatePatch { p ->
            val activeCount = p.tracks.size.coerceAtMost(16)
            val trackClips = p.tracks.take(activeCount).mapIndexed { idx, track ->
                TrackClip(
                    trackIdx = idx,
                    // What is playing, not what is left in the overlay — a clip taken
                    // from an engine track should hold the bar that was heard.
                    steps = effectiveSteps(idx, track).toList(),
                    stepCount = track.stepCount,
                    clockDivision = track.clockDivision,
                    direction = track.direction,
                    swing = track.swing,
                    modulationLanes = track.modulationLanes.toList(),
                    triggerLanes = track.triggerLanes.toList(),
                    compositionConfig = track.compositionConfig,
                    acidPattern = track.acidPattern,
                    euclidean = track.euclidean,
                    logic = track.logic,
                    genericLfos = track.genericLfos.toList(),
                    headsConfig = track.headsConfig
                )
            }
            val sceneName = name.ifEmpty { "P${(p.clipScenes.size + 1).toString().padStart(2, '0')}" }
            val scene = ClipScene(
                id = System.currentTimeMillis(),
                name = sceneName,
                trackClips = trackClips,
                bpm = p.bpm,
                speedMultiplier = p.speedMultiplier,
                scaleConfig = p.scaleConfig,
                compositionSeed = p.compositionSeed
            )
            p.copy(clipScenes = p.clipScenes + scene)
        }
        // Said, because the button that does this can be on another workspace than the list
        // it adds to.
        project.current.clipScenes.lastOrNull()?.let { showStatus("Captured scene ${it.name}") }
    }

    fun loadClipScene(sceneId: Long) {
        applyClipScene(sceneId)
        pendingRegen.clear()
        scheduleAutoRegen()
    }

    /**
     * The launch itself: the scene's clips over the tracks, its tempo and scale, and the tracks it
     * covers marked. Safe on the playback thread, which is where a launch waiting for the bar
     * line lands: the edit is compare-and-swapped and the maps are concurrent.
     */
    private fun applyClipScene(sceneId: Long) {
        rememberClipUnderlays(project.current.clipScenes.find { it.id == sceneId }?.trackClips.orEmpty().map { it.trackIdx })
        updatePatch { p ->
            val scene = p.clipScenes.find { it.id == sceneId } ?: return@updatePatch p
            val newTracks = p.tracks.toMutableList()
            for (clip in scene.trackClips) {
                if (clip.trackIdx < newTracks.size) {
                    newTracks[clip.trackIdx] = ClipLauncher.apply(
                        newTracks[clip.trackIdx], ClipLauncher.overlayOf(clip, newTracks.size)
                    )
                }
            }
            p.copy(
                tracks = newTracks,
                bpm = scene.bpm,
                speedMultiplier = scene.speedMultiplier,
                scaleConfig = scene.scaleConfig,
                compositionSeed = scene.compositionSeed
            )
        }
        // Mark all tracks from this scene as active
        val scene = project.current.clipScenes.find { it.id == sceneId } ?: return
        _activeClips.value = scene.trackClips.associate { it.trackIdx to sceneId }
    }

    // ==================== SCENES ON THE BAR LINE, AND THE CHAIN ====================

    private val _queuedScene = MutableStateFlow<Long?>(null)

    /** The scene that launches at the next bar line, while the sequence runs. */
    val queuedScene: StateFlow<Long?> = _queuedScene.asStateFlow()

    private val _chainOn = MutableStateFlow(false)

    /** Whether the chain plays: its scenes one after another, [GlitchPatch.chainBars] each. */
    val chainOn: StateFlow<Boolean> = _chainOn.asStateFlow()

    private val _chainAt = MutableStateFlow(-1)

    /** Which place in the chain is playing; -1 before its first bar. */
    val chainAt: StateFlow<Int> = _chainAt.asStateFlow()

    /**
     * Base ticks since the transport started; a bar is sixteen. Playback thread only. Also where
     * a loop is in its bar when Link takes over mid-play (see [startLinkClockSequencer]).
     */
    private var sceneBarTick = 0
    private var chainBarsLeft = 0

    /**
     * Launch a scene as a drum machine switches patterns: at once while stopped, and at the next
     * bar line while playing, so the change lands on a downbeat rather than mid-phrase. Choosing
     * a scene by hand stops the chain.
     */
    fun launchScene(sceneId: Long) {
        if (_chainOn.value) setChainOn(false)
        if (_isPlaying.value) _queuedScene.value = sceneId else loadClipScene(sceneId)
    }

    /** Add [sceneId] to the end of the chain; a scene can be in it more than once. */
    fun appendToChain(sceneId: Long) {
        updatePatchWithUndo { p ->
            if (p.clipScenes.none { it.id == sceneId } || p.sceneChain.size >= MAX_CHAIN) p
            else p.copy(sceneChain = p.sceneChain + sceneId)
        }
    }

    /** Take the last place off the chain. */
    fun dropLastFromChain() {
        updatePatchWithUndo { p -> if (p.sceneChain.isEmpty()) p else p.copy(sceneChain = p.sceneChain.dropLast(1)) }
    }

    /**
     * Keep [trackIdx] out of breeding and the project-wide randomisers, or let it back in. One
     * undo entry: a protected track is part of how the project is set up.
     */
    fun toggleRandProtected(trackIdx: Int) {
        updatePatchWithUndo { p ->
            if (trackIdx !in p.tracks.indices) p
            else p.copy(randProtectedTracks = if (trackIdx in p.randProtectedTracks) p.randProtectedTracks - trackIdx
                else p.randProtectedTracks + trackIdx)
        }
    }

    fun clearChain() {
        if (_chainOn.value) setChainOn(false)
        updatePatchWithUndo { p -> if (p.sceneChain.isEmpty()) p else p.copy(sceneChain = emptyList()) }
    }

    /** Play the chain from its start at the next bar line, or stop following it. */
    fun setChainOn(on: Boolean) {
        if (on && project.current.sceneChain.isEmpty()) {
            _statusMessage.value = "the chain is empty: hold a scene to add it"
            return
        }
        _chainOn.value = on
        _chainAt.value = -1
        chainBarsLeft = 0
        if (on) _queuedScene.value = null
        if (on && !_isPlaying.value) project.current.sceneChain.firstOrNull()?.let { loadClipScene(it); _chainAt.value = 0; chainBarsLeft = project.current.chainBars }
    }

    /**
     * Called at every base tick on the playback thread, before the tick reads the project: on a
     * bar line, launch what is waiting, or move the chain on.
     */
    private fun sceneTick() {
        if (sceneBarTick++ % 16 != 0) return
        val p = project.current
        val launch: Long? = if (_chainOn.value && p.sceneChain.isNotEmpty()) {
            if (chainBarsLeft <= 0) {
                val next = (_chainAt.value + 1) % p.sceneChain.size
                _chainAt.value = next
                chainBarsLeft = p.chainBars.coerceAtLeast(1)
                p.sceneChain[next]
            } else null
        } else _queuedScene.getAndUpdate { null }
        if (_chainOn.value) chainBarsLeft--
        if (launch != null) {
            applyClipScene(launch)
            viewModelScope.launch(Dispatchers.Main) { pendingRegen.clear(); scheduleAutoRegen() }
        }
    }

    fun loadSingleTrackClip(sceneId: Long, trackIdx: Int) {
        rememberClipUnderlays(listOf(trackIdx))
        updatePatch { p ->
            val scene = p.clipScenes.find { it.id == sceneId } ?: return@updatePatch p
            val clip = scene.trackClips.find { it.trackIdx == trackIdx } ?: return@updatePatch p
            if (trackIdx >= p.tracks.size) return@updatePatch p
            val newTracks = p.tracks.toMutableList()
            newTracks[trackIdx] = ClipLauncher.apply(
                newTracks[trackIdx], ClipLauncher.overlayOf(clip, newTracks.size)
            )
            p.copy(tracks = newTracks)
        }
        _activeClips.update { it + (trackIdx to sceneId) }
        pendingRegen.clear()
        scheduleAutoRegen()
    }

    /**
     * Remembers what a launch is about to cover, once per track.
     *
     * Once per track deliberately: launching a second clip over a track that is already
     * playing one must keep the *project's* state as what Stop reveals, not the clip it
     * replaced.
     */
    private fun rememberClipUnderlays(trackIndices: List<Int>) {
        val tracks = project.current.tracks
        for (idx in trackIndices) {
            val track = tracks.getOrNull(idx) ?: continue
            clipUnderlays.putIfAbsent(idx, ClipLauncher.capture(track))
        }
    }

    /**
     * Stop a launched clip and reveal the track it was covering.
     *
     * This used to write a default track — sixteen empty steps, no lanes, no automation,
     * no composition or Heads state — under a button marked with a stop symbol, which
     * destroyed the project pattern the clip was covering along with any edit made while
     * it played, with no undo. A track with no recorded underlay is now left alone: the
     * app cannot know what was there, and inventing a blank one is not a better guess.
     */
    fun stopTrackClip(trackIdx: Int) {
        val underlay = clipUnderlays.remove(trackIdx)
        if (underlay != null) {
            updatePatch { p ->
                if (trackIdx >= p.tracks.size) return@updatePatch p
                val newTracks = p.tracks.toMutableList()
                newTracks[trackIdx] = ClipLauncher.apply(newTracks[trackIdx], underlay)
                p.copy(tracks = newTracks)
            }
            // An underlay carries a composition config, so revealing it can hand the
            // track back an engine. Reprint rather than wait for the track to loop: what
            // Stop reveals should be audible on the next step, not a bar later.
            regenerateCompositionOutput()
        }
        _activeClips.update { it - trackIdx }
        pendingRegen.clear()
    }

    /** Stops the tracks that actually have a clip running, and no others. */
    fun stopAllTrackClips() {
        for (trackIdx in (_activeClips.value.keys + clipUnderlays.keys).toList()) {
            stopTrackClip(trackIdx)
        }
    }

    fun deleteClipScene(sceneId: Long) {
        updatePatch { it.copy(clipScenes = it.clipScenes.filter { s -> s.id != sceneId }, sceneChain = it.sceneChain.filter { s -> s != sceneId }) }
        if (_queuedScene.value == sceneId) _queuedScene.value = null
        if (_chainOn.value && project.current.sceneChain.isEmpty()) setChainOn(false)
    }

    fun moveClipScene(fromIdx: Int, toIdx: Int) {
        updatePatch { p ->
            val scenes = p.clipScenes.toMutableList()
            if (fromIdx in scenes.indices && toIdx in scenes.indices) {
                val item = scenes.removeAt(fromIdx)
                scenes.add(toIdx, item)
            }
            p.copy(clipScenes = scenes)
        }
    }

    fun renameClipScene(sceneId: Long, name: String) {
        updatePatch { p ->
            p.copy(clipScenes = p.clipScenes.map { s ->
                if (s.id == sceneId) s.copy(name = name) else s
            })
        }
    }

    fun deleteTrackClip(sceneId: Long, trackIdx: Int) {
        updatePatch { p ->
            p.copy(clipScenes = p.clipScenes.map { s ->
                if (s.id == sceneId) s.copy(trackClips = s.trackClips.filter { it.trackIdx != trackIdx })
                else s
            })
        }
    }

    // ==================== HELPERS ====================

    private fun updatePatch(transform: (GlitchPatch) -> GlitchPatch) = project.edit(transform)

    /** Push current state to undo stack before applying a user-initiated edit. */
    private fun updatePatchWithUndo(transform: (GlitchPatch) -> GlitchPatch) =
        project.editWithUndo(transform = transform)

    fun undo() {
        val replaced = project.current
        val previous = project.undo { restored, tag -> keepLinkTempo(restored, replaced, tag) } ?: return
        afterProjectReplaced(previous, replaced, "undo")
    }

    fun redo() {
        val replaced = project.current
        val next = project.redo { restored, tag -> keepLinkTempo(restored, replaced, tag) } ?: return
        afterProjectReplaced(next, replaced, "redo")
    }

    /**
     * [restored], what an undo or redo brings back, with the tempo of [replaced] while there are
     * other apps in the Link session. An undo brings a whole earlier project back, tempo and all,
     * so undoing a step would otherwise give every app in the session the tempo from before
     * another app last changed it. An edit of the tempo itself, undone or redone, still moves it.
     */
    private fun keepLinkTempo(restored: GlitchPatch, replaced: GlitchPatch, tag: Any?): GlitchPatch {
        if (restored.bpm == replaced.bpm || !LinkSession.enabled || linkPeersSeen == 0) return restored
        if ((tag as? com.atomoutput.kollatz.param.ParamAddress)?.id == Params.PATCH_BPM.id) return restored
        return restored.copy(bpm = replaced.bpm)
    }

    /**
     * Bring everything derived from the project along after it has been replaced with
     * [patch] wholesale.
     *
     * Undo used to assign the patch and stop there, which left every piece of state that
     * is *about* the project but not *in* it describing the version that had just been
     * replaced: clips still launched from patterns that no longer existed, a queued
     * regeneration still aimed at the old tracks, and the MIDI throttle still set from the
     * old settings. A visually successful undo could leave the app running the previous
     * project.
     *
     * The connected device is told only what the step taken back or put back changed of
     * what it is sent: each CC slider whose value, number or channel differs between
     * [replaced] and [patch] is sent again as it now stands, unless its track bypasses its
     * CCs. Nothing else is resent, so undoing a step edit never rewrites a sound on the
     * gear. The CC delta cache is dropped first: it models what the hardware was last told,
     * and after the project changes underneath it, its idea of which sends are redundant is
     * no longer trustworthy.
     *
     * The readout then says what moved (`undo · decay 60 %`, see [UndoNames]). It used to
     * say "Undo", and with a device connected "device not resynced, use RESET DEVICE" as a
     * failure that stayed until tapped, though reset clears the CC maps rather than
     * resending anything.
     */
    private fun afterProjectReplaced(patch: GlitchPatch, replaced: GlitchPatch, action: String) {
        // The round's parent is a project that has just been replaced; auditioning from it
        // would write the old pattern back over the new one.
        _breed.value = BreedState(generation = _breed.value.generation)
        _activeClips.value = emptyMap()
        clipUnderlays.clear()
        pendingRegen.clear()
        autoRegenJob?.cancel()
        // The engines' output belongs to the project that was just replaced. Reset the
        // counters and reprint, so a loaded project starts at the top of its own seed
        // rather than continuing wherever the last one had got to — and so the first tick
        // after the swap has a pattern to read.
        clearCompositionOutput()
        regenerateCompositionOutput()
        midiController.setThrottleProfile(patch.midiThrottleProfile)
        midiController.resetCCFilter()
        for ((i, track) in patch.tracks.withIndex()) {
            val config = track.genericConfig
            if (config.ccBypass) continue
            val before = replaced.tracks.getOrNull(i)?.genericConfig?.ccSliders.orEmpty()
            for (slider in config.ccSliders) {
                if (before.none { it == slider }) midiController.sendGenericCC(config, slider)
            }
        }
        _statusMessage.value = UndoNames.message(action, project.lastHistoryTag, replaced, patch)
    }

    /**
     * Ordered teardown. Every step here exists because the one before it can still
     * produce MIDI.
     *
     * Withdrawing the transport first means a notification Stop arriving mid-teardown
     * takes the fallback path instead of re-entering a view model being destroyed. The
     * draft is written before anything is torn down, so a QUIT still costs nothing.
     * [stop] then closes off the event sources — sequencer, clock, retrigs, scheduled
     * triggers, gate-offs — before [MidiController.shutdown] closes the queue and
     * sweeps the device; running these the other way round left the sequencer feeding
     * a queue with no consumer. [deviceManager] closes last because the sweep needs
     * the port still open.
     */
    override fun onCleared() {
        PlaybackEngine.unregisterTransport(transportCommand)
        project.flushDraft()
        // Same reason as the draft, and the same cost: a destination changed a moment ago has
        // its write launched into a scope that is about to be cancelled, so on the way out
        // it is written here instead, where nothing can cancel it.
        deviceSettingsStore.save(currentDeviceSettings())
        // Leaving is not stopping: with start/stop sync a stop here would stop every app in the
        // Link session, so this one leaves it instead, below. Saved enabled, it joins at next launch.
        steppingByLink = false
        stop()
        motionSensor.stop()
        midiController.shutdown()
        gateOffScheduler.shutdownNow()
        deviceManager.close()
        // After the sweep, for the same reason [deviceManager] closes after it: the sweep's
        // All Sound Off is what silences the engine, and it needs somewhere to arrive.
        audioSinkProvider.setEnabled(false)
        LinkSession.setEnabled(getApplication(), false, project.current.bpm.toDouble())
        super.onCleared()
    }

    /**
     * Last in the class, so these start only once every field above is set: the session can start
     * and stop the transport, and [play] and [stop] reach state declared all through this file. An
     * init block runs where it is written, and an earlier one would let Link's thread in first.
     *
     * Ableton Link: the session's tempo and its start and stop come to the project, and the
     * project's tempo goes to the session, whatever changed it. See [onLinkStatus]. Both on the
     * main thread, as the draft's restore, the setup page and the transport keys are, so none of
     * them sees the tempo halfway through another's change to it.
     */
    init {
        viewModelScope.launch {
            LinkSession.status.collect { onLinkStatus(it) }
        }
        viewModelScope.launch {
            patch.map { it.bpm }.distinctUntilChanged().collect { shareTempoWithLink() }
        }
    }
}

/** How many kept patterns the lineage holds before the oldest go. */
private const val LINEAGE_LIMIT = 60
