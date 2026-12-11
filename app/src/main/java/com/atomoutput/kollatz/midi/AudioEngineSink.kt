package com.atomoutput.kollatz.midi

import com.atomoutput.kollatz.audio.AudioEngine
import com.atomoutput.kollatz.data.DrumMachine
import com.atomoutput.kollatz.data.EngineParam

/**
 * What a sink can ask of a voice, which is very little.
 *
 * Exists for the same reason [MidiSink] does, one layer further in: the interesting thing
 * about [AudioEngineSink] is which bytes it decides are a note, and that decision cannot
 * be asserted against a native library a JVM test cannot load. With this in the way, the
 * parse is testable and the engine stays untestable in exactly the parts that are a stream
 * and a speaker.
 */
interface EngineVoice {
    fun noteOn(part: Int, note: Int, hz: Float, velocity: Float)

    /**
     * End a note. What that means is the part's business, not this sink's — see
     * [com.atomoutput.kollatz.data.EnvelopeMode].
     */
    fun noteOff(part: Int, note: Int)

    /** [value] normalised 0..1; the engine owns the curve. See [AudioEngine.setPartParam]. */
    fun setParam(part: Int, param: Int, value: Float)

    /** Cut whatever [part] is sounding: a choke group's other member was struck. */
    fun choke(part: Int) {}

    fun silence()
}

/** The real one. A no-op wherever the native library did not load. */
object NativeEngineVoice : EngineVoice {
    override fun noteOn(part: Int, note: Int, hz: Float, velocity: Float) =
        AudioEngine.noteOn(part, note, hz, velocity)

    override fun noteOff(part: Int, note: Int) = AudioEngine.noteOff(part, note)

    override fun setParam(part: Int, param: Int, value: Float) =
        AudioEngine.setPartParam(part, param, value)

    override fun choke(part: Int) = AudioEngine.choke(part)

    override fun silence() = AudioEngine.silence()
}

/**
 * The internal engine, wearing the same shape as a MIDI port.
 *
 * This is the whole join between the sequencer and [AudioEngine], and it is a
 * [MidiSink] rather than anything richer on purpose: every modulation route the app
 * already has — LFOs, mod lanes, p-locks, clips, conditional triggers — reaches the port
 * as bytes, so meeting the engine at the same place means none of them needs to learn
 * that an engine exists. `MidiController` fans out to it in `offer`, downstream of every
 * decision about *what* to play.
 *
 * **Nothing here may block, allocate or wait.** `MidiController.offer` feeds this from
 * the sequencer's own thread, deliberately, so the engine hears a note at the moment it
 * was played instead of behind the hardware sender's pacing. [AudioEngine.noteOn] posts
 * to a lock-free queue, and the parse below allocates nothing.
 *
 * The engine has no opinion about MIDI beyond what this file gives it, which is
 * deliberately little:
 *
 *  - **Note On sounds a note**, on the part its channel addresses. Velocity 0 is a Note Off,
 *    by the usual convention.
 *  - **Note Off is passed on**, and what happens to it is the part's business. A ONE-SHOT part
 *    throws it away exactly as the Volca does; a SUSTAIN part has been holding its contour's
 *    last breakpoint waiting for it. This sink does not know which, and must not: the envelope
 *    mode belongs with the sound, and the sound belongs to the patch.
 *  - **The Sound Controller CCs move a parameter** on that channel's part. See [CC_PARAMS].
 *  - **CC 120 and 123 silence it**, so the existing PANIC reaches the engine without
 *    PANIC having to know it is there.
 *  - **Everything else is skipped**, but skipped *correctly*: a buffer here is often a
 *    merged transaction — parameter setup wrapped around the note it belongs to — so
 *    finding the Note On means walking past the messages in front of it.
 *
 * That last point is what makes per-step timbre work at all, and it is worth being explicit
 * that nothing was built for it: because a transaction arrives as one buffer and this walks it
 * in order, a p-locked CC is handed to the engine before the note it belongs to, and the
 * engine's single queue keeps them in that order all the way to the strike.
 */
class AudioEngineSink(private val voice: EngineVoice = NativeEngineVoice) : MidiSink {

    /**
     * Each part's choke group, 0 for none: striking a part cuts every other part in its group, as
     * a closed hat cuts the open one. Set from the project by [AudioEngineSinkProvider.setChokeGroup];
     * read on the sequencer's thread, so swapped whole rather than edited in place.
     */
    @Volatile
    var chokeGroups: IntArray = IntArray(16)

    private fun chokeOthers(part: Int) {
        val groups = chokeGroups
        val group = groups[part]
        if (group == 0) return
        for (other in groups.indices) if (other != part && groups[other] == group) voice.choke(other)
    }

    override fun send(data: ByteArray, offset: Int, count: Int) {
        val end = offset + count
        var i = offset

        // The running status, or 0 when there is nothing to belong to. Kept per call
        // rather than per instance: a buffer is one musical event, and carrying status
        // between calls would let a truncated sweep chunk reinterpret the next one.
        var status = 0
        var firstData = 0
        var haveFirstData = false

        while (i < end) {
            val byte = data[i++].toInt() and 0xFF

            // Real-time messages are transparent. They are allowed between any two bytes
            // of any other message, and this app emits twenty-four of them a quarter note,
            // so treating one as a data byte would corrupt whatever it landed inside.
            if (byte >= REALTIME_FLOOR) continue

            if (byte >= 0x80) {
                haveFirstData = false
                status = when {
                    byte == SYSEX_START -> {
                        while (i < end && (data[i].toInt() and 0xFF) != SYSEX_END) i++
                        if (i < end) i++
                        0
                    }
                    // A status with no data completes on arrival; one with data waits.
                    dataByteCount(byte) == 0 -> 0
                    else -> byte
                }
                continue
            }

            // A data byte with no status to belong to. Reachable when a buffer starts
            // mid-message, which the final sweep can do because it writes fixed-size
            // chunks, and after a system common message has cancelled running status.
            if (status == 0) continue

            if (dataByteCount(status) == 2 && !haveFirstData) {
                firstData = byte
                haveFirstData = true
                continue
            }

            val d0 = if (haveFirstData) firstData else byte
            val d1 = byte
            haveFirstData = false

            // The channel is the part. It is the only address on the wire, which is why the
            // engine is addressed this way rather than by track — see `data/InternalPart.kt`.
            val part = status and 0x0F

            when (status and 0xF0) {
                NOTE_ON -> if (d1 > 0) {
                    chokeOthers(part)
                    voice.noteOn(
                        part = part,
                        note = d0 and 0x7F,
                        hz = NOTE_HZ[d0 and 0x7F],
                        velocity = d1 / 127f
                    )
                } else {
                    // Velocity zero is a Note Off, and has been since running status made
                    // alternating a stream of them the cheap way to play. Devices differ on which
                    // they send; both have to mean the same thing here.
                    voice.noteOff(part, d0 and 0x7F)
                }
                NOTE_OFF -> voice.noteOff(part, d0 and 0x7F)
                CONTROL_CHANGE -> when {
                    d0 == CC_ALL_SOUND_OFF || d0 == CC_ALL_NOTES_OFF -> voice.silence()
                    else -> {
                        val param = CC_PARAMS[d0]
                        // -1 for the great majority of CCs, including the ones this app already
                        // sends at Volca hardware. An engine that answered every controller
                        // would be unusable on a rig where both are live at once.
                        if (param >= 0) voice.setParam(part, param, d1 / 127f)
                    }
                }
            }

            // Running status repeats a channel message and is cancelled by anything else,
            // so a stray pair after a song select is not turned into a note.
            if (status >= 0xF0) status = 0
        }
    }

    private fun dataByteCount(status: Int): Int = when {
        status < 0xF0 ->
            if (status and 0xF0 == PROGRAM_CHANGE || status and 0xF0 == CHANNEL_PRESSURE) 1 else 2
        status == 0xF2 -> 2
        status == 0xF1 || status == 0xF3 -> 1
        else -> 0
    }

    companion object {
        private const val NOTE_OFF = 0x80
        private const val NOTE_ON = 0x90
        private const val CONTROL_CHANGE = 0xB0
        private const val PROGRAM_CHANGE = 0xC0
        private const val CHANNEL_PRESSURE = 0xD0
        private const val SYSEX_START = 0xF0
        private const val SYSEX_END = 0xF7
        private const val REALTIME_FLOOR = 0xF8
        private const val CC_ALL_SOUND_OFF = 120
        private const val CC_ALL_NOTES_OFF = 123

        /**
         * Equal temperament, A4 = 440 Hz, as a table.
         *
         * Precomputed because `send` runs on the sequencer's thread inside the trigger
         * path: 128 floats is nothing, and a `pow` per note is work done in the one place
         * the app has decided not to do work.
         */
        private val NOTE_HZ = FloatArray(128) { note ->
            (440.0 * Math.pow(2.0, (note - 69) / 12.0)).toFloat()
        }

        /**
         * Which engine parameter each CC moves, or -1 for the ones it does not.
         *
         * The block is the MIDI specification's own Sound Controllers, CC 70 to 79, plus channel
         * volume at 7 and a general-purpose controller at 80 for the drift law. That is where
         * these belong semantically, and choosing it rather than an arbitrary free range means a
         * hardware controller with sensible defaults already lands somewhere useful.
         *
         * Every number in the block reaches something now; nothing is reserved.
         *
         * A table rather than a `when`, because this runs on the sequencer's thread inside the
         * trigger path: one array index against up to a dozen comparisons, for 128 bytes.
         *
         * Two parameters are absent on purpose and cannot be added here. `points` and `seed`
         * restructure the breakpoint list — `Walk.retune` re-derives it — so reaching them from
         * a modulation source would rebuild the waveform underneath itself. They come from the
         * patch only. See D2 in docs/synth-voice.md. The envelope mode and Walk C's target are
         * absent for the second half of that reason: they are what a part *is*, not where one of
         * its controls stands.
         */
        /** CC 115, undefined in the MIDI spec: which [DrumMachine] a part plays, in its zones. */
        const val MACHINE_CC = 115

        /**
         * The machine's eight controls, in slot order: the two effect controls, then LSB slots of
         * controllers nothing in this app or a Volca sends as 14-bit pairs.
         */
        val MACHINE_CONTROL_CCS = intArrayOf(12, 13, 35, 41, 44, 45, 62, 63)

        /**
         * CC 54: how much a part sends to the echo. The MIDI spec's effect sends, 91 to 95, are
         * the space's send and the body's four, and 54 is the LSB of a controller (22) that
         * nothing sends as a 14-bit pair, on neither Volca channel map.
         */
        const val ECHO_CC = 54

        private val CC_PARAMS = IntArray(128) { -1 }.also { map ->
            map[7] = EngineParam.LEVEL
            map[10] = EngineParam.PAN
            map[91] = EngineParam.SEND
            map[ECHO_CC] = EngineParam.ECHO
            map[70] = EngineParam.RATE
            map[71] = EngineParam.VALUE_DRIFT
            map[72] = EngineParam.DURATION_DRIFT
            map[73] = EngineParam.GRAVITY
            map[74] = EngineParam.AMP_RATE
            map[75] = EngineParam.AMP_VALUE_DRIFT
            map[76] = EngineParam.FOLD
            map[77] = EngineParam.DECIMATE
            map[78] = EngineParam.MOD_RATE
            map[79] = EngineParam.MOD_DEPTH
            map[80] = EngineParam.DISTRIBUTION
            // docs/voice-engines.md E6 and E9. Not 81 to 86 or 89 to 90: a Volca in single-channel
            // mode sends those for parts 5 and 6, and a Volca track routed inward would move a body
            // every time it set a level. 87, 88 and 92 to 95 are clear of every Volca mapping.
            map[87] = EngineParam.SOURCE
            map[88] = EngineParam.BODY
            map[92] = EngineParam.BODY_TUNE
            map[93] = EngineParam.BODY_DECAY
            map[94] = EngineParam.BODY_DAMP
            map[95] = EngineParam.BODY_MIX
            // Unassigned controllers clear of both Volca channel maps and MIDI channel-mode CCs.
            map[3] = EngineParam.WAVESET_MODE
            map[9] = EngineParam.WAVESET_AMOUNT
            map[102] = EngineParam.WAVESET_MIX
            // The drum machine and its eight controls (docs/drum-machines.md). Scattered on purpose:
            // these are the controllers left that neither Volca channel map, a pedal, RPN nor 14-bit
            // bank select sends, so a rig driving both never moves a drum by accident.
            map[MACHINE_CC] = EngineParam.MACHINE
            MACHINE_CONTROL_CCS.forEachIndexed { i, cc -> map[cc] = EngineParam.MACHINE_0 + i }
        }
    }
}

/**
 * Supplies [AudioEngineSink] while the engine is meant to be running, and null otherwise.
 *
 * Null is how "no channel is routed inward" reaches `MidiController`: it is the same
 * answer an absent MIDI port gives, and it costs the sender one null check. That is what
 * keeps the promise that silence is free — a session driving only hardware never opens a
 * stream, never starts an audio thread, and never pays for an engine it is not using.
 *
 * [setEnabled] is the only thing that opens or closes the stream, and it is deliberately
 * not [AudioEngine.isRunning]: asking the engine would mean a JNI call taking a mutex for
 * every message on the sequencer's hot path, to answer a question that changes only when
 * the user changes a setting.
 */
class AudioEngineSinkProvider : MidiSinkProvider {

    private val sink = AudioEngineSink()

    /** One part's choke group (0 for none), as the project has it. Cheap: an array swapped whole. */
    fun setChokeGroup(part: Int, group: Int) {
        val groups = sink.chokeGroups
        val p = part and 0x0F
        if (groups[p] == group) return
        sink.chokeGroups = groups.copyOf().also { it[p] = group }
    }

    @Volatile
    private var active = false

    override fun currentSink(): MidiSink? = if (active) sink else null

    /**
     * Open or close the engine's stream.
     *
     * Enabling reflects what the engine actually managed: a device that cannot load the
     * native library, or cannot open a stream, leaves this false and the sequencer goes on
     * driving hardware with no idea anything was attempted.
     *
     * Disabling clears the flag before stopping, so the last message in flight finds no
     * sink rather than a closing one.
     */
    fun setEnabled(enabled: Boolean) {
        if (enabled) {
            active = AudioEngine.start()
        } else {
            active = false
            AudioEngine.stop()
        }
    }
}
