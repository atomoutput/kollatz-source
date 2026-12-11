package com.atomoutput.kollatz.ui.panel

import com.atomoutput.kollatz.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.atomoutput.kollatz.data.GlitchPatch
import com.atomoutput.kollatz.param.Domain
import com.atomoutput.kollatz.param.ParamAddress
import com.atomoutput.kollatz.param.ParamId
import com.atomoutput.kollatz.param.ParamScope
import com.atomoutput.kollatz.param.ParamSpec
import com.atomoutput.kollatz.param.Params
import kotlin.random.Random

/** A value copied from one cell's hold ring, to be pasted into a cell of the same parameter. */
internal class PanelClipboard { var copied: Pair<ParamId, Float>? = null }

/**
 * The bank: four units across, two rows, filled exactly by [slots].
 *
 * @param address where the page's parameters are read: the selected track and step. A patch
 *   parameter ignores both.
 */
@Composable
internal fun Bank(
    slots: List<Slot>?,
    patch: GlitchPatch,
    track: Int,
    step: Int,
    hue: Color,
    legend: Boolean,
    width: Dp,
    rowHeight: Dp,
    clipboard: PanelClipboard,
    onTouch: (ParamAddress) -> Unit,
    onSet: (ParamAddress, Float) -> Unit,
    onKey: (PanelKey) -> Unit,
    indexFor: (ParamScope) -> Int = { 0 },
    chosen: (Chooser) -> Int = { 0 },
    sessionValues: Map<ParamId, Float> = emptyMap(),
    onChoose: (Chooser, Int) -> Unit = { _, _ -> },
    keyActions: (PanelKey) -> List<RingAction> = { emptyList() },
    onStrip: (StripKind, Int?) -> Unit = { _, _ -> },
    learn: CellLearn = CellLearn.NONE,
    enabled: (PanelKey) -> Boolean = { true },
    lit: (PanelKey) -> Boolean = { false },
    pickable: (ParamSpec) -> Boolean = { false },
    onPick: (ParamAddress) -> Unit = {}
) {
    val cellWidth = width / BankLayout.COLUMNS
    val placements = slots?.let(BankLayout::place)
    Box(Modifier.size(width, rowHeight * BankLayout.ROWS)) {
        Canvas(Modifier.fillMaxSize()) {
            val hair = 1.dp.toPx()
            drawLine(Panel.Hairline, Offset(0f, 0f), Offset(size.width, 0f), hair)
            drawLine(Panel.Hairline, Offset(0f, size.height - hair), Offset(size.width, size.height - hair), hair)
            // The line between the rows, except under a cell that is two rows high.
            val column = size.width / BankLayout.COLUMNS
            for (c in 0 until BankLayout.COLUMNS) {
                if (placements?.any { it.rows == 2 && c in it.column until it.column + it.columns } == true) continue
                drawLine(Panel.Hairline, Offset(c * column, size.height / 2), Offset((c + 1) * column, size.height / 2), hair)
            }
        }
        if (placements == null) {
            Text(stringResource(R.string.frame_not_built), style = Panel.Small, modifier = Modifier.align(Alignment.Center))
            return@Box
        }
        for (p in placements) {
            Box(Modifier.offset(cellWidth * p.column, rowHeight * p.row).size(cellWidth * p.columns, rowHeight * p.rows)) {
                when (val slot = p.slot) {
                    is Slot.Key -> KeyCell(slot.key, enabled(slot.key), lit(slot.key), { keyActions(slot.key) }) { onKey(slot.key) }
                    is Slot.Strip -> StripCell(slot.strip, hue) { onStrip(slot.strip, it) }
                    is Slot.Choose -> {
                        val t = patch.tracks.getOrNull(track)
                        val selected = chosen(slot.chooser)
                        when (slot.chooser) {
                            Chooser.HEAD -> ChooseCell(slot.chooser, selected = selected, hue = hue,
                                lit = { i -> t?.headsConfig?.enabled == true &&
                                    (if (i == 0) t.headsConfig.mainPlays else t.headsConfig.playheads.getOrNull(i)?.enabled == true) },
                                exists = { true }) { onChoose(slot.chooser, it) }
                            // Lanes that do not exist yet are drawn but cannot be chosen: "add" makes them.
                            // The next lane that does not exist yet is a "+": touching it adds one, as "add" does.
                            Chooser.LANE -> ChooseCell(slot.chooser, selected = selected, hue = hue,
                                lit = { i -> t?.modulationLanes?.getOrNull(i)?.let { it.isActive && !it.isMuted } == true },
                                exists = { i -> i < (t?.modulationLanes?.size ?: 0) },
                                next = t?.modulationLanes?.size ?: 0, onNext = { onKey(PanelKey.LANE_ADD) }) { onChoose(slot.chooser, it) }
                            // Every kind can be chosen: painting one on the ring makes it. Lit while it exists.
                            Chooser.TRIG -> ChooseCell(slot.chooser, selected = selected, hue = hue,
                                lit = { i -> t?.triggerLanes?.any { it.type.ordinal == i } == true },
                                exists = { true }) { onChoose(slot.chooser, it) }
                            Chooser.SCENE_BANK -> ChooseCell(slot.chooser, selected = selected, hue = hue,
                                lit = { false }, exists = { true }) { onChoose(slot.chooser, it) }
                            Chooser.LFO -> {
                                val lfos = t?.genericLfos.orEmpty()
                                ChooseCell(slot.chooser, selected = selected, hue = hue,
                                    lit = { i -> lfos.getOrNull(i)?.enabled == true },
                                    exists = { i -> i < lfos.size },
                                    next = lfos.size, onNext = { onKey(PanelKey.LFO_ADD) }) { onChoose(slot.chooser, it) }
                            }
                            Chooser.SLIDER -> {
                                val count = t?.genericConfig?.ccSliders?.size ?: 0
                                ChooseCell(slot.chooser, selected = selected, hue = hue,
                                    lit = { i -> i < count }, exists = { i -> i < count }) { onChoose(slot.chooser, it) }
                            }
                            // Like lanes: a mapping that does not exist is drawn but not chosen; "add" makes it.
                            Chooser.MAPPING -> {
                                val count = patch.vectorPad.ccMappings.size
                                ChooseCell(slot.chooser, selected = selected, hue = hue,
                                    lit = { i -> i < count }, exists = { i -> i < count }) { onChoose(slot.chooser, it) }
                            }
                        }
                    }
                    is Slot.Param -> {
                        val spec = Params[slot.id] ?: return@Box
                        val index = indexFor(spec.scope)
                        val address = ParamAddress(spec.id, track, step, index)
                        val domain = spec.domainAt(patch, address)
                        val value = sessionValues[spec.id] ?: spec.get(patch, address)
                        if (!spec.command && spec.scope != ParamScope.PATCH && !spec.present(patch, address)) {
                            // Nothing there to set: no note chosen, a lane or lock that does not exist.
                            Absent(spec.label(patch, address), legend)
                        } else if (slot.segments) {
                            SegmentsCell(spec, domain, value, hue, onTouch = { onTouch(address) }, onSet = { onSet(address, it) })
                        } else {
                            Cell(spec, domain, spec.label(patch, address), address, value, hue, legend, tall = p.rows == 2,
                                read = { id -> Params[id]?.get(patch, address.copy(id = id)) ?: 0f },
                                clipboard = clipboard, onTouch = { onTouch(address) }, onSet = { onSet(address, it) },
                                learn = learn, pick = if (pickable(spec)) ({ onPick(address) }) else null,
                                unit = spec.unitAt(patch, address))
                        }
                    }
                }
            }
        }
    }
}

/**
 * One parameter: its picture, its number, and its name when the legend is on.
 *
 * Drag up or down from anywhere in it; the drag is relative, so touching never jumps the value.
 * A choice of four or fewer also steps on a tap. Hold for its actions.
 */
@Composable
private fun Cell(
    spec: ParamSpec,
    domain: Domain,
    label: String,
    address: ParamAddress,
    value: Float,
    hue: Color,
    legend: Boolean,
    tall: Boolean,
    read: (ParamId) -> Float,
    clipboard: PanelClipboard,
    onTouch: () -> Unit,
    onSet: (Float) -> Unit,
    learn: CellLearn = CellLearn.NONE,
    pick: (() -> Unit)? = null,
    unit: String = spec.unit
) {
    val haptics = LocalHapticFeedback.current
    val learnt = learn.learnt(spec, address)
    val density = LocalDensity.current
    val latestValue by rememberUpdatedState(value)
    val dragStart = remember { mutableFloatStateOf(0f) }
    val positions = when (domain) {
        is Domain.Whole -> domain.last - domain.first + 1
        is Domain.Choice -> domain.options.size
        is Domain.Continuous, is Domain.Log -> 0
    }
    // The whole range is this far: a few millimetres a position, never too short or long a throw.
    val travelPx = with(density) { (if (positions > 0) (positions * 8).coerceIn(160, 320) else 240).dp.toPx() }
    val tapSteps = domain is Domain.Choice && domain.options.size <= 4
    val glyph = Glyphs[spec.id]
    val text = domain.format(value)

    fun set(v: Float) {
        val before = domain.snap(latestValue)
        val after = domain.snap(v)
        if (after == before) return
        onSet(after)
        if (positions in 1..64) {
            val crossedDefault = (before - domain.default) * (after - domain.default) <= 0f
            haptics.performHapticFeedback(if (crossedDefault) HapticFeedbackType.LongPress else HapticFeedbackType.TextHandleMove)
        }
    }

    val actions = {
        listOfNotNull(
            RingAction("default") { set(domain.default) },
            RingAction("random") { set(domain.denormalize(Random.nextFloat())) },
            RingAction("copy") { clipboard.copied = spec.id to latestValue },
            clipboard.copied?.takeIf { it.first == spec.id }?.let { (_, v) -> RingAction("paste") { set(v) } },
            if (learn.can(spec)) RingAction("learn") { learn.learn(address) } else null,
            if (learnt) RingAction("forget", destructive = true) { learn.forget(address) } else null
        )
    }

    Box(
        Modifier.fillMaxSize()
            .semantics {
                contentDescription = label
                stateDescription = listOf(text, unit, if (learnt) "learnt" else "").filter { it.isNotEmpty() }.joinToString(" ")
                progressBarRangeInfo = ProgressBarRangeInfo(value, domain.min..domain.max, (positions - 2).coerceAtLeast(0))
                setProgress { v -> set(v); true }
            }
            .panelPress(
                key = address,
                actions = actions,
                onDown = { onTouch(); dragStart.floatValue = latestValue },
                // A choice with a map opens it on a tap; dragging still steps through the list.
                onTap = { if (pick != null) pick() else if (tapSteps) set(if (value >= domain.max) domain.min else value + 1f) },
                // In the range's own terms, so a log range moves by ratios and a linear one by steps.
                onDrag = { up -> set(domain.denormalize(domain.normalize(dragStart.floatValue) + up / travelPx)) }
            )
            .padding(horizontal = 10.dp, vertical = 6.dp)
    ) {
        // A choice with a picture is the picture: "forward" next to an arrow says it twice.
        // Choices spelled as numbers (1/16, ×2) keep them.
        val showValue = glyph == null || domain !is Domain.Choice || text.firstOrNull()?.let { it.isDigit() || it in "+-×" } == true
        // Large for a number that is the picture (a tempo); a word stays at the number's size.
        val big = tall || (glyph == null && domain !is Domain.Choice)
        // Picture, then number, then name: the picture takes whatever height the row has, and
        // the name has the cell's whole width to itself, the way a label sits under a knob.
        Column(Modifier.fillMaxSize()) {
            if (glyph != null) {
                Canvas(Modifier.fillMaxWidth().weight(1f).padding(vertical = 2.dp)) {
                    with(glyph) { draw(value, domain.normalize(value), hue, Panel.Hairline) { id -> read(id) } }
                }
            } else {
                Spacer(Modifier.weight(1f))
            }
            if (showValue) Text(text, style = if (big) Panel.Large else Panel.Number, maxLines = 1,
                overflow = if (domain is Domain.Choice) TextOverflow.Ellipsis else TextOverflow.Clip)
            if (legend) Text(label, style = Panel.Small, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        // A knob on the desk turns this: one small square in the corner, one meaning.
        if (learnt) Canvas(Modifier.align(Alignment.TopEnd).size(5.dp)) { drawRect(Panel.Secondary) }
        // A map behind it: four small squares in the other corner.
        if (pick != null) Canvas(Modifier.align(Alignment.BottomEnd).size(9.dp)) {
            val s = 3.5.dp.toPx()
            for (x in 0..1) for (y in 0..1) drawRect(Panel.Secondary, Offset(x * (size.width - s), y * (size.height - s)), Size(s, s))
        }
    }
}

/**
 * MIDI Learn on a bank's cells: whether a cell's parameter has a hardware control, and what its hold
 * ring's learn and forget do. [NONE] for a bank that learns nothing.
 */
internal class CellLearn(
    val can: (ParamSpec) -> Boolean,
    val learnt: (ParamSpec, ParamAddress) -> Boolean,
    val learn: (ParamAddress) -> Unit,
    val forget: (ParamAddress) -> Unit
) {
    companion object {
        val NONE = CellLearn({ false }, { _, _ -> false }, {}, {})
    }
}

/**
 * A choice with every option in view, one touch each: the selected one is a field in the
 * track's colour, because it is that track's setting.
 */
@Composable
private fun SegmentsCell(spec: ParamSpec, choices: Domain, value: Float, hue: Color, onTouch: () -> Unit, onSet: (Float) -> Unit) {
    val domain = choices as? Domain.Choice ?: return
    val selected = domain.snap(value).toInt()
    Row(Modifier.fillMaxSize().padding(horizontal = 4.dp, vertical = 10.dp)
        .semantics { contentDescription = spec.name; stateDescription = domain.options[selected] }) {
        domain.options.forEachIndexed { i, option ->
            val on = i == selected
            Box(
                Modifier.weight(1f).fillMaxHeight().padding(2.dp).background(if (on) hue else Panel.Ground)
                    .panelPress(key = option, actions = { emptyList() }, onDown = onTouch, onTap = { onSet(i.toFloat()) }),
                contentAlignment = Alignment.Center
            ) {
                Text(option, style = Panel.Word.copy(color = if (on) Panel.Ground else Panel.Ink), maxLines = 1, overflow = TextOverflow.Clip)
            }
        }
    }
}

/**
 * An action: its word, and a picture where one says it better. A tap runs it. A key with nothing
 * to act on (a page past the last, a row not chosen) is grey, and a tap still reaches [onRun] so
 * the frame can say why.
 */
@Composable
private fun KeyCell(key: PanelKey, enabled: Boolean, lit: Boolean, actions: () -> List<RingAction>, onRun: () -> Unit) {
    val haptics = LocalHapticFeedback.current
    Column(
        Modifier.fillMaxSize().padding(4.dp)
            // A key that is a switch (the chain) is a white field while it is on.
            .background(if (lit) Panel.Ink else Panel.Ground)
            .semantics {
                contentDescription = key.word + when (key) { PanelKey.SHIFT_EARLIER -> " ←"; PanelKey.SHIFT_LATER -> " →"; else -> "" }
                if (lit) stateDescription = "on"
            }
            .panelPress(key = key, actions = actions, onTap = {
                haptics.performHapticFeedback(HapticFeedbackType.LongPress); onRun()
            }),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        val ink = when { lit -> Panel.Ground; !enabled -> Panel.Hairline; key.destructive -> Panel.Signal; else -> Panel.Ink }
        Canvas(Modifier.size(28.dp, 16.dp)) {
            val hair = 1.5.dp.toPx()
            val y = size.height / 2
            when (key) {
                PanelKey.SHIFT_EARLIER, PanelKey.SHIFT_LATER -> {
                    val back = key == PanelKey.SHIFT_EARLIER
                    val tip = if (back) 0f else size.width
                    val head = (if (back) 1f else -1f) * size.height * 0.45f
                    drawLine(ink, Offset(0f, y), Offset(size.width, y), hair)
                    drawLine(ink, Offset(tip, y), Offset(tip + head, y - kotlin.math.abs(head)), hair)
                    drawLine(ink, Offset(tip, y), Offset(tip + head, y + kotlin.math.abs(head)), hair)
                }
                PanelKey.ROLL -> for (k in 0 until 6) {
                    val h = size.height * listOf(0.9f, 0.4f, 0.7f, 0.2f, 1f, 0.5f)[k]
                    val x = size.width * (k + 0.5f) / 6
                    drawLine(ink, Offset(x, size.height), Offset(x, size.height - h), hair)
                }
                PanelKey.CLEAR, PanelKey.TRIG_CLEAR -> drawLine(ink, Offset(0f, y), Offset(size.width, y), hair)
                PanelKey.LANE_ADD, PanelKey.LFO_ADD -> {
                    drawLine(ink, Offset(size.width / 2 - y, y), Offset(size.width / 2 + y, y), hair)
                    drawLine(ink, Offset(size.width / 2, 0f), Offset(size.width / 2, size.height), hair)
                }
                PanelKey.LANE_REMOVE, PanelKey.LFO_REMOVE, PanelKey.DISCARD -> drawLine(ink, Offset(size.width / 2 - y, y), Offset(size.width / 2 + y, y), hair)
                PanelKey.BREED -> for (k in 0 until 4) {
                    val r = size.height * 0.22f
                    drawCircle(ink, r, Offset(size.width * (0.2f + 0.2f * k), y), style = androidx.compose.ui.graphics.drawscope.Stroke(hair))
                }
                PanelKey.KEEP -> {
                    drawLine(ink, Offset(size.width * 0.3f, y), Offset(size.width * 0.45f, size.height), hair)
                    drawLine(ink, Offset(size.width * 0.45f, size.height), Offset(size.width * 0.75f, 0f), hair)
                }
                PanelKey.TRANSPOSE_DOWN, PanelKey.TRANSPOSE_UP, PanelKey.OCTAVE_DOWN, PanelKey.OCTAVE_UP -> {
                    val up = key == PanelKey.TRANSPOSE_UP || key == PanelKey.OCTAVE_UP
                    val tip = if (up) 0f else size.height
                    val head = size.height * 0.45f * (if (up) 1f else -1f)
                    drawLine(ink, Offset(size.width / 2, 0f), Offset(size.width / 2, size.height), hair)
                    drawLine(ink, Offset(size.width / 2, tip), Offset(size.width / 2 - kotlin.math.abs(head), tip + head), hair)
                    drawLine(ink, Offset(size.width / 2, tip), Offset(size.width / 2 + kotlin.math.abs(head), tip + head), hair)
                }
                PanelKey.ACID_GENERATE -> {
                    val pts = listOf(0.8f, 0.3f, 0.6f, 0.1f, 0.9f, 0.4f)
                    for (k in 0 until pts.size - 1) {
                        val x0 = size.width * k / (pts.size - 1)
                        val x1 = size.width * (k + 1) / (pts.size - 1)
                        drawLine(ink, Offset(x0, size.height * pts[k]), Offset(x1, size.height * pts[k + 1]), hair)
                    }
                }
                // The rest are their word alone: a letter for a corner or a snapshot, a verb.
                else -> Unit
            }
        }
        Text(key.word, style = Panel.Word.copy(color = ink), modifier = Modifier.padding(top = 4.dp))
    }
}

/**
 * Which one the page edits, numbered, all in view. The chosen one is a white field because it
 * is a place; a number in the track's colour is one that plays, grey one that does not.
 */
@Composable
private fun ChooseCell(
    chooser: Chooser, selected: Int, hue: Color, lit: (Int) -> Boolean, exists: (Int) -> Boolean,
    next: Int = -1, onNext: () -> Unit = {}, onChoose: (Int) -> Unit
) {
    Row(Modifier.fillMaxSize().padding(horizontal = 4.dp, vertical = 10.dp)
        .semantics { contentDescription = chooser.word; stateDescription = chooser.names?.getOrNull(selected) ?: "${selected + 1}" }) {
        for (i in 0 until chooser.count) {
            val there = exists(i)
            val on = i == selected && there
            Box(
                Modifier.weight(1f).fillMaxHeight().padding(2.dp).background(if (on) Panel.Ink else Panel.Ground)
                    .panelPress(key = i, actions = { emptyList() }, onTap = { if (there) onChoose(i) else if (i == next) onNext() }),
                contentAlignment = Alignment.Center
            ) {
                // Sixteen to a row leaves no room for the large figures.
                val name = chooser.names?.getOrNull(i)
                Text(name ?: when { there -> "${i + 1}"; i == next -> "+"; else -> "·" }, style = (when {
                    name != null -> Panel.Word
                    chooser.count > 8 -> Panel.Small
                    else -> Panel.Number
                }).copy(color = when {
                    on -> Panel.Ground
                    lit(i) -> hue
                    there || i == next -> Panel.Secondary
                    else -> Panel.Hairline
                }))
            }
        }
    }
}

/**
 * Something played, not set: touch one of its options and it engages, lift and it releases. A
 * second finger moving onto another option changes it, as a hardware strip does.
 */
@Composable
private fun StripCell(strip: StripKind, hue: Color, onHold: (Int?) -> Unit) {
    val haptics = LocalHapticFeedback.current
    val held = remember { mutableStateOf<Int?>(null) }
    val latestHold by rememberUpdatedState(onHold)
    Column(Modifier.fillMaxSize().padding(horizontal = 4.dp, vertical = 6.dp)
        .semantics { contentDescription = strip.word; stateDescription = held.value?.toString() ?: "off" }) {
        Box(Modifier.fillMaxWidth().weight(1f)
            .pointerInput(strip) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    fun optionAt(x: Float) = (x / (size.width / strip.options.size)).toInt().coerceIn(0, strip.options.size - 1)
                    var at = optionAt(down.position.x)
                    held.value = at; latestHold(strip.options[at])
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    while (true) {
                        val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) break
                        change.consume()
                        val next = optionAt(change.position.x)
                        if (next != at) { at = next; held.value = at; latestHold(strip.options[at]); haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove) }
                    }
                    held.value = null
                    latestHold(null)
                }
            }) {
            Row(Modifier.fillMaxSize()) {
                strip.options.forEachIndexed { i, option ->
                    val on = held.value == i
                    Box(Modifier.weight(1f).fillMaxHeight().padding(2.dp).background(if (on) Panel.Ink else Panel.Ground),
                        contentAlignment = Alignment.Center) {
                        Text("$option", style = Panel.Number.copy(color = if (on) Panel.Ground else hue))
                    }
                }
            }
        }
        Text(strip.word, style = Panel.Small, maxLines = 1)
    }
}

/** A cell whose parameter has nothing at this address: its name, and a dash. */
@Composable
private fun Absent(label: String, legend: Boolean) {
    Column(Modifier.fillMaxSize().padding(horizontal = 10.dp, vertical = 6.dp)) {
        Spacer(Modifier.weight(1f))
        Text("—", style = Panel.Number.copy(color = Panel.Hairline))
        if (legend) Text(label, style = Panel.Small.copy(color = Panel.Hairline), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
