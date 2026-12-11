package com.atomoutput.kollatz.ui.panel

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.atomoutput.kollatz.R
import com.atomoutput.kollatz.logic.GridLens
import com.atomoutput.kollatz.logic.PatternSource
import com.atomoutput.kollatz.logic.RingTools
import com.atomoutput.kollatz.logic.StepLens
import com.atomoutput.kollatz.param.ParamAddress
import com.atomoutput.kollatz.param.Params
import com.atomoutput.kollatz.ui.audible
import com.atomoutput.kollatz.ui.isFailure
import com.atomoutput.kollatz.viewmodel.SequencerViewModel
import kotlinx.coroutines.delay

/**
 * Where everything goes when the ring fills the screen, in dp.
 *
 * The ring is a square as large as the window allows once the rows it needs are in: the bar
 * (transport, tempo, undo), the readout, the layers, two rows of tools and the tracks, eight to a
 * row with a row of mute keys under each. Portrait stacks them under the ring; landscape puts them
 * in a column beside it, with the readout inside the bar, where a sideways phone has width to spare
 * and no height; whichever gives the larger ring, as [FrameLayout] chooses for the frame. Rows grow
 * into spare height up to [ROW_MAX], so a tall phone gets larger keys rather than a blank band.
 */
object FullRingLayout {
    const val BAR = 52f
    const val READOUT = 40f
    const val ROW = 48f
    const val ROW_MAX = 64f
    const val GAP = 4f

    /**
     * The least a row is squeezed to on a phone on its side too short for the column at [ROW]: a
     * 393 dp-tall window with nine or more tracks needs 404. Rows a little under the touch-target
     * size there beat what that window got before, which was no ring at all.
     */
    const val ROW_MIN = 40f

    /** Eight keys a row, each at least a touch target wide. */
    const val COLUMN_MIN = 8 * FrameLayout.KEY

    data class Geometry(
        val landscape: Boolean,
        /** Side of the ring's square. */
        val ring: Float,
        /** Height of a layer, tool or track row. */
        val row: Float,
        /** Width of what stands beside the ring in landscape; the window's width in portrait. */
        val column: Float,
        /** How many rows the tracks take, each with its mute keys: one up to eight tracks, two up to sixteen. */
        val trackRows: Int
    )

    /** Rows of keys, counted in [ROW]s: layers, two of tools, and each row of tracks with its mutes. */
    fun rows(trackRows: Int): Float = 3 + trackRows * (1 + MUTE_SHARE)

    /**
     * A row of mute keys is this much of a row. A whole one: anything less puts a sixteen-track mute
     * key under the touch-target floor on a phone, and they still fit beside or under the ring.
     */
    const val MUTE_SHARE = 1f

    /** Portrait, besides the ring: bar, readout and rows, with the seven gaps between eight things. */
    fun portraitFixed(trackRows: Int): Float = BAR + READOUT + rows(trackRows) * ROW + 7 * GAP

    /** The landscape column: bar (holding the readout) and rows, four gaps between five things. */
    fun landscapeFixed(trackRows: Int): Float = BAR + rows(trackRows) * ROW + 4 * GAP

    fun of(width: Float, height: Float, tracks: Int): Geometry {
        val trackRows = ((tracks.coerceIn(1, 16) + 7) / 8)
        val rows = rows(trackRows)
        val portraitRing = minOf(width, height - portraitFixed(trackRows)).coerceAtLeast(0f)
        // Too short for the column at full row height, its rows are squeezed to fit, down to
        // ROW_MIN. Only then: portrait needs more height than the column, so it cannot fit either,
        // and without this the window had no ring.
        val squeezed = height < landscapeFixed(trackRows)
        val landscapeRow = if (squeezed) (height - BAR - 4 * GAP) / rows
            else ROW + ((height - landscapeFixed(trackRows)) / rows).coerceIn(0f, ROW_MAX - ROW)
        val landscapeRing = if (landscapeRow >= ROW_MIN) minOf(height, width - COLUMN_MIN).coerceAtLeast(0f) else 0f
        return if (landscapeRing > portraitRing) {
            Geometry(true, landscapeRing, landscapeRow, width - landscapeRing, trackRows)
        } else {
            val row = ROW + ((height - portraitFixed(trackRows) - portraitRing) / rows).coerceIn(0f, ROW_MAX - ROW)
            Geometry(false, portraitRing, row, width, trackRows)
        }
    }
}

/** The layers the strip offers, in the ring's order. Lock only where the track has something to lock: a slider, or the voice. */
private val STRIP_LAYERS = listOf(GridLens.VELOCITY, GridLens.CHANCE, GridLens.TIMING, GridLens.RETRIG, GridLens.CONDITION, GridLens.LOCK)

/**
 * The ring filling the screen: the frame put away on demand, for playing and fast edits.
 *
 * What stays is what a pattern is played and edited with, each one touch away: the transport and
 * the tempo, undo and redo; the ring, larger, its own track's band wider than in the frame; what is
 * being edited, in words; every layer as a key; tools that rewrite the whole loop at once; a fill
 * held like a drum machine's; and every track at once, eight to a row. Gone are the bank, the pages
 * and the modes. The ring's corner key, back, or a double tap on its centre give the frame back.
 */
@Composable
internal fun FullRing(viewModel: SequencerViewModel, geometry: FullRingLayout.Geometry) {
    val res = LocalContext.current.resources
    val patch by viewModel.patch.collectAsState()
    val focus by viewModel.focusedTrack.collectAsState()
    val selected by viewModel.sequence.selectedStep.collectAsState()
    val lens = viewModel.sequence.lens.collectAsState().value.let { if (it == GridLens.TRIG) GridLens.VELOCITY else it }
    val lockKey by viewModel.sequence.lockKey.collectAsState()
    val destinations by viewModel.channelDestinations.collectAsState()
    val status by viewModel.statusMessage.collectAsState()
    val waiting by viewModel.learning.collectAsState()
    val clip by viewModel.patternClip.collectAsState()
    val playing = viewModel.isPlaying.collectAsState()
    val cmp = viewModel.compositionOutput.collectAsState()
    val trackCount = patch.tracks.size
    val focused = focus.coerceIn(0, (trackCount - 1).coerceAtLeast(0))
    val track = patch.tracks.getOrNull(focused)
    val hue = Panel.track(focused)
    val manual = track != null && PatternSource.of(track) == PatternSource.MANUAL
    val locks = androidx.compose.runtime.remember(patch, focused, destinations) {
        if (track == null) emptyList() else viewModel.ringLockTargets(focused, patch)
    }
    val lock = StepLens.chosen(locks, lockKey)
    val currents: List<State<Int>> = (0 until trackCount).map { viewModel.currentStepForTrack(it).collectAsState() }
    val holdToConfirm = stringResource(R.string.frame_hold_to_confirm)

    BackHandler { viewModel.panel.setFull(false) }

    fun generated() {
        track?.let { viewModel.showStatus(res.getString(R.string.ring_generated, PatternSource.of(it).label)) }
    }
    fun sounding(i: Int): Boolean {
        if (!playing.value) return false
        val t = patch.tracks.getOrNull(i) ?: return false
        if (!audible(patch.tracks.map { it.mute }, patch.tracks.map { it.solo }, i)) return false
        val steps = if (PatternSource.of(t) == PatternSource.ENGINE) cmp.value[i] ?: t.steps else t.steps
        return steps.getOrNull(currents[i].value)?.isActive == true
    }
    // The tools count from the chosen step, or the loop's first.
    val from = selected.coerceAtLeast(0)
    fun tool(t: RingTools.Tool) { if (manual) viewModel.applyRingTool(focused, t, from) else generated() }

    // ---- the readout: a result while it shows, else what the ring is editing ----
    val shownSteps = track?.let { ringSteps(it, focused, patch.tracks, cmp.value) }.orEmpty()
    val layerName = if (lens == GridLens.LOCK) lock?.label?.lowercase() ?: lens.label.lowercase() else lens.label.lowercase()
    val editing = if (track != null && selected in 0 until track.stepCount) {
        val step = shownSteps.getOrNull(selected)
        stringResource(R.string.full_step, selected + 1, layerName, step?.let { StepLens.describe(lens, it, track, lock) } ?: "")
    } else stringResource(R.string.full_track, focused + 1, layerName)
    val message = status ?: waiting?.let { stringResource(R.string.learn_waiting, it.label) }
    if (message != null) androidx.compose.runtime.LaunchedEffect(message) {
        if (!isFailure(message)) { delay(3_500L); viewModel.clearStatusMessage(message) }
    }

    val margin = (FrameLayout.MARGIN - 2).dp
    val row = geometry.row.dp
    val readoutText: @Composable (Modifier) -> Unit = { m ->
        Box(
            m.height(FullRingLayout.READOUT.dp).padding(horizontal = FrameLayout.MARGIN.dp)
                .panelPress(key = "readout", actions = { emptyList() }, onTap = {
                    if (status == null && waiting != null) viewModel.cancelLearning() else viewModel.clearStatusMessage()
                }),
            contentAlignment = Alignment.CenterStart
        ) {
            Text(message ?: editing, style = Panel.Word.copy(color = if (message != null && isFailure(message)) Panel.Signal else Panel.Ink),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
    val bar: @Composable () -> Unit = {
        FullBar(viewModel, Modifier.padding(horizontal = margin), if (geometry.landscape) readoutText else null)
    }
    val ring: @Composable () -> Unit = {
        Box(Modifier.size(geometry.ring.dp)) { PatternDisplay(viewModel, geometry.ring.dp, focused, full = true) }
    }
    val readout: @Composable () -> Unit = { readoutText(Modifier.fillMaxWidth()) }
    val layers: @Composable () -> Unit = {
        Row(Modifier.fillMaxWidth().height(row).padding(horizontal = margin)) {
            for (l in STRIP_LAYERS) {
                val on = l == lens
                val usable = l != GridLens.LOCK || locks.isNotEmpty()
                // Tapped again, the lock key draws the next lock: the full ring has no step page to choose one on.
                FullKey(if (l == GridLens.CONDITION) "cond" else l.label.lowercase(), Modifier.weight(1f).fillMaxHeight(),
                    fill = if (on) hue else null, ink = when { on -> Panel.Ground; usable -> Panel.Ink; else -> Panel.Hairline },
                    description = l.label.lowercase(), chosen = on) {
                    when {
                        !usable -> Unit
                        on && l == GridLens.LOCK -> viewModel.sequence.nextLock(locks, lock)
                        else -> viewModel.sequence.setLens(l)
                    }
                }
            }
        }
    }
    val edits: @Composable () -> Unit = {
        Row(Modifier.fillMaxWidth().height(row).padding(horizontal = margin)) {
            val ink = if (manual) Panel.Ink else Panel.Hairline
            FullKey("←", Modifier.weight(1f).fillMaxHeight(), ink = ink, description = "earlier") {
                if (manual) viewModel.shiftTrackSequence(focused, -1) else generated()
            }
            FullKey("→", Modifier.weight(1f).fillMaxHeight(), ink = ink, description = "later") {
                if (manual) viewModel.shiftTrackSequence(focused, 1) else generated()
            }
            for (t in RingTools.Tool.entries) {
                FullKey(t.word, Modifier.weight(if (t.word.length > 3) 1.4f else 1f).fillMaxHeight(), ink = ink) { tool(t) }
            }
        }
    }
    val plays: @Composable () -> Unit = {
        Row(Modifier.fillMaxWidth().height(row).padding(horizontal = margin)) {
            FillKey(patch.isFillActive, hue, Modifier.weight(1.4f).fillMaxHeight()) { viewModel.setFill(it) }
            FullKey("random", Modifier.weight(1.2f).fillMaxHeight(), ink = if (manual) Panel.Ink else Panel.Hairline) {
                if (manual) viewModel.randomizeTrackTriggers(focused) else generated()
            }
            FullKey("copy", Modifier.weight(1f).fillMaxHeight()) { viewModel.copyPattern(focused) }
            FullKey("paste", Modifier.weight(1f).fillMaxHeight(), ink = if (clip != null && manual) Panel.Ink else Panel.Hairline) {
                when {
                    clip == null -> viewModel.showStatus(res.getString(R.string.full_copy_first))
                    !manual -> generated()
                    else -> viewModel.pastePattern(focused)
                }
            }
            val anyMuted = patch.tracks.any { it.mute || it.solo }
            FullKey("unmute", Modifier.weight(1.2f).fillMaxHeight(), ink = if (anyMuted) Panel.Ink else Panel.Hairline,
                description = res.getString(R.string.full_unmute)) {
                viewModel.muteAllTracks(false); viewModel.unsoloAllTracks()
            }
            FullKey("clear", Modifier.weight(1f).fillMaxHeight(), ink = if (manual) Panel.Signal else Panel.Hairline,
                actions = { if (manual) listOf(RingAction("clear", destructive = true) { viewModel.clearTrackSteps(focused) }) else emptyList() }) {
                if (manual) viewModel.showStatus(holdToConfirm) else generated()
            }
        }
    }
    val tracks: @Composable () -> Unit = {
        TrackGrid(trackCount, focused,
            muted = { patch.tracks.getOrNull(it)?.mute == true },
            soloed = { patch.tracks.getOrNull(it)?.solo == true },
            sounding = ::sounding,
            rowHeight = row,
            muteHeight = row * FullRingLayout.MUTE_SHARE,
            modifier = Modifier.padding(horizontal = margin),
            name = { trackName(patch, destinations, it) },
            onSelect = { viewModel.focusTrack(it); viewModel.sequence.selectStep(-1) },
            onMute = { viewModel.toggleMute(it) },
            onSolo = { viewModel.toggleSolo(it) })
    }

    val gap = FullRingLayout.GAP.dp
    if (geometry.landscape) {
        Row(Modifier.fillMaxSize().background(Panel.Ground)) {
            Box(Modifier.fillMaxHeight(), contentAlignment = Alignment.Center) { ring() }
            Column(Modifier.width(geometry.column.dp).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(gap)) {
                bar(); layers(); edits(); plays(); tracks()
            }
        }
    } else {
        // Everything but the bar stands at the bottom, where thumbs reach; any height left over
        // goes between the bar and the ring.
        Column(Modifier.fillMaxSize().background(Panel.Ground), verticalArrangement = Arrangement.spacedBy(gap),
            horizontalAlignment = Alignment.CenterHorizontally) {
            bar(); Spacer(Modifier.weight(1f)); ring(); readout(); layers(); edits(); plays(); tracks()
        }
    }
}

/**
 * Play (hold for panic), the tempo, undo and redo. The tempo is set by dragging its number: up is
 * faster, a beat a minute every few millimetres, one undo entry a drag.
 */
@Composable
private fun FullBar(viewModel: SequencerViewModel, modifier: Modifier, middle: (@Composable (Modifier) -> Unit)?) {
    val playing by viewModel.isPlaying.collectAsState()
    val patch by viewModel.patch.collectAsState()
    val canUndo by viewModel.canUndo.collectAsState()
    val canRedo by viewModel.canRedo.collectAsState()
    val haptics = LocalHapticFeedback.current
    val latestBpm by rememberUpdatedState(patch.bpm)
    val dragFrom = remember { mutableFloatStateOf(0f) }
    Row(modifier.fillMaxWidth().height(FullRingLayout.BAR.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(FullRingLayout.BAR.dp).background(if (playing) Panel.Ink else Panel.Ground)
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
        val bpm = Params.PATCH_BPM
        Box(
            Modifier.padding(start = 8.dp).height(FrameLayout.KEY.dp).width(96.dp)
                .semantics { contentDescription = "tempo"; stateDescription = "${patch.bpm}" }
                .panelPress(key = "bpm", actions = { emptyList() },
                    onDown = { dragFrom.floatValue = latestBpm.toFloat() },
                    onDrag = { up ->
                        val next = (dragFrom.floatValue + up / BPM_PX).let { bpm.domain.snap(it) }
                        if (next.toInt() != latestBpm) {
                            viewModel.setParam(ParamAddress(bpm.id), next)
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        }
                    }),
            contentAlignment = Alignment.CenterStart
        ) {
            Text("%03d".format(patch.bpm), style = Panel.Large)
        }
        if (middle != null) middle(Modifier.weight(1f)) else Spacer(Modifier.weight(1f))
        GlyphKey("undo", canUndo, { viewModel.undo() }) { ink -> arrow(ink, back = true) }
        GlyphKey("redo", canRedo, { viewModel.redo() }) { ink -> arrow(ink, back = false) }
    }
}

/** How far a drag goes for a beat a minute, in pixels. */
private const val BPM_PX = 14f

/** A word to touch: tapped to act, held for [actions] where it has any. */
@Composable
private fun FullKey(
    word: String,
    modifier: Modifier,
    ink: Color = Panel.Ink,
    fill: Color? = null,
    description: String = word,
    chosen: Boolean = false,
    actions: () -> List<RingAction> = { emptyList() },
    onTap: () -> Unit
) {
    val haptics = LocalHapticFeedback.current
    Box(
        modifier.padding(2.dp).let { if (fill != null) it.background(fill) else it }
            .semantics { contentDescription = description; if (chosen) selected = true }
            .panelPress(key = word, actions = actions, onTap = {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove); onTap()
            }),
        contentAlignment = Alignment.Center
    ) {
        Text(word, style = Panel.Word.copy(color = ink), maxLines = 1, overflow = TextOverflow.Clip)
    }
}

/**
 * Fill, for as long as it is held: on when the finger lands, off when it lifts, as a drum machine's
 * fill key plays. Filled in the track's colour while it sounds.
 */
@Composable
private fun FillKey(on: Boolean, hue: Color, modifier: Modifier, onHold: (Boolean) -> Unit) {
    val haptics = LocalHapticFeedback.current
    val latest by rememberUpdatedState(onHold)
    var held by remember { mutableStateOf(false) }
    Box(
        modifier.padding(2.dp).background(if (on || held) hue else Panel.Ground)
            .semantics { contentDescription = "fill"; selected = on }
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown().consume()
                    held = true
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    latest(true)
                    waitForUpOrCancellation()
                    held = false
                    latest(false)
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Text("fill", style = Panel.Word.copy(color = if (on || held) Panel.Ground else Panel.Ink))
    }
}

/**
 * The ring's corner key: four corners pointing out to fill the screen, in to give the frame back.
 * One picture, one meaning.
 */
@Composable
internal fun FullRingKey(full: Boolean, hue: Color, modifier: Modifier, onToggle: () -> Unit) {
    val description = stringResource(if (full) R.string.full_close else R.string.full_open)
    Box(
        modifier.padding(4.dp).size(48.dp)
            .semantics { contentDescription = description; selected = full }
            .panelPress(key = "full", actions = { emptyList() }, onTap = onToggle),
        contentAlignment = Alignment.Center
    ) {
        Canvas(Modifier.size(20.dp)) {
            val w = size.width
            val arm = w * 0.32f
            val hair = 1.5.dp.toPx()
            // Each corner: an L whose point is out at the corner (open) or in toward the centre (close).
            for ((cx, cy) in listOf(0f to 0f, w to 0f, 0f to w, w to w)) {
                val sx = if (cx == 0f) 1f else -1f
                val sy = if (cy == 0f) 1f else -1f
                val corner = if (full) Offset(cx + sx * arm, cy + sy * arm) else Offset(cx, cy)
                val dx = if (full) -sx * arm else sx * arm
                val dy = if (full) -sy * arm else sy * arm
                drawLine(hue, corner, Offset(corner.x + dx, corner.y), hair)
                drawLine(hue, corner, Offset(corner.x, corner.y + dy), hair)
            }
        }
    }
}
