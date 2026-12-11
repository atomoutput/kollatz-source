package com.atomoutput.kollatz.midi

/**
 * Notes out of a stream of incoming MIDI bytes.
 *
 * A device's bytes arrive in whatever chunks its driver hands over, and three things make
 * them more than a list of three-byte messages:
 *
 * - **Running status.** After a Note On, a keyboard may send only the two data bytes of the
 *   next note, meaning "the same kind of message again". The last status byte is kept.
 * - **Realtime bytes.** Clock and transport (0xF8 to 0xFF) are one byte each and can arrive
 *   in the middle of another message without disturbing it. They are passed to [onRealtime]
 *   and do not touch running status.
 * - **Note On at velocity 0** means Note Off, and many keyboards send nothing else for it.
 *
 * Control changes go to [onControlChange], for MIDI Learn. Everything else — pitch bend, program
 * change, system exclusive — is read past rather than understood, so a message this app does not
 * use cannot be mistaken for a note or a control.
 *
 * Not thread-safe; one parser per input, fed from that input's thread.
 */
class MidiInputParser(
    private val onNoteOn: (channel: Int, note: Int, velocity: Int) -> Unit,
    private val onNoteOff: (channel: Int, note: Int) -> Unit,
    private val onRealtime: (status: Int) -> Unit = {},
    private val onControlChange: (channel: Int, controller: Int, value: Int) -> Unit = { _, _, _ -> }
) {
    private var status = 0
    private val data = IntArray(2)
    private var count = 0
    private var inSysex = false

    fun feed(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size) {
        for (i in offset until offset + length) feed(bytes[i].toInt() and 0xFF)
    }

    fun feed(byte: Int) {
        when {
            byte >= 0xF8 -> onRealtime(byte)
            byte == 0xF0 -> { inSysex = true; status = 0; count = 0 }
            byte == 0xF7 -> { inSysex = false; status = 0; count = 0 }
            byte >= 0xF0 -> { status = 0; count = 0 } // system common: ends running status
            byte >= 0x80 -> { inSysex = false; status = byte; count = 0 }
            inSysex || status == 0 -> Unit // a data byte with nothing to belong to
            else -> {
                data[count++] = byte
                if (count == dataLength(status)) {
                    emit()
                    count = 0
                }
            }
        }
    }

    private fun dataLength(status: Int): Int = when (status and 0xF0) {
        0xC0, 0xD0 -> 1
        else -> 2
    }

    private fun emit() {
        val channel = status and 0x0F
        when (status and 0xF0) {
            0x90 -> if (data[1] == 0) onNoteOff(channel, data[0]) else onNoteOn(channel, data[0], data[1])
            0x80 -> onNoteOff(channel, data[0])
            0xB0 -> onControlChange(channel, data[0], data[1])
        }
    }
}
