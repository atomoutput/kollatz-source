package com.atomoutput.kollatz.ui.panel

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import com.atomoutput.kollatz.R
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.atomoutput.kollatz.data.ConditionActionType
import com.atomoutput.kollatz.logic.PatternSource
import com.atomoutput.kollatz.viewmodel.SequencerViewModel
import kotlinx.coroutines.launch

/**
 * A key that holds while a finger is on it and lets go when it lifts: solo and fill on the pads.
 * Drawn as a field while held. It takes only its own finger, so the other hand taps pads.
 */
@Composable
private fun MomentaryKey(word: String, held: Boolean, modifier: Modifier, onHeld: (Boolean) -> Unit) {
    val latest by rememberUpdatedState(onHeld)
    Box(
        modifier.background(if (held) Panel.Ink else Panel.Ground)
            .semantics { contentDescription = word; stateDescription = if (held) "held" else "" }
            .pointerInput(word) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    latest(true)
                    while (true) {
                        val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) break
                    }
                    latest(false)
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Canvas(Modifier.fillMaxSize()) { if (!held) drawRect(Panel.Hairline, style = Stroke(1.dp.toPx())) }
        Text(word, style = Panel.Word.copy(color = if (held) Panel.Ground else Panel.Ink))
    }
}

/** A switch that stays where it is put: filled while on, in [on]'s colour. */
@Composable
private fun LatchKey(word: String, on: Boolean, colour: androidx.compose.ui.graphics.Color, modifier: Modifier, onToggle: () -> Unit) {
    Box(
        modifier.background(if (on) colour else Panel.Ground)
            .semantics { contentDescription = word; stateDescription = if (on) "on" else "off" }
            .panelPress(key = word, actions = { emptyList() }, onTap = onToggle),
        contentAlignment = Alignment.Center
    ) {
        Canvas(Modifier.fillMaxSize()) { if (!on) drawRect(Panel.Hairline, style = Stroke(1.dp.toPx())) }
        Text(word, style = Panel.Word.copy(color = if (on) Panel.Ground else Panel.Ink))
    }
}

/**
 * Eight pads, one per track: its number, its hits as bars, filled with its colour while it sounds.
 * Tap to mute. Hold solo or fill above them with one hand and tap pads with the other to solo them
 * or to fill them. With hit on, a pad strikes its track as the finger lands; with rec on too, a
 * strike into a running loop is written on the nearest step.
 */
@Composable
internal fun PadsDisplay(viewModel: SequencerViewModel, side: Dp, focused: Int) {
    val patch by viewModel.patch.collectAsState()
    val playing by viewModel.isPlaying.collectAsState()
    val bank by viewModel.panel.trackBank.collectAsState()
    var solo by remember { mutableStateOf(false) }
    var fill by remember { mutableStateOf(false) }
    // Hit: the pads strike their tracks instead of muting them. Rec: strikes are written into the
    // running loop (and notes from a MIDI keyboard into the chosen track, the same switch).
    var strike by remember { mutableStateOf(false) }
    val recording by viewModel.recordArmed.collectAsState()
    val haptics = LocalHapticFeedback.current
    val count = patch.tracks.size
    val first = if (count > 8) bank.coerceIn(0, 1) * 8 else 0
    val shown = (first until minOf(count, first + 8)).toList()
    Column(Modifier.size(side).background(Panel.Ground).padding(8.dp)) {
        Row(Modifier.fillMaxWidth().height(48.dp)) {
            MomentaryKey("solo", solo, Modifier.weight(1f).fillMaxHeight().padding(2.dp)) { solo = it }
            MomentaryKey("fill", fill, Modifier.weight(1f).fillMaxHeight().padding(2.dp)) { fill = it }
            LatchKey("hit", strike || recording, Panel.Ink, Modifier.weight(1f).fillMaxHeight().padding(2.dp)) {
                strike = !(strike || recording)
                if (!strike) viewModel.setRecordArmed(false)
            }
            LatchKey("rec", recording, Panel.Signal, Modifier.weight(1f).fillMaxHeight().padding(2.dp)) {
                viewModel.setRecordArmed(!recording)
                if (!recording) strike = true
            }
        }
        for (row in 0 until 4) Row(Modifier.fillMaxWidth().weight(1f)) {
            for (col in 0 until 2) {
                val i = shown.getOrNull(row * 2 + col)
                if (i == null) { Box(Modifier.weight(1f)); continue }
                val t = patch.tracks[i]
                val hue = Panel.track(i)
                val current by viewModel.currentStepForTrack(i).collectAsState()
                val steps = t.steps.take(t.stepCount)
                val sounding = playing && !t.mute && steps.getOrNull(current)?.isActive == true
                var struck by remember(i) { mutableStateOf(false) }
                val playsPads = (strike || recording) && !solo && !fill
                Box(
                    Modifier.weight(1f).fillMaxSize().padding(2.dp)
                        .background(if (sounding || struck) hue else Panel.Ground)
                        .semantics { contentDescription = "pad ${i + 1}" }
                        .then(if (playsPads) Modifier.pointerInput(i) {
                            // Struck as the finger lands, not as it lifts: a drum is played on the way down.
                            awaitEachGesture {
                                val down = awaitFirstDown()
                                struck = true
                                // Where the finger lands is how hard: the top of the pad is loudest.
                                val height = size.height.toFloat().coerceAtLeast(1f)
                                val velocity = (127f - (down.position.y / height).coerceIn(0f, 1f) * (127f - PAD_SOFTEST)).toInt()
                                viewModel.strikePad(i, velocity)
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                while (true) {
                                    val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                                    if (!change.pressed) break
                                }
                                struck = false
                            }
                        } else Modifier.panelPress(key = i, actions = { emptyList() }, onTap = {
                            when {
                                solo -> viewModel.toggleSolo(i)
                                fill -> viewModel.togglePerTrackFill(i)
                                else -> viewModel.toggleMute(i)
                            }
                        }))
                ) {
                    val ink = if (sounding || struck) Panel.Ground else if (t.mute) Panel.Secondary else hue
                    Canvas(Modifier.fillMaxSize()) {
                        if (i == focused) drawRect(Panel.Ink, style = Stroke(2.dp.toPx()))
                        else drawRect(Panel.Hairline, style = Stroke(1.dp.toPx()))
                        val n = steps.size.coerceAtLeast(1)
                        val w = (size.width - 16.dp.toPx()) / n
                        val h = size.height * 0.28f
                        for (k in steps.indices) if (steps[k].isActive) {
                            drawRect(ink, Offset(8.dp.toPx() + k * w, size.height - h - 8.dp.toPx()), Size((w * 0.5f).coerceAtLeast(1f), h))
                        }
                    }
                    Text("%02d".format(i + 1), style = Panel.Large.copy(color = ink,
                        textDecoration = if (t.mute) TextDecoration.LineThrough else null), modifier = Modifier.padding(8.dp))
                    if (t.solo || t.perTrackFillActive) Text(listOfNotNull("s".takeIf { t.solo }, "f".takeIf { t.perTrackFillActive }).joinToString(" "),
                        style = Panel.Word.copy(color = ink), modifier = Modifier.align(Alignment.TopEnd).padding(8.dp))
                }
            }
        }
    }
}

/**
 * Sixteen scenes of the chosen bank, four by four: each its name and its tracks in miniature.
 * Tap one to launch it; a playing scene is outlined white. Hold one to launch, rename or delete
 * it, or to move it a place earlier or later.
 */
@Composable
internal fun ScenesDisplay(viewModel: SequencerViewModel, side: Dp) {
    val scenes by viewModel.clipScenesFlow.collectAsState()
    val active by viewModel.activeClips.collectAsState()
    val bank by viewModel.panel.sceneBank.collectAsState()
    val queued by viewModel.queuedScene.collectAsState()
    val patch by viewModel.patch.collectAsState()
    val chainOn by viewModel.chainOn.collectAsState()
    val chainAt by viewModel.chainAt.collectAsState()
    val measurer = rememberTextMeasurer()
    var renaming by remember { mutableStateOf<com.atomoutput.kollatz.data.ClipScene?>(null) }
    renaming?.let { scene ->
        NameDialog(stringResource(R.string.frame_name_scene), scene.name, limit = 16,
            onDone = { viewModel.renameClipScene(scene.id, it); renaming = null },
            onDismiss = { renaming = null })
    }
    Column(Modifier.size(side).background(Panel.Ground).padding(8.dp)) {
        for (row in 0 until 4) Row(Modifier.fillMaxWidth().weight(1f)) {
            for (col in 0 until 4) {
                val k = bank * 16 + row * 4 + col
                val scene = scenes.getOrNull(k)
                val on = scene != null && active.values.any { it == scene.id }
                val waiting = scene != null && scene.id == queued
                // Where this scene stands in the chain, counted from one; the place playing is ringed.
                val places = if (scene == null) emptyList() else patch.sceneChain.indices.filter { patch.sceneChain[it] == scene.id }
                Box(
                    Modifier.weight(1f).fillMaxSize().padding(3.dp)
                        .semantics { contentDescription = scene?.name ?: "empty" }
                        .panelPress(key = k, onTap = { scene?.let { viewModel.launchScene(it.id) } }, actions = {
                            if (scene == null) emptyList() else listOfNotNull(
                                RingAction("now") { viewModel.loadClipScene(scene.id) },
                                RingAction("chain") { viewModel.appendToChain(scene.id) },
                                RingAction("rename") { renaming = scene },
                                if (k > 0) RingAction("earlier") { viewModel.moveClipScene(k, k - 1) } else null,
                                if (k < scenes.size - 1) RingAction("later") { viewModel.moveClipScene(k, k + 1) } else null,
                                RingAction("delete", destructive = true) { viewModel.deleteClipScene(scene.id) }
                            )
                        })
                ) {
                    Canvas(Modifier.fillMaxSize()) {
                        drawRect(if (on) Panel.Ink else Panel.Hairline, style = Stroke((if (on) 2 else 1).dp.toPx()))
                        // Waiting for the bar line: a white corner, filled in when it lands.
                        if (waiting) drawRect(Panel.Ink, Offset(0f, 0f), Size(10.dp.toPx(), 10.dp.toPx()))
                        if (places.isNotEmpty()) {
                            val word = places.joinToString(" ") { (it + 1).toString() }
                            val playingHere = chainOn && chainAt in places
                            val mark = measurer.measure(word, Panel.Small.copy(color = if (playingHere) Panel.Ground else Panel.Ink))
                            val at = Offset(size.width - mark.size.width - 6.dp.toPx(), 3.dp.toPx())
                            if (playingHere) drawRect(Panel.Ink, at - Offset(3.dp.toPx(), 0f), Size(mark.size.width + 6.dp.toPx(), mark.size.height.toFloat()))
                            drawText(mark, topLeft = at)
                        }
                        if (scene == null) {
                            drawCircle(Panel.Hairline, 1.5.dp.toPx(), center)
                            return@Canvas
                        }
                        val clips = scene.trackClips.sortedBy { it.trackIdx }
                        val rowH = (size.height - 22.dp.toPx()) / clips.size.coerceAtLeast(1)
                        clips.forEachIndexed { r, clip ->
                            val n = clip.stepCount.coerceAtLeast(1)
                            val w = (size.width - 8.dp.toPx()) / n
                            for (s in 0 until n) if (clip.steps.getOrNull(s)?.isActive == true) {
                                drawRect(Panel.track(clip.trackIdx), Offset(4.dp.toPx() + s * w, 4.dp.toPx() + r * rowH),
                                    Size((w * 0.6f).coerceAtLeast(1f), (rowH * 0.6f).coerceAtLeast(1f)))
                            }
                        }
                        val name = measurer.measure(scene.name.lowercase(), Panel.Small.copy(color = if (on) Panel.Ink else Panel.Secondary),
                            maxLines = 1, overflow = TextOverflow.Ellipsis, constraints = androidx.compose.ui.unit.Constraints(maxWidth = (size.width - 8.dp.toPx()).toInt().coerceAtLeast(1)))
                        drawText(name, topLeft = Offset(4.dp.toPx(), size.height - name.size.height - 3.dp.toPx()))
                    }
                }
            }
        }
    }
}

/**
 * The XY pad, the whole display: drag the dot and each CC mapping moves with it, leaving a short
 * trail. Let go and, unless frozen, it springs back to the middle, the CCs gliding with it, and
 * every mapping is sent its centre, as the old pad did. The mappings are listed along the foot,
 * the one the bank edits in ink.
 */
@Composable
internal fun XyDisplay(viewModel: SequencerViewModel, side: Dp, focused: Int) {
    val pad by viewModel.vectorPadFlow.collectAsState()
    val chosen by viewModel.panel.mapping.collectAsState()
    val latestPad by rememberUpdatedState(pad)
    val scope = rememberCoroutineScope()
    val x = remember { Animatable(0.5f) }
    val y = remember { Animatable(0.5f) }
    val trail = remember { mutableStateListOf<Offset>() }
    val measurer = rememberTextMeasurer()
    val hue = Panel.track(focused)
    Box(
        Modifier.size(side).background(Panel.Ground)
            .semantics { contentDescription = "xy"; stateDescription = "%02d·%02d".format((x.value * 100).toInt(), (y.value * 100).toInt()) }
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    fun move(p: Offset) {
                        val nx = (p.x / size.width).coerceIn(0f, 1f)
                        val ny = (p.y / size.height).coerceIn(0f, 1f)
                        scope.launch { x.snapTo(nx); y.snapTo(ny) }
                        trail.add(Offset(nx, ny)); while (trail.size > 24) trail.removeAt(0)
                        viewModel.onVectorPadMove(nx, ny)
                    }
                    move(down.position)
                    while (true) {
                        val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) break
                        change.consume()
                        move(change.position)
                    }
                    viewModel.onVectorPadRelease()
                    trail.clear()
                    if (!latestPad.frozen) scope.launch {
                        launch { x.animateTo(0.5f, spring(dampingRatio = 0.5f, stiffness = 200f)) }
                        launch { y.animateTo(0.5f, spring(dampingRatio = 0.5f, stiffness = 200f)) }
                        launch {
                            snapshotFlow { x.value to y.value }.collect { (ax, ay) ->
                                if (x.isRunning || y.isRunning) viewModel.onVectorPadMove(ax, ay)
                            }
                        }
                        snapshotFlow { x.isRunning || y.isRunning }.collect { running ->
                            if (!running) { viewModel.vectorSafeGeneric(); return@collect }
                        }
                    }
                }
            }
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val hair = 1.dp.toPx()
            drawRect(Panel.Hairline, style = Stroke(hair))
            drawLine(Panel.Hairline, Offset(size.width / 2, 0f), Offset(size.width / 2, size.height), hair)
            drawLine(Panel.Hairline, Offset(0f, size.height / 2), Offset(size.width, size.height / 2), hair)
            for ((k, p) in trail.withIndex()) {
                drawCircle(hue.copy(alpha = 1f), hair * (1f + 2f * k / trail.size.coerceAtLeast(1)), Offset(p.x * size.width, p.y * size.height))
            }
            drawCircle(Panel.Ink, 8.dp.toPx(), Offset(x.value * size.width, y.value * size.height), style = Stroke(2 * hair))
            var left = 8.dp.toPx()
            for ((i, m) in pad.ccMappings.withIndex()) {
                val label = measurer.measure("cc%03d".format(m.ccNumber),
                    Panel.Small.copy(color = if (i == chosen) Panel.Ink else Panel.Secondary))
                if (left + label.size.width > size.width - 8.dp.toPx()) break
                drawText(label, topLeft = Offset(left, size.height - label.size.height - 8.dp.toPx()))
                left += label.size.width + 12.dp.toPx()
            }
        }
    }
}

/** Every track's role and engine, in its colour, and a bar while it sounds: the generators together. */
@Composable
internal fun GenDisplay(viewModel: SequencerViewModel, side: Dp) {
    val patch by viewModel.patch.collectAsState()
    val playing by viewModel.isPlaying.collectAsState()
    val count = patch.tracks.size
    Column(Modifier.size(side).background(Panel.Ground).padding(12.dp)) {
        Text("%d".format(patch.compositionSeed), style = Panel.Small, modifier = Modifier.padding(bottom = 8.dp))
        for (i in 0 until count.coerceAtMost(16)) {
            val t = patch.tracks[i]
            val c = t.compositionConfig
            val current by viewModel.currentStepForTrack(i).collectAsState()
            val sounding = playing && t.steps.getOrNull(current)?.isActive == true
            Row(Modifier.fillMaxWidth().weight(1f), verticalAlignment = Alignment.CenterVertically) {
                Text("%02d".format(i + 1), style = Panel.Number.copy(color = Panel.track(i)), modifier = Modifier.width(40.dp))
                Text(c.role.name.lowercase(), style = Panel.Word.copy(color = Panel.Ink), modifier = Modifier.weight(1f))
                Text(if (PatternSource.of(t) == PatternSource.ENGINE) c.engine.name.lowercase() else PatternSource.of(t).label.lowercase(),
                    style = Panel.Word, modifier = Modifier.weight(1f))
                Box(Modifier.size(24.dp, 4.dp).background(if (sounding) Panel.track(i) else Panel.Hairline))
            }
        }
    }
}

/**
 * The project's rules, eight to a page: each one's number, whether it plays, when and what. Tap
 * one to edit it in the bank; the last row adds one. Hold one to delete it.
 */
@Composable
internal fun RulesDisplay(viewModel: SequencerViewModel, side: Dp) {
    val patch by viewModel.patch.collectAsState()
    val selected by viewModel.panel.rule.collectAsState()
    val rules = patch.conditionalRules
    val page = (selected / 8).coerceAtLeast(0)
    Column(Modifier.size(side).background(Panel.Ground).padding(8.dp)) {
        for (row in 0 until 8) {
            val k = page * 8 + row
            val rule = rules.getOrNull(k)
            Box(
                Modifier.fillMaxWidth().weight(1f).padding(2.dp)
                    .background(if (k == selected && rule != null) Panel.Ink else Panel.Ground)
                    .semantics { contentDescription = "rule ${k + 1}" }
                    .panelPress(key = k, onTap = {
                        if (rule != null) viewModel.panel.setRule(k)
                        else if (k == rules.size) { viewModel.addConditionalRule(); viewModel.panel.setRule(k) }
                    }, actions = {
                        if (rule == null) emptyList() else listOf(RingAction("delete", destructive = true) {
                            viewModel.removeConditionalRule(rule.id); viewModel.panel.setRule((k - 1).coerceAtLeast(0))
                        })
                    }),
                contentAlignment = Alignment.CenterStart
            ) {
                val ink = if (k == selected && rule != null) Panel.Ground else Panel.Ink
                when {
                    rule != null -> Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("%02d".format(k + 1), style = Panel.Number.copy(color = ink), modifier = Modifier.width(40.dp).padding(start = 6.dp))
                        Text(rule.triggerType.label.lowercase() + " " + rule.triggerValue, style = Panel.Word.copy(color = if (rule.enabled) ink else Panel.Secondary),
                            modifier = Modifier.weight(1f))
                        Text(rule.actionType.label.lowercase() + if (rule.actionType == ConditionActionType.SHIFT_SCALE || rule.actionType == ConditionActionType.LOAD_SNAPSHOT) "" else " %02d".format(rule.actionTrackIndex + 1),
                            style = Panel.Word.copy(color = if (rule.enabled) ink else Panel.Secondary), modifier = Modifier.weight(1f))
                    }
                    k == rules.size && k < 64 -> Text("+", style = Panel.Large.copy(color = Panel.Secondary), modifier = Modifier.padding(start = 8.dp))
                    else -> Unit
                }
            }
        }
    }
}

/** The velocity a pad plays at its very bottom; its top plays 127. */
private const val PAD_SOFTEST = 40f
