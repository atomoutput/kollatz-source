package com.atomoutput.kollatz.midi

/**
 * Plain MIDI into BLE-MIDI packets, for a central that subscribed to this phone: the other half
 * of [BleMidiDecoder].
 *
 * Bytes come as the app's sender writes them: one whole message, several in one call (a batch
 * of controls), or a long run cut anywhere (the sweep on letting go of a port). So the stream is
 * read as MIDI is, with running status, a message finished across calls, and realtime bytes
 * anywhere, and each whole message waits with the time it was handed over until [next] packs
 * what is waiting into one packet.
 *
 * - **Each message carries its own status**, never running status: a few bytes more, and a
 *   packet lost on the way cannot leave the next one meaning something else.
 * - **Each message carries its own timestamp**, the time it was handed over. A packet spans at
 *   most 127 ms, so the one carry a receiver makes into the high bits covers it.
 * - **System exclusive is dropped.** The app sends none, and splitting it across packets is the
 *   one hard part of the format; if it ever does, here is where it goes.
 * - **At most [maxPending] messages wait.** More means the central has stopped taking them, and
 *   the newest are dropped and counted in [dropped].
 *
 * Free of Android, so a plain unit test reaches it. Not thread-safe.
 */
class BleMidiEncoder(private val maxPending: Int = 1024) {
    private class Message(val ms: Long, val bytes: ByteArray)

    private val pending = ArrayDeque<Message>()
    private var status = 0
    private val data = IntArray(2)
    private var count = 0
    private var inSysex = false

    /** Messages dropped because [maxPending] were waiting. */
    var dropped = 0
        private set

    /** Whether nothing is waiting to be packed. */
    val isEmpty: Boolean get() = pending.isEmpty()

    /** Take [length] bytes of MIDI from [bytes], handed over at [nowMs] (any millisecond clock). */
    fun add(bytes: ByteArray, offset: Int, length: Int, nowMs: Long) {
        for (i in offset until offset + length) add(bytes[i].toInt() and 0xFF, nowMs)
    }

    private fun add(byte: Int, nowMs: Long) {
        when {
            byte >= 0xF8 -> queue(nowMs, byte)
            byte == 0xF0 -> { inSysex = true; status = 0; count = 0 }
            byte == 0xF7 -> { inSysex = false; status = 0; count = 0 }
            byte >= 0xF0 -> {
                // System common: no running status after it. Tune request has no data; the two
                // undefined ones are dropped.
                inSysex = false
                count = 0
                status = when (byte) {
                    0xF6 -> { queue(nowMs, byte); 0 }
                    0xF1, 0xF2, 0xF3 -> byte
                    else -> 0
                }
            }
            byte >= 0x80 -> { inSysex = false; status = byte; count = 0 }
            inSysex || status == 0 -> Unit // a data byte with nothing to belong to
            else -> {
                data[count++] = byte
                if (count == dataLength(status)) {
                    if (count == 1) queue(nowMs, status, data[0]) else queue(nowMs, status, data[0], data[1])
                    count = 0
                    if (status >= 0xF0) status = 0
                }
            }
        }
    }

    private fun dataLength(status: Int): Int = when {
        status == 0xF2 -> 2
        status >= 0xF0 -> 1
        (status and 0xF0) == 0xC0 || (status and 0xF0) == 0xD0 -> 1
        else -> 2
    }

    private fun queue(ms: Long, vararg bytes: Int) {
        if (pending.size >= maxPending) { dropped++; return }
        pending.addLast(Message(ms, ByteArray(bytes.size) { bytes[it].toByte() }))
    }

    /**
     * The next packet from what is waiting, at most [maxSize] bytes (the link's ATT MTU less 3;
     * 20 until the central asks for more), or null when nothing is waiting.
     */
    fun next(maxSize: Int): ByteArray? {
        val first = pending.firstOrNull() ?: return null
        val size = maxSize.coerceAtLeast(MIN_PACKET)
        val packet = ByteArray(size)
        packet[0] = (0x80 or ((first.ms ushr 7).toInt() and 0x3F)).toByte()
        var used = 1
        while (true) {
            val message = pending.firstOrNull() ?: break
            if (message.ms - first.ms > 127) break
            if (used + 1 + message.bytes.size > size) break
            packet[used++] = (0x80 or (message.ms.toInt() and 0x7F)).toByte()
            message.bytes.copyInto(packet, used)
            used += message.bytes.size
            pending.removeFirst()
        }
        return packet.copyOf(used)
    }

    companion object {
        /** A header, a timestamp and the longest message the encoder keeps: always room for one. */
        private const val MIN_PACKET = 5
    }
}
