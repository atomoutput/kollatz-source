package com.atomoutput.kollatz.midi

import android.bluetooth.BluetoothDevice
import android.content.Context
import android.media.midi.MidiDevice
import android.media.midi.MidiDeviceInfo
import android.media.midi.MidiInputPort
import android.media.midi.MidiManager
import android.media.midi.MidiOutputPort
import android.media.midi.MidiReceiver
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.roundToInt

/**
 * Manages MIDI device enumeration, connection, and hot-plug detection: the output the app
 * sends to, and the input clock, notes and learnt knobs arrive from.
 *
 * Opens what it is told to and nothing else. Which device that is — the one the user chose,
 * none, or the first found for a user who never chose — is the view model's decision, made
 * from [com.atomoutput.kollatz.data.PortChoice] each time the device list changes.
 */
class MidiDeviceManager(context: Context) {

    private val midiManager = context.getSystemService(Context.MIDI_SERVICE) as MidiManager
    private val handler = Handler(Looper.getMainLooper())
    private val appContext = context.applicationContext

    /**
     * Bluetooth MIDI devices this app opened, by address. Android lists one to apps only while
     * some app holds it open, so these are held for the session, apart from the output and input
     * connections that are opened on top of them. Touched on the main thread only.
     */
    private val bluetoothHeld = HashMap<String, MidiDevice>()

    /**
     * Set by [close]. A Bluetooth open answers later, on the main thread; one that answers after
     * the manager is closed is let go at once, or it would hold the connection until the process died.
     */
    private var closed = false

    /**
     * One per session, because output and clock source are opened independently and a
     * change to either must not invalidate a request outstanding on the other.
     */
    private val outputArbiter = ConnectionArbiter()
    private val clockArbiter = ConnectionArbiter()

    // --- Output (sending MIDI to the gear) ---
    @Volatile private var openDevice: MidiDevice? = null
    @Volatile private var _inputPort: MidiInputPort? = null  // "input port" = port we send INTO
    val inputPort: MidiInputPort? get() = _inputPort

    /**
     * The device being opened for output, by name, from the request until its answer. Lets the
     * view model tell "asked for and on its way" from "not asked for", so a device list that
     * changes during a slow USB enumeration does not ask a second time.
     */
    @Volatile var outputPending: String? = null
        private set

    /** Same as [outputPending], for the input. */
    @Volatile var inputPending: String? = null
        private set

    // --- Input (receiving MIDI clock from external device) ---
    @Volatile private var clockDevice: MidiDevice? = null
    @Volatile private var clockOutputPort: MidiOutputPort? = null  // "output port" = port we read FROM
    var onMidiClockTick: (() -> Unit)? = null
    var onMidiStart: (() -> Unit)? = null
    var onMidiStop: (() -> Unit)? = null
    var onMidiContinue: (() -> Unit)? = null

    /**
     * Every byte the input device sends, as it arrives, for whatever reads notes out of it —
     * see [MidiInputParser]. Clock and transport are handled here first, either way.
     */
    @Volatile var onInputBytes: ((ByteArray, Int, Int) -> Unit)? = null

    private val _availableDevices = MutableStateFlow<List<MidiDeviceInfo>>(emptyList())
    val availableDevices = _availableDevices.asStateFlow()

    private val _connectionState = MutableStateFlow(OUTPUT_IDLE)
    val connectionState = _connectionState.asStateFlow()

    private val _clockSourceState = MutableStateFlow(INPUT_IDLE)
    val clockSourceState = _clockSourceState.asStateFlow()

    private val _clockSourceDeviceName = MutableStateFlow<String?>(null)

    /** The input device open now, by name; null when none is. */
    val inputName = _clockSourceDeviceName.asStateFlow()

    private val _outputName = MutableStateFlow<String?>(null)

    /** The output device open now, by name; null when none is. */
    val outputName = _outputName.asStateFlow()

    // BPM detection from incoming clock — uses 96-tick window (4 beats) for stability
    private val CLOCK_WINDOW = 96
    private val clockTimestamps = LongArray(CLOCK_WINDOW)
    @Volatile private var clockTimestampIdx = 0
    @Volatile private var clockTickCount = 0
    private val _detectedBpm = MutableStateFlow(0)
    val detectedBpm = _detectedBpm.asStateFlow()

    private val clockReceiver = object : MidiReceiver() {
        override fun onSend(msg: ByteArray, offset: Int, count: Int, timestamp: Long) {
            for (i in offset until offset + count) {
                when (msg[i].toInt() and 0xFF) {
                    0xF8 -> { // Timing Clock
                        val now = System.nanoTime()
                        clockTimestamps[clockTimestampIdx % CLOCK_WINDOW] = now
                        clockTimestampIdx++
                        clockTickCount++

                        // Calculate BPM after filling the window
                        // N timestamps = N-1 intervals; 24 clocks = 1 quarter note
                        if (clockTickCount >= CLOCK_WINDOW) {
                            val oldest = clockTimestamps[clockTimestampIdx % CLOCK_WINDOW]
                            val newest = clockTimestamps[(clockTimestampIdx - 1 + CLOCK_WINDOW) % CLOCK_WINDOW]
                            val spanNs = newest - oldest
                            if (spanNs > 0) {
                                val intervals = CLOCK_WINDOW - 1
                                // avgClockInterval = spanNs / intervals
                                // quarterNoteDuration = avgClockInterval * 24
                                // bpm = 60e9 / quarterNoteDuration
                                // Rounded, not cut: a clock at 120 measures 119.97 as often as
                                // 120.03, and cut it read 119 half the time, in the project too.
                                val bpm = (60_000_000_000.0 * intervals / (spanNs.toDouble() * 24.0)).roundToInt()
                                if (bpm in 30..300) {
                                    _detectedBpm.value = bpm
                                }
                            }
                        }

                        onMidiClockTick?.invoke()
                    }
                    0xFA -> onMidiStart?.invoke()   // Start
                    0xFC -> onMidiStop?.invoke()     // Stop
                    0xFB -> (onMidiContinue ?: onMidiStart)?.invoke() // Continue (resume, don't reset)
                }
            }
            // Notes after the clock, which is what the timing depends on.
            onInputBytes?.invoke(msg, offset, count)
        }
    }

    private val deviceCallback = object : MidiManager.DeviceCallback() {
        override fun onDeviceAdded(device: MidiDeviceInfo) {
            refreshDeviceList()
        }

        override fun onDeviceRemoved(device: MidiDeviceInfo) {
            // Gone out of range or switched off: let go, so a later scan can open it afresh.
            bluetoothAddress(device)?.let { address ->
                bluetoothHeld.remove(address)?.let { held -> closeQuietly("bluetooth device") { held.close() } }
            }
            refreshDeviceList()
            if (openDevice != null && openDevice?.info == device) {
                disconnect()
            }
            if (clockDevice != null && clockDevice?.info == device) {
                disconnectClockSource()
            }
        }
    }

    /**
     * Whether the platform accepted [deviceCallback]. It refuses past a per-app limit of listeners
     * with a SecurityException ("too many MIDI listeners"), which used to be thrown out of this
     * constructor and so out of the view model's, crashing the app at launch. Without the callback
     * the app still works; it only stops noticing devices plugged in, and **scan** still finds them.
     */
    private val listening: Boolean = try {
        @Suppress("DEPRECATION")
        midiManager.registerDeviceCallback(deviceCallback, handler)
        true
    } catch (e: SecurityException) {
        Log.w("MidiDeviceManager", "MIDI device callback refused; hot-plug is off until restart", e)
        false
    }

    init {
        refreshDeviceList()
        reopenBluetooth()
    }

    @Suppress("DEPRECATION")
    fun refreshDeviceList() {
        _availableDevices.value = midiManager.devices.toList()
    }

    /** What the user's **scan** does: list again, and look for the Bluetooth gear chosen before. */
    fun scan() {
        refreshDeviceList()
        reopenBluetooth()
    }

    /**
     * Open the Bluetooth MIDI gear chosen in the picker on earlier days, so it comes back like a
     * USB device that stayed plugged in. Gear that is off or away comes to nothing.
     */
    private fun reopenBluetooth() {
        for (device in BluetoothMidiPicker.associatedDevices(appContext)) {
            if (device.address !in bluetoothHeld) openBluetooth(device) {}
        }
    }

    /**
     * Open [device] as a MIDI device and keep it open, which is what puts it in the device list.
     * [onOpened] gets its info once it is there, or null if the system could not open it.
     */
    fun openBluetooth(device: BluetoothDevice, onOpened: (MidiDeviceInfo?) -> Unit) {
        bluetoothHeld[device.address]?.let { onOpened(it.info); return }
        try {
            midiManager.openBluetoothDevice(device, { opened ->
                if (opened == null) {
                    onOpened(null); return@openBluetoothDevice
                }
                if (closed) {
                    closeQuietly("bluetooth device after close") { opened.close() }
                    return@openBluetoothDevice
                }
                val already = bluetoothHeld[device.address]
                if (already != null) {
                    // Two requests crossed; one handle is enough.
                    closeQuietly("duplicate bluetooth device") { opened.close() }
                    onOpened(already.info)
                } else {
                    bluetoothHeld[device.address] = opened
                    refreshDeviceList()
                    onOpened(opened.info)
                }
            }, handler)
        } catch (e: RuntimeException) {
            Log.w("MidiDeviceManager", "Bluetooth MIDI open refused", e)
            onOpened(null)
        }
    }

    private fun bluetoothAddress(info: MidiDeviceInfo): String? {
        if (info.type != MidiDeviceInfo.TYPE_BLUETOOTH) return null
        @Suppress("DEPRECATION")
        val device = info.properties.getParcelable<BluetoothDevice>(MidiDeviceInfo.PROPERTY_BLUETOOTH_DEVICE)
        return device?.address
    }

    fun connectToDevice(info: MidiDeviceInfo) {
        // disconnect() invalidates anything in flight, so this request's token has to be
        // taken after it, not before.
        disconnect()
        val token = outputArbiter.begin()

        val deviceName = nameOf(info)
        outputPending = deviceName
        _connectionState.value = "Connecting: $deviceName..."

        midiManager.openDevice(info, { device ->
            if (!outputArbiter.isCurrent(token)) {
                // Superseded by a later selection or by a disconnect. The device really
                // did open, so it is closed rather than dropped, and nothing is published
                // — installing it here is how the app ends up on a device nobody chose.
                closeQuietly("stale device") { device?.close() }
                return@openDevice
            }
            outputPending = null
            if (device == null) {
                _connectionState.value = "Failed: $deviceName"
                return@openDevice
            }
            val port = device.openInputPort(0)
            if (port == null) {
                // Nothing to send through, so nothing to hold the handle for.
                closeQuietly("device with no input port") { device.close() }
                _connectionState.value = "No input port: $deviceName"
                return@openDevice
            }
            openDevice = device
            _inputPort = port
            _outputName.value = deviceName
            _connectionState.value = "Connected: $deviceName"
        }, handler)
    }

    private inline fun closeQuietly(what: String, close: () -> Unit) {
        try {
            close()
        } catch (e: Exception) {
            Log.e("MidiDeviceManager", "Error closing $what", e)
        }
    }

    fun disconnect() {
        // Before anything else: a connection still opening must not land after this and
        // reopen the session that is being closed.
        outputArbiter.invalidate()
        outputPending = null
        if (peripheralOut) {
            peripheralOut = false
            releasePeripheral()
        }
        // Null volatile references BEFORE closing — gives sender thread a clean null check
        // instead of an IOException on a closed port
        val port = _inputPort
        val device = openDevice
        _inputPort = null
        openDevice = null
        _outputName.value = null
        try {
            port?.close()
            device?.close()
        } catch (e: Exception) {
            Log.e("MidiDeviceManager", "Error disconnecting", e)
        }
        _connectionState.value = OUTPUT_IDLE
    }

    // ==================== THIS PHONE OVER BLUETOOTH ====================

    /**
     * This phone, waiting to be found as BLE MIDI gear (see [BluetoothMidiPeripheral]), while the
     * input or the output is it, or both: one server for the two, as a device is one device
     * whichever way it is used. Set on the main thread; the sender thread reads it.
     */
    @Volatile private var peripheral: BluetoothMidiPeripheral? = null
    @Volatile private var peripheralIn = false
    @Volatile private var peripheralOut = false
    private var peripheralStatus: BluetoothMidiPeripheral.Status? = null

    /** Whether the input is this phone being found over Bluetooth, whatever has connected to it. */
    val peripheralInputOpen: Boolean get() = peripheralIn

    /** Whether the output is this phone being found over Bluetooth, whatever has connected to it. */
    val peripheralOutputOpen: Boolean get() = peripheralOut

    /** What the output sends into when it is this phone over Bluetooth and a central hears it; else null. */
    val peripheralSink: MidiSink? get() = peripheral?.takeIf { peripheralOut && it.heard }?.sink

    /**
     * Read clock, notes and learnt knobs from whatever connects to this phone over Bluetooth.
     * Takes the input's place, as choosing a device does. Its bytes go through the same receiver
     * as a device's, so the tempo heard, Start and Stop, notes and MIDI Learn all work as they do
     * with a cable.
     */
    fun openPeripheral() {
        disconnectClockSource()
        resetClockDetection()
        peripheralIn = true
        usePeripheral()
    }

    /**
     * Send to whatever connects to this phone over Bluetooth and subscribes: notes, controls and
     * clock, as to a device. Takes the output's place, as choosing a device does.
     */
    fun openPeripheralOutput() {
        disconnect()
        peripheralOut = true
        usePeripheral()
    }

    private fun usePeripheral() {
        if (peripheral != null) {
            peripheralStatus?.let(::showPeripheral)
            return
        }
        val opened = BluetoothMidiPeripheral(appContext,
            onMidi = { bytes, offset, count, atNs -> if (peripheralIn) clockReceiver.onSend(bytes, offset, count, atNs) },
            onStatus = { status ->
                peripheralStatus = status
                showPeripheral(status)
            })
        peripheral = opened
        opened.start()
    }

    /** [status] on the lines of whichever ports are this phone. */
    private fun showPeripheral(status: BluetoothMidiPeripheral.Status) {
        if (peripheralIn) {
            _clockSourceState.value = status.central?.let { "Listening: $it" } ?: status.state
            _clockSourceDeviceName.value = status.central
        }
        if (peripheralOut) {
            _connectionState.value = when {
                status.listener != null -> "Connected: ${status.listener}"
                // Connected and sending, but not subscribed: it hears nothing sent to it.
                status.central != null -> "Not listening: ${status.central}"
                else -> status.state
            }
            _outputName.value = status.listener
        }
    }

    /** Stop being found once neither port is this phone. */
    private fun releasePeripheral() {
        if (peripheralIn || peripheralOut) return
        peripheral?.stop()
        peripheral = null
        peripheralStatus = null
    }

    // ==================== CLOCK SOURCE (INPUT) ====================

    fun connectClockSource(info: MidiDeviceInfo) {
        disconnectClockSource()
        val token = clockArbiter.begin()

        val deviceName = nameOf(info)
        inputPending = deviceName
        _clockSourceState.value = "Connecting: $deviceName..."

        midiManager.openDevice(info, { device ->
            if (!clockArbiter.isCurrent(token)) {
                closeQuietly("stale clock source") { device?.close() }
                return@openDevice
            }
            inputPending = null
            if (device == null) {
                _clockSourceState.value = "Failed: $deviceName"
                _clockSourceDeviceName.value = null
                return@openDevice
            }
            // Output port 0 on the device is what this app reads MIDI *from*.
            val outputPort = device.openOutputPort(0)
            if (outputPort == null) {
                closeQuietly("clock source with no output port") { device.close() }
                _clockSourceState.value = "No output port: $deviceName"
                _clockSourceDeviceName.value = null
                return@openDevice
            }
            clockDevice = device
            clockOutputPort = outputPort
            outputPort.connect(clockReceiver)
            _clockSourceState.value = "Listening: $deviceName"
            _clockSourceDeviceName.value = deviceName
            resetClockDetection()
        }, handler)
    }

    fun disconnectClockSource() {
        clockArbiter.invalidate()
        inputPending = null
        if (peripheralIn) {
            peripheralIn = false
            releasePeripheral()
        }
        try {
            clockOutputPort?.disconnect(clockReceiver)
            clockOutputPort?.close()
            clockDevice?.close()
        } catch (e: Exception) {
            Log.e("MidiDeviceManager", "Error disconnecting clock source", e)
        }
        clockOutputPort = null
        clockDevice = null
        _clockSourceState.value = INPUT_IDLE
        _clockSourceDeviceName.value = null
        resetClockDetection()
    }

    private fun resetClockDetection() {
        _detectedBpm.value = 0
        clockTickCount = 0
        clockTimestampIdx = 0
    }

    fun close() {
        closed = true
        if (listening) midiManager.unregisterDeviceCallback(deviceCallback)
        disconnectClockSource()
        disconnect()
        for (held in bluetoothHeld.values) closeQuietly("bluetooth device") { held.close() }
        bluetoothHeld.clear()
    }

    companion object {
        /** [connectionState] with nothing open or opening. */
        const val OUTPUT_IDLE = "No Device"

        /** [clockSourceState] with nothing open or opening. */
        const val INPUT_IDLE = "No MIDI input"

        /** The name a device shows, and is remembered by. */
        fun nameOf(info: MidiDeviceInfo): String = info.properties.let {
            deviceName(
                it.getString(MidiDeviceInfo.PROPERTY_NAME),
                it.getString(MidiDeviceInfo.PROPERTY_MANUFACTURER),
                it.getString(MidiDeviceInfo.PROPERTY_PRODUCT)
            )
        }

        /**
         * Whether the app can send to [info]: it has a port that takes MIDI in. A controller that
         * only sends has none, and choosing it as the output used to fail after the fact.
         */
        fun canSendTo(info: MidiDeviceInfo): Boolean = info.inputPortCount > 0

        /** Whether the app can read from [info]: it has a port that sends MIDI out. */
        fun canReceiveFrom(info: MidiDeviceInfo): Boolean = info.outputPortCount > 0
    }
}

/**
 * What a device is called, which is also how a chosen port is remembered: its own name, or else its
 * maker and product, as Android names a USB device.
 *
 * A virtual device from another app (a MidiDeviceService) usually has no name, only the maker and
 * product from its XML. Every one of them was "Unknown", so the chooser could not tell them apart
 * and lit them all as chosen, and a remembered "Unknown" opened whichever came first.
 */
internal fun deviceName(name: String?, manufacturer: String?, product: String?): String {
    name?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    return listOfNotNull(manufacturer, product).map { it.trim() }.filter { it.isNotEmpty() }
        .joinToString(" ").ifEmpty { "Unknown" }
}
