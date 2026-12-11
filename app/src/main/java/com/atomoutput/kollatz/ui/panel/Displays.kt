package com.atomoutput.kollatz.ui.panel

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import com.atomoutput.kollatz.R
import com.atomoutput.kollatz.data.SequencerStep
import com.atomoutput.kollatz.data.TriggerLaneType
import com.atomoutput.kollatz.engine.LoopClock
import com.atomoutput.kollatz.logic.CircularSequencer
import com.atomoutput.kollatz.logic.TriggerLanes
import com.atomoutput.kollatz.viewmodel.SequencerViewModel
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * A lane on the ring: the lanes page's display. The outer ring is the lane, one wedge per lane
 * step, each as long as its value; the track's own steps sit inside it as a thin ring, so the
 * two can be lined up by eye. A tap or a stroke sets values from the radius; a stroke from the
 * off band puts them back to the middle; holding a step opens its actions. Nothing is switched on
 * or off: every lane step has a value.
 */
@Composable
internal fun LaneDisplay(viewModel: SequencerViewModel, side: Dp, focused: Int, laneIndex: Int) {
    val tracks by viewModel.tracksFlow.collectAsState()
    val track = tracks.getOrNull(focused) ?: return
    val lane = track.modulationLanes.getOrNull(laneIndex) ?: return
    val clipboard = remember { mutableStateOf<Int?>(null) }
    fun set(step: Int, v: Int) = viewModel.paintLaneSteps(focused, laneIndex, System.nanoTime(), mapOf(step to v))
    StepValueRing(viewModel, side, focused,
        count = lane.stepCount.coerceIn(1, 64), binary = false,
        value = { lane.steps.getOrNull(it)?.value ?: 64 },
        clock = { viewModel.laneClock(focused, lane.id) },
        description = "lane ${laneIndex + 1}", word = lane.targetDisplayName.lowercase(),
        paint = { id, values -> viewModel.paintLaneSteps(focused, laneIndex, id, values) },
        actions = { step ->
            listOfNotNull(
                RingAction("middle") { set(step, 64) },
                RingAction("top") { set(step, 127) },
                RingAction("bottom") { set(step, 0) },
                RingAction("copy") { clipboard.value = lane.steps.getOrNull(step)?.value },
                clipboard.value?.let { v -> RingAction("paste") { set(step, v) } }
            )
        })
}

/**
 * A trigger lane on the ring: the trigs page's display, drawn as a lane is. Skip, accent and
 * slide are on or off per step: a tap flips one, a stroke turns steps on, a stroke from the off
 * band turns them off. Gate is a length per step, set from the radius as a lane's value is.
 * Painting a lane the track does not have makes it; until then gate shows, in grey, the steps'
 * own gates, which a new gate lane starts from. Holding a step fills an on/off lane every
 * second, third or fourth step from it, or inverts it; on gate it offers what a lane step does.
 */
@Composable
internal fun TrigDisplay(viewModel: SequencerViewModel, side: Dp, focused: Int, type: TriggerLaneType) {
    val tracks by viewModel.tracksFlow.collectAsState()
    val track = tracks.getOrNull(focused) ?: return
    val lane = TriggerLanes.of(track, type)
    val binary = TriggerLanes.binary(type)
    val clipboard = remember(type) { mutableStateOf<Int?>(null) }
    fun paint(values: Map<Int, Int>) = viewModel.paintTriggerLaneSteps(focused, type, System.nanoTime(), values)
    StepValueRing(viewModel, side, focused,
        count = TriggerLanes.length(track, type), binary = binary,
        value = { TriggerLanes.valueAt(track, type, it) },
        clock = { if (lane == null) null else viewModel.trigClock(focused, type) },
        description = "trig ${type.name.lowercase()}", word = type.name.lowercase(),
        faint = lane == null,
        paint = { id, values -> viewModel.paintTriggerLaneSteps(focused, type, id, values) },
        actions = { step ->
            if (binary) listOf(2, 3, 4).map { n -> RingAction("÷$n") { paint(TriggerLanes.every(track, type, step, n)) } } +
                RingAction("invert") { paint(TriggerLanes.inverted(track, type)) }
            else listOfNotNull(
                RingAction("middle") { paint(mapOf(step to TriggerLanes.NEUTRAL)) },
                RingAction("top") { paint(mapOf(step to 127)) },
                RingAction("bottom") { paint(mapOf(step to 0)) },
                RingAction("copy") { clipboard.value = TriggerLanes.valueAt(track, type, step) },
                clipboard.value?.let { v -> RingAction("paste") { paint(mapOf(step to v)) } }
            )
        })
}

/**
 * One value per step, 0 to 127, on the ring: what the lanes and trigs pages draw. The outer ring
 * holds [count] wedges, each as deep as its value, or, where [binary], full where on and empty
 * where off. The track's own steps sit in a thin grey ring inside, to line the two up by eye.
 *
 * A tap sets a step from its radius, or flips it where [binary]; a stroke paints from the radius,
 * or on where [binary]; a stroke from the off band puts values back to the middle, or off. Holding
 * still opens [actions] for the step under the finger. [faint] draws the wedges' ruling in grey,
 * for a lane that does not exist yet.
 */
@Composable
private fun StepValueRing(
    viewModel: SequencerViewModel, side: Dp, focused: Int,
    count: Int, binary: Boolean, value: (Int) -> Int, clock: () -> LoopClock?,
    description: String, word: String, faint: Boolean = false,
    paint: (stroke: Long, values: Map<Int, Int>) -> Unit,
    actions: (step: Int) -> List<RingAction>
) {
    val haptics = LocalHapticFeedback.current
    val tracks by viewModel.tracksFlow.collectAsState()
    val playing by viewModel.isPlaying.collectAsState()
    val track = tracks.getOrNull(focused) ?: return
    val hue = Panel.track(focused)
    val latestCount by rememberUpdatedState(count)
    val latestBinary by rememberUpdatedState(binary)
    val latestValue by rememberUpdatedState(value)
    val latestPaint by rememberUpdatedState(paint)
    val latestActions by rememberUpdatedState(actions)
    val latestClock by rememberUpdatedState(clock)
    val host = LocalActionRing.current
    val holder = remember { LaneCoords() }

    // ---- motion, as the step ring moves: see RingMotion ----
    val animator = remember { RingAnimator() }
    val labels = rememberLabelCache()
    val painted = remember { mutableIntStateOf(-1) }
    val n = count.coerceIn(1, RingAnimator.STEPS)
    val targets = FloatArray(RingAnimator.STEPS) { i -> if (binary) 1f else value(i).coerceIn(0, 127) / 127f }
    val on = BooleanArray(RingAnimator.STEPS) { i -> i < n && (!binary || value(i) >= 64) }
    SideEffect {
        animator.playing = playing
        animator.counts = IntArray(tracks.size) { tracks[it].stepCount }
        animator.clockOf = { viewModel.trackClock(it) }
        animator.hitOf = { viewModel.trackHit(it) }
        animator.laneClock = { latestClock() }
        // A lane's value is applied at every step it passes; an on/off lane only lights where on.
        animator.laneLights = { i -> !latestBinary || latestValue(i) >= 64 }
        animator.retarget(description to focused, n, targets, on, -1)
    }
    LaunchedEffect(animator) { animator.run() }
    val touchKind = animator.touchKind
    val centre: String? = when {
        touchKind == RingTouch.Stroke.ERASE -> if (binary) "off" else "64"
        animator.dragging && painted.intValue in 0 until n -> {
            val v = value(painted.intValue)
            if (binary) (if (v >= 64) "on" else "off") else v.toString()
        }
        else -> null
    }
    val hueLarge = remember(hue) { Panel.Large.copy(color = hue) }
    val inkLarge = remember { Panel.Large.copy(color = Panel.Ink) }
    val inkWord = remember { Panel.Word.copy(color = Panel.Ink) }
    val greyWord = remember { Panel.Word.copy(color = Panel.Secondary) }

    Box(Modifier.size(side).background(Panel.Ground)) {
        Canvas(
            Modifier.fillMaxSize()
                .semantics { contentDescription = description; stateDescription = word }
                .onGloballyPositioned { holder.coords = it }
                .pointerInput(focused, description, side) {
                    val outer = size.width / 2f - 22.dp.toPx()
                    val rings = laneRings(outer)
                    val center = Offset(size.width / 2f, size.height / 2f)
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val r = hypot(down.position.x - center.x, down.position.y - center.y)
                        val stroke = RingTouch.classify(r, rings, 22.dp.toPx(), active = true, velocityLayer = false, manual = true)
                        if (stroke == RingTouch.Stroke.NONE) return@awaitEachGesture
                        animator.touch(stroke, r)
                        try {
                            val loop = latestCount
                            val id = System.nanoTime()
                            val erase = stroke == RingTouch.Stroke.ERASE
                            fun at(p: Offset): Pair<Int, Float> = CircularSequencer.stepAt(p.x - center.x, p.y - center.y, loop) to
                                rings.focused.fraction(hypot(p.x - center.x, p.y - center.y))
                            var previous = at(down.position)
                            fun paintTo(p: Offset) {
                                animator.drag(hypot(p.x - center.x, p.y - center.y))
                                val next = at(p)
                                val run = CircularSequencer.stroke(previous.first, next.first, previous.second, next.second, loop)
                                previous = next
                                painted.intValue = next.first
                                latestPaint(id, run.mapValues { (_, f) ->
                                    when {
                                        latestBinary -> if (erase) 0 else 127
                                        erase -> 64
                                        else -> (f * 127).roundToInt()
                                    }
                                })
                            }
                            var moved: Offset? = null
                            val outcome = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                                firstMove(down.id, down.position, viewConfiguration.touchSlop, draggable = true) { moved = it }
                            } ?: HELD
                            when (outcome) {
                                // A tap sets the one step from its radius, or flips it.
                                LIFTED -> {
                                    val step = at(down.position).first
                                    if (latestBinary && !erase) latestPaint(id, mapOf(step to if (latestValue(step) >= 64) 0 else 127))
                                    else paintTo(down.position)
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                                DRAGGED -> {
                                    paintTo(down.position)
                                    moved?.let(::paintTo)
                                    drag(down.id) { change -> change.consume(); paintTo(change.position) }
                                }
                                // Held still: that step's actions, chosen with the same finger.
                                HELD -> {
                                    animator.release()
                                    val step = at(down.position).first
                                    val coords = holder.coords ?: return@awaitEachGesture
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    host.open(coords, down.position, latestActions(step))
                                    while (true) {
                                        val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id }
                                        if (change == null) { host.cancel(); break }
                                        change.consume()
                                        if (!change.pressed) { host.release(); break }
                                        host.move(coords, change.position, 24.dp.toPx())
                                    }
                                }
                                else -> Unit
                            }
                        } finally {
                            animator.release()
                        }
                    }
                }
        ) {
            val frameNow = animator.frame.longValue
            val outer = size.width / 2f - 22.dp.toPx()
            val rings = laneRings(outer)
            val edit = rings.focused
            val c = center
            val hair = 1.dp.toPx()
            val slotsShown = animator.slotsShown.coerceAtLeast(1f)
            val sweep = 360f / slotsShown
            val drawn = minOf(RingAnimator.STEPS, maxOf(n, kotlin.math.ceil(slotsShown).toInt()))
            val headAlpha = animator.headAlpha(frameNow)
            ringCircle(c, Panel.Hairline, edit.outer, hair)
            ringCircle(c, Panel.Hairline, edit.inner, hair)
            for (i in 0 until drawn) {
                if (i * sweep >= 359.9f) break
                if (i >= n) continue
                ringRadial(c, -90f + i * sweep, edit.inner, edit.outer, Panel.Hairline, hair)
                if (i % 4 == 0) ringRadial(c, -90f + i * sweep, edit.outer, edit.outer + 5.dp.toPx(), Panel.Secondary, hair)
                else ringRadial(c, -90f + i * sweep, edit.outer, edit.outer + 2.5.dp.toPx(), Panel.Hairline, hair)
            }
            val laneStep = if (playing) animator.lane.step else -1
            if (laneStep in 0 until n) {
                ringArc(c, Panel.Ink.copy(alpha = 0.09f), -90f + laneStep * sweep + 0.6f, sweep - 1.2f, (edit.inner + edit.outer) / 2, edit.width)
            }
            for (i in 0 until drawn) {
                if (i * sweep >= 359.9f) break
                val d = animator.depth[i]
                if (d <= 0.004f) continue
                val active = animator.active[i]
                val px = edit.width * (if (active) d.coerceIn(0.03f, 1f) else d)
                val base = when {
                    !active && animator.removed[i] -> Panel.Signal
                    !active -> Panel.Secondary
                    faint -> Panel.Secondary
                    else -> hue
                }
                val f = animator.flash(RingAnimator.LANE, i, frameNow)
                ringArc(c, if (f > 0f) lerp(base, Panel.Ink, f) else base, -90f + (i + animator.rotation) * sweep + 0.6f, sweep - 1.2f, edit.inner + px / 2, px)
            }
            for (i in 0 until n) {
                if (n > 16 && i % 4 != 0) continue
                centredText(labels.get(STEP_NUMBERS[i], Panel.Small), polar(c, -90f + (i + 0.5f) * sweep, edit.outer + 12.dp.toPx()),
                    if (i == laneStep) Panel.Ink else Color.Unspecified)
            }
            // The middle, where an erasing stroke puts a value back.
            if (!binary) ringCircle(c, Panel.Hairline, edit.inner + edit.width * 64f / 127f, hair * 0.6f)
            val head = animator.head(RingAnimator.LANE, frameNow)
            if (head >= 0f) {
                scanner(c, -90f + head * sweep, if (playing) animator.lane.direction else 0, minOf(sweep * 0.9f, 28f),
                    edit.inner, edit.outer, 3.dp.toPx(), 1.5.dp.toPx(), headAlpha)
            }
            if (touchKind == RingTouch.Stroke.ADD || touchKind == RingTouch.Stroke.EDIT) {
                if (!binary) ringCircle(c, Panel.Ink.copy(alpha = 0.55f), animator.touchRadius.coerceIn(edit.inner, edit.outer), hair)
            }
            // The track's own steps in the band inside, in grey: to line the lane up with what it acts on.
            rings.others.firstOrNull()?.let { band ->
                val mid = (band.inner + band.outer) / 2
                val s = 360f / track.stepCount.coerceAtLeast(1)
                ringCircle(c, Panel.Hairline, mid, hair * 0.6f)
                for (i in 0 until track.stepCount) {
                    if (track.steps.getOrNull(i)?.isActive != true) continue
                    val f = animator.flash(focused, i, frameNow)
                    arc(c, if (f > 0f) lerp(Panel.Secondary, Panel.Ink, f) else Panel.Secondary, -90f + i * s + 1f, s - 2f, mid, band.width)
                }
                val h = animator.head(focused, frameNow)
                if (h >= 0f) ringRadial(c, -90f + h * s, band.inner - hair, band.outer + hair, Panel.Ink.copy(alpha = headAlpha), hair * 1.5f)
            }
            val dotted = (rings.offBand.start + rings.offBand.endInclusive) / 2
            offBandDots(c, dotted, if (touchKind == RingTouch.Stroke.ERASE) Panel.Signal else Panel.Hairline, hair * 1.8f)
            if (centre != null) {
                val big = labels.get(centre, inkLarge)
                centredText(big, c - Offset(0f, big.size.height / 2f), if (touchKind == RingTouch.Stroke.ERASE) Panel.Signal else Color.Unspecified)
                val target = labels.get(word, greyWord)
                centredText(target, c + Offset(0f, 2.dp.toPx() + target.size.height / 2f))
            } else {
                val number = labels.get(STEP_NUMBERS[focused], hueLarge)
                centredText(number, c - Offset(0f, number.size.height / 2f))
                val target = labels.get(word, if (faint) greyWord else inkWord)
                centredText(target, c + Offset(0f, 2.dp.toPx() + target.size.height / 2f))
            }
        }
    }
}

/**
 * A round of breeding: the vary page's display while offspring exist. Four rings, gentlest at the
 * top left, each the selected track as that offspring would play it, with how much of it changed.
 * Tap one to hear it, from the next bar line while playing; hold one to keep it, or go back to
 * the parent.
 */
@Composable
internal fun VaryDisplay(viewModel: SequencerViewModel, side: Dp, focused: Int) {
    val breed by viewModel.breed.collectAsState()
    val hue = Panel.track(focused)
    val measurer = rememberTextMeasurer()
    Column(Modifier.size(side).background(Panel.Ground).padding(8.dp)) {
        for (row in 0 until 2) Row(Modifier.fillMaxWidth().weight(1f)) {
            for (col in 0 until 2) {
                val i = row * 2 + col
                val kid = breed.offspring.getOrNull(i)
                val steps: List<SequencerStep> = kid?.tracks?.getOrNull(focused)?.let { it.steps.take(it.stepCount) } ?: emptyList()
                val hearing = breed.auditioning == i
                val waiting = breed.pending == i
                val changed = kid?.let { stringResource(R.string.frame_offspring_changed, it.difference) }.orEmpty()
                Box(
                    Modifier.weight(1f).fillMaxSize().padding(4.dp)
                        .semantics { contentDescription = "offspring ${i + 1}"; stateDescription = changed }
                        // Keeping is of what is heard: while playing, a choice waits for the bar
                        // line, so an offspring not yet heard is offered to hear first.
                        .panelPress(key = i, onTap = { if (kid != null) viewModel.auditionOffspring(i) }, actions = {
                            if (kid == null) emptyList() else listOf(
                                if (hearing) RingAction("keep") { viewModel.keepOffspring() }
                                else RingAction("hear") { viewModel.auditionOffspring(i) },
                                RingAction("parent") { viewModel.auditionOffspring(-1) }
                            )
                        })
                ) {
                    Canvas(Modifier.fillMaxSize()) {
                        val hair = 1.dp.toPx()
                        if (hearing) drawRect(Panel.Ink, style = Stroke(hair * 2))
                        else if (waiting) drawRect(Panel.Secondary, style = Stroke(hair))
                        val r = minOf(size.width, size.height) / 2 - 18.dp.toPx()
                        val c = center
                        val n = steps.size.coerceAtLeast(1)
                        val sweep = 360f / n
                        ring(c, r, Panel.Hairline, hair)
                        for (k in steps.indices) {
                            if (!steps[k].isActive) continue
                            val depth = r * 0.45f * (steps[k].velocity / 127f).coerceIn(0.1f, 1f)
                            arc(c, hue, -90f + k * sweep + 1f, sweep - 2f, r - depth / 2, depth)
                        }
                        kid?.let {
                            val label = measurer.measure("%02d".format(it.difference), Panel.Number.copy(color = if (hearing) Panel.Ink else Panel.Secondary))
                            drawText(label, topLeft = c - Offset(label.size.width / 2f, label.size.height / 2f))
                        }
                    }
                }
            }
        }
    }
}

/** Where the lane ring is laid out, for opening a hold ring from inside its gesture. */
private class LaneCoords { var coords: androidx.compose.ui.layout.LayoutCoordinates? = null }

/** The lane in the edited ring's place and size; the track's own steps in one band inside it. */
private fun androidx.compose.ui.unit.Density.laneRings(outer: Float) =
    RingTouch.rings(outer, 2, 0, 18.dp.toPx(), 2.dp.toPx(), 40.dp.toPx())

private fun DrawScope.ring(c: Offset, radius: Float, color: Color, width: Float) =
    drawCircle(color, radius, c, style = Stroke(width))

private fun DrawScope.arc(c: Offset, color: Color, start: Float, sweep: Float, radius: Float, width: Float) =
    drawArc(color, start, sweep, false, Offset(c.x - radius, c.y - radius), Size(radius * 2, radius * 2), style = Stroke(width))
