package com.atomoutput.kollatz.ui.panel

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import com.atomoutput.kollatz.R
import com.atomoutput.kollatz.viewmodel.PanelMode

/**
 * The selected key in every row is a filled field: white for a place (a page, a mode), the
 * track's own colour for a track. One shape means "selected" everywhere in the frame.
 */
@Composable
internal fun PageKeys(
    pages: List<Page>,
    selected: String?,
    subPage: Int,
    subPageCount: Int,
    modifier: Modifier = Modifier,
    onSelect: (Page) -> Unit
) {
    Row(modifier.fillMaxWidth().height(FrameLayout.KEYS.dp)) {
        pages.forEach { page ->
            val on = page.word == selected
            Box(
                Modifier.weight(1f).fillMaxHeight().padding(2.dp)
                    .background(if (on) Panel.Ink else Panel.Ground)
                    .semantics {
                        contentDescription = page.word; this.selected = on; role = Role.Tab
                        if (on && subPageCount > 1) stateDescription = "${subPage + 1} / $subPageCount"
                    }
                    .panelPress(key = page.word, actions = { emptyList() }, onTap = { onSelect(page) }),
                contentAlignment = Alignment.Center
            ) {
                // One line always: a word that does not fit is cut, never broken across two.
                Text(page.word, maxLines = 1, softWrap = false, style = Panel.Word.copy(color = when {
                    on -> Panel.Ground
                    page.built -> Panel.Ink
                    else -> Panel.Secondary
                }))
                // Numbered sub-pages on the same key: a square each, the current one filled.
                // Tapping the selected key again moves to the next.
                if (on && subPageCount > 1) {
                    Canvas(Modifier.align(Alignment.BottomCenter).padding(bottom = 5.dp).size((subPageCount * 7).dp, 4.dp)) {
                        val w = size.width / subPageCount
                        for (k in 0 until subPageCount) {
                            val tl = Offset(k * w + w * 0.15f, 0f)
                            val s = Size(w * 0.7f, size.height)
                            if (k == subPage) drawRect(Panel.Ground, tl, s) else drawRect(Panel.Ground, tl, s, style = Stroke(1.dp.toPx()))
                        }
                    }
                }
            }
        }
    }
}

/** One track's key: its number in its colour, a bar above it while it sounds, struck through when muted. */
@Composable
internal fun TrackKeys(
    count: Int,
    selected: Int,
    muted: (Int) -> Boolean,
    soloed: (Int) -> Boolean,
    sounding: (Int) -> Boolean,
    modifier: Modifier = Modifier,
    bank: Int = 0,
    onBank: (Int) -> Unit = {},
    name: (Int) -> String? = { null },
    actions: (Int) -> List<RingAction> = { emptyList() },
    onSelect: (Int) -> Unit,
    onMute: (Int) -> Unit,
    onSolo: (Int) -> Unit
) {
    // Eight keys at a time; a project with more tracks gets a key for the other eight.
    val banked = count > 8
    val first = if (banked) bank.coerceIn(0, 1) * 8 else 0
    val last = minOf(count, first + 8)
    Row(modifier.fillMaxWidth().height(FrameLayout.KEYS.dp)) {
        for (i in first until last) {
            TrackKey(i, i == selected, muted(i), soloed(i), sounding, Modifier.weight(1f).fillMaxHeight(), onSelect, onMute, onSolo,
                name(i), actions)
        }
        if (banked) {
            val other = 1 - bank.coerceIn(0, 1)
            val name = stringResource(R.string.frame_track_bank, other * 8 + 1, minOf(count, other * 8 + 8))
            Box(
                Modifier.weight(1f).fillMaxHeight().padding(2.dp)
                    .semantics { contentDescription = name }
                    .panelPress(key = "bank", actions = { emptyList() }, onTap = { onBank(other) }),
                contentAlignment = Alignment.Center
            ) {
                Text("%02d–%02d".format(other * 8 + 1, minOf(count, other * 8 + 8)), style = Panel.Small.copy(color = Panel.Ink))
            }
        }
    }
}

/**
 * One track: its number in its hue, filled when chosen, struck through when muted, underlined when
 * soloed, and a bar above that lights while it sounds. [name] under the number says what it plays
 * (the drum machine's code, or the track's own label), so a track is an instrument and not only a
 * number. Tap to choose it. Flick it down to mute it and up to solo it, one gesture each, as a
 * drum machine's mute keys are one press. Hold for mute and solo, then [actions] (copy, paste, clear).
 */
@Composable
internal fun TrackKey(
    i: Int,
    on: Boolean,
    mute: Boolean,
    solo: Boolean,
    sounding: (Int) -> Boolean,
    modifier: Modifier,
    onSelect: (Int) -> Unit,
    onMute: (Int) -> Unit,
    onSolo: (Int) -> Unit,
    name: String? = null,
    actions: (Int) -> List<RingAction> = { emptyList() }
) {
    val hue = Panel.track(i)
    val flick = with(androidx.compose.ui.platform.LocalDensity.current) { FLICK_DP.dp.toPx() }
    var travel by androidx.compose.runtime.remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
    Box(
        modifier.padding(2.dp)
            .background(if (on) hue else Panel.Ground)
            .semantics {
                contentDescription = listOfNotNull("track ${i + 1}", name).joinToString(" ")
                this.selected = on
                stateDescription = listOfNotNull("muted".takeIf { mute }, "soloed".takeIf { solo }).joinToString(", ")
            }
            .panelPress(key = i, onTap = { onSelect(i) }, actions = {
                listOf(
                    RingAction(if (mute) "unmute" else "mute") { onMute(i) },
                    RingAction(if (solo) "unsolo" else "solo") { onSolo(i) }
                ) + actions(i)
            }, onDrag = { up -> travel = up }, onDragEnd = {
                when {
                    travel <= -flick -> onMute(i)
                    travel >= flick -> onSolo(i)
                }
                travel = 0f
            })
            // While a flick is under way, the key leans the way it is going.
            .offset { androidx.compose.ui.unit.IntOffset(0, (-travel).coerceIn(-flick, flick).toInt() / 3) },
        contentAlignment = Alignment.Center
    ) {
        // The bar above the number lights while the track sounds, in every mode.
        Canvas(Modifier.fillMaxWidth().height(4.dp).align(Alignment.TopCenter)) {
            if (sounding(i)) drawRect(if (on) Panel.Ground else hue, Offset(size.width * 0.3f, 0f), Size(size.width * 0.4f, size.height))
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                "%02d".format(i + 1),
                style = Panel.Number.copy(
                    color = when { on -> Panel.Ground; mute -> Panel.Secondary; else -> hue },
                    textDecoration = if (mute) TextDecoration.LineThrough else null
                )
            )
            if (!name.isNullOrBlank()) Text(
                name, maxLines = 1,
                style = Panel.Small.copy(fontSize = Panel.Small.fontSize * 0.85f, lineHeight = Panel.Small.fontSize * 0.9f,
                    color = if (on) Panel.Ground else Panel.Secondary)
            )
        }
        if (solo) Box(Modifier.align(Alignment.BottomCenter).padding(bottom = 4.dp).size(12.dp, 2.dp)
            .background(if (on) Panel.Ground else Panel.Ink))
    }
}

/**
 * Every track at once, eight to a row: the full-screen ring has the room, so there is no bank to
 * switch. Each key is a [TrackKey], and under each row of them a row of mute keys ([MuteKey]): one
 * touch to mute, as playing needs, where the frame's track key wants a hold.
 */
@Composable
internal fun TrackGrid(
    count: Int,
    selected: Int,
    muted: (Int) -> Boolean,
    soloed: (Int) -> Boolean,
    sounding: (Int) -> Boolean,
    rowHeight: Dp,
    modifier: Modifier = Modifier,
    muteHeight: Dp = rowHeight,
    name: (Int) -> String? = { null },
    actions: (Int) -> List<RingAction> = { emptyList() },
    onSelect: (Int) -> Unit,
    onMute: (Int) -> Unit,
    onSolo: (Int) -> Unit
) {
    Column(modifier.fillMaxWidth()) {
        for (row in 0 until (count + 7) / 8) {
            Row(Modifier.fillMaxWidth().height(rowHeight)) {
                for (col in 0 until 8) {
                    val i = row * 8 + col
                    if (i < count) TrackKey(i, i == selected, muted(i), soloed(i), sounding, Modifier.weight(1f).fillMaxHeight(),
                        onSelect, onMute, onSolo, name(i), actions)
                    else Box(Modifier.weight(1f))
                }
            }
            Row(Modifier.fillMaxWidth().height(muteHeight)) {
                for (col in 0 until 8) {
                    val i = row * 8 + col
                    if (i < count) MuteKey(i, muted(i), soloed(i), sounding, Modifier.weight(1f).fillMaxHeight(), onMute, onSolo)
                    else Box(Modifier.weight(1f))
                }
            }
        }
    }
}

/**
 * A track's mute, one touch: a bar in its colour while it can be heard, flashing white as it
 * sounds; an empty outline when muted; a white line under it when soloed. Hold for solo.
 */
@Composable
internal fun MuteKey(
    i: Int,
    mute: Boolean,
    solo: Boolean,
    sounding: (Int) -> Boolean,
    modifier: Modifier,
    onMute: (Int) -> Unit,
    onSolo: (Int) -> Unit
) {
    val hue = Panel.track(i)
    Box(
        modifier.padding(2.dp)
            .semantics {
                contentDescription = "mute ${i + 1}"
                this.selected = mute
                stateDescription = listOfNotNull("muted".takeIf { mute }, "soloed".takeIf { solo }).joinToString(", ")
            }
            .panelPress(key = "mute$i", onTap = { onMute(i) }, actions = {
                listOf(RingAction(if (solo) "unsolo" else "solo") { onSolo(i) })
            }),
        contentAlignment = Alignment.Center
    ) {
        Canvas(Modifier.fillMaxWidth(0.62f).height(10.dp)) {
            if (mute) drawRect(Panel.Hairline, style = androidx.compose.ui.graphics.drawscope.Stroke(1.dp.toPx()))
            else drawRect(if (sounding(i)) Panel.Ink else hue)
        }
        if (solo) Box(Modifier.align(Alignment.BottomCenter).padding(bottom = 4.dp).size(18.dp, 2.dp).background(Panel.Ink))
    }
}

/** The four modes: a small picture and a word each. */
@Composable
internal fun ModeKeys(selected: PanelMode, height: Dp, modifier: Modifier = Modifier, onSelect: (PanelMode) -> Unit) {
    Row(modifier.fillMaxWidth().height(height)) {
        PanelMode.keyed.forEach { mode -> ModeKey(mode, mode == selected, Modifier.weight(1f).fillMaxHeight(), onSelect) }
    }
}

/**
 * The same four keys down the left edge, for a phone on its side: there the height is too short
 * for them to have a row, and putting them in the page keys' row made the column so wide that the
 * ring was left a third of the screen.
 */
@Composable
internal fun ModeRail(selected: PanelMode, width: Dp, modifier: Modifier = Modifier, onSelect: (PanelMode) -> Unit) {
    Column(modifier.width(width).fillMaxHeight()) {
        PanelMode.keyed.forEach { mode -> ModeKey(mode, mode == selected, Modifier.weight(1f).fillMaxWidth(), onSelect) }
    }
}

@Composable
private fun ModeKey(mode: PanelMode, on: Boolean, modifier: Modifier, onSelect: (PanelMode) -> Unit) {
    val ink = if (on) Panel.Ground else Panel.Secondary
    Column(
        modifier.padding(2.dp)
            .background(if (on) Panel.Ink else Panel.Ground)
            .semantics { contentDescription = mode.word; this.selected = on; role = Role.Tab }
            .panelPress(key = mode, actions = { emptyList() }, onTap = { onSelect(mode) }),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Canvas(Modifier.size(22.dp, 14.dp)) { modePicture(mode, ink) }
        Text(mode.word, style = Panel.Small.copy(color = ink), maxLines = 1, modifier = Modifier.padding(top = 2.dp))
    }
}

/** Pictures of what each mode's display shows: a ring, a wave, faders, pads. */
private fun DrawScope.modePicture(mode: PanelMode, ink: Color) {
    val hair = 1.5.dp.toPx()
    when (mode) {
        PanelMode.PATTERN -> {
            val r = size.height / 2 - hair
            drawCircle(ink, r, center, style = Stroke(hair))
            drawArc(ink, -90f, 110f, false, Offset(center.x - r, center.y - r), Size(r * 2, r * 2), style = Stroke(hair * 2.5f))
        }
        PanelMode.SOUND -> {
            val n = 6
            for (i in 0 until n) {
                val x0 = size.width * i / n
                val x1 = size.width * (i + 1) / n
                val y0 = if (i % 2 == 0) size.height * 0.8f else size.height * 0.2f
                val y1 = if (i % 2 == 0) size.height * 0.2f else size.height * 0.8f
                drawLine(ink, Offset(x0, y0), Offset(x1, y1), hair)
            }
        }
        PanelMode.MIX -> listOf(0.5f, 0.9f, 0.65f, 0.35f).forEachIndexed { i, h ->
            val w = size.width / 4
            drawRect(ink, Offset(w * i + w * 0.2f, size.height * (1 - h)), Size(w * 0.6f, size.height * h))
        }
        PanelMode.SETUP, PanelMode.PROJECT -> Unit
        PanelMode.PLAY -> {
            val w = size.width / 2 - hair
            val h = size.height / 2 - hair
            drawRect(ink, Offset(0f, 0f), Size(w, h))
            drawRect(ink, Offset(w + hair * 2, 0f), Size(w, h), style = Stroke(hair))
            drawRect(ink, Offset(0f, h + hair * 2), Size(w, h), style = Stroke(hair))
            drawRect(ink, Offset(w + hair * 2, h + hair * 2), Size(w, h), style = Stroke(hair))
        }
    }
}

/** A key with no picture of its own: a word on the ground, a field when selected. */
@Composable
internal fun WordKey(word: String, on: Boolean, modifier: Modifier = Modifier, onTap: () -> Unit) {
    Box(
        modifier.padding(2.dp).background(if (on) Panel.Ink else Panel.Ground)
            .semantics { contentDescription = word; selected = on }
            .panelPress(key = word, actions = { emptyList() }, onTap = onTap),
        contentAlignment = Alignment.Center
    ) {
        Text(word, style = Panel.Word.copy(color = if (on) Panel.Ground else Panel.Ink))
    }
}

@Composable
internal fun Placeholder(text: String, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text(text, style = Panel.Small) }
}

/**
 * What track [i] plays, in a word for its key: its own label if it has one, else its drum
 * machine's code while the internal voice plays its channel. Null for a track that only sends MIDI
 * and has no label: its number is all there is to say.
 */
internal fun trackName(patch: com.atomoutput.kollatz.data.GlitchPatch,
                       destinations: com.atomoutput.kollatz.data.ChannelDestinations, i: Int): String? {
    val track = patch.tracks.getOrNull(i) ?: return null
    track.genericConfig.label.trim().takeIf { it.isNotEmpty() }?.let { return it.lowercase().take(6) }
    val channel = com.atomoutput.kollatz.data.internalChannelForTrack(i, patch.tracks)
    if (destinations.forChannel(channel) == com.atomoutput.kollatz.data.MidiDestination.EXTERNAL) return null
    return patch.internalParts.forChannel(channel).machine
        .takeIf { it != com.atomoutput.kollatz.data.DrumMachine.NONE }?.code?.lowercase()
}

/** How far a track key is flicked, up or down, to solo or mute it. */
private const val FLICK_DP = 20f
