package com.atomoutput.kollatz.ui.panel

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.atomoutput.kollatz.audio.WalkPicture
import com.atomoutput.kollatz.param.ParamAddress
import com.atomoutput.kollatz.data.MidiDestination
import com.atomoutput.kollatz.param.MidiParams
import com.atomoutput.kollatz.param.VoiceParams
import com.atomoutput.kollatz.ui.components.rememberPartPicture
import com.atomoutput.kollatz.ui.components.rememberPartTrace
import com.atomoutput.kollatz.audio.Meters
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import com.atomoutput.kollatz.ui.audible
import com.atomoutput.kollatz.logic.PatternSource
import com.atomoutput.kollatz.data.PatchValidation
import com.atomoutput.kollatz.audio.AudioEngine
import com.atomoutput.kollatz.viewmodel.SequencerViewModel
import kotlin.math.abs

/** Which of the internal voice's three Walks a sound page is about. */
internal enum class Walk { WAVEFORM, CONTOUR, MODULATOR }

/**
 * The internal voice, live: the Walk the page is about, large, and the other two small beneath
 * it. Each breakpoint is drawn at its value, spaced by its duration, with a hairline back to where
 * it started, so drift is seen leaving and gravity seen pulling. The head moves while a note sounds.
 *
 * Flick sideways across it for the next or previous waveform seed: a seed is a whole waveform's
 * name, so it is browsed, not set.
 */
@Composable
internal fun VoiceDisplay(viewModel: SequencerViewModel, side: Dp, focused: Int, channel: Int, main: Walk) {
    val haptics = LocalHapticFeedback.current
    val parts by viewModel.internalParts.collectAsState()
    val part = parts.forChannel(channel)
    val picture by rememberPartPicture(channel, part)
    val trace = rememberPartTrace(channel)
    val hue = Panel.track(focused)
    val latestSeed by rememberUpdatedState(part.walk.seed)
    val measurer = rememberTextMeasurer()

    Column(
        Modifier.size(side).background(Panel.Ground).padding(12.dp)
            .semantics { contentDescription = "voice"; stateDescription = "seed ${part.walk.seed}" }
            .pointerInput(channel) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    var dx = 0f
                    drag(down.id) { change -> dx = change.position.x - down.position.x }
                    if (abs(dx) > 64.dp.toPx()) {
                        val next = (latestSeed + if (dx < 0) 1 else -1).coerceIn(0L, 99_999L)
                        viewModel.setParam(ParamAddress(VoiceParams.SEED.id, focused, 0, channel), next.toFloat())
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    }
                }
            }
    ) {
        val order = listOf(main) + Walk.entries.filter { it != main }
        fun pictureOf(w: Walk): WalkPicture = when (w) {
            Walk.WAVEFORM -> picture.waveform
            Walk.CONTOUR -> picture.contour
            Walk.MODULATOR -> picture.modulator
        }
        Canvas(Modifier.fillMaxWidth().weight(2f)) {
            // The sound coming out, traced behind the waveform that makes it.
            if (order[0] == Walk.WAVEFORM) trace.value?.let { trace(it) }
            walk(pictureOf(order[0]), hue, unipolar = order[0] == Walk.CONTOUR)
        }
        Row(Modifier.fillMaxWidth().weight(1f).padding(top = 12.dp)) {
            for (w in order.drop(1)) {
                Canvas(Modifier.weight(1f).fillMaxHeight().padding(end = 8.dp)) {
                    walk(pictureOf(w), Panel.Secondary, unipolar = w == Walk.CONTOUR)
                }
            }
        }
        Canvas(Modifier.fillMaxWidth().height(18.dp)) {
            val text = measurer.measure("%05d".format(part.walk.seed.coerceIn(0L, 99_999L)), Panel.Small)
            drawText(text, topLeft = Offset(0f, 0f))
        }
    }
}

/**
 * The part's output, half the trace wide, started on a rising zero crossing so it stands still. Drawn
 * at its real amplitude: a quiet part is a small trace.
 */
private fun DrawScope.trace(samples: FloatArray) {
    if (!Meters.audible(samples)) return
    val window = samples.size / 2
    val start = Meters.traceStart(samples, window)
    val path = Path()
    for (k in 0 until window) {
        val x = size.width * k / (window - 1)
        val y = size.height * (0.5f - 0.5f * samples[start + k].coerceIn(-1f, 1f))
        if (k == 0) path.moveTo(x, y) else path.lineTo(x, y)
    }
    drawPath(path, Panel.Secondary, style = Stroke(1.dp.toPx()))
}

/** One Walk: a closed line through its breakpoints, each tethered to its origin, and the head. */
internal fun DrawScope.walk(p: WalkPicture, ink: Color, unipolar: Boolean) {
    val n = p.points
    if (n < 1) return
    val hair = 1.dp.toPx()
    fun y(v: Float) = if (unipolar) size.height * (1f - abs(v).coerceIn(0f, 1f)) else size.height * (0.5f - 0.5f * v.coerceIn(-1f, 1f))
    drawLine(Panel.Hairline, Offset(0f, y(0f)), Offset(size.width, y(0f)), hair)
    var total = 0f
    for (i in 0 until n) total += p.durations[i].coerceAtLeast(0f)
    if (total <= 0f) return
    val xs = FloatArray(n + 1)
    var acc = 0f
    for (i in 0 until n) { xs[i] = size.width * acc / total; acc += p.durations[i].coerceAtLeast(0f) }
    xs[n] = size.width
    for (i in 0 until n) {
        val from = y(p.values[i])
        val to = y(p.origins[i])
        if (abs(from - to) > 0.5f) drawLine(Panel.Hairline, Offset(xs[i], from), Offset(xs[i], to), hair)
    }
    val path = Path().apply {
        moveTo(xs[0], y(p.values[0]))
        for (i in 1 until n) lineTo(xs[i], y(p.values[i]))
        lineTo(xs[n], y(p.values[0]))
    }
    drawPath(path, ink, style = Stroke(1.5f * hair))
    for (i in 0 until n) drawRect(ink, Offset(xs[i] - 1.5f * hair, y(p.values[i]) - 1.5f * hair), Size(3 * hair, 3 * hair))
    val hx = size.width * p.headPosition
    drawLine(Panel.Ink, Offset(hx, 0f), Offset(hx, size.height), hair)
}

/**
 * A row of vertical bars that are also the controls: drag one, or several with several fingers,
 * to its height. [centred] draws each from the middle, for a pan. A bar whose writer is null is
 * drawn grey and does not move: a track with nothing to set there.
 */
@Composable
internal fun BarsDisplay(
    values: List<Float>,
    colors: List<Color>,
    labels: List<String>,
    centred: Boolean,
    modifier: Modifier = Modifier,
    meters: State<MeterFrame>? = null,
    writable: (Int) -> Boolean,
    onSet: (Int, Float) -> Unit
) {
    val latestValues by rememberUpdatedState(values)
    val latestWritable by rememberUpdatedState(writable)
    val latestSet by rememberUpdatedState(onSet)
    val measurer = rememberTextMeasurer()
    Canvas(
        modifier.fillMaxSize()
            .pointerInput(values.size) {
                // Every finger is its own bar's drag, so several bars move at once.
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val barW = size.width / latestValues.size.coerceAtLeast(1)
                    fun barAt(x: Float) = (x / barW).toInt().coerceIn(0, latestValues.size - 1)
                    fun fraction(y: Float) = (1f - y / size.height).coerceIn(0f, 1f)
                    val owner = mutableMapOf(down.id to barAt(down.position.x))
                    if (latestWritable(owner.getValue(down.id))) latestSet(owner.getValue(down.id), fraction(down.position.y))
                    while (true) {
                        val event = awaitPointerEvent()
                        if (event.changes.none { it.pressed }) break
                        for (c in event.changes) {
                            if (!c.pressed) { owner.remove(c.id); continue }
                            val bar = owner.getOrPut(c.id) { barAt(c.position.x) }
                            if (latestWritable(bar)) latestSet(bar, fraction(c.position.y))
                            c.consume()
                        }
                    }
                }
            }
    ) {
        val n = values.size.coerceAtLeast(1)
        val w = size.width / n
        val hair = 1.dp.toPx()
        val labelSpace = 18.dp.toPx()
        val h = size.height - labelSpace
        for (i in values.indices) {
            val x = i * w + w * 0.15f
            val bw = w * 0.7f
            val on = writable(i)
            val ink = if (on) colors.getOrElse(i) { Panel.Ink } else Panel.Hairline
            drawRect(Panel.Hairline, Offset(x, 0f), Size(bw, h), style = Stroke(hair))
            val v = values[i].coerceIn(0f, 1f)
            if (centred) {
                val mid = h / 2
                val top = minOf(mid, h * (1 - v))
                drawRect(ink, Offset(x, top), Size(bw, abs(h * (1 - v) - mid).coerceAtLeast(hair)))
            } else {
                drawRect(ink, Offset(x, h * (1 - v)), Size(bw, h * v))
            }
            // The live level, cut out of the fader: ground where it crosses the fill, the track's
            // colour above it; a red bar along the top while the part is clipping.
            meters?.value?.let { frame ->
                val level = frame.levels.getOrElse(i) { 0f }
                if (level > 0f) {
                    val mx = x + bw * 0.35f
                    val mw = bw * 0.3f
                    val top = h * (1 - level)
                    val fillTop = h * (1 - v)
                    if (top < fillTop) drawRect(colors.getOrElse(i) { Panel.Ink }, Offset(mx, top), Size(mw, fillTop - top))
                    val cutTop = maxOf(top, fillTop)
                    if (cutTop < h) drawRect(Panel.Ground, Offset(mx, cutTop), Size(mw, h - cutTop))
                }
                if (frame.clipped.getOrElse(i) { false }) drawRect(Panel.Signal, Offset(x, 0f), Size(bw, 3.dp.toPx()))
            }
            val label = measurer.measure(labels.getOrElse(i) { "" }, Panel.Small, maxLines = 1)
            drawText(label, topLeft = Offset(i * w + (w - label.size.width) / 2f, h + 3.dp.toPx()))
        }
    }
}

/** Every track's meter height, 0..1, and whether it is clipping. */
internal class MeterFrame(val levels: FloatArray, val clipped: BooleanArray) {
    companion object {
        val SILENT = MeterFrame(FloatArray(0), BooleanArray(0))
    }
}

/**
 * Each track's live level for the mix meters. A track the internal voice plays reads its part's
 * peak from the engine, so two tracks on one channel share a meter. A track that only goes out over
 * MIDI has no audio here, so its meter jumps to the velocity of each step as it fires.
 *
 * Polled on frame ticks while playing, and until every meter has fallen back to zero after; then
 * the loop ends, so a still screen asks for no frames.
 */
@Composable
private fun rememberTrackMeters(viewModel: SequencerViewModel, enabled: Boolean): State<MeterFrame> {
    val frame = remember { mutableStateOf(MeterFrame.SILENT) }
    val playing by viewModel.isPlaying.collectAsState()
    LaunchedEffect(playing, enabled) {
        if (!enabled) { frame.value = MeterFrame.SILENT; return@LaunchedEffect }
        val peaks = FloatArray(AudioEngine.PARTS)
        val levels = FloatArray(PatchValidation.MAX_TRACKS)
        val clipUntil = LongArray(PatchValidation.MAX_TRACKS)
        frame.value.levels.copyInto(levels, endIndex = minOf(frame.value.levels.size, levels.size))
        var previous = IntArray(0)
        var last = 0L
        while (true) {
            val now = withFrameNanos { it }
            val seconds = if (last == 0L) 0f else (now - last) / 1e9f
            last = now
            AudioEngine.takePartPeaks(peaks)
            val patch = viewModel.patch.value
            val steps = viewModel.currentSteps.value
            val composed = viewModel.compositionOutput.value
            val destinations = viewModel.channelDestinations.value
            for (i in 0 until minOf(patch.tracks.size, levels.size)) {
                val track = patch.tracks[i]
                val channel = viewModel.channelForTrack(i)
                val peak = if (destinations.forChannel(channel) != MidiDestination.EXTERNAL) peaks[channel] else {
                    val at = steps.getOrElse(i) { -1 }
                    val shown = if (PatternSource.of(track) == PatternSource.ENGINE) composed[i] ?: track.steps else track.steps
                    val step = shown.getOrNull(at)
                    if (playing && at >= 0 && at != previous.getOrElse(i) { -1 } && step?.isActive == true &&
                        audible(patch.tracks.map { it.mute }, patch.tracks.map { it.solo }, i)
                    ) (step.notes.firstOrNull()?.velocity ?: step.velocity) / 127f else 0f
                }
                if (Meters.clipped(peak)) clipUntil[i] = now + Meters.CLIP_HOLD_NS
                levels[i] = Meters.fall(levels[i], peak, seconds)
            }
            previous = steps.copyOf()
            frame.value = MeterFrame(levels.copyOf(), BooleanArray(levels.size) { clipUntil[it] > now })
            if (!playing && levels.all { it == 0f } && clipUntil.all { it <= now }) break
        }
    }
    return frame
}

/**
 * A track played by MIDI gear: its CC sliders as bars, dragged directly, each labelled with the
 * controller it sends. While they are being set up, the [chosen] one is in ink.
 */
@Composable
internal fun MidiDisplay(viewModel: SequencerViewModel, side: Dp, focused: Int, chosen: Int, onTouch: (ParamAddress) -> Unit) {
    val tracks by viewModel.tracksFlow.collectAsState()
    val sliders = tracks.getOrNull(focused)?.genericConfig?.ccSliders.orEmpty().take(MidiParams.SLIDERS)
    val hue = Panel.track(focused)
    Box(Modifier.size(side).background(Panel.Ground).padding(12.dp)) {
        if (sliders.isEmpty()) {
            Placeholder(androidx.compose.ui.res.stringResource(com.atomoutput.kollatz.R.string.frame_no_sliders))
        } else {
            BarsDisplay(sliders.map { it.value / 127f }, List(sliders.size) { if (it == chosen) Panel.Ink else hue }, sliders.map { it.ccNumber.toString() },
                centred = false, writable = { true }) { i, f ->
                val address = ParamAddress(MidiParams.CC[i].id, focused)
                onTouch(address)
                viewModel.setParam(address, f * 127f)
            }
        }
    }
}

/** What one track's fader on a mix page reads and writes: the parameter, and how the bar maps to it. */
private class Fader(val value: Float, val address: ParamAddress?, val toValue: (Float) -> Float)

/**
 * Every track's level, pan, space send or echo send as a fader in its colour, with a mute key under
 * each: tap to mute, hold for solo. Several faders move at once under several fingers. On the two
 * send pages the effect itself is drawn above its faders (FxDisplays.kt).
 *
 * What a fader is depends on what plays the track, as in the old mixer: an internal voice's own
 * level, pan and sends; or a MIDI track's CC sliders 7, 10, 91 and 94 where it has them — the MIDI
 * spec's volume and pan, and the reverb and fourth effect sends a GS or XG instrument answers — and
 * nothing where it does not.
 */
@Composable
internal fun MixDisplay(viewModel: SequencerViewModel, side: Dp, page: String, onTouch: (ParamAddress) -> Unit) {
    val patch by viewModel.patch.collectAsState()
    val destinations by viewModel.channelDestinations.collectAsState()
    val count = patch.tracks.size
    val faders = (0 until count).map { i ->
        val t = patch.tracks[i]
        val ch = viewModel.channelForTrack(i)
        val internal = destinations.forChannel(ch) != MidiDestination.EXTERNAL
        val part = patch.internalParts.forChannel(ch)
        when {
            internal -> when (page) {
                "pan" -> Fader((part.pan + 1f) / 2f, ParamAddress(VoiceParams.PAN.id, i, 0, ch)) { it * 2f - 1f }
                "space" -> Fader(part.send, ParamAddress(VoiceParams.SEND.id, i, 0, ch)) { it }
                "echo" -> Fader(part.echoSend, ParamAddress(VoiceParams.ECHO.id, i, 0, ch)) { it }
                else -> Fader(part.level, ParamAddress(VoiceParams.LEVEL.id, i, 0, ch)) { it }
            }
            else -> {
                val number = when (page) { "pan" -> 10; "space" -> 91; "echo" -> 94; else -> 7 }
                val n = t.genericConfig.ccSliders.indexOfFirst { it.ccNumber == number }
                if (n !in 0 until MidiParams.SLIDERS) Fader(0f, null) { it }
                else Fader(t.genericConfig.ccSliders[n].value / 127f, ParamAddress(MidiParams.CC[n].id, i)) { it * 127f }
            }
        }
    }
    val meters = rememberTrackMeters(viewModel, enabled = page == "level")
    Column(Modifier.size(side).background(Panel.Ground).padding(12.dp)) {
        val picture = Modifier.fillMaxWidth().weight(0.55f).padding(bottom = 12.dp)
        when (page) {
            "space" -> SpacePicture(patch.internalParts.space, picture)
            "echo" -> EchoPicture(patch.internalParts.echo, patch.bpm * patch.speedMultiplier, picture)
        }
        BarsDisplay(faders.map { it.value }, List(count) { Panel.track(it) }, List(count) { "%02d".format(it + 1) },
            centred = page == "pan", modifier = Modifier.weight(1f), meters = if (page == "level") meters else null,
            writable = { i -> faders.getOrNull(i)?.address != null && !patch.tracks[i].mute }) { i, f ->
            val fader = faders[i]
            val address = fader.address ?: return@BarsDisplay
            onTouch(address)
            viewModel.setParam(address, fader.toValue(f))
        }
        Row(Modifier.fillMaxWidth().height(40.dp).padding(top = 4.dp)) {
            for (i in 0 until count) {
                val t = patch.tracks[i]
                Box(
                    Modifier.weight(1f).fillMaxHeight().padding(horizontal = 2.dp)
                        .background(if (t.mute) Panel.Ink else Panel.Ground)
                        .semantics { contentDescription = "mute ${i + 1}" }
                        .panelPress(key = i, onTap = { viewModel.toggleMute(i) }, actions = {
                            listOf(RingAction(if (t.solo) "unsolo" else "solo") { viewModel.toggleSolo(i) })
                        }),
                    contentAlignment = Alignment.Center
                ) {
                    Text(if (t.solo) "s" else "m", style = Panel.Word.copy(color = if (t.mute) Panel.Ground else if (t.solo) Panel.track(i) else Panel.Secondary))
                }
            }
        }
    }
}
