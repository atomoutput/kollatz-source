package com.atomoutput.kollatz.ui.panel

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.atomoutput.kollatz.BuildConfig
import com.atomoutput.kollatz.R
import com.atomoutput.kollatz.data.DeviceProfile
import com.atomoutput.kollatz.data.DeviceProfiles
import com.atomoutput.kollatz.data.MidiDestination
import com.atomoutput.kollatz.midi.MidiDeviceManager
import com.atomoutput.kollatz.param.ParamAddress
import com.atomoutput.kollatz.param.ParamId
import com.atomoutput.kollatz.param.Params
import com.atomoutput.kollatz.param.SetupParams
import com.atomoutput.kollatz.viewmodel.MidiLearn
import com.atomoutput.kollatz.viewmodel.SequencerViewModel

/** As many learnt controls as the display holds; the rest are counted. */
private const val LEARN_LINES = 9

/**
 * Where the app's source is published, as the GNU GPL requires of every release: the code of
 * each version, tagged with its version name. tools/export-source.sh fills it.
 */
internal const val SOURCE_URL = "https://github.com/atomoutput/kollatz-source"

/** One line of the setup display: a word, and what it is now. */
@Composable
private fun Line(word: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(word, style = Panel.Word, modifier = Modifier.width(96.dp))
        Text(value, style = Panel.Word.copy(color = Panel.Ink), maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

/** A line that opens what it shows: a port's choice, as the bank key of that name does, or the source. */
@Composable
private fun PortLine(word: String, value: String, onTap: () -> Unit) {
    Box(Modifier.fillMaxWidth()
        .semantics { contentDescription = word; stateDescription = value }
        .panelPress(key = word, actions = { emptyList() }, onTap = onTap)) {
        Line(word, value)
    }
}

/**
 * Setup's display, page by page: what is connected, each port tapped to choose it; the device
 * profiles to apply; where each channel goes, tapped to change; what a roll may change, tapped
 * to switch; and what the app is, with its licence notice and where its source is.
 *
 * @param onPort opens the chooser for "output" or "input".
 */
@Composable
internal fun SetupDisplay(
    viewModel: SequencerViewModel,
    side: Dp,
    page: Page,
    onPort: (String) -> Unit,
    onProfile: (DeviceProfile) -> Unit
) {
    val patch by viewModel.patch.collectAsState()
    Column(Modifier.size(side).background(Panel.Ground).padding(16.dp)) {
        when (page) {
            Pages.SETUP_MIDI -> {
                val output by viewModel.deviceManager.connectionState.collectAsState()
                val input by viewModel.deviceManager.clockSourceState.collectAsState()
                val outputOpen by viewModel.deviceManager.outputName.collectAsState()
                val inputOpen by viewModel.deviceManager.inputName.collectAsState()
                val outputChoice by viewModel.outputChoice.collectAsState()
                val inputChoice by viewModel.inputChoice.collectAsState()
                val bpm by viewModel.deviceManager.detectedBpm.collectAsState()
                val devices by viewModel.deviceManager.availableDevices.collectAsState()
                PortLine("output", outputChoice.describe(outputOpen, output, MidiDeviceManager.OUTPUT_IDLE)) { onPort("output") }
                PortLine("input", inputChoice.describe(inputOpen, input, MidiDeviceManager.INPUT_IDLE)) { onPort("input") }
                // The tempo heard on the input's clock; nothing until a clock has been heard.
                Line("tempo", if (bpm > 0) bpm.toString() else "—")
                Line("devices", devices.size.toString())
            }
            Pages.SETUP_LINK -> LinkDisplay(viewModel)
            Pages.SETUP_LEARN -> {
                // Each learnt control: which knob, and what it turns where the panel now stands.
                val learned by viewModel.learned.collectAsState()
                val input by viewModel.deviceManager.clockSourceState.collectAsState()
                val focus by viewModel.focusedTrack.collectAsState()
                val step by viewModel.sequence.selectedStep.collectAsState()
                Line("input", input.toString().lowercase())
                if (learned.isEmpty()) {
                    Text(stringResource(R.string.learn_how), style = Panel.Word, modifier = Modifier.padding(top = 8.dp))
                }
                val shown = learned.take(LEARN_LINES)
                for (control in shown) {
                    val spec = Params[ParamId(control.param)]
                    val name = spec?.let { s ->
                        val at = MidiLearn.address(s, control.index, patch, focus, step) ?: ParamAddress(s.id, focus, 0, control.index)
                        s.label(patch, at)
                    } ?: control.param
                    val knob = stringResource(R.string.learn_knob, control.controller, control.channel + 1)
                    Box(Modifier.fillMaxWidth()
                        .semantics { contentDescription = "$knob, $name" }
                        .panelPress(key = control, actions = {
                            listOf(RingAction("forget", destructive = true) { viewModel.forgetLearnt(control) })
                        }, onTap = {})) {
                        Line(knob, name)
                    }
                }
                if (learned.size > shown.size) Text("+ ${learned.size - shown.size}", style = Panel.Small)
            }
            Pages.SETUP_INSTRUMENT -> {
                Line("profiles", DeviceProfiles.ALL.size.toString())
                for (profile in DeviceProfiles.ALL) {
                    Box(Modifier.fillMaxWidth().padding(vertical = 4.dp)
                        .semantics { contentDescription = profile.name }
                        .panelPress(key = profile.name, actions = { emptyList() }, onTap = { onProfile(profile) })) {
                        Column(Modifier.padding(vertical = 8.dp)) {
                            Text(profile.name.lowercase(), style = Panel.Number)
                            Text(profile.description, style = Panel.Small, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
            Pages.SETUP_ROUTING -> {
                val destinations by viewModel.channelDestinations.collectAsState()
                for (row in 0 until 4) Row(Modifier.fillMaxWidth().weight(1f)) {
                    for (col in 0 until 4) {
                        val ch = row * 4 + col
                        val dest = destinations.forChannel(ch)
                        val word = when (dest) { MidiDestination.EXTERNAL -> "midi"; MidiDestination.INTERNAL -> "voice"; MidiDestination.BOTH -> "both" }
                        Box(
                            Modifier.weight(1f).fillMaxSize().padding(3.dp)
                                .background(if (dest == MidiDestination.EXTERNAL) Panel.Ground else Panel.Hairline)
                                .semantics { contentDescription = "channel ${ch + 1}"; stateDescription = word }
                                .panelPress(key = ch, actions = { emptyList() }, onTap = {
                                    viewModel.setChannelDestination(ch, MidiDestination.entries[(dest.ordinal + 1) % MidiDestination.entries.size])
                                })
                        ) {
                            Text("%02d".format(ch + 1), style = Panel.Number, modifier = Modifier.padding(6.dp))
                            Text(word, style = Panel.Small.copy(color = Panel.Ink), modifier = Modifier.align(Alignment.BottomStart).padding(6.dp))
                        }
                    }
                }
            }
            Pages.SETUP_RANDOM -> {
                // The bank says what random may change; the display, which tracks it may touch.
                // A protected track is kept out of breeding and the project-wide randomisers.
                Text(stringResource(R.string.frame_random_protect), style = Panel.Small, modifier = Modifier.padding(bottom = 8.dp))
                val count = patch.tracks.size
                for (row in 0 until (count + 3) / 4) Row(Modifier.fillMaxWidth().weight(1f)) {
                    for (col in 0 until 4) {
                        val i = row * 4 + col
                        if (i >= count) { Box(Modifier.weight(1f)); continue }
                        val kept = i in patch.randProtectedTracks
                        val hue = Panel.track(i)
                        Box(
                            Modifier.weight(1f).fillMaxSize().padding(2.dp)
                                .background(if (kept) Panel.Ground else hue)
                                .border(1.dp, if (kept) Panel.Hairline else hue)
                                .semantics { contentDescription = "track ${i + 1}"; stateDescription = if (kept) "protected" else "random" }
                                .panelPress(key = "protect$i", actions = { emptyList() }, onTap = { viewModel.toggleRandProtected(i) }),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("%02d".format(i + 1), style = Panel.Number.copy(color = if (kept) Panel.Secondary else Panel.Ground))
                            if (kept) Text(stringResource(R.string.frame_random_kept), style = Panel.Small,
                                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 4.dp))
                        }
                    }
                }
            }
            else -> {
                Text(stringResource(R.string.app_name).lowercase(), style = Panel.Large)
                Text(stringResource(R.string.app_tagline), style = Panel.Word, modifier = Modifier.padding(top = 8.dp))
                Line("seed", patch.masterSeed.toString())
                Line("version", BuildConfig.VERSION_NAME)
                // The GPL's notices: who holds the copyright, that there is no warranty, that it may
                // be shared, and where its licence is. The source line opens the repository.
                Text(stringResource(R.string.app_notice), style = Panel.Small, modifier = Modifier.padding(vertical = 4.dp))
                val uri = LocalUriHandler.current
                PortLine("source", SOURCE_URL.removePrefix("https://")) {
                    // No browser to open it in: the address is on screen to be typed instead.
                    try { uri.openUri(SOURCE_URL) } catch (_: Exception) {}
                }
                Text(stringResource(R.string.app_includes), style = Panel.Small, modifier = Modifier.padding(top = 4.dp))
            }
        }
    }
}

/**
 * setup › link: whether Ableton Link is enabled, then the session as it stands: how many other
 * apps are in it, its tempo, where it is in the bar, and how early the voice is played so it is
 * heard on the beat.
 */
@Composable
private fun LinkDisplay(viewModel: SequencerViewModel) {
    val status by viewModel.linkStatus.collectAsState()
    var phase by remember { mutableFloatStateOf(0f) }
    var latency by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(status.enabled) {
        latency = null
        if (!status.enabled) return@LaunchedEffect
        var measuredAt = 0L
        while (true) {
            withFrameNanos { phase = viewModel.linkPhase().toFloat() }
            val now = System.nanoTime()
            if (now - measuredAt > 1_000_000_000L) {
                latency = viewModel.voiceLatencyMs()
                measuredAt = now
            }
        }
    }
    Text(stringResource(R.string.link_name), style = Panel.Large)
    Text(stringResource(if (status.enabled) R.string.link_enabled else R.string.link_disabled),
        style = Panel.Word.copy(color = Panel.Ink), modifier = Modifier.padding(top = 4.dp, bottom = 8.dp))
    when {
        !status.available -> Text(stringResource(R.string.link_unavailable), style = Panel.Word)
        !status.enabled -> Text(stringResource(R.string.link_about), style = Panel.Word)
        else -> {
            Line("peers", status.peers.toString())
            Line("tempo", String.format(java.util.Locale.ROOT, "%.2f", status.tempo))
            Line("latency", latency?.let { stringResource(R.string.link_ms, it) } ?: "—")
            BarPhase(phase)
            if (status.peers == 0) {
                Text(stringResource(R.string.link_alone), style = Panel.Small, modifier = Modifier.padding(top = 8.dp))
            }
        }
    }
}

/** The session's bar as four beats, the one it is on lit: what a Link app shows to compare by. */
@Composable
private fun BarPhase(phase: Float) {
    val beat = phase.toInt().coerceIn(0, 3)
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp).height(28.dp)
        .semantics { contentDescription = "beat"; stateDescription = "${beat + 1}" }) {
        for (i in 0 until 4) {
            Box(Modifier.weight(1f).fillMaxSize().padding(horizontal = 2.dp)
                .background(if (i == beat) Panel.Ink else Panel.Ground)
                .border(1.dp, if (i == beat) Panel.Ink else Panel.Hairline))
        }
    }
}

/**
 * While Ableton Link is enabled, a mark beside the tempo: "link", and how many other apps are in
 * the session. Nothing while it is off, which is most of the time.
 */
@Composable
internal fun LinkMark(viewModel: SequencerViewModel, inverted: Boolean) {
    val status by viewModel.linkStatus.collectAsState()
    if (!status.enabled) return
    val ink = if (inverted) Panel.Ground else Panel.Ink
    Column(Modifier.padding(start = 6.dp).semantics { contentDescription = "link"; stateDescription = "${status.peers}" }) {
        Text("link", style = Panel.Small.copy(color = ink))
        Text(status.peers.toString(), style = Panel.Small.copy(color = ink))
    }
}
