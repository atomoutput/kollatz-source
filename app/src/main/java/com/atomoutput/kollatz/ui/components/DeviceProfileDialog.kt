package com.atomoutput.kollatz.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.atomoutput.kollatz.R
import com.atomoutput.kollatz.data.DeviceProfile
import com.atomoutput.kollatz.ui.panel.Panel

/**
 * Confirmation for applying a hardware auto-map.
 *
 * Applying rewrites track configuration and sends CC to the connected device,
 * so the prerequisites and consequences are shown before the user commits.
 */
@Composable
fun DeviceProfileDialog(
    profile: DeviceProfile,
    onConfirm: (sendValues: Boolean, ccBypass: Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    var ccBypass by remember { mutableStateOf(profile.ccBypassDefault) }
    // Only meaningful without bypass — with it on, nothing is sent automatically.
    var sendValues by remember { mutableStateOf(false) }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        DialogImmersiveMode()
        Column(
            modifier = Modifier
                .widthIn(max = 360.dp)
                .background(Panel.Ground, RectangleShape)
                .border(1.dp, Panel.Hairline, RectangleShape)
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(profile.name.lowercase(), style = Panel.Number)
            Text(profile.description, style = Panel.Small)

            Column(
                modifier = Modifier
                    .heightIn(max = 300.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (profile.prerequisites.isNotEmpty()) {
                    Heading(stringResource(R.string.profile_on_device))
                    profile.prerequisites.forEach { Text("· $it", style = Panel.Small.copy(color = Panel.Ink)) }
                }
                if (profile.warnings.isNotEmpty()) {
                    Heading(stringResource(R.string.profile_this_will), signal = true)
                    profile.warnings.forEach { Text("· $it", style = Panel.Small.copy(color = Panel.Ink)) }
                }
                Heading(stringResource(R.string.profile_mapping))
                profile.tracks.forEachIndexed { idx, t ->
                    Column(Modifier.fillMaxWidth().border(1.dp, Panel.Hairline, RectangleShape).padding(6.dp)) {
                        Text(stringResource(R.string.profile_track_line, idx + 1, t.label.lowercase(), t.midiChannel + 1, t.ccSliders.size),
                            style = Panel.Small.copy(color = Panel.Ink))
                        Text(t.ccSliders.joinToString("  ") { "${it.label.lowercase()} ${it.cc}" }, style = Panel.Small)
                    }
                }
            }

            Box(Modifier.fillMaxWidth().height(1.dp).background(Panel.Hairline))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PanelButton(stringResource(R.string.profile_bypass), ccBypass, kind = ControlKind.Toggle) {
                    ccBypass = !ccBypass
                    if (ccBypass) sendValues = false
                }
                if (!ccBypass) {
                    PanelButton(stringResource(R.string.profile_send), sendValues, kind = ControlKind.Toggle, fill = Panel.Signal) {
                        sendValues = !sendValues
                    }
                }
            }
            Text(
                when {
                    ccBypass -> stringResource(R.string.profile_send_protected)
                    sendValues -> stringResource(R.string.profile_send_now)
                    else -> stringResource(R.string.profile_send_later)
                },
                style = Panel.Small.copy(color = if (ccBypass) Panel.Secondary else Panel.Signal)
            )

            Row(modifier = Modifier.fillMaxWidth().padding(top = 2.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PanelButton(stringResource(R.string.frame_name_cancel), false) { onDismiss() }
                PanelButton(stringResource(R.string.profile_apply), false) { onConfirm(sendValues, ccBypass) }
            }
        }
    }
}

/** A section's word: grey, or red over what the profile will overwrite. */
@Composable
private fun Heading(word: String, signal: Boolean = false) {
    Text(word, style = Panel.Word.copy(color = if (signal) Panel.Signal else Panel.Secondary), modifier = Modifier.padding(top = 4.dp))
}
