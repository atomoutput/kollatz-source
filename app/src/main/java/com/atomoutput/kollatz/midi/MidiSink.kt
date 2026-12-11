package com.atomoutput.kollatz.midi

import android.media.midi.MidiInputPort

/**
 * Somewhere MIDI bytes can be written.
 *
 * [MidiController] talks to this rather than to [MidiInputPort] directly so its
 * output can be observed in a unit test. The real implementation is a one-line
 * delegate; the point of the seam is that byte order, panic behaviour and queue
 * pressure are properties worth asserting on, and none of them can be asserted
 * against a live Android MIDI port.
 */
interface MidiSink {
    /**
     * Write [count] bytes from [data] starting at [offset].
     *
     * @throws java.io.IOException if the underlying device rejects the write. The
     *   sender thread counts consecutive failures and resets its state after enough
     *   of them, so throwing is a supported outcome rather than a fatal one.
     */
    fun send(data: ByteArray, offset: Int, count: Int)
}

/**
 * Supplies the sink currently connected, or null when there is no device.
 *
 * Kept separate from [MidiSink] because connection comes and goes underneath a
 * running sequencer: the sender thread re-reads it on every message so a hot-unplug
 * is noticed immediately rather than at the next reconnect.
 */
fun interface MidiSinkProvider {
    fun currentSink(): MidiSink?
}

/** Adapts an Android [MidiInputPort] — the port the app sends *into* — to [MidiSink]. */
class MidiPortSink(private val port: MidiInputPort) : MidiSink {
    override fun send(data: ByteArray, offset: Int, count: Int) = port.send(data, offset, count)
}

/**
 * Wraps [MidiDeviceManager]'s current port, reusing the adapter until the port changes, or
 * gives the phone's own Bluetooth sink when the output is that.
 *
 * The sender thread asks for the sink once per message, so allocating a wrapper each
 * time would put garbage on the hot path. Deliberately unsynchronised: only the sender
 * thread ever calls [currentSink], and the port field it reads is itself volatile.
 */
class DeviceManagerSinkProvider(private val deviceManager: MidiDeviceManager) : MidiSinkProvider {

    private var lastPort: MidiInputPort? = null
    private var lastSink: MidiSink? = null

    override fun currentSink(): MidiSink? {
        // The phone itself over Bluetooth, when the output is it and someone listens.
        deviceManager.peripheralSink?.let { return it }
        val port = deviceManager.inputPort ?: return null
        if (port !== lastPort) {
            lastPort = port
            lastSink = MidiPortSink(port)
        }
        return lastSink
    }
}
