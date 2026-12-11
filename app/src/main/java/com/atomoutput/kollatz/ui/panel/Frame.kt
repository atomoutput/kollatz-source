package com.atomoutput.kollatz.ui.panel

import com.atomoutput.kollatz.data.TriggerLaneType
import com.atomoutput.kollatz.R
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.atomoutput.kollatz.data.MidiDestination
import com.atomoutput.kollatz.data.sourceHeard
import com.atomoutput.kollatz.param.MidiParams
import com.atomoutput.kollatz.param.ParamScope
import com.atomoutput.kollatz.logic.PatternSource
import com.atomoutput.kollatz.param.Params
import com.atomoutput.kollatz.ui.audible
import com.atomoutput.kollatz.ui.components.PopupImmersiveMode
import com.atomoutput.kollatz.ui.isFailure
import kotlinx.coroutines.delay
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import com.atomoutput.kollatz.ui.components.DeviceProfileDialog
import com.atomoutput.kollatz.ui.components.MidiDeviceDialog
import com.atomoutput.kollatz.midi.MidiDeviceManager
import com.atomoutput.kollatz.viewmodel.AppScreen
import com.atomoutput.kollatz.viewmodel.PanelMode
import com.atomoutput.kollatz.data.LibraryKind
import com.atomoutput.kollatz.viewmodel.Pick
import com.atomoutput.kollatz.viewmodel.MidiLearn
import com.atomoutput.kollatz.viewmodel.SequencerViewModel

/** The bank cells whose value is chosen on a map in the display, with dragging still stepping through it. */
private val PICKABLE = setOf(
    com.atomoutput.kollatz.param.LaneParams.TARGET.id,
    com.atomoutput.kollatz.param.MidiParams.LFO_TARGET.id,
    com.atomoutput.kollatz.param.VoiceParams.MOD_DESTINATION.id
)

/**
 * The fixed frame: every mode in the same rows, nothing scrolling, nothing sliding over it but
 * the hold ring and the ⋮ menu. See docs/redesign-2026-11-14.
 *
 * Portrait, top to bottom: transport, display, readout, bank, page keys, track keys,
 * mode keys. Landscape puts the display on the left and the rest beside it. [FrameLayout]
 * decides which, and how big the display is.
 */
@Composable
fun PanelFrame(viewModel: SequencerViewModel) {
    PanelTextScale {
        BoxWithConstraints(Modifier.fillMaxSize().background(Panel.Ground)) {
            // A large screen draws the frame larger, laid out for the window shrunk by the same.
            val scale = FrameLayout.scaleFor(maxWidth.value, maxHeight.value)
            val geometry = FrameLayout.of(maxWidth.value / scale, maxHeight.value / scale)
            val windowWidth = maxWidth.value / scale
            val windowHeight = maxHeight.value / scale
            val host = remember { ActionRingHost() }
            val screen by viewModel.currentScreen.collectAsState()
            // The ring filling the screen, on demand: see FullRing.
            val full by viewModel.panel.full.collectAsState()
            val mode by viewModel.panel.mode.collectAsState()
            val tracks = viewModel.tracksFlow.collectAsState()
            val trackCount by remember { androidx.compose.runtime.derivedStateOf { tracks.value.size } }
            val density = LocalDensity.current
            CompositionLocalProvider(LocalActionRing provides host,
                LocalDensity provides androidx.compose.ui.unit.Density(density.density * scale, density.fontScale)) {
                Box(Modifier.fillMaxSize().onGloballyPositioned { host.frame = it }) {
                    // Anything that asks for the settings screen (the project sheet's link) gets the frame's setup.
                    LaunchedEffect(screen) {
                        if (screen == AppScreen.SETTINGS) { viewModel.panel.setMode(PanelMode.SETUP); viewModel.navigateTo(AppScreen.SEQUENCER) }
                    }
                    if (full && mode == PanelMode.PATTERN) {
                        FullRing(viewModel, FullRingLayout.of(windowWidth, windowHeight, trackCount))
                    } else {
                        FrameContent(viewModel, geometry)
                    }
                    ActionRingOverlay(host)
                }
            }
        }
    }
}

@Composable
private fun FrameContent(viewModel: SequencerViewModel, geometry: FrameLayout.Geometry) {
    val mode by viewModel.panel.mode.collectAsState()
    val pages by viewModel.panel.pages.collectAsState()
    val tempoShown by viewModel.panel.tempo.collectAsState()
    val legend by viewModel.panel.legend.collectAsState()
    val touched by viewModel.panel.touched.collectAsState()
    val patch by viewModel.patch.collectAsState()
    val focus by viewModel.focusedTrack.collectAsState()
    val selectedStep by viewModel.sequence.selectedStep.collectAsState()
    val playing = viewModel.isPlaying.collectAsState()
    val cmp = viewModel.compositionOutput.collectAsState()
    val clipboard = remember { PanelClipboard() }
    // MIDI Learn: every cell's hold ring can learn a control, and a learnt one is marked.
    val learnedControls by viewModel.learned.collectAsState()
    val learn = remember(learnedControls) {
        val targets = learnedControls.map { it.param to it.index }.toSet()
        CellLearn(
            can = { spec -> MidiLearn.learnable(spec) },
            learnt = { spec, a -> MidiLearn.target(spec, a) in targets },
            learn = { a -> viewModel.startLearning(a) },
            forget = { a -> viewModel.forgetLearnt(a) }
        )
    }

    // Back steps out of setup, the project or the tempo page first. In the frame itself, while
    // the music plays, it sends the app to the background like home does, so a stray swipe does
    // not stop the music; stopped, it leaves as any app does.
    val pick by viewModel.panel.pick.collectAsState()
    val inside = mode !in PanelMode.keyed || tempoShown || pick != null
    val activityForBack = androidx.compose.ui.platform.LocalContext.current as? android.app.Activity
    androidx.activity.compose.BackHandler(enabled = inside || playing.value) {
        if (!viewModel.panel.back()) activityForBack?.moveTaskToBack(true)
    }

    val trackCount = patch.tracks.size
    val focused = focus.coerceIn(0, (trackCount - 1).coerceAtLeast(0))
    val hue = Panel.track(focused)
    // The target map is for one track's lane or LFO: another track closes it.
    LaunchedEffect(focused) { viewModel.panel.pick(null) }
    // What plays the focused track decides sound mode's pages: the internal voice on its channel,
    // external MIDI gear, or the voice and the gear together.
    val destinations by viewModel.channelDestinations.collectAsState()
    val channel = viewModel.channelForTrack(focused)
    // A part playing a drum machine, with no step locking it off, is a drum: the machine replaces
    // its source and contour, so those pages go (see Pages.SoundKind).
    val drum = patch.internalParts.forChannel(channel).machine != com.atomoutput.kollatz.data.DrumMachine.NONE &&
        !patch.sourceHeard(channel)
    val soundKind = when (destinations.forChannel(channel)) {
        MidiDestination.INTERNAL -> if (drum) Pages.SoundKind.DRUM else Pages.SoundKind.INTERNAL
        MidiDestination.BOTH -> if (drum) Pages.SoundKind.DRUM_AND_MIDI else Pages.SoundKind.INTERNAL_AND_MIDI
        MidiDestination.EXTERNAL -> Pages.SoundKind.MIDI
    }
    val modePages = if (mode == PanelMode.SOUND) Pages.sound(soundKind) else Pages.byMode.getValue(mode)
    val page = if (tempoShown) Pages.TEMPO else modePages.firstOrNull { it.word == pages[mode] } ?: modePages.firstOrNull { it.built } ?: modePages.first()
    val subPageMap by viewModel.panel.subPages.collectAsState()
    val head by viewModel.panel.head.collectAsState()
    val trackBank by viewModel.panel.trackBank.collectAsState()
    val lane by viewModel.panel.lane.collectAsState()
    val trig by viewModel.panel.trig.collectAsState()
    val lfo by viewModel.panel.lfo.collectAsState()
    val sceneBank by viewModel.panel.sceneBank.collectAsState()
    val rollNote by viewModel.panel.rollNote.collectAsState()
    val rollPage by viewModel.panel.rollPage.collectAsState()
    val rollOctave by viewModel.panel.rollOctave.collectAsState()
    val devices by viewModel.deviceManager.availableDevices.collectAsState()
    val outputChoice by viewModel.outputChoice.collectAsState()
    val inputChoice by viewModel.inputChoice.collectAsState()
    val outputOpen by viewModel.deviceManager.outputName.collectAsState()
    val inputOpen by viewModel.deviceManager.inputName.collectAsState()
    var deviceDialog by remember { mutableStateOf<String?>(null) }
    val holdToConfirm = stringResource(R.string.frame_hold_to_confirm)
    val chooseRow = stringResource(R.string.frame_choose_row)

    // ---- the library: presets, sounds and kits ----
    val presetList by viewModel.presetList.collectAsState()
    val soundList by viewModel.soundList.collectAsState()
    val kitList by viewModel.kitList.collectAsState()
    val dirty by viewModel.isDirty.collectAsState()
    val libraryRow by viewModel.panel.libraryRow.collectAsState()
    val libraryPage by viewModel.panel.libraryPage.collectAsState()
    val libraryWord = pages[PanelMode.PROJECT] ?: Pages.PRESETS.word
    val library: List<com.atomoutput.kollatz.data.PresetInfo> = when (libraryWord) {
        Pages.SOUNDS.word -> soundList
        Pages.KITS.word -> kitList.map { com.atomoutput.kollatz.data.PresetInfo(it.filename, it.name, it.timestamp) }
        else -> presetList
    }
    val chosen = library.getOrNull(libraryRow)
    val libraryKind = when (libraryWord) {
        Pages.SOUNDS.word -> LibraryKind.SOUND
        Pages.KITS.word -> LibraryKind.KIT
        else -> LibraryKind.PRESET
    }
    // What is open, as this list would keep it: the name an export of it suggests, and the line
    // above the list, which is what export writes while no row is chosen.
    val untitled = stringResource(R.string.frame_untitled)
    val projectName = if (patch.name == com.atomoutput.kollatz.data.GlitchPatch.DEFAULT_NAME) untitled else patch.name
    val trackLabel = patch.tracks.getOrNull(focused)?.genericConfig?.label?.trim()?.takeIf { it.isNotEmpty() }
        ?: trackName(patch, destinations, focused)
    val trackWord = stringResource(R.string.frame_open_track, focused + 1)
    val trackLine = trackLabel?.let { stringResource(R.string.frame_open_track_named, focused + 1, it.lowercase()) } ?: trackWord
    val unsavedWord = stringResource(R.string.frame_unsaved)
    val kitLine = stringResource(R.string.frame_open_kit, projectName.lowercase())
    val openName = when (libraryKind) {
        LibraryKind.SOUND -> trackLabel ?: trackWord
        else -> projectName
    }
    val openLine = when (libraryKind) {
        LibraryKind.PRESET -> projectName.lowercase() + if (dirty) " · $unsavedWord" else ""
        LibraryKind.SOUND -> trackLine
        LibraryKind.KIT -> kitLine
    }
    var naming by remember { mutableStateOf(false) }
    // What the save picker is open for: the kind, and the row's file or, with none, the track and
    // the name for what is open. Saveable, because the activity can be recreated behind the
    // picker, and the answer still has to reach what it was asked for; held in memory alone, it
    // came back to nothing and left an empty file.
    var exportingKind by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    var exportingFile by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    var exportingTrack by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableIntStateOf(0) }
    var exportingName by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    val activity = androidx.compose.ui.platform.LocalContext.current as? android.app.Activity
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val kind = LibraryKind.entries.firstOrNull { it.name == exportingKind }
        val file = exportingFile
        if (uri != null) when {
            kind == null -> viewModel.discardUnusedExport(uri)
            file != null -> viewModel.exportItem(kind, file, uri)
            else -> viewModel.exportOpen(kind, exportingTrack, exportingName, uri)
        }
        exportingKind = null
        exportingFile = null
    }
    // The row an import put in the library, chosen once its list is in view and holds it. The
    // import goes to the list its file belongs to, which need not be the one that was showing.
    var importedPage by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    var importedFile by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    val importFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.importFile(uri) { kind, file ->
            val page = when (kind) {
                LibraryKind.PRESET -> Pages.PRESETS.word
                LibraryKind.SOUND -> Pages.SOUNDS.word
                LibraryKind.KIT -> Pages.KITS.word
            }
            viewModel.panel.setPage(PanelMode.PROJECT, page)
            importedPage = page
            importedFile = file
        }
    }
    LaunchedEffect(importedPage, importedFile, libraryWord, library) {
        val file = importedFile ?: return@LaunchedEffect
        if (libraryWord != importedPage) return@LaunchedEffect
        val at = library.indexOfFirst { it.filename == file }
        if (at >= 0) {
            viewModel.panel.setLibraryPage(at / LIBRARY_ROWS)
            viewModel.panel.setLibraryRow(at)
            importedPage = null
            importedFile = null
        }
    }
    LaunchedEffect(mode, libraryWord) { if (mode == PanelMode.PROJECT && libraryWord == Pages.SOUNDS.word) viewModel.refreshSoundList() }
    if (naming) {
        NameDialog(
            title = stringResource(when (libraryWord) {
                Pages.SOUNDS.word -> R.string.frame_name_save_sound
                Pages.KITS.word -> R.string.frame_name_save_kit
                else -> R.string.frame_name_save_preset
            }),
            // Saving again under the open project's name is the usual case; a chosen row is a deliberate choice.
            initial = chosen?.name ?: patch.name.takeIf { libraryWord == Pages.PRESETS.word && it != com.atomoutput.kollatz.data.GlitchPatch.DEFAULT_NAME }.orEmpty(),
            taken = library.map { it.name },
            onDone = { name ->
                when (libraryWord) {
                    Pages.SOUNDS.word -> viewModel.saveTrackSound(focus, name)
                    Pages.KITS.word -> viewModel.saveKit(name)
                    else -> viewModel.savePreset(name)
                }
                naming = false
            },
            onDismiss = { naming = false })
    }
    // The slider the sliders page's "name" key is naming, by its id.
    var namingSlider by remember { mutableStateOf<Int?>(null) }
    namingSlider?.let { id ->
        val slider = patch.tracks.getOrNull(focus)?.genericConfig?.ccSliders?.firstOrNull { it.id == id }
        if (slider == null) namingSlider = null
        else NameDialog(stringResource(R.string.frame_name_slider), slider.label, limit = 16,
            onDone = { name ->
                viewModel.updateGenericCCSliderConfig(focus, id, slider.ccNumber, name, slider.channel)
                namingSlider = null
            },
            onDismiss = { namingSlider = null })
    }
    fun loadChosen() {
        val file = chosen?.filename ?: return
        when (libraryWord) {
            Pages.SOUNDS.word -> viewModel.loadTrackSound(focus, file)
            Pages.KITS.word -> viewModel.loadKit(file)
            else -> viewModel.loadPreset(file)
        }
    }
    fun deleteChosen() {
        val file = chosen?.filename ?: return
        when (libraryWord) {
            Pages.SOUNDS.word -> viewModel.deleteTrackSound(file)
            Pages.KITS.word -> viewModel.deleteKit(file)
            else -> viewModel.deletePreset(file)
        }
        viewModel.panel.setLibraryRow(-1)
    }
    // A preset loaded over unsaved work, a new project and quitting all lose something: a tap
    // says so, a hold does it.
    val loadNeedsHold = libraryWord == Pages.PRESETS.word && dirty
    var pendingProfile by remember { mutableStateOf<com.atomoutput.kollatz.data.DeviceProfile?>(null) }
    val backup = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { it?.let(viewModel::exportBackup) }
    val restore = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(viewModel::importBackup) }
    // Bluetooth gear comes from the system's own picker, which hands back the one device chosen
    // and needs no permission. Which port it is for is read when the picker answers, and kept
    // saveable: the activity can be recreated behind the picker, and the answer still has to
    // reach the port it was asked for.
    val context = androidx.compose.ui.platform.LocalContext.current
    val bluetoothSupported = remember { com.atomoutput.kollatz.midi.BluetoothMidiPicker.isSupported(context) }
    var bluetoothForOutput by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(true) }
    val bluetoothPicker = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            com.atomoutput.kollatz.midi.BluetoothMidiPicker.deviceFrom(context, result.data)
                ?.let { viewModel.connectBluetoothMidi(it, bluetoothForOutput) }
        }
    }
    // Being found over Bluetooth needs Android 12's nearby-devices permission, asked for when it
    // is chosen and not before: nobody else is asked for anything.
    val peripheralSupported = remember { com.atomoutput.kollatz.midi.BluetoothMidiPeripheral.isSupported(context) }
    var peripheralForOutput by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    val peripheralPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted.values.all { it }) viewModel.selectBluetoothPeripheral(peripheralForOutput) else viewModel.bluetoothPeripheralRefused()
    }
    // The device pickers and the profile's confirmation are dialogs, which the frame allows.
    deviceDialog?.let { which ->
        val output = which == "output"
        val choice = if (output) outputChoice else inputChoice
        MidiDeviceDialog(
            title = stringResource(if (output) R.string.midi_output_title else R.string.midi_input_title),
            noneDetail = stringResource(if (output) R.string.midi_output_none_detail else R.string.midi_input_none_detail),
            // Only the devices that can do the job: one that only sends cannot be sent to.
            devices = devices.filter(if (output) MidiDeviceManager::canSendTo else MidiDeviceManager::canReceiveFrom),
            // Nobody chose yet: what is open is what is chosen, as far as the user can tell.
            chosenName = when {
                choice.none -> null
                choice.device != null -> choice.device
                else -> if (output) outputOpen else inputOpen
            },
            onDeviceSelected = {
                if (output) viewModel.selectMidiDevice(it) else viewModel.selectClockSource(it)
                deviceDialog = null
            },
            onNone = {
                if (output) viewModel.selectNoOutput() else viewModel.selectNoInput()
                deviceDialog = null
            },
            onDismiss = { deviceDialog = null },
            onRefresh = { viewModel.scanMidiDevices() },
            onBluetooth = if (!bluetoothSupported) null else {
                {
                    bluetoothForOutput = output
                    deviceDialog = null
                    com.atomoutput.kollatz.midi.BluetoothMidiPicker.request(
                        context,
                        onReady = { bluetoothPicker.launch(androidx.activity.result.IntentSenderRequest.Builder(it).build()) },
                        onFailure = viewModel::bluetoothPickerFailed
                    )
                }
            },
            onPeripheral = if (!peripheralSupported) null else {
                {
                    deviceDialog = null
                    peripheralForOutput = output
                    val missing = com.atomoutput.kollatz.midi.BluetoothMidiPeripheral.missingPermissions(context)
                    if (missing.isEmpty()) viewModel.selectBluetoothPeripheral(output) else peripheralPermission.launch(missing)
                }
            },
            peripheralDetail = stringResource(if (output) R.string.midi_output_peripheral_detail else R.string.midi_port_peripheral_detail),
            peripheralChosen = choice.peripheral
        )
    }
    pendingProfile?.let { profile ->
        DeviceProfileDialog(profile = profile, onConfirm = { send, bypass ->
            viewModel.applyDeviceProfile(profile, send, bypass); pendingProfile = null
        }, onDismiss = { pendingProfile = null })
    }
    val rule by viewModel.panel.rule.collectAsState()
    val mapping by viewModel.panel.mapping.collectAsState()
    val slider by viewModel.panel.slider.collectAsState()
    val breedSettings by viewModel.breedSettings.collectAsState()
    val linkSettings by viewModel.linkSettings.collectAsState()
    val sessionValues = remember(breedSettings, linkSettings) { viewModel.sessionParamValues(breedSettings, linkSettings) }
    val breed by viewModel.breed.collectAsState()
    val chainOn by viewModel.chainOn.collectAsState()
    val subPages = page.subPagesFor(patch.tracks.getOrNull(focus.coerceIn(0, (patch.tracks.size - 1).coerceAtLeast(0))))
        // A track the internal voice plays can lock the voice too.
        .let { if (page == Pages.STEP && soundKind != Pages.SoundKind.MIDI) it + Pages.VOICE_LOCKS else it }
    val subPage = (subPageMap[page.word] ?: 0).coerceIn(0, (subPages.size - 1).coerceAtLeast(0))
    // The target map shows only while what it is for exists and is in view, and closes otherwise,
    // so it is never open unseen: after an undo took its lane away, under the tempo page, or in a
    // window with no room for the display, where Back would quietly have closed it first.
    val pickShown: Pick? = pick?.takeIf { p ->
        val t = patch.tracks.getOrNull(focused)
        !tempoShown && geometry.display >= 120f && when (p) {
            is Pick.Lane -> page == Pages.LANES && p.index < (t?.modulationLanes?.size ?: 0)
            is Pick.Lfo -> page == Pages.MIDI_LFO && p.index < (t?.genericLfos?.size ?: 0)
            // The modulator of the part the focused track plays: another track on another channel closes it.
            is Pick.Mod -> page == Pages.MOD && p.index == channel
        }
    }
    LaunchedEffect(pick, pickShown) { if (pick != null && pickShown == null) viewModel.panel.pick(null) }
    // A lane or LFO taken away (an undo, a removal) leaves the choice on the last one there is,
    // rather than on one that no longer exists, which showed the page empty beside real lanes.
    val laneTotal = patch.tracks.getOrNull(focused)?.modulationLanes?.size ?: 0
    val lfoTotal = patch.tracks.getOrNull(focused)?.genericLfos?.size ?: 0
    LaunchedEffect(laneTotal, lane) { if (laneTotal > 0 && lane >= laneTotal) viewModel.panel.setLane(laneTotal - 1) }
    LaunchedEffect(lfoTotal, lfo) { if (lfoTotal > 0 && lfo >= lfoTotal) viewModel.panel.setLfo(lfoTotal - 1) }
    val currents: List<State<Int>> = (0 until trackCount).map { viewModel.currentStepForTrack(it).collectAsState() }

    fun sounding(i: Int): Boolean {
        if (!playing.value) return false
        val t = patch.tracks.getOrNull(i) ?: return false
        if (!audible(patch.tracks.map { it.mute }, patch.tracks.map { it.solo }, i)) return false
        val steps = if (PatternSource.of(t) == PatternSource.ENGINE) cmp.value[i] ?: t.steps else t.steps
        return steps.getOrNull(currents[i].value)?.isActive == true
    }

    val transport: @Composable () -> Unit = {
        Transport(viewModel, tempoShown, Modifier.padding(horizontal = FrameLayout.MARGIN.dp))
    }
    val display: @Composable () -> Unit = {
        Box(Modifier.size(geometry.display.dp)) {
            // While a lane's or an LFO's target is being chosen, the display is the map of what it can move.
            val picking = pickShown
            if (picking != null) TargetMap(viewModel, geometry.display.dp, focused, picking)
            else if (geometry.display >= 120f) when (mode) {
                PanelMode.PATTERN -> {
                    val laneCount = patch.tracks.getOrNull(focused)?.modulationLanes?.size ?: 0
                    when {
                        // While a round of breeding runs, vary shows the offspring.
                        !tempoShown && page == Pages.VARY && breed.active -> VaryDisplay(viewModel, geometry.display.dp, focused)
                        // The lanes page shows its lane on the ring, drawn like velocity.
                        !tempoShown && page == Pages.LANES && lane < laneCount -> LaneDisplay(viewModel, geometry.display.dp, focused, lane)
                        !tempoShown && page == Pages.TRIGS -> TrigDisplay(viewModel, geometry.display.dp, focused, TriggerLaneType.entries[trig])
                        !tempoShown && page == Pages.ROLL -> RollDisplay(viewModel, geometry.display.dp, focused)
                        else -> PatternDisplay(viewModel, geometry.display.dp, focused)
                    }
                }
                PanelMode.SOUND -> {
                    val side = geometry.display.dp
                    val touch: (com.atomoutput.kollatz.param.ParamAddress) -> Unit = { viewModel.panel.touch(it) }
                    when {
                        page == Pages.MIDI_HALF || soundKind == Pages.SoundKind.MIDI -> MidiDisplay(viewModel, side, focused, if (page == Pages.SLIDERS) slider else -1, touch)
                        // A drum's body and char show the drum too, so it stays in view while it is shaped.
                        page == Pages.MACHINE || page == Pages.DRUM_MACHINE || (drum && page != Pages.MOD) ->
                            MachineDisplay(viewModel, side, focused, channel)
                        else -> VoiceDisplay(viewModel, side, focused, channel, when (page) {
                            Pages.CONTOUR -> Walk.CONTOUR
                            Pages.MOD -> Walk.MODULATOR
                            else -> Walk.WAVEFORM
                        })
                    }
                }
                PanelMode.SETUP -> SetupDisplay(viewModel, geometry.display.dp, page,
                    onPort = { deviceDialog = it }) { pendingProfile = it }
                PanelMode.PROJECT -> LibraryDisplay(library, libraryRow, libraryPage, geometry.display.dp,
                    // The chosen row tapped again, or the line above, lets it go.
                    onChoose = { viewModel.panel.setLibraryRow(if (it == libraryRow) -1 else it) },
                    actions = { k ->
                        listOf(
                            RingAction("load") { viewModel.panel.setLibraryRow(k); library.getOrNull(k)?.let { item ->
                                when (libraryWord) {
                                    Pages.SOUNDS.word -> viewModel.loadTrackSound(focus, item.filename)
                                    Pages.KITS.word -> viewModel.loadKit(item.filename)
                                    else -> viewModel.loadPreset(item.filename)
                                }
                            } },
                            RingAction("delete", destructive = true) { viewModel.panel.setLibraryRow(k); deleteChosen() }
                        )
                    },
                    open = openLine,
                    empty = stringResource(when (libraryWord) {
                        Pages.SOUNDS.word -> R.string.frame_library_empty_sounds
                        Pages.KITS.word -> R.string.frame_library_empty_kits
                        else -> R.string.frame_library_empty_presets
                    }))
                PanelMode.MIX -> MixDisplay(viewModel, geometry.display.dp, if (tempoShown) "level" else page.word) { viewModel.panel.touch(it) }
                PanelMode.PLAY -> when (if (tempoShown) null else page) {
                    Pages.SCENES -> ScenesDisplay(viewModel, geometry.display.dp)
                    Pages.XY -> XyDisplay(viewModel, geometry.display.dp, focused)
                    Pages.GEN -> GenDisplay(viewModel, geometry.display.dp)
                    Pages.RULES -> RulesDisplay(viewModel, geometry.display.dp)
                    else -> PadsDisplay(viewModel, geometry.display.dp, focused)
                }
                else -> Placeholder(stringResource(R.string.frame_later, mode.word))
            }
        }
    }
    val readout: @Composable () -> Unit = {
        val status by viewModel.statusMessage.collectAsState()
        val waiting by viewModel.learning.collectAsState()
        val waitingText = waiting?.let { stringResource(R.string.learn_waiting, it.label) }
        val message = status ?: waitingText
        // A result reads for a few seconds and goes; a failure stays until it is tapped away.
        if (message != null) LaunchedEffect(message) {
            if (!isFailure(message)) { delay(3_500L); viewModel.clearStatusMessage(message) }
        }
        val stepFormat = stringResource(R.string.frame_step)
        // What was touched last, while it is still what the bank shows: a value of another step,
        // track or voice would read as this one's (a step chosen after a drag kept the old step's
        // velocity in the readout).
        val current = touched?.let { a ->
            val spec = Params[a.id] ?: return@let null
            val inView = when (spec.scope) {
                ParamScope.STEP -> a.track == focused && a.step == selectedStep
                ParamScope.NOTE -> a.track == focused && rollNote == (a.step to a.index)
                ParamScope.CHANNEL -> a.index == channel
                ParamScope.PATCH, ParamScope.SESSION, ParamScope.RULE, ParamScope.MAPPING -> true
                else -> a.track == focused
            }
            if (!inView) null
            else if (spec.scope == ParamScope.STEP) stepReadout(stepFormat, a.step, spec.describe(patch, a))
            else spec.describe(patch, a, sessionValues[spec.id])
        }
        val place = if (mode == PanelMode.PATTERN && page == Pages.STEP && selectedStep >= 0 && !tempoShown)
            stepReadout(stepFormat, selectedStep, null) else listOf(mode.word, page.word).joinToString(" · ")
        val text = message ?: current ?: place
        Readout(text, failure = message != null && isFailure(message), legend = legend,
            modifier = Modifier.padding(horizontal = FrameLayout.MARGIN.dp),
            onText = {
                // A tap on the readout while it waits for a control stops waiting.
                if (status == null && waiting != null) viewModel.cancelLearning()
                else if (message != null) viewModel.clearStatusMessage()
            }) { viewModel.panel.toggleLegend() }
    }
    val bank: @Composable () -> Unit = {
        val width = (geometry.column - 2 * FrameLayout.MARGIN).dp
        Box(Modifier.padding(horizontal = FrameLayout.MARGIN.dp)) {
            if (page == Pages.STEP && selectedStep < 0) {
                Box(Modifier.size(width, (geometry.bankRow * 2).dp)) { Placeholder(stringResource(R.string.frame_pick_step)) }
            } else {
                Bank(subPages.getOrNull(subPage), patch, focused, if (page == Pages.ROLL) rollNote?.first ?: -1 else selectedStep,
                    hue, legend, width, geometry.bankRow.dp, clipboard,
                    // A step page lock cell also puts its lock on the ring (touchControl).
                    onTouch = { viewModel.touchControl(it) },
                    onSet = { a, v -> viewModel.touchControl(a); viewModel.setParam(a, v) },
                    onKey = { key ->
                        when (key) {
                            PanelKey.SHIFT_EARLIER -> viewModel.shiftTrackSequence(focused, -1)
                            PanelKey.SHIFT_LATER -> viewModel.shiftTrackSequence(focused, 1)
                            PanelKey.ROLL -> viewModel.randomizeTrackTriggers(focused)
                            PanelKey.CLEAR -> viewModel.clearTrackSteps(focused)
                            PanelKey.ACID_GENERATE -> viewModel.generateAcidPattern(focused)
                            // A new lane is chosen and asks at once what it should move.
                            PanelKey.LANE_ADD -> {
                                val before = patch.tracks.getOrNull(focused)?.modulationLanes?.size ?: 0
                                viewModel.addModulationLane(focused)
                                if (before < 4) { viewModel.panel.setLane(before); viewModel.panel.pick(Pick.Lane(before)) }
                            }
                            PanelKey.LANE_REMOVE -> patch.tracks.getOrNull(focused)?.modulationLanes?.getOrNull(lane)?.let {
                                viewModel.removeModulationLane(focused, it.id)
                                viewModel.panel.setLane((lane - 1).coerceAtLeast(0))
                            }
                            PanelKey.TRIG_CLEAR -> viewModel.clearTriggerLane(focused, TriggerLaneType.entries[trig])
                            PanelKey.LFO_ADD -> {
                                val before = patch.tracks.getOrNull(focused)?.genericLfos?.size ?: 0
                                viewModel.addGenericLfo(focused)
                                if (before < 8) {
                                    viewModel.panel.setLfo(before); viewModel.panel.pick(Pick.Lfo(before))
                                }
                            }
                            PanelKey.LFO_REMOVE -> {
                                viewModel.removeGenericLfo(focused, lfo)
                                viewModel.panel.setLfo((lfo - 1).coerceAtLeast(0))
                            }
                            PanelKey.TRANSPOSE_DOWN -> viewModel.transposeTrack(focused, -1)
                            PanelKey.TRANSPOSE_UP -> viewModel.transposeTrack(focused, 1)
                            PanelKey.CAPTURE -> viewModel.snapshotToClipScene()
                            PanelKey.CHAIN -> viewModel.setChainOn(!chainOn)
                            PanelKey.RETURN -> viewModel.stopAllTrackClips()
                            PanelKey.SLIDER_ADD -> patch.tracks.getOrNull(focused)?.genericConfig?.ccSliders?.let { sliders ->
                                // The lowest controller the track does not send yet.
                                val number = (1..127).firstOrNull { n -> sliders.none { it.ccNumber == n } } ?: return@let
                                viewModel.addGenericCCSlider(focused, number)
                                if (sliders.size < MidiParams.SLIDERS) viewModel.panel.setSlider(sliders.size)
                            }
                            PanelKey.SLIDER_NAME -> patch.tracks.getOrNull(focused)?.genericConfig?.ccSliders?.getOrNull(slider)?.let {
                                namingSlider = it.id
                            }
                            PanelKey.SLIDER_REMOVE -> patch.tracks.getOrNull(focused)?.genericConfig?.ccSliders?.getOrNull(slider)?.let {
                                viewModel.removeGenericCCSlider(focused, it.id)
                                viewModel.panel.setSlider((slider - 1).coerceAtLeast(0))
                            }
                            PanelKey.MAPPING_ADD -> {
                                val before = patch.vectorPad.ccMappings.size
                                viewModel.addVectorCCMapping()
                                if (before < 8) viewModel.panel.setMapping(before)
                            }
                            PanelKey.MAPPING_REMOVE -> patch.vectorPad.ccMappings.getOrNull(mapping)?.let {
                                viewModel.removeVectorCCMapping(it.id)
                                viewModel.panel.setMapping((mapping - 1).coerceAtLeast(0))
                            }
                            PanelKey.NEW_SEED -> viewModel.generateComposition()
                            PanelKey.ITERATE -> viewModel.iterateComposition()
                            PanelKey.GEN_BACK -> viewModel.undoGeneration()
                            PanelKey.GEN_FORWARD -> viewModel.redoGeneration()
                            // A tap loads a snapshot; saving one is a hold, so it is never done by accident.
                            PanelKey.SNAP_A, PanelKey.SNAP_B, PanelKey.SNAP_C, PanelKey.SNAP_D ->
                                viewModel.loadCompositionSnapshot(key.word.uppercase())
                            PanelKey.OUTPUT -> deviceDialog = "output"
                            PanelKey.INPUT -> deviceDialog = "input"
                            PanelKey.INPUT_OFF -> viewModel.selectNoInput()
                            PanelKey.SCAN -> viewModel.scanMidiDevices()
                            // These two replace things wholesale: a tap only says so, a hold does it.
                            PanelKey.RESET_DEVICE, PanelKey.RESTORE, PanelKey.FORGET_LEARNT -> viewModel.showStatus(holdToConfirm)
                            PanelKey.ALL_EXTERNAL -> viewModel.setAllChannelDestinations(MidiDestination.EXTERNAL)
                            PanelKey.ALL_INTERNAL -> viewModel.setAllChannelDestinations(MidiDestination.INTERNAL)
                            PanelKey.ALL_BOTH -> viewModel.setAllChannelDestinations(MidiDestination.BOTH)
                            PanelKey.BYPASS_ON -> viewModel.setCcBypassAll(true)
                            PanelKey.BYPASS_OFF -> viewModel.setCcBypassAll(false)
                            // Dated, so a second backup sits beside the first rather than becoming "(1)".
                            PanelKey.BACKUP -> backup.launch("kollatz-backup-${java.time.LocalDate.now()}.zip")
                            // Any file: what it holds decides which list it goes to, not its type.
                            PanelKey.IMPORT -> importFile.launch(arrayOf("application/json", "*/*"))
                            PanelKey.SAVE -> naming = true
                            // The chosen row, or with none, what is open, as it is and unsaved.
                            PanelKey.EXPORT -> {
                                exportingKind = libraryKind.name
                                exportingFile = chosen?.filename
                                exportingTrack = focused
                                exportingName = openName
                                export.launch((chosen?.name ?: openName) + ".json")
                            }
                            // Nothing chosen in the list: say so, rather than doing nothing.
                            PanelKey.LOAD, PanelKey.DELETE -> when {
                                chosen == null -> viewModel.showStatus(chooseRow)
                                key == PanelKey.LOAD -> if (loadNeedsHold) viewModel.showStatus(holdToConfirm) else loadChosen()
                                else -> viewModel.showStatus(holdToConfirm)
                            }
                            PanelKey.NEW, PanelKey.QUIT -> viewModel.showStatus(holdToConfirm)
                            // The same two keys page the library in project and the roll in pattern.
                            PanelKey.PAGE_BACK -> if (mode == PanelMode.PROJECT) viewModel.panel.setLibraryPage(libraryPage - 1)
                                else viewModel.panel.setRollPage(rollPage - 1)
                            PanelKey.PAGE_ON -> if (mode == PanelMode.PROJECT) {
                                if ((libraryPage + 1) * LIBRARY_ROWS < library.size) viewModel.panel.setLibraryPage(libraryPage + 1)
                            } else if ((rollPage + 1) * ROLL_STEPS < (patch.tracks.getOrNull(focused)?.stepCount ?: 0)) {
                                viewModel.panel.setRollPage(rollPage + 1)
                            }
                            PanelKey.OCTAVE_DOWN -> viewModel.panel.setRollOctave(rollOctave - 1)
                            PanelKey.OCTAVE_UP -> viewModel.panel.setRollOctave(rollOctave + 1)
                            PanelKey.BREED -> viewModel.breedOffspring()
                            PanelKey.KEEP -> viewModel.keepOffspring()
                            PanelKey.DISCARD -> viewModel.discardOffspring()
                        }
                    },
                    indexFor = { scope ->
                        when (scope) {
                            ParamScope.HEAD -> head
                            ParamScope.LANE -> lane
                            ParamScope.TRIG -> trig
                            ParamScope.CHANNEL -> channel
                            ParamScope.LFO -> lfo
                            ParamScope.RULE -> rule
                            ParamScope.MAPPING -> mapping
                            ParamScope.SLIDER -> slider
                            ParamScope.NOTE -> rollNote?.second ?: -1
                            else -> 0
                        }
                    },
                    chosen = { chooser ->
                        when (chooser) {
                            Chooser.HEAD -> head
                            Chooser.LANE -> lane
                            Chooser.TRIG -> trig
                            Chooser.LFO -> lfo
                            Chooser.SCENE_BANK -> sceneBank
                            Chooser.MAPPING -> mapping
                            Chooser.SLIDER -> slider
                        }
                    },
                    sessionValues = sessionValues,
                    onChoose = { chooser, i ->
                        when (chooser) {
                            Chooser.HEAD -> viewModel.panel.setHead(i)
                            Chooser.LANE -> viewModel.panel.setLane(i)
                            Chooser.TRIG -> viewModel.panel.setTrig(i)
                            Chooser.LFO -> viewModel.panel.setLfo(i)
                            Chooser.SCENE_BANK -> viewModel.panel.setSceneBank(i)
                            Chooser.MAPPING -> viewModel.panel.setMapping(i)
                            Chooser.SLIDER -> viewModel.panel.setSlider(i)
                        }
                    },
                    keyActions = { key ->
                        when (key) {
                            PanelKey.SNAP_A, PanelKey.SNAP_B, PanelKey.SNAP_C, PanelKey.SNAP_D -> {
                                val name = key.word.uppercase()
                                listOf(
                                    RingAction("load") { viewModel.loadCompositionSnapshot(name) },
                                    RingAction("save") { viewModel.saveCompositionSnapshot(name) },
                                    RingAction("delete", destructive = true) { viewModel.deleteCompositionSnapshot(name) }
                                )
                            }
                            PanelKey.CHAIN -> listOfNotNull(
                                RingAction(if (chainOn) "stop" else "play") { viewModel.setChainOn(!chainOn) },
                                RingAction("drop") { viewModel.dropLastFromChain() }.takeIf { patch.sceneChain.isNotEmpty() },
                                RingAction("clear", destructive = true) { viewModel.clearChain() }.takeIf { patch.sceneChain.isNotEmpty() }
                            )
                            PanelKey.RESET_DEVICE -> listOf(RingAction("reset", destructive = true) { viewModel.resetDeviceConfig() })
                            PanelKey.FORGET_LEARNT -> listOf(RingAction("forget", destructive = true) { viewModel.forgetAllLearnt() })
                            PanelKey.LOAD -> listOf(RingAction("load") { loadChosen() })
                            PanelKey.DELETE -> listOf(RingAction("delete", destructive = true) { deleteChosen() })
                            PanelKey.NEW -> listOf(RingAction("new", destructive = true) { viewModel.initializeNewPatch() })
                            PanelKey.QUIT -> listOf(RingAction("quit", destructive = true) { activity?.finishAndRemoveTask() })
                            PanelKey.RESTORE -> listOf(RingAction("restore", destructive = true) {
                                // Zips go by several names, depending on where the file has been.
                                restore.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/x-zip",
                                    "application/octet-stream"))
                            })
                            else -> emptyList()
                        }
                    },
                    // Beat repeat plays while held: the length under the finger, off when it lifts.
                    onStrip = { strip, value -> if (strip == StripKind.BEAT_REPEAT) viewModel.setBeatRepeatLength(value ?: 0) },
                    learn = learn,
                    // A lane's or an LFO's target, or the modulator's destination, opens the map of
                    // everything it can move; touched again, it closes.
                    pickable = { it.id in PICKABLE },
                    onPick = { a ->
                        val what = when (a.id) {
                            com.atomoutput.kollatz.param.LaneParams.TARGET.id -> Pick.Lane(a.index)
                            com.atomoutput.kollatz.param.VoiceParams.MOD_DESTINATION.id -> Pick.Mod(a.index)
                            else -> Pick.Lfo(a.index)
                        }
                        viewModel.panel.pick(if (pick == what) null else what)
                    },
                    enabled = { key ->
                        val rollPages = ((patch.tracks.getOrNull(focused)?.stepCount ?: 0) + ROLL_STEPS - 1) / ROLL_STEPS
                        when (key) {
                            PanelKey.PAGE_BACK -> if (mode == PanelMode.PROJECT) libraryPage > 0 else rollPage > 0
                            PanelKey.PAGE_ON -> if (mode == PanelMode.PROJECT) (libraryPage + 1) * LIBRARY_ROWS < library.size
                                else rollPage + 1 < rollPages
                            PanelKey.LOAD, PanelKey.DELETE -> chosen != null
                            PanelKey.CHAIN -> patch.sceneChain.isNotEmpty()
                            else -> true
                        }
                    },
                    lit = { key ->
                        // The routing keys say which of them is already in force.
                        fun allGo(d: MidiDestination) = (0 until 16).all { destinations.forChannel(it) == d }
                        when (key) {
                            PanelKey.CHAIN -> chainOn
                            PanelKey.ALL_EXTERNAL -> allGo(MidiDestination.EXTERNAL)
                            PanelKey.ALL_INTERNAL -> allGo(MidiDestination.INTERNAL)
                            PanelKey.ALL_BOTH -> allGo(MidiDestination.BOTH)
                            PanelKey.BYPASS_ON -> patch.tracks.isNotEmpty() && patch.tracks.all { it.genericConfig.ccBypass }
                            PanelKey.BYPASS_OFF -> patch.tracks.none { it.genericConfig.ccBypass }
                            else -> false
                        }
                    })
            }
        }
    }
    val pageKeys: @Composable (Modifier) -> Unit = { m ->
        PageKeys(modePages, if (tempoShown) null else page.word, subPage, subPages.size, m) {
            // The selected key again moves through its numbered sub-pages.
            if (!tempoShown && it.word == page.word && subPages.size > 1) viewModel.panel.setSubPage(page.word, (subPage + 1) % subPages.size)
            else viewModel.panel.setPage(mode, it.word)
        }
    }
    // A track key's hold ring, after mute and solo: its loop copied, pasted over, or cleared, as on
    // a drum machine's track key. A generator owns its notes, so it offers copy alone.
    val patternClip by viewModel.patternClip.collectAsState()
    fun trackActions(i: Int): List<RingAction> {
        val manual = patch.tracks.getOrNull(i)?.let { PatternSource.of(it) == PatternSource.MANUAL } == true
        return listOfNotNull(
            RingAction("copy") { viewModel.copyPattern(i) },
            RingAction("paste") { viewModel.pastePattern(i) }.takeIf { manual && patternClip != null },
            RingAction("clear", destructive = true) { viewModel.clearTrackSteps(i) }.takeIf { manual }
        )
    }
    val trackKeys: @Composable () -> Unit = {
        TrackKeys(trackCount, focused,
            muted = { patch.tracks.getOrNull(it)?.mute == true },
            soloed = { patch.tracks.getOrNull(it)?.solo == true },
            sounding = ::sounding,
            modifier = Modifier.padding(horizontal = (FrameLayout.MARGIN - 2).dp),
            bank = trackBank,
            onBank = { viewModel.panel.setTrackBank(it) },
            name = { trackName(patch, destinations, it) },
            actions = { i -> trackActions(i) },
            onSelect = { viewModel.focusTrack(it); viewModel.sequence.selectStep(-1); viewModel.panel.setRollNote(null) },
            onMute = { viewModel.toggleMute(it) },
            onSolo = { viewModel.toggleSolo(it) })
    }
    val modeKeys: @Composable (Dp, Modifier) -> Unit = { h, m -> ModeKeys(mode, h, m) { viewModel.panel.setMode(it) } }

    val gap = FrameLayout.GAP.dp
    if (geometry.landscape) {
        Row(Modifier.fillMaxSize()) {
            // A phone on its side: the modes down the left edge, so the column beside the ring can be
            // as narrow as eight page keys and the ring as tall as the window.
            if (geometry.rail) {
                ModeRail(mode, FrameLayout.RAIL.dp, Modifier.padding(vertical = 2.dp)) { viewModel.panel.setMode(it) }
            }
            Box(Modifier.width(geometry.stage.dp).fillMaxHeight(), contentAlignment = Alignment.Center) { display() }
            Column(Modifier.width(geometry.column.dp).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(gap)) {
                transport(); readout(); bank()
                pageKeys(Modifier.padding(horizontal = (FrameLayout.MARGIN - 2).dp))
                trackKeys()
                if (geometry.splitKeys) modeKeys(FrameLayout.MODES.dp, Modifier.padding(horizontal = (FrameLayout.MARGIN - 2).dp))
            }
        }
    } else {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(gap), horizontalAlignment = Alignment.CenterHorizontally) {
            transport()
            Box(Modifier.fillMaxWidth().height(geometry.stage.dp), contentAlignment = Alignment.Center) { display() }
            readout(); bank()
            pageKeys(Modifier.padding(horizontal = (FrameLayout.MARGIN - 2).dp))
            trackKeys()
            modeKeys(FrameLayout.MODES.dp, Modifier.padding(horizontal = (FrameLayout.MARGIN - 2).dp))
        }
    }
}

/** Play, the tempo (tap for the tempo page), undo, redo and the menu. */
@Composable
private fun Transport(viewModel: SequencerViewModel, tempoShown: Boolean, modifier: Modifier) {
    val playing by viewModel.isPlaying.collectAsState()
    val patch by viewModel.patch.collectAsState()
    val canUndo by viewModel.canUndo.collectAsState()
    val canRedo by viewModel.canRedo.collectAsState()
    var menu by remember { mutableStateOf(false) }
    Row(modifier.fillMaxWidth().height(FrameLayout.TRANSPORT.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(FrameLayout.TRANSPORT.dp).background(if (playing) Panel.Ink else Panel.Ground)
                // The key sits in the back gesture's edge, where Android takes a touch from the app
                // after a few dp of sideways travel, so a tap with a little sideways roll on it was
                // lost. Play is the key that most needs to answer, so the edge gives way to it here.
                .systemGestureExclusion()
                .semantics { contentDescription = if (playing) "stop" else "play"; selected = playing }
                .panelPress(key = "play", onTap = { viewModel.togglePlay() }, actions = {
                    listOf(RingAction("panic", destructive = true) { viewModel.panicNoteOff() })
                }),
            contentAlignment = Alignment.Center
        ) {
            Canvas(Modifier.size(18.dp)) {
                if (playing) drawRect(Panel.Ground)
                else drawPath(Path().apply { moveTo(0f, 0f); lineTo(size.width, size.height / 2); lineTo(0f, size.height); close() }, Panel.Ink)
            }
        }
        Box(
            Modifier.padding(start = 8.dp).height(FrameLayout.KEY.dp)
                .background(if (tempoShown) Panel.Ink else Panel.Ground)
                .semantics { contentDescription = "tempo"; selected = tempoShown }
                .panelPress(key = "tempo", actions = { emptyList() }, onTap = { viewModel.panel.toggleTempo() })
                .padding(horizontal = 8.dp),
            contentAlignment = Alignment.CenterStart
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("%03d".format(patch.bpm), style = Panel.Large.copy(color = if (tempoShown) Panel.Ground else Panel.Ink))
                LinkMark(viewModel, tempoShown)
            }
        }
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) { SceneKey(viewModel) }
        GlyphKey("undo", canUndo, { viewModel.undo() }) { ink -> arrow(ink, back = true) }
        GlyphKey("redo", canRedo, { viewModel.redo() }) { ink -> arrow(ink, back = false) }
        Box {
            GlyphKey("menu", true, { menu = true }) { ink ->
                for (k in 0..2) drawCircle(ink, 1.6.dp.toPx(), Offset(size.width / 2, size.height * (0.2f + 0.3f * k)))
            }
            DropdownMenu(menu, { menu = false }, Modifier.background(Panel.Ground)) {
                PopupImmersiveMode()
                @Composable
                fun item(word: String, onClick: () -> Unit) = DropdownMenuItem(
                    text = { Text(word, style = Panel.Word.copy(color = Panel.Ink)) }, onClick = { menu = false; onClick() })
                item("project") { viewModel.panel.setMode(PanelMode.PROJECT) }
                item("setup") { viewModel.panel.setMode(PanelMode.SETUP) }
                item("help") { viewModel.openHelp() }
            }

        }
    }
}

/**
 * Which scene is playing, in the transport, so the pattern can be read from every mode: "live",
 * a scene's name, the chain's place, and "→ name" while a launch waits for the bar line. Tap it for
 * play › scenes; hold it to go back to the live pattern. Absent while the project has no scenes.
 */
@Composable
private fun SceneKey(viewModel: SequencerViewModel) {
    val scenes by viewModel.clipScenesFlow.collectAsState()
    if (scenes.isEmpty()) return
    val active by viewModel.activeClips.collectAsState()
    val queued by viewModel.queuedScene.collectAsState()
    val chainOn by viewModel.chainOn.collectAsState()
    val chainAt by viewModel.chainAt.collectAsState()
    val patch by viewModel.patch.collectAsState()
    fun name(id: Long?) = scenes.firstOrNull { it.id == id }?.name?.lowercase()
    val playing = name(active.values.firstOrNull())
    val word = when {
        queued != null -> "→ " + (name(queued) ?: "")
        chainOn -> stringResource(R.string.frame_scene_chain, (chainAt + 1).coerceAtLeast(1), patch.sceneChain.size)
        playing != null -> playing
        else -> stringResource(R.string.frame_scene_live)
    }
    Box(
        Modifier.padding(start = 4.dp).height(FrameLayout.KEY.dp)
            .semantics { contentDescription = "scene"; stateDescription = word }
            .panelPress(key = "scene", onTap = {
                viewModel.panel.setMode(PanelMode.PLAY); viewModel.panel.setPage(PanelMode.PLAY, Pages.SCENES.word)
            }, actions = {
                if (active.isEmpty()) emptyList() else listOf(RingAction("live") { viewModel.setChainOn(false); viewModel.stopAllTrackClips() })
            })
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.CenterStart
    ) {
        Text(word, style = Panel.Word.copy(color = if (queued != null || chainOn) Panel.Ink else Panel.Secondary),
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** A straight arrow, pointing back for undo and forward for redo. */
internal fun androidx.compose.ui.graphics.drawscope.DrawScope.arrow(ink: Color, back: Boolean) {
    val hair = 1.5.dp.toPx()
    val y = size.height / 2
    val tip = if (back) size.width * 0.1f else size.width * 0.9f
    val tail = if (back) size.width * 0.9f else size.width * 0.1f
    val head = size.height * 0.3f * (if (back) 1f else -1f)
    drawLine(ink, Offset(tail, y), Offset(tip, y), hair)
    drawLine(ink, Offset(tip, y), Offset(tip + head, y - kotlin.math.abs(head)), hair)
    drawLine(ink, Offset(tip, y), Offset(tip + head, y + kotlin.math.abs(head)), hair)
}

@Composable
internal fun GlyphKey(word: String, enabled: Boolean, onTap: () -> Unit, picture: androidx.compose.ui.graphics.drawscope.DrawScope.(Color) -> Unit) {
    Box(
        Modifier.size(FrameLayout.KEY.dp)
            .semantics { contentDescription = word }
            .panelPress(key = word, actions = { emptyList() }, onTap = { if (enabled) onTap() }),
        contentAlignment = Alignment.Center
    ) {
        Canvas(Modifier.size(20.dp)) { picture(if (enabled) Panel.Ink else Panel.Hairline) }
    }
}

/** "step 07", or "step 07 · velocity 100": which step a value belongs to, as the full ring says it. */
private fun stepReadout(stepFormat: String, step: Int, value: String?): String =
    listOfNotNull(String.format(java.util.Locale.ROOT, stepFormat, step + 1), value).joinToString(" · ")

/** The name and exact value of what was touched last, and the legend key. */
@Composable
private fun Readout(text: String, failure: Boolean, legend: Boolean, modifier: Modifier, onText: () -> Unit, onLegend: () -> Unit) {
    Row(modifier.fillMaxWidth().height(FrameLayout.READOUT.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f).fillMaxHeight().panelPress(key = text, actions = { emptyList() }, onTap = onText),
            contentAlignment = Alignment.CenterStart) {
            Text(text, style = Panel.Word.copy(color = if (failure) Panel.Signal else Panel.Ink), maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Box(
            Modifier.size(FrameLayout.KEY.dp)
                .semantics { contentDescription = "legend"; selected = legend }
                .panelPress(key = "legend", actions = { emptyList() }, onTap = onLegend),
            contentAlignment = Alignment.Center
        ) {
            Box(Modifier.size(22.dp).background(if (legend) Panel.Ink else Panel.Ground), contentAlignment = Alignment.Center) {
                Canvas(Modifier.fillMaxSize()) { if (!legend) drawRect(Panel.Hairline, style = Stroke(1.dp.toPx())) }
                Text("a", style = Panel.Word.copy(color = if (legend) Panel.Ground else Panel.Secondary))
            }
        }
    }
}
