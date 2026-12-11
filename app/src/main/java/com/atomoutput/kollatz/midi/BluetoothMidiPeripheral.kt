package com.atomoutput.kollatz.midi

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import androidx.core.content.ContextCompat
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.locks.LockSupport

/**
 * This phone as Bluetooth LE MIDI gear, for a device that can only look for gear and connect to
 * it, never be found: GrainBrick on a TrimUI Brick is one (see
 * docs/bluetooth-midi-peripheral-2026-12-10.md). The app's other Bluetooth path,
 * [BluetoothMidiPicker], does the looking itself, so two such devices never met.
 *
 * Advertises the BLE-MIDI service with the phone's Bluetooth name, and serves its one
 * characteristic, both ways:
 *
 * - **In**: what a central writes is unpacked ([BleMidiDecoder]) and handed to [onMidi] as plain
 *   MIDI, on a thread of its own, at the time the sender stamped it, a steady delay later
 *   ([BleMidiTimer]). Bluetooth delivers in bunches, and a clock played as it arrived put steps
 *   up to 25 ms off the beat. Notes go the same way, so they keep their place against the clock.
 * - **Out**: what is written to [sink] goes to every central that subscribed, packed
 *   ([BleMidiEncoder]) and sent as notifications, one at a time as Android requires, with
 *   whatever came meanwhile packed into the next.
 *
 * Not encrypted: GrainBrick connects without pairing, and a characteristic that asks for
 * encryption would refuse it. But the phone asks each host to pair, once, the first time it
 * connects and sends MIDI or subscribes ([askToPair]): the phone's Bluetooth address changes about
 * every 15 minutes and whenever it starts being found again, and only a host it is paired with
 * knows it under the next one, which is what lets GrainBrick's AUTO CONNECT, which goes by
 * address, find it again.
 *
 * Android tells a GATT server about every LE connection the phone has, a watch's included, so
 * a device counts as connected here only once it writes MIDI or subscribes. Until then the state
 * says the phone is waiting to be found.
 *
 * When the app's process ends while a central stays connected (an update, the system reclaiming
 * memory), the link can outlive it. The central's writes reach the next server, but what it
 * subscribed to is gone on both sides: BlueZ dropped it and never asked again, and notifications
 * sent anyway went nowhere (tried 2026-12-11). So such a central shows as not listening, which
 * it is, until it connects again.
 *
 * Every call that needs a Bluetooth permission is reached only after [missingPermissions] came
 * back empty, and a permission revoked meanwhile is caught as the SecurityException it throws.
 * Start and stop on the main thread.
 *
 * @param onStatus how it stands, called on the main thread whenever that changes.
 */
@SuppressLint("MissingPermission")
class BluetoothMidiPeripheral(
    context: Context,
    private val onMidi: (bytes: ByteArray, offset: Int, count: Int, atNs: Long) -> Unit,
    private val onStatus: (Status) -> Unit
) {
    /**
     * How it stands.
     *
     * @param state while no central is connected: starting, visible, or why not, in
     *   [MidiDeviceManager]'s words.
     * @param central the central sending or subscribed, by name, once there is one.
     * @param listener the central subscribed, which hears what is sent, by name.
     */
    data class Status(val state: String, val central: String?, val listener: String?)

    private val context = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val manager: BluetoothManager? = this.context.getSystemService(BluetoothManager::class.java)

    @Volatile private var server: BluetoothGattServer? = null
    /** The characteristic as the server holds it, which notifications go through. */
    @Volatile private var io: BluetoothGattCharacteristic? = null
    private var running = false
    private var state = STATE_STARTING
    private var advertising = false
    private var nameInScanResponse = true

    /** The devices sending MIDI here or subscribed, by address. Written from binder threads. */
    private val centrals = ConcurrentHashMap<String, BluetoothDevice>()
    private val decoders = ConcurrentHashMap<String, BleMidiDecoder>()
    private val timers = ConcurrentHashMap<String, BleMidiTimer>()

    /** The centrals subscribed, by address, each with what waits to be sent to it. */
    private val listeners = ConcurrentHashMap<String, Outgoing>()

    /** The ATT MTU each central asked for, by address, kept for when it subscribes. */
    private val mtus = ConcurrentHashMap<String, Int>()

    /** The centrals asked to pair while this runs, by address: asked once, whatever the answer. */
    private val pairingAsked = ConcurrentHashMap.newKeySet<String>()

    /** Where what came in waits for its time; open while running. */
    @Volatile private var delivery: TimedDelivery? = null

    /**
     * MIDI to every subscribed central. Never blocks: a message waits in the central's queue
     * while a notification is out. Any thread.
     */
    val sink: MidiSink = object : MidiSink {
        override fun send(data: ByteArray, offset: Int, count: Int) {
            val now = System.nanoTime()
            for (out in listeners.values) {
                synchronized(out) { out.encoder.add(data, offset, count, now / 1_000_000) }
                pump(out)
            }
        }
    }

    /** Whether any central hears [sink]. */
    val heard: Boolean get() = listeners.isNotEmpty()

    /** Opens when Bluetooth comes on, closes when it goes off, while this is running. */
    private val bluetoothState = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                BluetoothAdapter.STATE_ON -> if (running && server == null) open()
                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                    close()
                    report(STATE_BLUETOOTH_OFF)
                }
            }
        }
    }
    private var receiving = false

    /** Be found, and listen. Says why not through [onStatus] when it cannot. */
    fun start() {
        if (running) return
        running = true
        delivery = TimedDelivery { bytes, atNs -> onMidi(bytes, 0, bytes.size, atNs) }
        if (!receiving) {
            ContextCompat.registerReceiver(context, bluetoothState,
                IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
            receiving = true
        }
        open()
    }

    /**
     * Stop being found and let go of every central. What was just sent to them (the note-offs a
     * port is let go with) still goes out first, for up to [DRAIN_MS].
     */
    fun stop() {
        running = false
        if (receiving) {
            try { context.unregisterReceiver(bluetoothState) } catch (e: IllegalArgumentException) { /* not registered */ }
            receiving = false
        }
        stopAdvertising()
        delivery?.close()
        delivery = null
        val until = System.nanoTime() + DRAIN_MS * 1_000_000
        fun closeWhenSent() {
            if (server != null && listeners.values.any { !it.idle } && System.nanoTime() < until) {
                handler.postDelayed({ closeWhenSent() }, 20)
            } else {
                close()
            }
        }
        closeWhenSent()
    }

    /** Say how it stands, with [state] the new one when given. Main thread; nothing once stopped. */
    private fun report(state: String? = null) {
        if (state != null) this.state = state
        if (!running) return
        onStatus(Status(this.state, centrals.values.firstOrNull()?.let(::nameOf), listeners.values.firstOrNull()?.device?.let(::nameOf)))
    }

    private fun open() {
        if (missingPermissions(context).isNotEmpty()) { report(STATE_NOT_ALLOWED); return }
        val manager = manager
        val adapter = manager?.adapter
        if (manager == null || adapter == null) { report(STATE_NO_BLUETOOTH); return }
        if (!adapter.isEnabled) { report(STATE_BLUETOOTH_OFF); return }
        if (!adapter.isMultipleAdvertisementSupported || adapter.bluetoothLeAdvertiser == null) {
            report(STATE_CANNOT_ADVERTISE); return
        }
        val opened = try {
            manager.openGattServer(context, callback)
        } catch (e: SecurityException) {
            Log.w(TAG, "GATT server refused", e)
            report(STATE_NOT_ALLOWED); return
        } catch (e: IllegalStateException) {
            // Bluetooth went off between the check and the call.
            report(STATE_BLUETOOTH_OFF); return
        }
        if (opened == null) { report("Failed: bluetooth server"); return }
        server = opened
        nameInScanResponse = true
        report(STATE_STARTING)
        // Advertising starts once the service is in: see onServiceAdded.
        val service = midiService()
        io = service.getCharacteristic(MIDI_IO)
        if (!opened.addService(service)) {
            close()
            report("Failed: bluetooth service")
        }
    }

    private fun close() {
        stopAdvertising()
        val gatt = server
        server = null
        if (gatt != null) {
            try {
                for (device in centrals.values) gatt.cancelConnection(device)
                gatt.clearServices()
                gatt.close()
            } catch (e: RuntimeException) {
                // Refused, or Bluetooth already off: either way it is gone.
                Log.w(TAG, "GATT server close", e)
            }
        }
        io = null
        centrals.clear()
        decoders.clear()
        timers.clear()
        listeners.clear()
        mtus.clear()
        pairingAsked.clear()
    }

    private fun midiService(): BluetoothGattService {
        val io = BluetoothGattCharacteristic(
            MIDI_IO,
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE or
                BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ or BluetoothGattCharacteristic.PERMISSION_WRITE
        )
        io.addDescriptor(BluetoothGattDescriptor(CLIENT_CONFIG,
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
        return BluetoothGattService(MIDI_SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY).apply { addCharacteristic(io) }
    }

    private fun advertise() {
        if (!running || server == null || advertising) return
        val advertiser = manager?.adapter?.bluetoothLeAdvertiser ?: run { report(STATE_BLUETOOTH_OFF); return }
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        // Flags (3 bytes) and the 128-bit service (18) fit the 31 bytes; the name goes in the scan
        // response, which a scan for BLE-MIDI asks for. A name too long for that is left out.
        val data = AdvertiseData.Builder().addServiceUuid(ParcelUuid(MIDI_SERVICE)).setIncludeDeviceName(false).build()
        val response = AdvertiseData.Builder().setIncludeDeviceName(nameInScanResponse).build()
        try {
            advertiser.startAdvertising(settings, data, response, advertiseCallback)
        } catch (e: SecurityException) {
            Log.w(TAG, "advertising refused", e)
            report(STATE_NOT_ALLOWED)
        } catch (e: IllegalStateException) {
            report(STATE_BLUETOOTH_OFF)
        }
    }

    private fun stopAdvertising() {
        if (!advertising) return
        advertising = false
        try {
            manager?.adapter?.bluetoothLeAdvertiser?.stopAdvertising(advertiseCallback)
        } catch (e: RuntimeException) {
            // Refused, or Bluetooth already off, which stopped it anyway.
            Log.w(TAG, "stop advertising", e)
        }
    }

    /** Called on the main thread, as the advertiser's callbacks are. */
    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            advertising = true
            if (!running) { stopAdvertising(); return }
            report(waiting())
        }

        override fun onStartFailure(errorCode: Int) {
            when {
                errorCode == ADVERTISE_FAILED_ALREADY_STARTED -> advertising = true
                errorCode == ADVERTISE_FAILED_DATA_TOO_LARGE && nameInScanResponse -> {
                    nameInScanResponse = false
                    advertise()
                }
                else -> report("Failed: advertising ($errorCode)")
            }
        }
    }

    /** What the state says while no central is sending: the name to look for on the other device. */
    private fun waiting(): String {
        val name = try { manager?.adapter?.name } catch (e: SecurityException) { null }
        return if (nameInScanResponse && !name.isNullOrBlank()) "$STATE_WAITING_AS $name" else STATE_WAITING
    }

    private fun nameOf(device: BluetoothDevice): String =
        (try { device.name } catch (e: SecurityException) { null })?.takeIf { it.isNotBlank() } ?: device.address

    /**
     * [device] has written or subscribed, so it is MIDI gear and not a watch on the same radio.
     * Hidden from then on until it leaves: one sender of clock at a time, and no advertising
     * battery spent while nobody needs to find the phone.
     */
    private fun adopt(device: BluetoothDevice) {
        if (centrals.putIfAbsent(device.address, device) != null) return
        handler.post {
            if (!running || !centrals.containsKey(device.address)) return@post
            stopAdvertising()
            report()
            askToPair(device)
        }
    }

    /**
     * Ask [device] to pair, unless it is paired or was asked this run. Over the LE link it is
     * connected by: the phone sends the host a security request, the host starts pairing, and
     * Android shows its own prompt ("Pair with …?"). Nothing here waits for the answer.
     */
    private fun askToPair(device: BluetoothDevice) {
        if (!pairingAsked.add(device.address)) return
        try {
            if (device.bondState == BluetoothDevice.BOND_NONE && !device.createBond()) {
                Log.w(TAG, "pairing could not be asked for")
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "pairing refused", e)
        }
    }

    /** [device] subscribed, or stopped listening: it hears [sink] from now on, or no longer. */
    private fun listen(device: BluetoothDevice, on: Boolean) {
        val changed = if (on) {
            listeners.putIfAbsent(device.address, Outgoing(device, payloadFor(mtus[device.address]))) == null
        } else {
            listeners.remove(device.address) != null
        }
        if (changed) handler.post { report() }
    }

    /** What fits in one notification on a link with this ATT MTU: three bytes go to the ATT header. */
    private fun payloadFor(mtu: Int?): Int = (mtu ?: DEFAULT_MTU) - 3

    /**
     * Send [out] its next packet, unless one is out: Android takes one notification per central
     * at a time, and [BluetoothGattServerCallback.onNotificationSent] calls this again. A
     * notification refused is tried again shortly; one never confirmed is given up on after
     * [STALL_MS], so a lost callback cannot stop the output for good. Any thread.
     */
    private fun pump(out: Outgoing) {
        val gatt = server ?: return
        val characteristic = io ?: return
        val now = System.nanoTime()
        val packet = synchronized(out) {
            if (out.sentAtNs != 0L && now - out.sentAtNs < STALL_MS * 1_000_000) return
            val packet = out.held ?: out.encoder.next(out.payload) ?: run { out.sentAtNs = 0L; return }
            out.held = packet
            out.sentAtNs = now
            packet
        }
        if (notify(gatt, characteristic, out.device, packet)) {
            synchronized(out) { if (out.held === packet) out.held = null }
        } else {
            synchronized(out) { out.sentAtNs = 0L }
            handler.postDelayed({ if (listeners[out.device.address] === out) pump(out) }, RETRY_MS)
        }
    }

    private fun notify(gatt: BluetoothGattServer, characteristic: BluetoothGattCharacteristic, device: BluetoothDevice, packet: ByteArray): Boolean =
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.notifyCharacteristicChanged(device, characteristic, false, packet) == BluetoothStatusCodes.SUCCESS
            } else synchronized(characteristic) {
                @Suppress("DEPRECATION")
                characteristic.value = packet
                @Suppress("DEPRECATION")
                gatt.notifyCharacteristicChanged(device, characteristic, false)
            }
        } catch (e: RuntimeException) {
            // Refused (a permission revoked), or the central gone meanwhile.
            Log.w(TAG, "notification", e)
            false
        }

    /**
     * What waits to be sent to one subscribed central. Guarded by itself.
     *
     * @property held the packet out now, or refused and to be sent again; null once confirmed.
     * @property sentAtNs when the packet out now went, 0 when none is out.
     */
    private class Outgoing(val device: BluetoothDevice, var payload: Int) {
        val encoder = BleMidiEncoder()
        var held: ByteArray? = null
        var sentAtNs = 0L

        /** Nothing waiting and nothing out. */
        val idle: Boolean get() = synchronized(this) { held == null && sentAtNs == 0L && encoder.isEmpty }
    }

    private val callback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService?) {
            handler.post {
                if (status == BluetoothGatt.GATT_SUCCESS) advertise()
                else report("Failed: bluetooth service ($status)")
            }
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState != BluetoothProfile.STATE_DISCONNECTED) return
            mtus.remove(device.address)
            listeners.remove(device.address)
            handler.post {
                if (centrals.remove(device.address) == null) return@post
                decoders.remove(device.address)
                timers.remove(device.address)
                if (!running) return@post
                if (centrals.isNotEmpty()) {
                    report()
                    return@post
                }
                report(waiting())
                // Seen again, so the device can find the phone when it comes back. Stopped first:
                // the connection may have ended the advertising without saying so.
                stopAdvertising()
                advertise()
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?
        ) {
            val arrived = System.nanoTime()
            val gatt = server ?: return
            if (responseNeeded) respond(gatt, device, requestId, offset, null)
            if (characteristic.uuid != MIDI_IO || preparedWrite || value == null) return
            adopt(device)
            val runs = decoders.getOrPut(device.address) { BleMidiDecoder() }.decode(value)
            val timer = timers.getOrPut(device.address) { BleMidiTimer() }
            val out = delivery ?: return
            for (run in runs) out.post(timer.deliverAt(arrived, run.timestampMs), run.bytes)
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice, requestId: Int, offset: Int, characteristic: BluetoothGattCharacteristic
        ) {
            // BLE-MIDI: a read answers with no MIDI.
            server?.let { respond(it, device, requestId, 0, ByteArray(0)) }
        }

        override fun onDescriptorReadRequest(
            device: BluetoothDevice, requestId: Int, offset: Int, descriptor: BluetoothGattDescriptor
        ) {
            val value = if (listeners.containsKey(device.address)) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                else BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
            server?.let { respond(it, device, requestId, 0, value) }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?
        ) {
            val gatt = server ?: return
            if (responseNeeded) respond(gatt, device, requestId, offset, value)
            if (descriptor.uuid != CLIENT_CONFIG) return
            adopt(device)
            listen(device, value != null && value.isNotEmpty() && (value[0].toInt() and 0x01) != 0)
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            mtus[device.address] = mtu
            listeners[device.address]?.let { synchronized(it) { it.payload = payloadFor(mtu) } }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            val out = listeners[device.address] ?: return
            synchronized(out) {
                // Refused on the way: the packet stays held and goes again.
                if (status == BluetoothGatt.GATT_SUCCESS) out.held = null
                out.sentAtNs = 0L
            }
            pump(out)
        }

        override fun onExecuteWrite(device: BluetoothDevice, requestId: Int, execute: Boolean) {
            server?.let { respond(it, device, requestId, 0, null) }
        }
    }

    /**
     * What came in, each handed on at its time, in the order it came: the one thread [onMidi]
     * is called on, so a [MidiInputParser] behind it is only ever fed from one. A thread rather
     * than a Handler: a Handler's times are whole milliseconds and its looper is the main thread.
     */
    private class TimedDelivery(private val deliver: (ByteArray, Long) -> Unit) {
        private class Due(val atNs: Long, val bytes: ByteArray)

        private val queue = LinkedBlockingQueue<Due>()
        @Volatile private var open = true
        private val thread = Thread({ run() }, "BLE MIDI in").apply {
            isDaemon = true
            // As the sequencer's own thread, which these ticks wake.
            priority = Thread.MAX_PRIORITY - 1
            start()
        }

        fun post(atNs: Long, bytes: ByteArray) {
            if (open) queue.add(Due(atNs, bytes))
        }

        fun close() {
            open = false
            queue.clear()
            thread.interrupt()
        }

        private fun run() {
            while (open) {
                val due = try { queue.take() } catch (e: InterruptedException) { return }
                while (open) {
                    val wait = due.atNs - System.nanoTime()
                    if (wait <= 0) break
                    LockSupport.parkNanos(wait)
                }
                if (open) deliver(due.bytes, due.atNs)
            }
        }
    }

    private fun respond(gatt: BluetoothGattServer, device: BluetoothDevice, requestId: Int, offset: Int, value: ByteArray?) {
        try {
            gatt.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
        } catch (e: RuntimeException) {
            Log.w(TAG, "response", e)
        }
    }

    companion object {
        private const val TAG = "BluetoothMidiPeripheral"

        /** The BLE-MIDI 1.0 service and its one characteristic, and the descriptor a subscriber writes. */
        val MIDI_SERVICE: UUID = UUID.fromString("03B80E5A-EDE8-4B33-A751-6CE34EC4C700")
        val MIDI_IO: UUID = UUID.fromString("7772E5DB-3868-4112-A1A9-F2669D106BF3")
        private val CLIENT_CONFIG: UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")

        const val STATE_STARTING = "Starting bluetooth"
        const val STATE_WAITING_AS = "Visible as"
        const val STATE_WAITING = "Visible over bluetooth"
        const val STATE_BLUETOOTH_OFF = "Bluetooth is off"
        const val STATE_NOT_ALLOWED = "Failed: nearby devices not allowed"
        const val STATE_NO_BLUETOOTH = "Failed: no bluetooth"
        const val STATE_CANNOT_ADVERTISE = "Failed: this phone cannot be found over bluetooth"

        /** Until a central asks for more: 20 bytes of MIDI a notification. */
        private const val DEFAULT_MTU = 23

        /** How long a notification may go unconfirmed before the next is sent anyway. */
        private const val STALL_MS = 500L

        /** How soon a refused notification is tried again. */
        private const val RETRY_MS = 5L

        /** How long [stop] waits for what was sent last to go out. */
        private const val DRAIN_MS = 300L

        /** Whether the phone has Bluetooth LE at all; whether it can advertise is known only once it is on. */
        fun isSupported(context: Context): Boolean =
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)

        /**
         * What to ask for before [start]: advertising and connecting are runtime permissions from
         * Android 12, granted at install before it.
         */
        fun missingPermissions(context: Context): Array<String> {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return emptyArray()
            return arrayOf(Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT)
                .filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }
                .toTypedArray()
        }
    }
}
