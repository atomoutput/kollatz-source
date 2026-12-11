package com.atomoutput.kollatz.midi

/**
 * Plain MIDI out of Bluetooth LE MIDI packets (BLE-MIDI 1.0), the bytes a central writes to this
 * phone when it is found over Bluetooth (see [BluetoothMidiPeripheral]).
 *
 * A packet is a header byte, then each message behind a timestamp byte:
 *
 * - **Header**: bit 7 set, bit 6 clear, then the timestamp's high six bits.
 * - **Timestamp**: bit 7 set, then its low seven bits. With the header's, a 13-bit count of
 *   milliseconds on the sender's clock. A low part smaller than the one before it in the same
 *   packet has wrapped, and carries one into the high part.
 * - **Status**: bit 7 set, and right after a timestamp, which is how the two are told apart. A
 *   set bit 7 anywhere else is a timestamp, with one exception: BlueZ, Linux's Bluetooth stack,
 *   repeats a realtime byte without one (`81 80 F8 F8 F8`: three clocks, seen 2026-12-11 when it
 *   caught up after a stall), so a realtime byte straight after the same one is another of it.
 *   Unless it is also the timestamp in force: Android stamps every clock, and two in one
 *   millisecond whose stamp happens to be `F8` read `F8 F8 F8 F8`, two clocks.
 * - **Data**: bit 7 clear. Data after data, or after a timestamp with no status, is running status,
 *   left to [MidiInputParser] to read as it reads a cable's.
 * - **Realtime** (clock, start, stop) is one status byte, allowed anywhere, inside SysEx too.
 * - **SysEx** may run on over several packets, each continuing straight after its header with data
 *   bytes. It is skipped here: nothing in the app reads it.
 *
 * Returns each packet as [Run]s of MIDI bytes that share a timestamp, so the sender's own timing can
 * be read where it matters. Keeps SysEx's state between packets; not thread-safe, one per sender.
 *
 * Free of Android, so a plain unit test reaches it.
 */
class BleMidiDecoder {

    /** MIDI bytes the sender stamped with one time, [timestampMs] of its 13-bit clock. */
    class Run(val timestampMs: Int, val bytes: ByteArray)

    private var inSysex = false

    /** The packet's MIDI, or an empty list for one that is not BLE-MIDI (no header) or carries none. */
    fun decode(packet: ByteArray, offset: Int = 0, length: Int = packet.size): List<Run> {
        if (length < 1) return emptyList()
        val header = packet[offset].toInt() and 0xFF
        if (header and 0xC0 != 0x80) return emptyList()
        var high = header and 0x3F
        var previousLow = -1
        var timestamp = high shl 7
        var lastWasTimestamp = false
        var stampByte = -1
        var lastRealtime = -1
        val runs = ArrayList<Run>(1)
        val run = ByteArray(length)
        var count = 0
        fun flush() {
            if (count > 0) runs += Run(timestamp, run.copyOf(count))
            count = 0
        }
        for (i in offset + 1 until offset + length) {
            val b = packet[i].toInt() and 0xFF
            if (b and 0x80 != 0 && !lastWasTimestamp && !(b == lastRealtime && b != stampByte)) {
                lastWasTimestamp = true
                lastRealtime = -1
                stampByte = b
                val low = b and 0x7F
                if (low < previousLow) high = (high + 1) and 0x3F
                previousLow = low
                val stamp = (high shl 7) or low
                if (stamp != timestamp) {
                    flush()
                    timestamp = stamp
                }
                continue
            }
            lastWasTimestamp = false
            lastRealtime = if (b >= 0xF8) b else -1
            when {
                b and 0x80 == 0 -> if (!inSysex) run[count++] = b.toByte()
                // From here bit 7 is set and a timestamp came just before: a status.
                b >= 0xF8 -> run[count++] = b.toByte()
                b == 0xF0 -> inSysex = true
                b == 0xF7 -> inSysex = false
                else -> {
                    // Any other status ends a SysEx, as on a cable.
                    inSysex = false
                    run[count++] = b.toByte()
                }
            }
        }
        flush()
        return runs
    }
}
