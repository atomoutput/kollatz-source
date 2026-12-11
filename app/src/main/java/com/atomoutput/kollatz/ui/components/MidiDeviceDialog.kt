package com.atomoutput.kollatz.ui.components

import android.media.midi.MidiDeviceInfo
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.atomoutput.kollatz.R
import com.atomoutput.kollatz.midi.MidiDeviceManager
import com.atomoutput.kollatz.ui.panel.Panel

/**
 * One port's choices, the output's or the input's, drawn like the frame it opens over: a
 * hairline box, the chosen row as a white field, and two keys.
 *
 * **none** comes first and is always there. Without it the output could not be emptied: the
 * app opened the first device it found and kept sending to it. A device that was chosen but is
 * not plugged in stays in the list, marked so, which is how the user can see what will open
 * when it comes back.
 *
 * @param devices the devices that can serve this port — the caller filters by direction.
 * @param chosenName the device chosen, by name; null when the choice is none, or when nothing
 *   has been chosen and nothing is open, which comes to the same thing.
 * @param onBluetooth opens the system's Bluetooth picker; null where the device has none.
 * @param onPeripheral chooses this phone, found over Bluetooth, as the port; null where the phone
 *   has no Bluetooth LE.
 * @param peripheralDetail what that does for this port.
 * @param peripheralChosen whether that is the choice now, which then is the one row lit.
 */
@Composable
fun MidiDeviceDialog(
    title: String,
    noneDetail: String,
    devices: List<MidiDeviceInfo>,
    chosenName: String?,
    onDeviceSelected: (MidiDeviceInfo) -> Unit,
    onNone: () -> Unit,
    onDismiss: () -> Unit,
    onRefresh: () -> Unit,
    onBluetooth: (() -> Unit)? = null,
    onPeripheral: (() -> Unit)? = null,
    peripheralDetail: String = "",
    peripheralChosen: Boolean = false
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        DialogImmersiveMode()
        Column(
            modifier = Modifier
                .widthIn(max = 340.dp)
                .background(Panel.Ground, RectangleShape)
                .border(1.dp, Panel.Hairline, RectangleShape)
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(title, style = Panel.Number)

            // What connected to the phone over Bluetooth is no device of the list's, and not absent.
            val absent = chosenName?.takeIf { name -> !peripheralChosen && devices.none { MidiDeviceManager.nameOf(it) == name } }
            LazyColumn(
                modifier = Modifier.heightIn(max = 300.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                item(key = "none") {
                    PortRow(stringResource(R.string.midi_port_none), noneDetail, chosen = chosenName == null && !peripheralChosen, onClick = onNone)
                }
                if (onPeripheral != null) item(key = "peripheral") {
                    PortRow(stringResource(R.string.midi_port_peripheral), peripheralDetail,
                        chosen = peripheralChosen, onClick = onPeripheral)
                }
                if (absent != null) item(key = "absent") {
                    // Already the choice; tapping it again has nothing to do until it is plugged in.
                    PortRow(absent, stringResource(R.string.midi_port_absent), chosen = true, onClick = {})
                }
                items(devices, key = { it.id }) { device ->
                    val name = MidiDeviceManager.nameOf(device)
                    val manufacturer = device.properties.getString(MidiDeviceInfo.PROPERTY_MANUFACTURER).orEmpty()
                    val type = when (device.type) {
                        MidiDeviceInfo.TYPE_USB -> "usb"
                        MidiDeviceInfo.TYPE_BLUETOOTH -> "ble"
                        MidiDeviceInfo.TYPE_VIRTUAL -> "virtual"
                        else -> "other"
                    }
                    PortRow(name, listOf(manufacturer, type).filter { it.isNotEmpty() }.joinToString(" · "),
                        chosen = !peripheralChosen && name == chosenName) { onDeviceSelected(device) }
                }
            }
            if (devices.isEmpty()) {
                // Bluetooth is offered only where the phone has the picker for it.
                Text(stringResource(if (onBluetooth != null) R.string.midi_no_devices else R.string.midi_no_devices_usb), style = Panel.Small, modifier = Modifier.padding(vertical = 4.dp))
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                PanelButton(stringResource(R.string.midi_devices_scan), false) { onRefresh() }
                onBluetooth?.let { PanelButton(stringResource(R.string.midi_devices_bluetooth), false) { it() } }
                Spacer(Modifier.weight(1f))
                PanelButton(stringResource(R.string.midi_devices_close), false) { onDismiss() }
            }
        }
    }
}

/** One choice: a name and a line under it, white when it is the one chosen. */
@Composable
private fun PortRow(name: String, detail: String, chosen: Boolean, onClick: () -> Unit) {
    val ink = if (chosen) Panel.Ground else Panel.Ink
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(if (chosen) Panel.Ink else Panel.Ground, RectangleShape)
            .border(1.dp, if (chosen) Panel.Ink else Panel.Hairline, RectangleShape)
            .controlSemantics(ControlKind.Selection, active = chosen, onClick = onClick)
            .padding(10.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(name, style = Panel.Word.copy(color = ink))
            if (detail.isNotEmpty()) {
                Text(detail, style = Panel.Small.copy(color = if (chosen) Panel.Ground else Panel.Secondary))
            }
        }
    }
}
