package com.atomoutput.kollatz.ui.panel

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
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
import com.atomoutput.kollatz.data.CompositionEngineType
import com.atomoutput.kollatz.data.StepNote
import com.atomoutput.kollatz.logic.NoteEdits
import com.atomoutput.kollatz.logic.PatternSource
import com.atomoutput.kollatz.logic.RollGeometry
import com.atomoutput.kollatz.viewmodel.PanelSession
import com.atomoutput.kollatz.viewmodel.SequencerViewModel
import kotlin.math.floor
import kotlin.math.roundToInt

/** Steps the roll shows at once: a page. */
internal const val ROLL_STEPS = PanelSession.ROLL_PAGE

private val NAMES = listOf("c", "c#", "d", "d#", "e", "f", "f#", "g", "g#", "a", "a#", "b")
private class RollCoords { var coords: LayoutCoordinates? = null }

/** A second finger came down before the first did anything: the roll is being scrolled. */
private const val TWO = 10

/**
 * As [firstMove], and also [TWO] when a second finger comes down first: what a touch on the roll
 * turns out to be, short of being held.
 */
private suspend fun AwaitPointerEventScope.firstTouch(id: PointerId, start: Offset, slop: Float): Int {
    while (true) {
        val event = awaitPointerEvent()
        if (event.changes.count { it.pressed } >= 2) return TWO
        val change = event.changes.firstOrNull { it.id == id } ?: return LEFT
        if (change.isConsumed) return LEFT
        if (!change.pressed) return LIFTED
        if ((change.position - start).getDistance() > slop) return DRAGGED
    }
}

/** How long a played note flashes, as the ring's steps do. */
private const val FLASH_NS = 180_000_000L

/** A length of a quarter step, the unit a stretched note snaps to. */
private const val QUARTER = StepNote.STEP / 4

/**
 * The piano roll as a page of the frame: one octave high, sixteen steps wide, never scrolled past.
 *
 * It shows what the ring shows — the same steps, Euclidean and logic hits and an engine's output
 * included, and a step that plays the track's note with the note it plays — and it keeps the ring's
 * place: choosing a note chooses its step on the ring, a step chosen on the ring opens the roll on
 * it, and the two turn pages together. The playhead glides as the ring's does, the extra heads go
 * by in grey, a note flashes as it is heard, and when the playhead runs off the page being shown
 * the page turns with it.
 *
 * Tap an empty cell to put a note there; tap a note to choose it, hearing it either way. Drag a
 * note to move it, in time and pitch, and drag its end to stretch it; drag across empty cells to
 * draw a note as long as the drag. Hold a note to delete it. Two fingers scroll: up and down by
 * octave, sideways by page. The corner says which page of how many, and a tap turns to the next;
 * a tap on a key down the left sounds it. Marks at the top and bottom edges are notes above and
 * below the octave shown.
 */
@Composable
internal fun RollDisplay(viewModel: SequencerViewModel, side: Dp, focused: Int) {
    val haptics = LocalHapticFeedback.current
    val host = LocalActionRing.current
    val res = LocalContext.current.resources
    val tracks by viewModel.tracksFlow.collectAsState()
    val cmp by viewModel.compositionOutput.collectAsState()
    val playing by viewModel.isPlaying.collectAsState()
    val octave by viewModel.panel.rollOctave.collectAsState()
    val page by viewModel.panel.rollPage.collectAsState()
    val chosen by viewModel.panel.rollNote.collectAsState()
    val selected by viewModel.sequence.selectedStep.collectAsState()
    val track = tracks.getOrNull(focused) ?: return
    val editable = track.compositionConfig.engine == CompositionEngineType.NONE
    val steps = ringSteps(track, focused, tracks, cmp)
    val fallback = track.genericConfig.noteNumber
    val count = track.stepCount.coerceAtLeast(1)
    val pages = (count + ROLL_STEPS - 1) / ROLL_STEPS
    val shown = page.coerceIn(0, pages - 1)
    val first = shown * ROLL_STEPS
    val columns = minOf(ROLL_STEPS, count - first).coerceAtLeast(1)
    // C4 is MIDI 60, as everywhere else in the app (a track's default note, 36, is C2).
    val low = (octave + 1) * 12
    val pitches = low until low + 12
    val hue = Panel.track(focused)
    val notes = RollGeometry.pageNotes(steps, count, first, columns, pitches.first..pitches.last, fallback)
    val (above, below) = RollGeometry.outside(steps, count, first, columns, pitches.first..pitches.last, fallback)

    val latestSteps by rememberUpdatedState(steps)
    val latestTrack by rememberUpdatedState(track)
    val latestNotes by rememberUpdatedState(notes)
    val latestFirst by rememberUpdatedState(first)
    val latestLow by rememberUpdatedState(low)
    val latestColumns by rememberUpdatedState(columns)
    val latestEditable by rememberUpdatedState(editable)
    val latestPages by rememberUpdatedState(pages)
    val latestShown by rememberUpdatedState(shown)

    fun warn() = viewModel.showStatus(res.getString(R.string.ring_generated, PatternSource.of(latestTrack).label))

    // Open where the track's notes are: an octave with none of them in it looks like an empty
    // track. Only when the track changes, so paging up and down by hand is left alone.
    LaunchedEffect(focused) {
        val all = steps.take(count).filter { it.isActive }.flatMap { s -> s.notes.map { it.pitch }.ifEmpty { listOf(fallback) } }
        if (all.isNotEmpty() && all.none { it in pitches }) {
            val busiest = all.groupingBy { it / 12 - 1 }.eachCount().maxByOrNull { it.value }?.key ?: return@LaunchedEffect
            viewModel.panel.setRollOctave(busiest)
        }
    }

    // The ring's chosen step, wherever it was chosen: the roll turns to its page and chooses its note
    // (the one in view, else the highest, and the octave that shows it). A note the roll chose names
    // its own step first, so this leaves it alone.
    LaunchedEffect(focused, selected) {
        if (selected !in 0 until count) return@LaunchedEffect
        val target = selected / ROLL_STEPS
        if (viewModel.panel.rollPage.value != target) viewModel.panel.setRollPage(target)
        if (viewModel.panel.rollNote.value?.first == selected) return@LaunchedEffect
        val step = latestSteps.getOrNull(selected)
        val heard = if (step == null || !step.isActive) emptyList() else step.notes.map { it.pitch }.ifEmpty { listOf(fallback) }
        if (heard.isEmpty()) { viewModel.panel.setRollNote(null); return@LaunchedEffect }
        val lowNow = (viewModel.panel.rollOctave.value + 1) * 12
        val pick = heard.filter { it in lowNow until lowNow + 12 }.maxOrNull()
            ?: heard.max().also { viewModel.panel.setRollOctave(it / 12 - 1) }
        viewModel.panel.setRollNote(selected to pick)
    }

    // A chosen note that is no longer there (undone, deleted on the ring, its step switched off or
    // cut off by a shorter loop) is let go, rather than left choosing nothing while the bank shows
    // dashes. A step that plays the track's note without one of its own still counts as having it.
    // Checked when the steps change, not when the choice does, and against the choice as it is now:
    // a tap that writes a note and chooses it sets both at once, but they can reach this a frame
    // apart, and a choice checked against the steps from before its note would be thrown away.
    LaunchedEffect(steps, count) {
        val (s, p) = viewModel.panel.rollNote.value ?: return@LaunchedEffect
        val step = steps.getOrNull(s)
        val there = s < count && step != null && step.isActive &&
            (step.noteAt(p) != null || (step.notes.isEmpty() && p == fallback))
        if (!there) viewModel.panel.setRollNote(null)
    }

    // Every frame while playing, for the playheads to glide and the flashes to fade; and when the
    // playhead runs off the page being shown, the page turns with it. Paged away by hand, the roll
    // stays where it was put.
    val frame = remember { mutableLongStateOf(0L) }
    LaunchedEffect(playing, focused) {
        var lastCell = -1
        while (playing) {
            withFrameNanos { frame.longValue = it }
            val cell = viewModel.trackClock(focused)?.cell(System.nanoTime()) ?: continue
            if (cell != lastCell) {
                val watched = latestShown
                if (lastCell >= 0 && lastCell / ROLL_STEPS == watched && cell / ROLL_STEPS != watched) {
                    viewModel.panel.setRollPage(cell / ROLL_STEPS)
                }
                lastCell = cell
            }
        }
    }

    val measurer = rememberTextMeasurer()
    val holder = remember { RollCoords() }

    /** Choose [key] for the bank and its step for the ring, and sound it. */
    fun choose(key: Pair<Int, Int>, velocity: Int) {
        viewModel.panel.setRollNote(key)
        viewModel.sequence.selectStep(key.first)
        viewModel.auditionNote(focused, key.second, velocity)
    }

    Box(Modifier.size(side).background(Panel.Ground)
        .semantics { contentDescription = "roll"; stateDescription = "${NAMES[0]}$octave, ${shown + 1} / $pages" }) {
        Canvas(
            Modifier.fillMaxSize()
                .onGloballyPositioned { holder.coords = it }
                .pointerInput(focused, side) {
                    val label = 32.dp.toPx()
                    val top = 20.dp.toPx()
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        val p0 = down.position
                        val w = (size.width - label) / latestColumns
                        val h = (size.height - top) / 12
                        fun pitchAt(y: Float) = latestLow + 11 - ((y - top) / h).toInt().coerceIn(0, 11)
                        val slop = viewConfiguration.touchSlop

                        // The corner: which page; a tap turns to the next.
                        if (p0.x < label && p0.y < top) {
                            if (firstMove(down.id, p0, slop, draggable = false) { } == LIFTED && latestPages > 1) {
                                viewModel.panel.setRollPage((latestShown + 1) % latestPages)
                            }
                            return@awaitEachGesture
                        }
                        // The keys down the left: a tap sounds one.
                        if (p0.x < label) {
                            if (firstMove(down.id, p0, slop, draggable = false) { } == LIFTED) viewModel.auditionNote(focused, pitchAt(p0.y))
                            return@awaitEachGesture
                        }
                        if (p0.y < top) return@awaitEachGesture

                        val col = (p0.x - label) / w
                        val pitch = pitchAt(p0.y)
                        val step = (latestFirst + floor(col).toInt().coerceIn(0, latestColumns - 1))
                        val hit = RollGeometry.pageHit(latestNotes, col, pitch)
                        // Near the drawn end of a note whose end is on the page, a drag stretches it;
                        // anywhere else on it, a drag moves it. Short notes keep most of themselves for moving.
                        val onEnd = hit != null && hit.end <= latestColumns &&
                            (hit.end - col) * w <= minOf(12.dp.toPx(), (hit.end - maxOf(hit.start, 0f)) * w * 0.4f)

                        val outcome = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                            firstTouch(down.id, p0, slop)
                        } ?: HELD
                        val stepCount = latestTrack.stepCount.coerceAtLeast(1)

                        // What the track is when the finger goes down, with a step that plays the
                        // track's note given that note to hold: everything a drag changes is from this.
                        val impliedAt = { s: Int -> latestSteps.getOrNull(s)?.let { it.isActive && it.notes.isEmpty() } == true }
                        fun origin(s: Int) = latestTrack.let { if (impliedAt(s)) NoteEdits.materialize(it, s) else it }

                        when (outcome) {
                            TWO -> {
                                // Two fingers: up and down by octave, sideways by page, as far as they go.
                                var last: Offset? = null
                                var fingers = 0
                                var dx = 0f
                                var dy = 0f
                                val octaveStep = h * 3
                                val pageStep = (size.width - label) / 3
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val pressed = event.changes.filter { it.pressed }
                                    event.changes.forEach { it.consume() }
                                    if (pressed.isEmpty()) break
                                    val c = Offset(pressed.map { it.position.x }.average().toFloat(), pressed.map { it.position.y }.average().toFloat())
                                    if (pressed.size == fingers && last != null) { dx += c.x - last.x; dy += c.y - last.y }
                                    last = c
                                    fingers = pressed.size
                                    // Content follows the fingers: down brings the higher notes into view.
                                    while (dy >= octaveStep) { viewModel.panel.setRollOctave(viewModel.panel.rollOctave.value + 1); dy -= octaveStep }
                                    while (dy <= -octaveStep) { viewModel.panel.setRollOctave(viewModel.panel.rollOctave.value - 1); dy += octaveStep }
                                    while (dx <= -pageStep) {
                                        viewModel.panel.setRollPage((viewModel.panel.rollPage.value + 1).coerceAtMost(latestPages - 1)); dx += pageStep
                                    }
                                    while (dx >= pageStep) {
                                        viewModel.panel.setRollPage((viewModel.panel.rollPage.value - 1).coerceAtLeast(0)); dx -= pageStep
                                    }
                                }
                            }
                            LIFTED -> {
                                val existing = latestSteps.getOrNull(step)?.noteAt(pitch)
                                when {
                                    hit != null -> {
                                        // A step that plays the track's note gets it written out, so the bank can edit it.
                                        if (hit.implied && latestEditable) viewModel.editRollTrack(focused) { NoteEdits.materialize(it, hit.step) }
                                        choose(hit.key, hit.velocity)
                                    }
                                    // A note at this pitch later in the cell, its offset past where the finger was.
                                    existing != null && latestSteps.getOrNull(step)?.isActive == true -> choose(step to pitch, existing.velocity)
                                    !latestEditable -> warn()
                                    else -> {
                                        viewModel.editRollTrack(focused) { t ->
                                            NoteEdits.toggle(if (impliedAt(step)) NoteEdits.materialize(t, step) else t, step, pitch)
                                        }
                                        choose(step to pitch, 100)
                                    }
                                }
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                            DRAGGED -> when {
                                !latestEditable -> { warn(); drag(down.id) { it.consume() } }
                                // From the end of a note: its length, in quarter steps.
                                hit != null && onEnd -> {
                                    val gesture = System.nanoTime()
                                    val from = origin(hit.step)
                                    val length = hit.end - hit.start
                                    var lastQuarters = (length * 4).roundToInt()
                                    choose(hit.key, hit.velocity)
                                    drag(down.id) { change ->
                                        change.consume()
                                        val quarters = ((length + (change.position.x - p0.x) / w) * 4).roundToInt().coerceIn(1, 256)
                                        if (quarters != lastQuarters) {
                                            lastQuarters = quarters
                                            viewModel.dragRollTrack(focused, gesture, from) {
                                                NoteEdits.edit(it, listOf(hit.key)) { n -> n.copy(length = quarters * QUARTER) }
                                            }
                                        }
                                    }
                                }
                                // From the body of a note: the note, whole, a step and a semitone at a time,
                                // kept on the page and in the octave shown.
                                hit != null -> {
                                    val gesture = System.nanoTime()
                                    val from = origin(hit.step)
                                    var at = hit.key
                                    choose(hit.key, hit.velocity)
                                    val earliest = minOf(latestFirst, hit.step)
                                    drag(down.id) { change ->
                                        change.consume()
                                        val toStep = (hit.step + ((change.position.x - p0.x) / w).roundToInt())
                                            .coerceIn(earliest, latestFirst + latestColumns - 1).coerceIn(0, stepCount - 1)
                                        val toPitch = (hit.pitch + ((p0.y - change.position.y) / h).roundToInt())
                                            .coerceIn(latestLow, latestLow + 11)
                                        val key = toStep to toPitch
                                        if (key != at) {
                                            viewModel.dragRollTrack(focused, gesture, from) {
                                                NoteEdits.move(it, setOf(hit.key), toStep - hit.step, toPitch - hit.pitch)
                                            }
                                            if (toPitch != at.second) viewModel.auditionNote(focused, toPitch, hit.velocity)
                                            at = key
                                            viewModel.panel.setRollNote(key)
                                            viewModel.sequence.selectStep(toStep)
                                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        }
                                    }
                                }
                                // Across empty cells: a note from the first, as long as the drag.
                                else -> {
                                    val gesture = System.nanoTime()
                                    val from = origin(step)
                                    var lastSteps = 0
                                    choose(step to pitch, 100)
                                    fun drawTo(x: Float) {
                                        val end = (latestFirst + floor((x - label) / w).toInt().coerceIn(0, latestColumns - 1)).coerceAtLeast(step)
                                        val n = end - step + 1
                                        if (n == lastSteps) return
                                        lastSteps = n
                                        viewModel.dragRollTrack(focused, gesture, from) {
                                            NoteEdits.add(it, step, StepNote(pitch, 100, n * StepNote.STEP))
                                        }
                                    }
                                    drawTo(p0.x)
                                    drag(down.id) { change -> change.consume(); drawTo(change.position.x) }
                                }
                            }
                            HELD -> if (hit != null) {
                                val coords = holder.coords ?: return@awaitEachGesture
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                viewModel.panel.setRollNote(hit.key)
                                viewModel.sequence.selectStep(hit.step)
                                host.open(coords, p0, listOf(RingAction("delete", destructive = true) {
                                    if (!latestEditable) warn()
                                    else {
                                        viewModel.editRollTrack(focused) { t ->
                                            NoteEdits.delete(if (hit.implied) NoteEdits.materialize(t, hit.step) else t, setOf(hit.key))
                                        }
                                        viewModel.panel.setRollNote(null)
                                    }
                                }))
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
                    }
                }
        ) {
            frame.longValue  // Read to redraw every frame while playing.
            val now = System.nanoTime()
            val label = 32.dp.toPx()
            val top = 20.dp.toPx()
            val hair = 1.dp.toPx()
            val w = (size.width - label) / columns
            val h = (size.height - top) / 12
            // Rows, high to low; black keys shaded, C named.
            for (row in 0 until 12) {
                val pitch = low + 11 - row
                val y = top + row * h
                if (pitch % 12 in setOf(1, 3, 6, 8, 10)) drawRect(Panel.Hairline, Offset(label, y), Size(size.width - label, h))
                drawLine(Panel.Hairline, Offset(label, y), Offset(size.width, y), hair)
                val name = measurer.measure(NAMES[pitch % 12] + if (pitch % 12 == 0) "${pitch / 12 - 1}" else "", Panel.Small)
                drawText(name, topLeft = Offset(2.dp.toPx(), y + (h - name.size.height) / 2))
            }
            // The step the ring has chosen, as a faint column.
            if (selected in first until first + columns) {
                drawRect(hue.copy(alpha = 0.14f), Offset(label + (selected - first) * w, top), Size(w, size.height - top))
            }
            // Beats, a step a column, every fourth stronger.
            for (c in 0..columns) {
                val x = label + c * w
                drawLine(if ((first + c) % 4 == 0) Panel.Secondary else Panel.Hairline, Offset(x, top), Offset(x, size.height), hair)
                if (c < columns && (first + c) % 4 == 0) {
                    val t = measurer.measure("%02d".format(first + c + 1), Panel.Small)
                    drawText(t, topLeft = Offset(x + 2.dp.toPx(), 2.dp.toPx()))
                }
            }
            // The corner: which page of how many.
            if (pages > 1) {
                val t = measurer.measure("${shown + 1}/$pages", Panel.Small.copy(color = Panel.Ink))
                drawText(t, topLeft = Offset(2.dp.toPx(), 2.dp.toPx()))
            }
            // Notes, from their step plus offset for as long as they sound, cut at the page's edges;
            // fuller the louder. A step playing the track's note without one of its own is outlined.
            val hit = if (playing) viewModel.trackHit(focused) else null
            for (n in notes) {
                val x0 = label + maxOf(n.start, 0f) * w
                val x1 = label + minOf(n.end, columns.toFloat()) * w
                val y = top + (11 - (n.pitch - low)) * h
                val tl = Offset(x0 + hair, y + hair * 2)
                val sz = Size((x1 - x0 - hair * 2).coerceAtLeast(hair * 2), h - hair * 4)
                if (n.implied) drawRect(hue, tl, sz, style = Stroke(hair * 1.5f))
                else drawRect(hue.copy(alpha = 0.35f + 0.65f * n.velocity / 127f), tl, sz)
                if (hit != null && hit.step == n.step && now - hit.atNs in 0 until FLASH_NS) {
                    drawRect(Panel.Ink.copy(alpha = 0.7f * (1f - (now - hit.atNs).toFloat() / FLASH_NS)), tl, sz)
                }
                if (chosen == n.key) drawRect(Panel.Ink, tl, sz, style = Stroke(hair * 2))
            }
            // Notes above and below the octave shown, as marks at the edges of their columns.
            val mark = 5.dp.toPx()
            for (c in above) {
                val cx = label + (c + 0.5f) * w
                drawPath(Path().apply { moveTo(cx - mark, top + mark); lineTo(cx + mark, top + mark); lineTo(cx, top); close() }, hue)
            }
            for (c in below) {
                val cx = label + (c + 0.5f) * w
                drawPath(Path().apply { moveTo(cx - mark, size.height - mark); lineTo(cx + mark, size.height - mark); lineTo(cx, size.height); close() }, hue)
            }
            // Playheads, gliding as the ring's do: the extra heads grey, the track's own white.
            if (playing) {
                fun head(at: Float?, ink: androidx.compose.ui.graphics.Color, width: Float) {
                    if (at == null || at < first || at >= first + columns) return
                    drawRect(ink, Offset(label + (at - first) * w - width / 2, top), Size(width, size.height - top))
                }
                for (extra in 1..3) head(viewModel.headClock(focused, extra)?.position(now), Panel.Secondary, hair * 1.5f)
                head(viewModel.trackClock(focused)?.position(now), Panel.Ink, hair * 2)
            }
        }
    }
}
