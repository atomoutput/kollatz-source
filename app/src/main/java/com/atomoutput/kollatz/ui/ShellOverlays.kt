package com.atomoutput.kollatz.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.atomoutput.kollatz.R
import com.atomoutput.kollatz.data.MidiDestination
import com.atomoutput.kollatz.ui.components.ControlKind
import com.atomoutput.kollatz.ui.components.controlSemantics
import com.atomoutput.kollatz.viewmodel.SequencerViewModel

/** A message that reports something going wrong, which must wait to be read. */
internal fun isFailure(message: String): Boolean {
    val m = message.lowercase()
    return FAILURE_WORDS.any { it in m }
}

/**
 * Stems rather than phrases. Status messages are still plain strings from dozens of call sites, so
 * severity is read from their words; a typed severity at every emitter is the better fix and the
 * larger change.
 */
private val FAILURE_WORDS = listOf("fail", "error", "resynced", "invalid", "unable", "cannot")

/**
 * The first-run question: where should notes go?
 *
 * The internal voice is opt-in — silence is free, and a rig driving hardware never opens an audio
 * stream — which left discovery to a DESTINATION section in Settings that nobody has a reason to
 * open. So the first run asks, once. Dismissing it keeps MIDI gear, exactly as the app behaved
 * before, and records the answer so it is not asked again.
 */
@Composable
fun SoundDestinationPrompt(viewModel: SequencerViewModel) {
    val ask by viewModel.askSoundDestination.collectAsState()
    if (ask) SoundDestinationDialog { viewModel.chooseSoundDestination(it) }
}

/**
 * [SoundDestinationPrompt] without the view model, drawn like the frame it opens over. Back answers
 * MIDI gear, as the app behaved before it asked; a tap beside it does nothing, since a stray touch
 * choosing silence for someone with nothing plugged in is the worst first impression there is.
 */
@Composable
fun SoundDestinationDialog(onChoose: (MidiDestination) -> Unit) {
    Dialog(
        onDismissRequest = { onChoose(MidiDestination.EXTERNAL) },
        properties = androidx.compose.ui.window.DialogProperties(dismissOnClickOutside = false)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(com.atomoutput.kollatz.ui.panel.Panel.Ground, RectangleShape)
                .border(1.dp, com.atomoutput.kollatz.ui.panel.Panel.Hairline, RectangleShape)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(stringResource(R.string.sound_choice_title), style = com.atomoutput.kollatz.ui.panel.Panel.Number)
            Text(
                stringResource(R.string.sound_choice_body, stringResource(R.string.app_name)),
                style = com.atomoutput.kollatz.ui.panel.Panel.Word
            )
            Choice(R.string.sound_choice_internal, R.string.sound_choice_internal_detail, first = true) {
                onChoose(MidiDestination.INTERNAL)
            }
            Choice(R.string.sound_choice_external, R.string.sound_choice_external_detail) {
                onChoose(MidiDestination.EXTERNAL)
            }
            Choice(R.string.sound_choice_both, R.string.sound_choice_both_detail) {
                onChoose(MidiDestination.BOTH)
            }
        }
    }
}

/** One answer: a white field for the one most people want, hairline boxes for the others. */
@Composable
private fun Choice(title: Int, detail: Int, first: Boolean = false, onClick: () -> Unit) {
    val ink = if (first) com.atomoutput.kollatz.ui.panel.Panel.Ground else com.atomoutput.kollatz.ui.panel.Panel.Ink
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(if (first) com.atomoutput.kollatz.ui.panel.Panel.Ink else com.atomoutput.kollatz.ui.panel.Panel.Ground, RectangleShape)
            .border(1.dp, com.atomoutput.kollatz.ui.panel.Panel.Hairline, RectangleShape)
            .controlSemantics(ControlKind.Action, active = false, onClick = onClick)
            .padding(12.dp)
    ) {
        Text(stringResource(title), style = com.atomoutput.kollatz.ui.panel.Panel.Word.copy(color = ink))
        Text(stringResource(detail), style = com.atomoutput.kollatz.ui.panel.Panel.Small.copy(
            color = if (first) com.atomoutput.kollatz.ui.panel.Panel.Ground else com.atomoutput.kollatz.ui.panel.Panel.Secondary))
    }
}
