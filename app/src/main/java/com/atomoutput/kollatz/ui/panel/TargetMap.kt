package com.atomoutput.kollatz.ui.panel

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.atomoutput.kollatz.R
import com.atomoutput.kollatz.param.MidiParams
import com.atomoutput.kollatz.param.ModDestinationMap
import com.atomoutput.kollatz.param.TargetCatalog
import com.atomoutput.kollatz.viewmodel.Pick
import com.atomoutput.kollatz.viewmodel.SequencerViewModel

/**
 * Where the target map's families and tiles go, in pixels: kept apart from the drawing so it can be
 * checked without a screen.
 *
 * Each family's word stands in a column at the left, its tiles in rows to the right, every family
 * starting a row of its own. A row holds the fewest tiles that still lets every row be at least
 * [minRow] tall, so tiles are as large as the count allows and nothing is ever scrolled; with too
 * many even for eight a row, the rows shrink rather than overflow. What is left over is shared above
 * and below, so a short map sits in the middle of the display.
 */
internal object TargetMapLayout {

    data class Tile(val family: Int, val item: Int, val left: Float, val top: Float, val width: Float, val height: Float) {
        fun contains(x: Float, y: Float): Boolean = x >= left && x <= left + width && y >= top && y <= top + height
    }

    data class Heading(val family: Int, val left: Float, val top: Float, val width: Float, val height: Float)

    data class Result(val tiles: List<Tile>, val headings: List<Heading>, val perRow: Int, val rowHeight: Float)

    const val FEWEST = 3
    const val MOST = 8

    fun of(sizes: List<Int>, width: Float, height: Float, heading: Float, gap: Float, minRow: Float, maxRow: Float): Result {
        if (sizes.all { it <= 0 } || width <= heading || height <= 0f) return Result(emptyList(), emptyList(), FEWEST, 0f)
        fun rows(per: Int) = sizes.sumOf { (it + per - 1) / per }
        fun fit(per: Int) = (height - gap * (rows(per) - 1)) / rows(per)
        val per = (FEWEST..MOST).firstOrNull { fit(it) >= minRow } ?: MOST
        val row = fit(per).coerceAtMost(maxRow)
        val tileW = (width - heading - gap * per) / per
        val used = rows(per) * row + (rows(per) - 1) * gap
        var y = ((height - used) / 2).coerceAtLeast(0f)
        val tiles = mutableListOf<Tile>()
        val headings = mutableListOf<Heading>()
        sizes.forEachIndexed { f, n ->
            if (n <= 0) return@forEachIndexed
            headings += Heading(f, 0f, y, heading, row)
            for (k in 0 until n) {
                tiles += Tile(f, k, heading + gap + (k % per) * (tileW + gap), y + (k / per) * (row + gap), tileW, row)
            }
            y += ((n + per - 1) / per) * (row + gap)
        }
        return Result(tiles, headings, per, row)
    }
}

/** One tile: what it is (to match the one chosen), its name, its value now on 0..127, and who else moves it. */
private data class MapTile(val key: String, val name: String, val value: Int?, val usedBy: String?, val choose: () -> Unit)

private data class MapFamily(val word: String, val tiles: List<MapTile>)

/**
 * Everything a lane, an LFO or a part's modulator can move, at once, in the display: the faster way
 * to point one than stepping through a list. Opened by touching the lane's or LFO's target or the
 * mod page's destination, or by adding a lane or LFO; one touch on a tile points it there and gives
 * the display back, and touching anywhere else, the cell again or back closes it unchanged.
 *
 * Each tile is a setting, by name, under its family's word: the page it lives on. Its value now is
 * a bar along its foot, in the track's colour; the one already chosen is the white field; the
 * numbers in its corner are the track's other lanes, or LFOs, that already move it. The modulator's
 * map ([ModDestinationMap]) has its off first, and no numbers: a part has one modulator.
 */
@Composable
internal fun TargetMap(viewModel: SequencerViewModel, side: Dp, focused: Int, pick: Pick) {
    val patch by viewModel.patch.collectAsState()
    val track = patch.tracks.getOrNull(focused) ?: return
    val hue = Panel.track(focused)
    val current: String?
    val families: List<MapFamily>
    when (pick) {
        is Pick.Mod -> {
            current = patch.internalParts.forChannel(pick.index).modDestination.name
            families = ModDestinationMap.families(patch, pick.index).map { f ->
                MapFamily(f.word, f.items.map { item ->
                    MapTile(item.destination.name, item.name, item.value, null) {
                        viewModel.chooseModDestination(focused, pick.index, item.destination)
                    }
                })
            }
        }
        is Pick.Lane, is Pick.Lfo -> {
            val lane = pick is Pick.Lane
            current = when (pick) {
                is Pick.Lane -> track.modulationLanes.getOrNull(pick.index)?.targetParam?.wireName
                else -> track.genericLfos.getOrNull(pick.index)?.let(MidiParams::lfoTarget)?.wireName
            }
            val usedBy: Map<String, String> = when (pick) {
                is Pick.Lane -> track.modulationLanes.mapIndexedNotNull { i, l -> if (i == pick.index) null else l.targetParam.wireName to i + 1 }
                else -> track.genericLfos.mapIndexedNotNull { i, l -> if (i == pick.index) null else MidiParams.lfoTarget(l)?.let { it.wireName to i + 1 } }
            }.groupBy({ it.first }, { it.second }).mapValues { (_, n) -> n.joinToString(" ") }
            families = TargetCatalog.families(patch, track, velocity = lane).map { f ->
                MapFamily(f.word, f.items.map { item ->
                    val wire = item.target.wireName
                    MapTile(wire, item.name, item.value, usedBy[wire]) {
                        if (pick is Pick.Lane) viewModel.chooseLaneTarget(focused, pick.index, item.target)
                        else viewModel.chooseLfoTarget(focused, pick.index, item.target)
                    }
                })
            }
        }
    }

    // The tiles come in as a quick raster sweep from the first, so the map is seen to open.
    val open = remember(pick) { Animatable(0f) }
    LaunchedEffect(pick) { open.animateTo(1f, tween(RingMotion.SWEEP_NS.toInt() / 1_000_000, easing = LinearEasing)) }

    val density = LocalDensity.current
    val sizes = families.map { it.tiles.size }
    val layout = remember(sizes, side, density) {
        with(density) {
            TargetMapLayout.of(sizes, side.toPx() - 8.dp.toPx(), side.toPx() - 8.dp.toPx(),
                heading = 64.dp.toPx(), gap = 4.dp.toPx(), minRow = 42.dp.toPx(), maxRow = 64.dp.toPx())
        }
    }
    val count = layout.tiles.size.coerceAtLeast(1)

    Box(
        Modifier.size(side).background(Panel.Ground)
            // A touch between the tiles closes the map, leaving the target as it was.
            .pointerInput(pick) { detectTapGestures { viewModel.panel.pick(null) } }
    ) {
        if (layout.tiles.isEmpty()) {
            Text(stringResource(R.string.map_nothing), style = Panel.Word, modifier = Modifier.align(Alignment.Center))
            return@Box
        }
        val inset = 4.dp
        for (h in layout.headings) {
            val family = families[h.family]
            Box(Modifier.offset(inset + with(density) { h.left.toDp() }, inset + with(density) { h.top.toDp() })
                .size(with(density) { h.width.toDp() }, with(density) { h.height.toDp() }), contentAlignment = Alignment.CenterStart) {
                Text(family.word, style = Panel.Small, maxLines = 1, overflow = TextOverflow.Clip)
            }
        }
        layout.tiles.forEachIndexed { k, t ->
            val family = families[t.family]
            val tile = family.tiles[t.item]
            val chosen = tile.key == current
            val others = tile.usedBy
            val usedText = others?.let { stringResource(R.string.map_used_by, it) }
            Box(
                Modifier.offset(inset + with(density) { t.left.toDp() }, inset + with(density) { t.top.toDp() })
                    .size(with(density) { t.width.toDp() }, with(density) { t.height.toDp() })
                    .graphicsLayer { alpha = ((open.value * (count + 4) - k) / 4f).coerceIn(0f, 1f) }
                    .background(if (chosen) Panel.Ink else Panel.Ground)
                    .semantics {
                        contentDescription = "${family.word} ${tile.name}"
                        if (chosen) selected = true
                        if (usedText != null) stateDescription = usedText
                    }
                    .panelPress(key = tile.key, actions = { emptyList() }, onTap = {
                        tile.choose()
                        viewModel.panel.pick(null)
                    })
            ) {
                Canvas(Modifier.fillMaxSize()) {
                    val hair = 1.dp.toPx()
                    if (!chosen) drawRect(Panel.Hairline, style = Stroke(hair))
                    // Its value now, along its foot.
                    tile.value?.let { v ->
                        val bar = 3.dp.toPx()
                        val inner = size.width - hair * 4
                        drawRect(if (chosen) Panel.Ground else Panel.Hairline, Offset(hair * 2, size.height - bar - hair * 2), Size(inner, bar))
                        drawRect(if (chosen) Panel.Ground else hue, Offset(hair * 2, size.height - bar - hair * 2), Size(inner * v / 127f, bar))
                    }
                }
                Column(Modifier.fillMaxSize().padding(horizontal = 6.dp, vertical = 4.dp)) {
                    Text(tile.name, style = Panel.Small.copy(color = if (chosen) Panel.Ground else Panel.Ink),
                        maxLines = if (t.height >= with(density) { 50.dp.toPx() }) 2 else 1, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.weight(1f))
                    Spacer(Modifier.fillMaxWidth().height(6.dp))
                }
                if (others != null) {
                    Text(others, style = Panel.Small.copy(color = if (chosen) Panel.Ground else hue),
                        modifier = Modifier.align(Alignment.TopEnd).padding(end = 4.dp, top = 2.dp), maxLines = 1)
                }
            }
        }
    }
}
