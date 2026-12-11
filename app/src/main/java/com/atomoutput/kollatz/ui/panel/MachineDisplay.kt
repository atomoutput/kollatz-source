package com.atomoutput.kollatz.ui.panel

import androidx.compose.foundation.Canvas
import kotlin.math.abs
import com.atomoutput.kollatz.param.VoiceParams
import com.atomoutput.kollatz.param.ParamAddress
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.atomoutput.kollatz.R
import com.atomoutput.kollatz.audio.AudioEngine
import com.atomoutput.kollatz.audio.Meters
import com.atomoutput.kollatz.data.DrumMachine
import com.atomoutput.kollatz.data.VoiceSource
import com.atomoutput.kollatz.data.MachineFamily
import com.atomoutput.kollatz.ui.components.rememberPartPicture
import com.atomoutput.kollatz.ui.components.rememberPartTrace
import com.atomoutput.kollatz.viewmodel.SequencerViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.sqrt

/**
 * One hit of a machine, as the engine plays it: the loudest sample in each slice of [window]
 * seconds, and how long the hit lasted. Rendered by the engine's own machine on a worker thread
 * (`AudioEngine.machinePreview`), never by a copy of its arithmetic here.
 */
@Immutable
internal class HitPicture(val peaks: FloatArray, val window: Float, val seconds: Float) {
    companion object {
        /** Wide enough that a short hit is a short picture and a long one is not cut off. */
        val WINDOWS = floatArrayOf(0.25f, 0.5f, 1f, 2f, 4f, 8f)
        const val COLUMNS = 2048
        const val BARS = 128

        /** The engine's hit, or null when there is no engine to render it. */
        fun of(machine: DrumMachine, params: List<Float>): HitPicture? {
            if (machine == DrumMachine.NONE) return null
            val longest = WINDOWS.last()
            val raw = FloatArray(COLUMNS)
            val seconds = AudioEngine.machinePreview(machine.ordinal, params.toFloatArray(), raw, longest)
            if (seconds < 0f) return null
            // The smallest window that holds the whole hit, as bars: a rim is short, a crash is long.
            val window = WINDOWS.firstOrNull { it >= seconds } ?: longest
            val used = (COLUMNS * window / longest).toInt().coerceAtLeast(BARS)
            val bars = FloatArray(BARS) { b ->
                var peak = 0f
                for (c in (b * used / BARS) until ((b + 1) * used / BARS)) peak = maxOf(peak, raw[c])
                peak
            }
            return HitPicture(bars, window, seconds)
        }
    }
}

/**
 * The engine page's display: what the part is playing, drawn, and every engine it can play.
 *
 * Above, the sound as it is set. A machine's is one hit: a bar per slice, its height the loudest
 * sample there (square-rooted, so a tail is seen), over the smallest window that holds it.
 * A source's is its waveform, edited in the bank below. The part's live output is traced across
 * while it sounds. Turning a control redraws it, so a decay is seen getting longer and a ramp
 * steeper.
 *
 * Below, every engine in one selector: the voice's own sources in two rows, then the machines'
 * three families, each machine by its two letters. Tap any to play it: a source turns the machine
 * off, a machine replaces the source. Navigation is words; values are pictures.
 */
@Composable
internal fun MachineDisplay(viewModel: SequencerViewModel, side: Dp, focused: Int, channel: Int) {
    val haptics = LocalHapticFeedback.current
    val parts by viewModel.internalParts.collectAsState()
    val part = parts.forChannel(channel)
    val hue = Panel.track(focused)
    // Watches the part (so its output is traced) and gives its waveform, which is what plays when
    // no machine is chosen.
    val picture by rememberPartPicture(channel, part)
    val trace by rememberPartTrace(channel)
    val hit by produceState<HitPicture?>(null, part.machine, part.machineParams) {
        value = withContext(Dispatchers.Default) { HitPicture.of(part.machine, part.machineParams) }
    }
    val measurer = rememberTextMeasurer()

    fun choose(machine: DrumMachine, source: VoiceSource? = null) {
        viewModel.chooseEngine(focused, channel, machine, source)
        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        // Heard as it is picked, the way a drum machine's machine select auditions its sound.
        viewModel.auditionSound(focused)
    }
    val hearLabel = stringResource(R.string.machine_hear)
    val latestSeed by rememberUpdatedState(part.walk.seed)
    val latestSource by rememberUpdatedState(part.machine == DrumMachine.NONE)
    // Every row as wide as the widest, so the codes sit in the same columns.
    val longest = MachineFamily.entries.maxOf { DrumMachine.of(it).size }

    Column(
        Modifier.size(side).background(Panel.Ground).padding(12.dp)
            .semantics {
                contentDescription = "engine"
                stateDescription = if (part.machine == DrumMachine.NONE) part.source.label.lowercase() else part.machine.label
            }
    ) {
        // Tap the picture to hear the sound as it is set. A source's waveform also takes the sideways
        // flick its own page took for the next or previous seed: a seed is a whole waveform's name.
        Canvas(Modifier.fillMaxWidth().weight(1.4f)
            .semantics { onClick(label = hearLabel) { viewModel.auditionSound(focused); true } }
            .pointerInput(channel) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    var dx = 0f
                    var far = 0f
                    drag(down.id) { change ->
                        dx = change.position.x - down.position.x
                        far = maxOf(far, (change.position - down.position).getDistance())
                    }
                    when {
                        latestSource && abs(dx) > 64.dp.toPx() -> {
                            val next = (latestSeed + if (dx < 0) 1 else -1).coerceIn(0L, 99_999L)
                            viewModel.setParam(ParamAddress(VoiceParams.SEED.id, focused, 0, channel), next.toFloat())
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        }
                        far < viewConfiguration.touchSlop -> viewModel.auditionSound(focused)
                    }
                }
            }) {
            drawLine(Panel.Hairline, Offset(0f, size.height / 2), Offset(size.width, size.height / 2), 1.dp.toPx())
            val shown = hit
            if (part.machine == DrumMachine.NONE) {
                // A source plays: its waveform, in the track's colour, as the bank below edits it.
                walk(picture.waveform, hue, unipolar = false)
            } else if (shown != null) {
                hitBars(shown, hue)
                val text = measurer.measure("%.2f".format(shown.seconds) + "s", Panel.Small)
                drawText(text, topLeft = Offset(size.width - text.size.width, 0f))
            }
            trace?.let { liveTrace(it) }
        }
        Column(Modifier.fillMaxWidth().weight(1.5f).padding(top = 10.dp), verticalArrangement = Arrangement.SpaceEvenly) {
            // The voice's own sources, five to a row, by name.
            for ((row, sources) in VoiceSource.entries.chunked(5).withIndex()) {
                Row(Modifier.fillMaxWidth().weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    Text(if (row == 0) VOICE_WORD else "", style = Panel.Small, modifier = Modifier.width(44.dp))
                    for (source in sources) {
                        val name = source.label.lowercase()
                        MachineCell(name, name, part.machine == DrumMachine.NONE && part.source == source, hue, Modifier.weight(1f)) {
                            choose(DrumMachine.NONE, source)
                        }
                    }
                }
            }
            for (family in listOf(MachineFamily.FM, MachineFamily.ANALOG, MachineFamily.MODAL)) {
                Row(Modifier.fillMaxWidth().weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    Text(family.label, style = Panel.Small, modifier = Modifier.width(44.dp))
                    for (machine in DrumMachine.of(family)) {
                        MachineCell(machine.code, machine.label, machine == part.machine, hue, Modifier.weight(1f)) { choose(machine) }
                    }
                    repeat(longest - DrumMachine.of(family).size) { Box(Modifier.weight(1f)) }
                }
            }
        }
    }
}

/** The word over the voice's own sources in the selector, as the families are named over theirs. */
private const val VOICE_WORD = "voice"

/** One machine to choose: its code, white when it is the one playing, underlined in the track's hue. */
@Composable
private fun MachineCell(code: String, label: String, chosen: Boolean, hue: androidx.compose.ui.graphics.Color, modifier: Modifier, onTap: () -> Unit) {
    Box(
        modifier.fillMaxHeight().clickable(role = Role.RadioButton, onClickLabel = label, onClick = onTap)
            .semantics { contentDescription = label; selected = chosen },
        contentAlignment = Alignment.Center
    ) {
        Text(code.lowercase(), style = if (chosen) Panel.Word.copy(color = Panel.Ink) else Panel.Word)
        if (chosen) {
            Canvas(Modifier.fillMaxSize()) {
                val y = size.height * 0.82f
                drawLine(hue, Offset(size.width * 0.25f, y), Offset(size.width * 0.75f, y), 2.dp.toPx())
            }
        }
    }
}

/** The hit as bars from the centre line, mirrored: its loudness over time, at a glance. */
private fun DrawScope.hitBars(p: HitPicture, ink: androidx.compose.ui.graphics.Color) {
    val n = p.peaks.size
    if (n == 0) return
    val w = size.width / n
    val mid = size.height / 2
    val stroke = (w * 0.6f).coerceAtLeast(1f)
    for (i in 0 until n) {
        val h = sqrt(p.peaks[i].coerceIn(0f, 1f)) * mid * 0.95f
        if (h < 0.5f) continue
        val x = i * w + w / 2
        drawLine(ink, Offset(x, mid - h), Offset(x, mid + h), stroke)
    }
}

/** The part's output while it sounds, as the voice page draws it: started on a rising zero crossing. */
private fun DrawScope.liveTrace(samples: FloatArray) {
    if (!Meters.audible(samples)) return
    val window = samples.size / 2
    val start = Meters.traceStart(samples, window)
    val path = Path()
    for (k in 0 until window) {
        val x = size.width * k / (window - 1)
        val y = size.height * (0.5f - 0.5f * samples[start + k].coerceIn(-1f, 1f))
        if (k == 0) path.moveTo(x, y) else path.lineTo(x, y)
    }
    drawPath(path, Panel.Ink.copy(alpha = 0.7f), style = Stroke(1.dp.toPx()))
}
