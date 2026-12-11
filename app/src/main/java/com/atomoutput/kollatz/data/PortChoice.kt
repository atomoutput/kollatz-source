package com.atomoutput.kollatz.data

import kotlinx.serialization.Serializable

/**
 * What the user chose for one MIDI port, the output or the input: nothing yet, nothing on
 * purpose, a device by the name it shows, or this phone itself, found over Bluetooth by a device
 * that can only look for gear ([peripheral]).
 *
 * Three states rather than a nullable name, because "nothing yet" and "nothing" behave
 * differently. Before this existed the app opened the first device it found at every
 * launch, and there was no way to say no: the output was always sending to something. A
 * user who never chose keeps that behaviour; one who chose **none** keeps none, through
 * relaunches and through gear being plugged in.
 *
 * Kept in [DeviceSettings], not the project, on the grounds that type gives: it says what is
 * plugged in, and loading a preset must not repatch it.
 *
 * Devices are known by name because that is all that survives a replug. The platform's
 * device id is new each time a device appears, and USB devices report no serial number
 * often enough that it cannot be relied on. Two identical devices share a name, and the
 * first of them is the one opened.
 */
@Serializable
data class PortChoice(
    /** True when the user chose no device: nothing is opened, at launch or on a replug. */
    val none: Boolean = false,
    /** The device chosen, by name. Null until one is chosen, and when [none] is. */
    val device: String? = null,
    /**
     * True when the port is this phone, waiting to be found over Bluetooth as MIDI gear
     * ([com.atomoutput.kollatz.midi.BluetoothMidiPeripheral]). No device is picked for it: it is
     * opened as itself, at launch and whenever chosen.
     */
    val peripheral: Boolean = false
) {

    /** True until the user has said anything about this port. */
    val unset: Boolean get() = !none && device == null && !peripheral

    /**
     * Which of [available] to open, or null for nothing.
     *
     * [fallBackToFirst] is the old behaviour, offered only to a port nobody has chosen for,
     * and only at launch: the caller asks for it for the output, where opening the first
     * device was what every earlier build did. A chosen device that is not plugged in opens
     * nothing rather than its neighbour — sending to whatever happens to be first is the
     * surprise this type exists to end.
     */
    fun pick(available: List<String>, fallBackToFirst: Boolean): String? = when {
        none || peripheral -> null
        device != null -> device.takeIf { it in available }
        fallBackToFirst -> available.firstOrNull()
        else -> null
    }

    /**
     * What the setup display says about this port.
     *
     * @param open the device open now, or null.
     * @param state how the connection stands, in the device manager's words.
     * @param idle the state that means nothing is open or opening.
     */
    fun describe(open: String?, state: String, idle: String): String = when {
        none -> "none"
        peripheral && state == idle -> "bluetooth, starting"
        open == null && state == idle -> device?.let { "waiting for $it" } ?: "none"
        else -> state.lowercase()
    }

    /** This, with a name too long to be a device's cut down: the file is one the user can reach. */
    fun bounded(): PortChoice = when {
        none -> NONE
        peripheral -> PERIPHERAL
        device != null && device.isBlank() -> UNSET
        device != null && device.length > MAX_NAME -> copy(device = device.take(MAX_NAME))
        else -> this
    }

    companion object {
        private const val MAX_NAME = 256

        val UNSET = PortChoice()
        val NONE = PortChoice(none = true)
        val PERIPHERAL = PortChoice(peripheral = true)
        fun device(name: String) = PortChoice(device = name)
    }
}
