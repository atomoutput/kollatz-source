package com.atomoutput.kollatz.ui.panel

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.atomoutput.kollatz.R
import com.atomoutput.kollatz.data.SequencerStep
import com.atomoutput.kollatz.logic.CircularSequencer
import com.atomoutput.kollatz.logic.GridLens
import com.atomoutput.kollatz.logic.PatternSource
import com.atomoutput.kollatz.logic.PinchLength
import com.atomoutput.kollatz.logic.LockTarget
import com.atomoutput.kollatz.logic.StepLens
import com.atomoutput.kollatz.data.StepCondition
import com.atomoutput.kollatz.data.Track
import com.atomoutput.kollatz.viewmodel.PanelMode
import com.atomoutput.kollatz.viewmodel.SequencerViewModel
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/** The layers the ring can show, in the order the layer key steps through them. */
private val LAYERS = listOf(GridLens.VELOCITY, GridLens.CHANCE, GridLens.TIMING, GridLens.RETRIG, GridLens.CONDITION, GridLens.LOCK)

/** The step page's lens is velocity; the session's TRIG is the grid's name for the same thing. */
private fun GridLens.onRing(): GridLens = if (this == GridLens.TRIG) GridLens.VELOCITY else this

/**
 * How many wedges the ring has: exactly the loop's length. The circle is always the whole loop,
 * so changing the length re-divides it rather than leaving dead wedges, as the old circle did.
 */
internal fun ringSlots(count: Int): Int = count.coerceIn(1, 64)

/**
 * How often the ring writes a step's number, for a loop of [count] steps round a [circumference]
 * where a number needs [room]: every step up to 16; past that every beat of four; every eighth
 * step where four steps are too narrow for a number, and every sixteenth where eight are.
 */
internal fun ringLabelEvery(count: Int, circumference: Float, room: Float): Int {
    if (count <= 16) return 1
    return listOf(4, 8).firstOrNull { circumference * it / count >= room } ?: 16
}

/**
 * Whether the ring writes step [index]'s number, writing every [every]th. The last step is
 * always written, because its number is the loop's length; a number too close before it gives
 * way to it.
 */
internal fun ringLabelled(index: Int, count: Int, every: Int): Boolean = when {
    index == count - 1 -> true
    index % every != 0 -> false
    else -> count - 1 - index > every / 2
}

/** How long a tick outside the rim is at step [index]: longest at each bar of 16, then each beat of 4. */
internal enum class RingTick { BAR, BEAT, STEP }

internal fun ringTick(index: Int): RingTick = when {
    index % 16 == 0 -> RingTick.BAR
    index % 4 == 0 -> RingTick.BEAT
    else -> RingTick.STEP
}

/** How much of the ring's radius the edited track's band takes: wider when the ring fills the screen. */
internal fun ringShare(full: Boolean): Float = if (full) 0.56f else 0.42f

/**
 * The pattern mode's display, which is also its editor: the selected track's steps on the
 * outer ring, the other tracks inside it. See [RingTouch] for what a stroke does.
 *
 * The ring is always the whole loop, one wedge per step, up to 64. Corners: the layer key at the
 * top left, the key that fills the screen with the ring (or gives the frame back) at the bottom
 * left. Two fingers apart or together set the loop's length; two fingers turning turn the loop.
 * A double tap on the centre fills the screen.
 *
 * @param full whether this is the ring filling the screen ([FullRing]): its band is wider, and
 *   the layer key gives way to the layer keys beneath it.
 */
@Composable
internal fun PatternDisplay(viewModel: SequencerViewModel, side: Dp, focused: Int, full: Boolean = false) {
    val res = LocalContext.current.resources
    val haptics = LocalHapticFeedback.current
    val tracks by viewModel.tracksFlow.collectAsState()
    val cmp by viewModel.compositionOutput.collectAsState()
    val lens = viewModel.sequence.lens.collectAsState().value.onRing()
    val lockKey by viewModel.sequence.lockKey.collectAsState()
    val selected by viewModel.sequence.selectedStep.collectAsState()
    // Read so the lock layer follows the routing: whether the voice's settings are offered is the rig's.
    val destinations by viewModel.channelDestinations.collectAsState()
    val playing = viewModel.isPlaying.collectAsState()

    val visible = tracks
    val track = visible.getOrNull(focused) ?: return
    val hue = Panel.track(focused)
    val manual = PatternSource.of(track) == PatternSource.MANUAL
    val shown = visible.mapIndexed { i, t -> ringSteps(t, i, tracks, cmp) }
    val patch by viewModel.patch.collectAsState()
    val locks = remember(patch, focused, destinations) { viewModel.ringLockTargets(focused, patch) }
    val lock = StepLens.chosen(locks, lockKey)
    val count = track.stepCount
    val slots = ringSlots(count)
    val values: List<Float?> = shown[focused].map { step ->
        when (lens) {
            GridLens.VELOCITY -> step.velocity / 127f
            GridLens.CONDITION -> (StepLens.conditionCycle.indexOf(step.condition).coerceAtLeast(0) + 1f) / StepLens.conditionCycle.size
            GridLens.TIMING -> StepLens.value(lens, step, track, lock)?.let { (it + 1f) / 2f }
            else -> StepLens.value(lens, step, track, lock)
        }
    }

    val latestShown by rememberUpdatedState(shown[focused])
    val latestTrack by rememberUpdatedState(track)
    val latestLens by rememberUpdatedState(lens)
    val latestLock by rememberUpdatedState(lock)
    val latestManual by rememberUpdatedState(manual)
    val pages by viewModel.panel.pages.collectAsState()
    // On the step page a tap is for choosing which step the bank edits, so an active step that is
    // not the chosen one is chosen rather than removed; tapping the chosen one again removes it.
    val onStepPage = pages[PanelMode.PATTERN] == Pages.STEP.word
    // On the heads page, the extra playhead being edited is drawn white and the others grey.
    val onHeadsPage = !full && pages[PanelMode.PATTERN] == Pages.HEADS.word
    val chosenHead by viewModel.panel.head.collectAsState()
    val latestOnStepPage by rememberUpdatedState(onStepPage)
    val latestSelected by rememberUpdatedState(selected)
    var menu by remember { mutableStateOf<MarkingMenuState?>(null) }
    val share = ringShare(full)
    val latestFull by rememberUpdatedState(full)
    val latestSlots by rememberUpdatedState(slots)
    val latestFocused by rememberUpdatedState(focused)
    val latestCount by rememberUpdatedState(count)
    // Whether two fingers are setting the length now: the centre shows it while they do.
    var stretching by remember { mutableStateOf(false) }
    // When the centre was last tapped, for a double tap there.
    val centreTap = remember { longArrayOf(0L) }

    // ---- motion: see RingMotion. The drawing reads the animator's frame, so a tick only redraws. ----
    val animator = remember { RingAnimator() }
    val labels = rememberLabelCache()
    val playingNow = playing.value
    val targets = FloatArray(RingAnimator.STEPS) { i -> (values.getOrNull(i) ?: 1f).coerceIn(0f, 1f) }
    val on = BooleanArray(RingAnimator.STEPS) { i -> i < count && shown[focused].getOrNull(i)?.isActive == true }
    SideEffect {
        animator.playing = playingNow
        animator.counts = IntArray(visible.size) { visible[it].stepCount }
        animator.clockOf = { viewModel.trackClock(it) }
        animator.headClockOf = { h -> viewModel.headClock(focused, h) }
        animator.headHitOf = { h -> viewModel.headHit(focused, h) }
        // Flashes are of what the sequencer really played, when it is heard (LoopHit).
        animator.hitOf = { viewModel.trackHit(it) }
        animator.retarget(Triple(focused, lens, lock?.label), count, targets, on, selected)
    }
    LaunchedEffect(animator) { animator.run() }
    // While a stroke is drawn, the centre shows the value it is setting, large, where no finger covers it.
    val touchKind = animator.touchKind
    val centreValue: String? = when {
        stretching -> count.toString()
        touchKind == RingTouch.Stroke.ERASE -> "off"
        animator.dragging && animator.strokeStep in 0 until count -> shown[focused].getOrNull(animator.strokeStep)?.let { centreValue(lens, it, track, lock) }
        else -> null
    }
    val layerWord = when {
        stretching -> "length"
        lens == GridLens.LOCK && lock != null -> lock.label.lowercase()
        else -> lens.label.lowercase()
    }
    val inkSmall = remember { Panel.Small.copy(color = Panel.Ink) }
    val hueLarge = remember(hue) { Panel.Large.copy(color = hue) }
    val inkLarge = remember { Panel.Large.copy(color = Panel.Ink) }
    val inkNumber = remember { Panel.Number.copy(color = Panel.Ink) }

    fun generatedWarning() {
        viewModel.showStatus(res.getString(R.string.ring_generated, PatternSource.of(latestTrack).label))
    }

    Box(Modifier.size(side).background(Panel.Ground)
        // Two fingers apart make the loop longer, together shorter: a step at a time, felt as a
        // tick, a heavier one at each bar of 16, with the length large in the centre. Two fingers
        // turning turn the loop, a step a wedge. Whichever the fingers do first decides the
        // gesture, so a pinch's small turn never shifts a pattern and a twist never resizes it.
        // One pinch is one undo. Seen before the ring's own gesture, which two fingers then end.
        .pointerInput(Unit) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                val target = latestFocused
                val twist = RingTwist(360f / latestSlots)
                val pinch = PinchLength(latestCount)
                val stroke = System.nanoTime()
                var length = latestCount
                // The two fingers measured. When one lifts and another lands, the new pair starts
                // from where it is, so nothing jumps.
                var pair: Pair<PointerId, PointerId>? = null
                try {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.isEmpty()) break
                        if (pressed.size < 2) continue
                        event.changes.forEach { it.consume() }
                        val ids = pressed[0].id to pressed[1].id
                        if (ids != pair) { pair = ids; twist.regrip(); pinch.regrip() }
                        val a = pressed[0].position
                        val b = pressed[1].position
                        if (!pinch.committed) {
                            val angle = Math.toDegrees(kotlin.math.atan2((b.y - a.y).toDouble(), (b.x - a.x).toDouble())).toFloat()
                            val steps = twist.turn(angle)
                            if (steps != 0) {
                                if (latestManual) {
                                    repeat(kotlin.math.abs(steps)) { viewModel.shiftTrackSequence(target, if (steps > 0) 1 else -1) }
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                } else generatedWarning()
                            }
                            if (twist.committed) continue
                        }
                        val next = pinch.stretch((a - b).getDistance()) ?: continue
                        stretching = true
                        if (next != length) {
                            length = next
                            viewModel.resizeCircularTrack(target, stroke, next)
                            if (latestSelected >= next) viewModel.sequence.selectStep(-1)
                            haptics.performHapticFeedback(if (next % 16 == 0) HapticFeedbackType.LongPress else HapticFeedbackType.TextHandleMove)
                        }
                    }
                } finally {
                    stretching = false
                }
            }
        }) {
        Canvas(
            Modifier.fillMaxSize()
                .semantics {
                    contentDescription = res.getString(R.string.ring_editor)
                    stateDescription = res.getString(R.string.frame_ring_state, focused + 1, count)
                }
                .pointerInput(focused, slots, lens, side, visible.size, share) {
                    val outer = size.width / 2f - 22.dp.toPx()
                    val rings = RingTouch.rings(outer, visible.size, focused, 18.dp.toPx(), 2.dp.toPx(), 40.dp.toPx(), share)
                    val center = Offset(size.width / 2f, size.height / 2f)
                    // A step's place on the loop: its wedge.
                    fun slotAt(p: Offset): Int = CircularSequencer.stepAt(p.x - center.x, p.y - center.y, slots)
                    fun valueAt(p: Offset): Float = rings.focused.fraction(hypot(p.x - center.x, p.y - center.y))

                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val radius = hypot(down.position.x - center.x, down.position.y - center.y)
                        // The centre, where the track's number is: a double tap there fills the
                        // screen with the ring, or gives the frame back.
                        if (radius < 40.dp.toPx()) {
                            val up = waitForUpOrCancellation() ?: return@awaitEachGesture
                            if (up.uptimeMillis - centreTap[0] < viewConfiguration.doubleTapTimeoutMillis) {
                                centreTap[0] = 0L
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                viewModel.panel.setFull(!latestFull)
                            } else centreTap[0] = up.uptimeMillis
                            return@awaitEachGesture
                        }
                        val index = slotAt(down.position)
                        if (index !in 0 until count) return@awaitEachGesture
                        val step = latestShown.getOrNull(index) ?: SequencerStep()
                        val velocityLayer = latestLens == GridLens.VELOCITY
                        val stroke = RingTouch.classify(radius, rings, 22.dp.toPx(), step.isActive, velocityLayer, latestManual)
                        if (stroke == RingTouch.Stroke.NONE) return@awaitEachGesture
                        // Shown from the moment the finger lands, because that is when its meaning is fixed.
                        animator.touch(stroke, radius)
                        try {

                            val slop = viewConfiguration.touchSlop
                            var moved: Offset? = null
                            val outcome = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                                firstMove(down.id, down.position, slop, draggable = true) { moved = it }
                            } ?: HELD

                            when (outcome) {
                                LEFT -> Unit
                                // A tap: a step goes on or off, on every layer; on the step page an
                                // active step is first chosen, and only a second tap removes it.
                                LIFTED -> {
                                    if (latestOnStepPage && step.isActive && latestSelected != index && stroke != RingTouch.Stroke.ERASE) {
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        viewModel.sequence.selectStep(index)
                                        return@awaitEachGesture
                                    }
                                    if (!latestManual) { generatedWarning(); return@awaitEachGesture }
                                    val id = System.nanoTime()
                                    if (step.isActive || stroke == RingTouch.Stroke.ERASE) {
                                        viewModel.paintCircularSteps(focused, id, mapOf(index to 0f), erase = true)
                                    } else {
                                        viewModel.paintCircularSteps(focused, id, mapOf(index to 100f / 127f))
                                    }
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    viewModel.sequence.selectStep(index)
                                }
                                // A stroke, whose meaning was fixed where it landed.
                                DRAGGED -> {
                                    if (stroke == RingTouch.Stroke.ADD && !latestManual) { generatedWarning(); return@awaitEachGesture }
                                    val id = System.nanoTime()
                                    var previous = index to valueAt(down.position)
                                    fun paint(p: Offset) {
                                        animator.drag(hypot(p.x - center.x, p.y - center.y))
                                        val next = slotAt(p) to valueAt(p)
                                        val run = CircularSequencer.stroke(previous.first, next.first, previous.second, next.second, slots)
                                            .filterKeys { it < count }
                                        previous = next
                                        if (run.isEmpty()) return
                                        when (stroke) {
                                            RingTouch.Stroke.ADD -> viewModel.paintCircularSteps(focused, id, run)
                                            RingTouch.Stroke.ERASE -> viewModel.paintCircularSteps(focused, id, run, erase = true)
                                            else -> {
                                                val l = latestLens
                                                val condition = if (l == GridLens.CONDITION) {
                                                    StepLens.conditionCycle[(run.values.last() * (StepLens.conditionCycle.size - 1)).roundToInt()]
                                                } else null
                                                if (l == GridLens.VELOCITY && !latestManual) generatedWarning()
                                                else viewModel.drawLens(focused, id, l, run, latestLock, condition)
                                            }
                                        }
                                        // An editing stroke changes only active steps: the step it last changed
                                        // is the one chosen and shown, not an empty one it passed over.
                                        val changed = if (stroke == RingTouch.Stroke.EDIT) run.keys.lastOrNull { latestShown.getOrNull(it)?.isActive == true }
                                            else run.keys.last()
                                        if (changed != null) { viewModel.sequence.selectStep(changed); animator.stroked(changed) }
                                    }
                                    paint(down.position)
                                    moved?.let(::paint)
                                    drag(down.id) { change -> change.consume(); paint(change.position) }
                                }
                                // Held still on a step: its values around the finger, or, if it is
                                // empty, it becomes the step the step page edits.
                                else -> {
                                    animator.release()
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    viewModel.sequence.selectStep(index)
                                    if (!step.isActive && latestManual) {
                                        viewModel.panel.setPage(PanelMode.PATTERN, Pages.STEP.word)
                                        return@awaitEachGesture
                                    }
                                    val disabled = buildSet {
                                        if (!latestManual) add(MarkingMenu.SECTORS.indexOf(GridLens.VELOCITY))
                                        if (latestLock == null) add(MarkingMenu.SECTORS.indexOf(GridLens.LOCK))
                                    }
                                    menu = MarkingMenuState(down.position, null, disabled, "")
                                    val edited = if (latestManual) step else step.copy(isActive = true)
                                    var sector: Int? = null
                                    var from = 0f
                                    var lockY = 0f
                                    var menuStroke = 0L
                                    drag(down.id) { change ->
                                        change.consume()
                                        val p = change.position
                                        val chosen = sector
                                        if (chosen == null) {
                                            val k = MarkingMenu.sectorAt(p.x - down.position.x, p.y - down.position.y, 28.dp.toPx())
                                            if (k != null && k !in disabled) {
                                                sector = k
                                                lockY = p.y
                                                from = MarkingMenu.startFraction(MarkingMenu.SECTORS[k], edited, latestTrack, latestLock)
                                                menuStroke = System.nanoTime()
                                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                menu = menu?.copy(sector = k, readout = StepLens.describe(MarkingMenu.SECTORS[k], edited, latestTrack, latestLock))
                                            }
                                        } else {
                                            val l = MarkingMenu.SECTORS[chosen]
                                            val travel = lockY - p.y
                                            if (l == GridLens.CONDITION) {
                                                val c = MarkingMenu.conditionAfter(edited.condition, (travel / MENU_NOTCH.toPx()).toInt())
                                                viewModel.drawLens(focused, menuStroke, l, mapOf(index to 0f), latestLock, c)
                                            } else {
                                                val f = (from + travel / MENU_RANGE.toPx()).coerceIn(0f, 1f)
                                                viewModel.drawLens(focused, menuStroke, l, mapOf(index to f), latestLock, null)
                                            }
                                            val after = viewModel.tracksFlow.value.getOrNull(focused)?.steps?.getOrNull(index)
                                            if (after != null) {
                                                val shownAfter = if (latestManual) after else after.copy(isActive = true)
                                                menu = menu?.copy(readout = StepLens.describe(l, shownAfter, latestTrack, latestLock))
                                            }
                                        }
                                    }
                                    menu = null
                                }
                            }
                        } finally {
                            animator.release()
                        }
                    }
                }
        ) {
            val now = animator.frame.longValue
            val outer = size.width / 2f - 22.dp.toPx()
            val rings = RingTouch.rings(outer, visible.size, focused, 18.dp.toPx(), 2.dp.toPx(), 40.dp.toPx(), share)
            val c = center
            val hair = 1.dp.toPx()
            val edit = rings.focused
            val mid = (edit.inner + edit.outer) / 2
            // The wedges drawn: while a new length eases in, the ring opens or closes between the two.
            val shownSlots = animator.slotsShown.coerceAtLeast(1f)
            val sweep = 360f / shownSlots
            val drawn = minOf(RingAnimator.STEPS, maxOf(slots, kotlin.math.ceil(shownSlots).toInt()))
            val headAlpha = animator.headAlpha(now)
            val current = if (playingNow) animator.heads[focused].step else -1
            val inLoop = { i: Int -> i in 0 until count }

            // The edited ring's structure: its rims and one hairline between each pair of steps. The
            // grid stands still; a turned pattern turns over it.
            ringCircle(c, Panel.Hairline, edit.outer, hair)
            ringCircle(c, Panel.Hairline, edit.inner, hair)
            // Outside the rim, a ruler read like a clock's face: a tick at every step, a longer one
            // on every beat of four, and the longest on every bar of 16, so a loop of 64 reads as
            // four bars of four beats rather than as a comb to count.
            for (index in 0 until minOf(drawn, count)) {
                if (index * sweep >= 359.9f) break
                val deg = -90f + index * sweep
                ringRadial(c, deg, edit.inner, edit.outer, Panel.Hairline, hair)
                when (ringTick(index)) {
                    RingTick.BAR -> ringRadial(c, deg, edit.outer, edit.outer + 7.dp.toPx(), Panel.Secondary, hair * 1.5f)
                    RingTick.BEAT -> ringRadial(c, deg, edit.outer, edit.outer + 5.dp.toPx(), Panel.Secondary, hair)
                    RingTick.STEP -> ringRadial(c, deg, edit.outer, edit.outer + 2.5.dp.toPx(), Panel.Hairline, hair)
                }
            }
            // The step playing now, lit faintly behind its wedge.
            if (inLoop(current)) {
                ringArc(c, Panel.Ink.copy(alpha = 0.09f), -90f + current * sweep + 0.6f, sweep - 1.2f, mid, edit.width)
            }

            // Each step as a wedge from the inner rim, as long as its value on this layer, easing to
            // a new value; white as it sounds, fading back to the track's colour; red as it is removed.
            for (index in 0 until drawn) {
                if (index * sweep >= 359.9f) break
                val d = animator.depth[index]
                if (d <= 0.004f) continue
                val active = animator.active[index]
                val amount = if (active) d.coerceIn(0.04f, 1f) else d
                val px = edit.width * amount
                val start = -90f + (index + animator.rotation) * sweep
                val step = shown[focused].getOrNull(index)
                // On the lock layer a step without the lock shows the track's own value, faint:
                // what it plays, but not something set on it.
                val inherited = active && lens == GridLens.LOCK && lock != null && step != null && !StepLens.isLocked(step, lock)
                val base = when {
                    !active && animator.removed[index] -> Panel.Signal
                    !active -> Panel.Secondary
                    inherited -> hue.copy(alpha = 0.35f)
                    else -> hue
                }
                val f = animator.flashWithHeads(focused, index, now)
                // Chance and retrig show on every layer but their own, as the wedge's raster.
                val chance = if (lens == GridLens.CHANCE || !active) 1f else step?.probability ?: 1f
                val rolls = if (lens == GridLens.RETRIG || !active) 1 else step?.retrigCount ?: 1
                wedge(c, if (f > 0f) lerp(base, Panel.Ink, f) else base, start + 0.6f, sweep - 1.2f, edit.inner, px, chance, rolls, hair * 1.5f)
                // A step that locks anything, on any layer: a mark inside the inner rim.
                if (active && step?.motionLock?.let { !it.genericCCOverrides.isNullOrEmpty() || !it.voiceOverrides.isNullOrEmpty() } == true) {
                    drawCircle(hue, 2.dp.toPx(), polar(c, start + sweep / 2, edit.inner - 5.dp.toPx()))
                }
            }

            // A sounding step's ripple: out from the rim, further the harder it was struck.
            val struck = animator.hitStep(focused)
            val since = animator.sinceHit(focused, now)
            if (since in 0 until RingMotion.RIPPLE_NS && inLoop(struck)) {
                ripple(c, -90f + (struck + animator.rotation) * sweep + 0.6f, sweep - 1.2f,
                    edit.outer + 3.dp.toPx(), (5 + 13 * animator.hitVelocity(focused)).dp.toPx(), 3.dp.toPx(), hue,
                    since.toFloat() / RingMotion.RIPPLE_NS)
            }

            // The chosen step: a white bar on the rim, gliding from the last one chosen.
            val chosen = animator.selectShown
            if (chosen >= 0f && inLoop(selected)) {
                ringArc(c, Panel.Ink, -90f + chosen * sweep + 0.6f, sweep - 1.2f, edit.outer + hair * 2, hair * 2)
            }

            // The step numbers, as many as there is room for, and always the last, which is the
            // loop's length; the one playing in white.
            val numbers = edit.outer + 12.dp.toPx()
            val every = ringLabelEvery(count, (2 * Math.PI * numbers).toFloat(), 28.dp.toPx())
            for (index in 0 until count) {
                if ((index + 0.5f) * sweep >= 360f) break
                if (!ringLabelled(index, count, every)) continue
                val label = labels.get(STEP_NUMBERS[index], if (index == current) inkSmall else Panel.Small)
                centredText(label, polar(c, -90f + (index + 0.5f) * sweep, numbers))
            }

            // The playhead, gliding at the loop's own rate.
            val head = animator.head(focused, now)
            if (head >= 0f && head <= slots) {
                scanner(c, -90f + head * sweep, if (playingNow) animator.heads[focused].direction else 0,
                    minOf(sweep * 0.9f, 28f), edit.inner, edit.outer, 3.dp.toPx(), 1.5.dp.toPx(), headAlpha)
            }

            // The off band: dotted, because it is where a stroke erases; red while one does.
            val dotted = (rings.offBand.start + rings.offBand.endInclusive) / 2
            offBandDots(c, dotted, if (touchKind == RingTouch.Stroke.ERASE) Panel.Signal else Panel.Hairline, hair * 1.8f)

            // The track's extra playheads (heads 2–4): each a thinner line with a shorter trail and
            // its number on the off band, so where each is, and how they drift apart at their own
            // rates and directions, reads at a glance. The steps they play flash as the track's do.
            for (h in 0 until RingAnimator.EXTRA_HEADS) {
                val at = animator.head(RingAnimator.HEAD0 + h, now)
                if (at < 0f || at > slots) continue
                val deg = -90f + at * sweep
                val ink = if (onHeadsPage && chosenHead != h + 1) Panel.Secondary else Panel.Ink
                scanner(c, deg, if (playingNow) animator.extra[h].direction else 0, minOf(sweep * 0.45f, 14f),
                    edit.inner, edit.outer, 2.dp.toPx(), hair, headAlpha, ink)
                val tag = polar(c, deg, dotted)
                drawCircle(Panel.Ground, 7.dp.toPx(), tag)
                centredText(labels.get(HEAD_NUMBERS[h], Panel.Small), tag, ink.copy(alpha = headAlpha))
            }

            // While a stroke sets values, the level it sets them to, round the whole ring, so it can
            // be matched against the others by eye.
            if (touchKind == RingTouch.Stroke.ADD || touchKind == RingTouch.Stroke.EDIT) {
                ringCircle(c, Panel.Ink.copy(alpha = 0.55f), animator.touchRadius.coerceIn(edit.inner, edit.outer), hair)
            }

            // The other tracks: each a hairline loop, its steps on it in its own colour, flashing as
            // they sound, and its own playhead turning at its own rate.
            for (band in rings.others) {
                val t = visible.getOrNull(band.track) ?: continue
                val n = t.stepCount.coerceAtLeast(1)
                val s = 360f / n
                val m = (band.inner + band.outer) / 2
                val trackHue = Panel.track(band.track)
                ringCircle(c, Panel.Hairline, m, hair * 0.6f)
                // Its step now, lit, so each loop's place reads even where it has no hit.
                val cur = if (playingNow) animator.heads[band.track].step else -1
                // Lined up across loops of one length they read as one arm; loops of other lengths break away from it.
                if (cur in 0 until n && !t.mute) {
                    val empty = shown[band.track].none { it.isActive }
                    ringArc(c, Panel.Ink.copy(alpha = if (empty) 0.1f else 0.2f), -90f + cur * s + 0.8f, s - 1.6f, m, band.width)
                }
                for (i in 0 until n) {
                    if (shown[band.track].getOrNull(i)?.isActive != true) continue
                    val f = animator.flash(band.track, i, now)
                    val ink = when {
                        t.mute -> Panel.Hairline
                        f > 0f -> lerp(trackHue, Panel.Ink, f)
                        else -> trackHue
                    }
                    ringArc(c, ink, -90f + i * s + 0.8f, s - 1.6f, m, band.width)
                }
                val h = animator.head(band.track, now)
                if (h >= 0f && headAlpha > 0f) {
                    ringRadial(c, -90f + h * s, band.inner - hair, band.outer + hair,
                        (if (t.mute) Panel.Secondary else Panel.Ink).copy(alpha = headAlpha), hair * 1.5f)
                }
            }

            // The shared downbeat.
            ringRadial(c, -90f, rings.offBand.start, edit.outer + 4.dp.toPx(), Panel.Secondary, hair)

            // The transport's start: a ring out from the centre to the rim.
            animator.ping()?.let { e ->
                val from = 20.dp.toPx()
                ringCircle(c, Panel.Ink.copy(alpha = 1f - e), from + (edit.outer - from) * RingMotion.outward(e), 1.5.dp.toPx() * (1f - e) + hair * 0.5f)
            }

            // The centre: the value a stroke is setting, while it sets it; otherwise the track,
            // flashing white as it sounds.
            if (centreValue != null) {
                val red = touchKind == RingTouch.Stroke.ERASE
                val big = labels.get(centreValue, if (centreValue.length > 4) inkNumber else inkLarge)
                val word = labels.get(layerWord, Panel.Small)
                centredText(big, c - Offset(0f, word.size.height / 2f), if (red) Panel.Signal else Color.Unspecified)
                centredText(word, c + Offset(0f, big.size.height / 2f))
            } else {
                val f = animator.flashWithHeads(focused, now)
                centredText(labels.get(STEP_NUMBERS[focused], hueLarge), c, if (f > 0f) lerp(hue, Panel.Ink, f) else Color.Unspecified)
            }
        }

        // The full screen has every layer as a key of its own beneath the ring.
        if (!full) LayerKey(lens, locks.isNotEmpty(), lock?.label?.lowercase(), hue, Modifier.align(Alignment.TopStart)) { next ->
            viewModel.sequence.setLens(next)
        }
        FullRingKey(full, hue, Modifier.align(Alignment.BottomStart)) { viewModel.panel.setFull(!full) }
        menu?.let { m -> StepMenuOverlay(m, MarkingMenu.SECTORS.map { it.label.lowercase() }) }
    }
}

/**
 * Which layer the ring draws. Tap for the next; hold for all of them. On the lock layer it names
 * the lock being drawn, [lockName]: chosen by touching a lock on the step page.
 */
@Composable
private fun LayerKey(lens: GridLens, hasLocks: Boolean, lockName: String?, hue: androidx.compose.ui.graphics.Color, modifier: Modifier, onChoose: (GridLens) -> Unit) {
    val layers = if (hasLocks) LAYERS else LAYERS - GridLens.LOCK
    val next = layers[(layers.indexOf(lens) + 1).mod(layers.size)]
    val word = if (lens == GridLens.LOCK && lockName != null) lockName else lens.label.lowercase()
    Box(
        modifier.padding(4.dp).size(width = 88.dp, height = 48.dp)
            .semantics { contentDescription = "layer"; stateDescription = word }
            .panelPress(key = lens, actions = { layers.map { l -> RingAction(l.label.lowercase()) { onChoose(l) } } },
                onTap = { onChoose(next) }),
        contentAlignment = Alignment.CenterStart
    ) {
        Text(word, style = Panel.Word.copy(color = hue), modifier = Modifier.padding(start = 6.dp),
            maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
    }
}

/**
 * A held step's six values around the finger, drawn the way the frame draws every hold ring:
 * solid ground, hairline sectors, the chosen one a white field. The value being set is written
 * above, where the finger does not cover it. The geometry is [MarkingMenu]'s, shared with the grid.
 */
@Composable
private fun StepMenuOverlay(state: MarkingMenuState, labels: List<String>) {
    val measurer = rememberTextMeasurer()
    // It opens out from under the finger, quickly: seen to come from the step that was held.
    val open = remember { androidx.compose.animation.core.Animatable(0.7f) }
    LaunchedEffect(Unit) { open.animateTo(1f, androidx.compose.animation.core.tween(120, easing = androidx.compose.animation.core.FastOutSlowInEasing)) }
    Canvas(Modifier.fillMaxSize()) {
        val grow = open.value
        val outer = 76.dp.toPx() * grow
        val inner = 26.dp.toPx() * grow
        val c = Offset(
            state.center.x.coerceIn(76.dp.toPx(), (size.width - 76.dp.toPx()).coerceAtLeast(76.dp.toPx())),
            state.center.y.coerceIn(76.dp.toPx(), (size.height - 76.dp.toPx()).coerceAtLeast(76.dp.toPx()))
        )
        drawCircle(Panel.Ground, outer + 2.dp.toPx(), c)
        MarkingMenu.SECTORS.indices.forEach { k ->
            val start = -90f - 30f + k * 60f
            val chosen = state.sector == k
            val off = k in state.disabled
            val path = androidx.compose.ui.graphics.Path().apply {
                arcTo(androidx.compose.ui.geometry.Rect(c - Offset(outer, outer), Size(outer * 2, outer * 2)), start, 60f, true)
                arcTo(androidx.compose.ui.geometry.Rect(c - Offset(inner, inner), Size(inner * 2, inner * 2)), start + 60f, -60f, false)
                close()
            }
            if (chosen) drawPath(path, Panel.Ink)
            drawPath(path, Panel.Hairline, style = androidx.compose.ui.graphics.drawscope.Stroke(1.dp.toPx()))
            val mid = Math.toRadians((start + 30f).toDouble())
            val r = (outer + inner) / 2f
            val text = measurer.measure(labels[k], Panel.Small.copy(color = when { chosen -> Panel.Ground; off -> Panel.Hairline; else -> Panel.Ink }))
            drawText(text, topLeft = Offset(c.x + (r * cos(mid)).toFloat() - text.size.width / 2f, c.y + (r * sin(mid)).toFloat() - text.size.height / 2f))
        }
        if (state.readout.isNotEmpty()) {
            val text = measurer.measure(state.readout, Panel.Word.copy(color = Panel.Ink))
            val pad = 6.dp.toPx()
            val top = (c.y - outer - text.size.height - pad * 3).coerceAtLeast(0f)
            val left = (c.x - text.size.width / 2f).coerceIn(0f, (size.width - text.size.width).coerceAtLeast(0f))
            drawRect(Panel.Ground, Offset(left - pad, top - pad), Size(text.size.width + pad * 2, text.size.height + pad * 2))
            drawText(text, topLeft = Offset(left, top))
        }
    }
}

/**
 * A step's value on [lens], short enough for the ring's centre: the number alone where the layer
 * word under it says what it is.
 */
private fun centreValue(lens: GridLens, step: SequencerStep, track: Track, lock: LockTarget?): String {
    if (!step.isActive) return "off"
    return when (lens) {
        GridLens.TIMING -> when {
            step.microTiming == 0 -> "0"
            step.microTiming < 0 -> "−${-step.microTiming}"
            else -> "+${step.microTiming}"
        }
        GridLens.CONDITION -> if (step.condition == StepCondition.ALWAYS) "always" else step.condition.label.lowercase()
        // The lock's value, or the track's own where the step does not lock it: the number either way.
        GridLens.LOCK -> StepLens.describe(lens, step, track, lock).substringAfterLast(' ')
        else -> StepLens.describe(lens, step, track, lock)
    }
}

/** The extra playheads' numbers on the ring, as the heads page counts them: the track's own is 1. */
private val HEAD_NUMBERS = listOf("2", "3", "4")
