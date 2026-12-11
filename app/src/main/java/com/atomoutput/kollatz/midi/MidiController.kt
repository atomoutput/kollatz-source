package com.atomoutput.kollatz.midi

import android.util.Log
import com.atomoutput.kollatz.data.ChannelDestinations
import com.atomoutput.kollatz.data.MidiDestination
import com.atomoutput.kollatz.data.ModTarget
import com.atomoutput.kollatz.data.MidiThrottleProfile
import com.atomoutput.kollatz.data.Track
import com.atomoutput.kollatz.data.GenericTrackConfig
import com.atomoutput.kollatz.data.GenericCCSlider
import com.atomoutput.kollatz.logic.GlitchEngine
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.locks.LockSupport
import kotlin.random.Random

/**
 * MIDI message construction and sending for the Korg Volca Drum.
 *
 * Supports two channel modes (verified against official MIDI Implementation Charts):
 *
 * SPLIT CHANNEL (factory default):
 *   - Part 1-6 = MIDI Ch 0-5
 *   - Per-layer CCs (L1, L2, Both) available
 *   - Shared CCs: Pan, BitRed, Fold, Drive, DryGain, Send per channel
 *
 * SINGLE CHANNEL (alternate):
 *   - All parts on one MIDI channel
 *   - Each part has unique CC numbers (no per-layer control)
 *   - Parts triggered by note number
 *   - BIT RED, FOLD, DRIVE, DRY GAIN NOT available
 *
 * Hardware facts:
 *   - Note Off (0x80) is NOT received
 *   - All Notes Off (CC 123) is NOT received
 *   - Notes are envelope-triggered one-shots
 *   - Velocity 0 on Note On does NOT act as Note Off (only V=1-127 triggers)
 *   - MIDI Clock (0xF8) IS received when Clock src = Auto
 *   - Start (0xFA), Stop (0xFC), Continue (0xFB) ARE received
 *   - Song Position Pointer (0xF2) IS received
 *
 * Architecture: All MIDI messages are enqueued into a priority queue and sent by a
 * dedicated high-priority thread. This eliminates race conditions from concurrent
 * coroutines and ensures priority ordering (clock > notes > CCs). Ordering *within*
 * a musical event is the job of [transaction], not of the queue.
 * MIDI clock bypasses the queue entirely for minimum jitter.
 *
 * Output goes through a [MidiSinkProvider] rather than an Android port so the byte
 * stream can be observed in tests.
 */
class MidiController(
    private val sinkProvider: MidiSinkProvider,
    /**
     * The internal audio engine, when there is one.
     *
     * A provider rather than a sink so an absent engine is the same shape as an absent
     * port, and so it can come and go — it is torn down and rebuilt when audio output
     * is reconfigured, on a thread that is not this one.
     */
    private val internalSinkProvider: MidiSinkProvider? = null
) {

    constructor(
        deviceManager: MidiDeviceManager,
        internalSinkProvider: MidiSinkProvider? = null
    ) : this(DeviceManagerSinkProvider(deviceManager), internalSinkProvider)

    /**
     * Which channels go to the port, to the engine, or to both.
     *
     * One value, one command, read-only from outside, so the view model's copy and this one
     * cannot drift out of agreement: two mutable copies that agree by convention are one
     * refactor from notes arriving at the wrong instrument.
     */
    @Volatile
    var destinations: ChannelDestinations = ChannelDestinations.ALL_EXTERNAL
        private set

    /** The one command that changes which channels reach the engine. */
    fun applyDestinations(destinations: ChannelDestinations) {
        this.destinations = destinations.bounded()
    }

    // ==================== PRIORITY QUEUE & SENDER THREAD ====================

    companion object {
        const val PRIORITY_CLOCK = 0
        const val PRIORITY_NOTE = 1
        const val PRIORITY_CC = 2
        /** Delta below which CC sends are dropped while the queue is backed up. */
        const val COARSE_TOLERANCE = 2
        /**
         * How long to wait before writing a message of [priority].
         *
         * Bulk mode exists to give a device time to digest a preset's worth of CCs, and
         * it used to be the first question asked — so while a preset loaded, every clock
         * tick and every note waited 1.5ms behind the one before it as well. At 120 BPM a
         * clock tick is due every 20.8ms, so that is a seven percent shove per tick, on
         * the one signal whose whole job is to be evenly spaced, applied at the exact
         * moment the user is changing sound mid-performance. Notes took it too.
         *
         * Real-time traffic is now asked about first and is never paced. Bulk mode slows
         * CCs and only CCs, which is all it was ever for.
         */
        fun sendIntervalNs(
            priority: Int,
            bulkMode: Boolean,
            throttleIntervalNs: Long,
            bulkIntervalNs: Long
        ): Long = when (priority) {
            PRIORITY_CLOCK -> 0L
            // Atomic buffers already prevent interleaving, so notes need no spacing.
            PRIORITY_NOTE -> 0L
            else -> if (bulkMode) bulkIntervalNs else throttleIntervalNs
        }

        /** How long [shutdown] waits for the sender thread before sweeping anyway. */
        private const val SENDER_JOIN_MS = 250L
        /** Max bytes per write in the shutdown sweep, kept under a MIDI packet. */
        private const val SWEEP_CHUNK_BYTES = 48
        private val messageSequence = java.util.concurrent.atomic.AtomicLong(0L)
    }

    private data class MidiMessage(
        val data: ByteArray,
        val size: Int,
        val priority: Int,
        val timestampNs: Long,  // desired send time (0=ASAP)
        val sequence: Long      // insertion order for stable sort within same priority
    ) : Comparable<MidiMessage> {
        override fun compareTo(other: MidiMessage): Int {
            val p = priority.compareTo(other.priority)
            if (p != 0) return p
            return sequence.compareTo(other.sequence)
        }
    }

    private val midiQueue = PriorityBlockingQueue<MidiMessage>(1024)

    /** Set once by [shutdown]; never cleared. A closed controller stays closed. */
    @Volatile private var closed = false

    @Volatile private var lastSendTimeNs: Long = 0L
    @Volatile var throttleIntervalNs: Long = MidiThrottleProfile.STANDARD.intervalNs

    // Slower interval for bulk sends (preset loads) — gives Volca time to process each CC
    private val bulkSendIntervalNs: Long = 1_500_000L
    @Volatile var bulkMode: Boolean = false

    // Pre-allocated transport buffers (1 byte each, reused)
    private val clockBuffer = byteArrayOf(0xF8.toByte())
    private val startBuffer = byteArrayOf(0xFA.toByte())
    private val stopBuffer = byteArrayOf(0xFC.toByte())
    private val continueBuffer = byteArrayOf(0xFB.toByte())

    // CC delta filtering — see CCValueCache for the invariant this relies on
    private val lastCCValues = CCValueCache()

    // Generic mode: track active notes for Note Off
    // Key: Triple(channel, note, owner) — see NoteOwner; channel and note alone are not
    // unique, since two tracks can be pointed at the same ones on purpose
    // Value: generation counter — prevents stale gate-offs from killing newer notes
    private val activeGenericNotes = java.util.concurrent.ConcurrentHashMap<Triple<Int, Int, Int>, Long>()
    private val genericNoteGeneration = java.util.concurrent.atomic.AtomicLong(0L)

    // Pre-allocated batch buffer for CC messages (up to 16 CCs × 3 bytes = 48 bytes)
    private val ccBatchBuffer = ByteArray(48)

    /**
     * Returns true when the queue is backed up, signaling producers
     * to shed low-priority traffic (e.g., use coarser LFO delta filtering).
     */
    fun isUnderPressure(): Boolean = midiQueue.size > 32

    /** Messages accepted but not yet written. Test/diagnostic use. */
    val queuedMessageCount: Int get() = midiQueue.size

    private val senderThread = Thread {
        var consecutiveFailures = 0
        while (!Thread.interrupted()) {
            try {
                val msg = midiQueue.take()
                val port = sinkProvider.currentSink()
                if (port == null) {
                    // Device disconnected — drain queue to prevent accumulation.
                    // Dropped CCs never reached the hardware, so the delta filter
                    // must forget them or it will suppress the resend on reconnect.
                    midiQueue.clear()
                    resetCCFilter()
                    continue
                }

                // What the port was handed, so a failed write can be undone in the CC
                // filter's model of the device — see CCValueCache.forgetAll.
                var attempted = msg.data
                var attemptedSize = msg.size
                try {
                    // CC batching: collect consecutive CC-priority messages into a single send.
                    // Restricted to lone 3-byte CCs: a merged transaction can carry more than
                    // the 48 bytes ccBatchBuffer holds, and it is already one atomic write.
                    if (msg.priority == PRIORITY_CC && msg.size == 3 && msg.timestampNs == 0L && !bulkMode) {
                        System.arraycopy(msg.data, 0, ccBatchBuffer, 0, msg.size)
                        var batchSize = msg.size
                        var batchCount = 1
                        while (batchCount < 16) {
                            val next = midiQueue.peek() ?: break
                            if (next.priority != PRIORITY_CC || next.size != 3 || next.timestampNs != 0L) break
                            val taken = midiQueue.poll() ?: break
                            System.arraycopy(taken.data, 0, ccBatchBuffer, batchSize, taken.size)
                            batchSize += taken.size
                            batchCount++
                        }

                        // Throttle once per batch — parkNanos instead of spin-wait to avoid thermal throttle
                        val interval = throttleIntervalNs
                        if (lastSendTimeNs != 0L) {
                            val remaining = interval - (System.nanoTime() - lastSendTimeNs)
                            if (remaining > 0) LockSupport.parkNanos(remaining)
                        }

                        attempted = ccBatchBuffer
                        attemptedSize = batchSize
                        port.send(ccBatchBuffer, 0, batchSize)
                        lastSendTimeNs = System.nanoTime()
                    } else {
                        // Single message: notes, clock, timestamped chords, bulk mode

                        // Wait until timestamp if set (for chord simultaneity)
                        if (msg.timestampNs > 0) {
                            val wait = msg.timestampNs - System.nanoTime()
                            if (wait > 0) LockSupport.parkNanos(wait)
                        }

                        // Per-priority throttle — parkNanos to avoid thermal throttle
                        val interval = sendIntervalNs(
                            msg.priority, bulkMode, throttleIntervalNs, bulkSendIntervalNs
                        )
                        if (interval > 0 && lastSendTimeNs != 0L) {
                            val remaining = interval - (System.nanoTime() - lastSendTimeNs)
                            if (remaining > 0) LockSupport.parkNanos(remaining)
                        }

                        port.send(msg.data, 0, msg.size)
                        lastSendTimeNs = System.nanoTime()
                    }
                    consecutiveFailures = 0
                } catch (e: java.io.IOException) {
                    consecutiveFailures++
                    Log.w("MidiController", "MIDI send failed ($consecutiveFailures consecutive)", e)
                    // These bytes never reached the device. Leaving them recorded would
                    // make the delta filter drop the retry as a duplicate and strand the
                    // parameter at whatever the hardware last actually heard.
                    lastCCValues.forgetAll(attempted, attemptedSize)
                    if (consecutiveFailures >= 10) {
                        midiQueue.clear()
                        resetCCFilter()
                        LockSupport.parkNanos(100_000_000L) // 100ms backoff
                    }
                }
            } catch (_: InterruptedException) {
                break
            } catch (e: Exception) {
                Log.e("MidiController", "Sender thread error", e)
            }
        }
    }.apply {
        name = "MidiSender"
        isDaemon = true
        priority = Thread.MAX_PRIORITY
        start()
    }

    /**
     * Messages accumulated by an open [transaction] on the calling thread.
     *
     * Thread-local because triggers run on the sequencer thread, the retrig pool and
     * the gate-off thread at the same time — a shared collector would splice two
     * tracks' parameter setup into one batch.
     */
    private val openTransaction = ThreadLocal<MidiTransaction?>()

    /**
     * Send everything [block] produces as one indivisible, in-order unit.
     *
     * [midiQueue] is a priority queue and notes outrank CCs, so `sendCC` followed by
     * `sendNoteOn` — which is how parameter locks, accents and poly voice setup are
     * all expressed — could be drained note-first, sounding the note with the
     * *previous* pitch, level or timbre. Whether it happened depended on how much
     * backlog the sender had, so it presented as an intermittent wrong note rather
     * than a reproducible bug.
     *
     * Inside a transaction the messages are concatenated in call order and enqueued as
     * a single item, so nothing can be reordered or interleaved between them. The item
     * carries the strongest priority of its contents, so wrapping CC setup around a
     * note does not demote that note behind unrelated CC traffic.
     *
     * Do not span a suspension or a sleep with this: a retrig burst wrapped whole
     * would buffer every hit and emit them together at the end. Wrap each hit.
     *
     * Nesting is a no-op — the outermost call owns the flush. If [block] throws, the
     * partial transaction is discarded rather than sent.
     */
    fun <T> transaction(block: () -> T): T {
        if (openTransaction.get() != null) return block()
        val tx = MidiTransaction()
        openTransaction.set(tx)
        val result = try {
            block()
        } finally {
            openTransaction.remove()
        }
        if (!tx.isEmpty) {
            offer(MidiMessage(tx.merge(), tx.size, tx.priority, tx.timestampNs, messageSequence.getAndIncrement()))
        }
        return result
    }

    private fun enqueue(buffer: ByteArray, priority: Int, timestampNs: Long = 0L) {
        val tx = openTransaction.get()
        if (tx != null) {
            tx.add(buffer, priority, timestampNs)
            return
        }
        offer(MidiMessage(buffer, buffer.size, priority, timestampNs, messageSequence.getAndIncrement()))
    }

    /**
     * The single admission point, so [shutdown] has one gate to close and destinations
     * have one place to fan out.
     *
     * Work is dropped rather than refused loudly: producers are sequencer coroutines
     * being torn down alongside this controller, and an exception on a MIDI send would
     * take out the thread that was in the middle of stopping.
     *
     * The engine is fed here rather than from the sender thread, which is deliberate.
     * Everything the sender does — the priority queue, the throttle, bulk pacing, CC
     * batching — exists to keep a hardware port from being overrun; `sendIntervalNs`
     * says as much. An in-process engine has no port to overrun, so putting it behind
     * that machinery would buy it nothing and cost it timing: it would inherit the
     * hardware's backpressure and arrive later than the moment it was played. Feeding
     * it on the producer's thread hands it the earliest timestamp available.
     *
     * That makes the sink's [MidiSink.send] part of the sequencer's hot path, so an
     * internal implementation must be non-blocking — push onto a lock-free queue and
     * return. It must not allocate, lock or wait for the audio thread.
     */
    private fun offer(message: MidiMessage) {
        if (closed) return
        if (message.size <= 0) {
            midiQueue.offer(message)
            return
        }

        // One immutable view for the whole payload. applyDestinations can run on the UI
        // thread while the sequencer is sending; counting under one map and projecting
        // under another could otherwise produce the wrong-sized destination buffer.
        val destinationSnapshot = destinations
        val internalBytes = routedByteCount(message, toInternal = true, destinationSnapshot)
        val externalBytes = routedByteCount(message, toInternal = false, destinationSnapshot)

        if (internalBytes > 0) {
            deliverInternal(projectMessage(message, toInternal = true, internalBytes, destinationSnapshot))
        }
        if (externalBytes > 0) {
            midiQueue.offer(projectMessage(message, toInternal = false, externalBytes, destinationSnapshot))
        }
    }

    /**
     * Split [message] into the bytes each sink is meant to receive.
     *
     * Most payloads contain one channel, in which case the original array is reused. A
     * transaction can contain a generic slider override on a different channel from its
     * note, though, and chord buffers can contain several channels. Each complete MIDI
     * member is therefore routed independently, while all members for one sink remain in
     * one payload and preserve their original order. Atomicity is retained per sink.
     *
     * System transport has no channel. It follows the set of outputs represented by the
     * channel map: external-only goes to hardware, internal-only goes to the engine, and
     * a mixed rig gets both.
     */
    private fun routedByteCount(
        message: MidiMessage,
        toInternal: Boolean,
        destinationSnapshot: ChannelDestinations
    ): Int {
        var offset = 0
        var byteCount = 0
        while (offset < message.size) {
            val status = message.data[offset].toInt() and 0xFF
            val memberSize = midiMemberSize(status).coerceAtMost(message.size - offset)
            val destination = destinationForStatus(status, destinationSnapshot)
            if (if (toInternal) destination.toInternal else destination.toExternal) {
                byteCount += memberSize
            }
            offset += memberSize
        }
        return byteCount
    }

    /** Reuses the original message unless a multi-channel payload actually needs splitting. */
    private fun projectMessage(
        message: MidiMessage,
        toInternal: Boolean,
        byteCount: Int,
        destinationSnapshot: ChannelDestinations
    ): MidiMessage {
        if (byteCount == message.size) return message
        val bytes = ByteArray(byteCount)
        var sourceOffset = 0
        var targetOffset = 0
        while (sourceOffset < message.size) {
            val status = message.data[sourceOffset].toInt() and 0xFF
            val memberSize = midiMemberSize(status).coerceAtMost(message.size - sourceOffset)
            val destination = destinationForStatus(status, destinationSnapshot)
            val include = if (toInternal) destination.toInternal else destination.toExternal
            if (include) {
                System.arraycopy(message.data, sourceOffset, bytes, targetOffset, memberSize)
                targetOffset += memberSize
            }
            sourceOffset += memberSize
        }
        return message.copy(data = bytes, size = byteCount)
    }

    private fun destinationForStatus(
        status: Int,
        destinationSnapshot: ChannelDestinations
    ): MidiDestination {
        if (status >= 0xF0) {
            return when {
                destinationSnapshot.anyInternal && destinationSnapshot.anyExternal -> MidiDestination.BOTH
                destinationSnapshot.anyInternal -> MidiDestination.INTERNAL
                else -> MidiDestination.EXTERNAL
            }
        }
        return destinationSnapshot.forChannel(status and 0x0F)
    }

    /** Length of one complete outbound MIDI member, including its status byte. */
    private fun midiMemberSize(status: Int): Int = when (status) {
        in 0x80..0xBF, in 0xE0..0xEF, 0xF2 -> 3
        in 0xC0..0xDF, 0xF1, 0xF3 -> 2
        else -> 1
    }

    /**
     * Hand a message to the engine, if one is attached.
     *
     * Failure is swallowed for the same reason [offer] drops work quietly: the caller is
     * the sequencer thread mid-trigger, and an engine fault must not stop the notes
     * going to the hardware that is still working.
     */
    private fun deliverInternal(message: MidiMessage) {
        val sink = internalSinkProvider?.currentSink() ?: return
        try {
            sink.send(message.data, 0, message.size)
        } catch (e: Exception) {
            Log.w("MidiController", "Internal sink send failed", e)
        }
    }

    fun setThrottleProfile(profile: MidiThrottleProfile) {
        throttleIntervalNs = profile.intervalNs
    }

    /**
     * Close the controller for good, in an order that ends with the device quiet.
     *
     * Previously this only interrupted the sender thread. Everything else kept its
     * assumptions: producers went on enqueueing into a queue nobody was draining, the
     * backlog stayed resident, the thread was never waited for, and whatever the device
     * was holding — generic notes, allocated poly voices, an external sequencer running
     * on our clock — was left holding it.
     *
     * The order is the whole point:
     *
     *  1. Close the gate, so no further work can enter the queue.
     *  2. Interrupt and join the sender, so nothing else is writing to the port while
     *     the sweep does. Bounded, because a wedged `send` must not hang teardown.
     *  3. Drop the backlog. It is unreachable now and dominated by the sweep anyway.
     *  4. Sweep the device directly, bypassing the queue that no longer has a consumer.
     *
     * Idempotent; safe to call from any thread. After it returns the controller emits
     * nothing further.
     */
    fun shutdown() {
        if (closed) return
        closed = true
        senderThread.interrupt()
        senderThread.join(SENDER_JOIN_MS)
        midiQueue.clear()
        finalSweep()
    }

    /**
     * Last MIDI the app ever sends: stop the clock, release the notes, silence the rest.
     *
     * Written straight to the sink because the sender thread is gone by this point.
     * MIDI Stop leads, unconditionally — if the app was clocking an external sequencer,
     * leaving it running past our teardown is the loudest possible failure, and a Stop
     * to a device that was not following us is ignored.
     */
    private fun finalSweep() {
        val out = ArrayList<Byte>(160)
        fun emit(vararg bytes: Int) = bytes.forEach { out.add(it.toByte()) }

        emit(0xFC)

        // One Note Off per sounding note, not per claim on it — same rule as
        // releaseAllGenericNotes, which cannot be reused here because it enqueues.
        val sounding = LinkedHashSet<Pair<Int, Int>>()
        for ((ch, note, _) in activeGenericNotes.keys.toList()) sounding.add(ch to note)
        activeGenericNotes.clear()
        for ((ch, note) in sounding) emit(0x80 + (ch and 0x0F), note and 0x7F, 0)

        // Covers notes this controller never tracked. Some devices ignore both, which is
        // why the explicit releases above come first rather than instead.
        for (ch in 0..15) {
            emit(0xB0 + ch, 120, 0)  // All Sound Off
            emit(0xB0 + ch, 123, 0)  // All Notes Off
        }

        // Everything, everywhere, regardless of [destinations]. A channel routed away
        // from a sink a moment ago may still be holding a note there, and the cost of
        // an unnecessary All Sound Off is nothing next to a voice left sounding after
        // the app is gone.
        val bytes = out.toByteArray()
        sweepTo(sinkProvider.currentSink(), bytes)
        sweepTo(internalSinkProvider?.currentSink(), bytes)
    }

    /**
     * Write the whole sweep to one sink, in packet-sized chunks, giving up on failure.
     *
     * Null is the ordinary case rather than an error — no device attached, or no engine
     * built — and the state this sweep clears has already been cleared by the time it is
     * called, so there is nothing to undo.
     */
    private fun sweepTo(sink: MidiSink?, bytes: ByteArray) {
        if (sink == null) return
        var offset = 0
        while (offset < bytes.size) {
            val count = minOf(SWEEP_CHUNK_BYTES, bytes.size - offset)
            try {
                sink.send(bytes, offset, count)
            } catch (e: Exception) {
                // Nothing left to retry with, and the port may already be gone.
                Log.w("MidiController", "Final sweep write failed", e)
                return
            }
            offset += count
        }
    }

    /**
     * Quieten a port the app is about to let go of: MIDI Stop, a Note Off for each note sent
     * to the port that is still held, then All Notes Off on every channel. Written to [port]
     * now, on the calling thread.
     *
     * Not through the queue, because the port is closed right after this returns, and the
     * sender drains whatever it finds queued for a port that is gone. A note held on the gear
     * when the user chooses another output, or none, would otherwise be held until someone
     * switched the gear off.
     *
     * The sender may be writing to the same port at the same moment. Each message here is a
     * write of its own, so the two can only interleave between whole messages, which the
     * port keeps intact (`MidiInputPort.send` is synchronised).
     *
     * The notes stay tracked. They may be sounding on the internal voice as well, and their
     * own gate-offs still have to find them there; a release that arrives later at a port with
     * nothing held is harmless. All Sound Off is left out, unlike [finalSweep]: a tail cut off
     * because the user changed a setting is a fault, where the app closing is not.
     */
    fun releasePort(port: MidiSink) {
        val destinationSnapshot = destinations
        fun write(vararg bytes: Int) {
            val msg = ByteArray(bytes.size) { bytes[it].toByte() }
            try {
                port.send(msg, 0, msg.size)
            } catch (e: Exception) {
                // The port may already be gone; nothing to retry with.
                Log.w("MidiController", "Release write failed", e)
            }
        }
        if (destinationSnapshot.anyExternal) write(0xFC)
        val held = LinkedHashSet<Pair<Int, Int>>()
        for ((ch, note, _) in activeGenericNotes.keys.toList()) {
            if (destinationSnapshot.forChannel(ch).toExternal) held.add(ch to note)
        }
        for ((ch, note) in held) write(0x80 + (ch and 0x0F), note and 0x7F, 0)
        for (ch in 0..15) {
            if (destinationSnapshot.forChannel(ch).toExternal) write(0xB0 + ch, 123, 0)
        }
    }

    // ==================== RAW MIDI ====================

    /** The last value sent on this controller, or null when nothing has been since a reset. */
    fun lastCC(channel: Int, control: Int): Int? = lastCCValues.last(channel and 0x0F, control and 0x7F)

    /**
     * Send a CC unconditionally.
     *
     * This is the single point where [lastCCValues] is updated. Every CC leaving the
     * app goes through here, so the delta filter's model of the hardware stays honest
     * — previously only the filtered helpers recorded values, so the ~70 unfiltered
     * call sites (preset loads, P-LOCK restores, param pushes) left the cache stale
     * and caused later filtered sends to be dropped as false duplicates.
     */
    fun sendCC(channel: Int, control: Int, value: Int) {
        val ch = channel and 0x0F
        val cc = control and 0x7F
        val v = value and 0x7F
        lastCCValues.record(ch, cc, v)
        val buffer = ByteArray(3)
        buffer[0] = (0xB0 + ch).toByte()
        buffer[1] = cc.toByte()
        buffer[2] = v.toByte()
        enqueue(buffer, PRIORITY_CC)
    }

    /**
     * Send CC only if value differs from last sent value for this channel+CC.
     * Returns true if the message was sent, false if filtered as duplicate.
     */
    fun sendCCFiltered(channel: Int, control: Int, value: Int): Boolean {
        if (lastCCValues.isDuplicate(channel, control, value)) return false
        sendCC(channel, control, value)
        return true
    }

    /**
     * Coarser delta filter for use under queue pressure.
     * Skips CC sends where the value changed by ±2 or less — perceptually transparent
     * but sheds significant traffic when many LFOs are active.
     */
    fun sendCCCoarseFiltered(channel: Int, control: Int, value: Int): Boolean {
        if (lastCCValues.isWithinTolerance(channel, control, value, COARSE_TOLERANCE)) return false
        sendCC(channel, control, value)
        return true
    }

    fun resetCCFilter() {
        lastCCValues.reset()
    }

    fun sendNoteOn(channel: Int, note: Int, velocity: Int) {
        val buffer = ByteArray(3)
        buffer[0] = (0x90 + (channel and 0x0F)).toByte()
        buffer[1] = (note and 0x7F).toByte()
        buffer[2] = (velocity.coerceIn(1, 127) and 0x7F).toByte()
        enqueue(buffer, PRIORITY_NOTE)
    }

    fun sendNoteOff(channel: Int, note: Int, velocity: Int = 0) {
        val buffer = ByteArray(3)
        buffer[0] = (0x80 + (channel and 0x0F)).toByte()
        buffer[1] = (note and 0x7F).toByte()
        buffer[2] = (velocity and 0x7F).toByte()
        enqueue(buffer, PRIORITY_NOTE)
    }

    // ==================== MIDI CLOCK / TRANSPORT ====================

    /**
     * Send MIDI clock (0xF8) directly on the calling thread, bypassing the queue.
     * Clock is a 1-byte system realtime message that doesn't need throttle protection
     * and must have minimum latency/jitter.
     */
    fun sendClock() {
        enqueue(clockBuffer, PRIORITY_CLOCK)
    }

    fun sendStart() {
        enqueue(startBuffer, PRIORITY_CLOCK)
    }

    fun sendStop() {
        midiQueue.clear()
        // Queued CCs were already recorded as sent; dropping them would leave the
        // filter believing the hardware is at a value it never received.
        resetCCFilter()
        enqueue(stopBuffer, PRIORITY_CLOCK)
    }

    /**
     * Send MIDI Continue (0xFB) directly, bypassing the queue.
     */
    fun sendContinue() {
        enqueue(continueBuffer, PRIORITY_CLOCK)
    }

    fun sendSongPosition(positionInSixteenths: Int) {
        val pos = positionInSixteenths.coerceIn(0, 16383)
        val buffer = ByteArray(3)
        buffer[0] = 0xF2.toByte()
        buffer[1] = (pos and 0x7F).toByte()
        buffer[2] = ((pos shr 7) and 0x7F).toByte()
        enqueue(buffer, PRIORITY_CLOCK)
    }

    // ==================== SPLIT CHANNEL MODE ====================

    // ==================== SINGLE CHANNEL MODE ====================

    // ==================== MODE-AWARE PUBLIC API ====================

    // ==================== GENERIC MODE ====================

    /**
     * Trigger a single generic note. Returns the generation counter for this trigger,
     * which must be passed to sendGenericNoteOff to prevent stale gate-offs.
     *
     * @param owner see [NoteOwner]. Only a re-trigger by the same owner re-articulates;
     *   another owner arriving on the same channel and note leaves this one held.
     */
    fun triggerGeneric(channel: Int, note: Int, velocity: Int, owner: Int): Long {
        val gen = genericNoteGeneration.incrementAndGet()
        val key = Triple(channel, note, owner)
        // Atomic put: claims ownership and detects if note was already active
        val wasActive = activeGenericNotes.put(key, gen) != null
        if (wasActive) {
            // Atomic note-off + note-on in single enqueue to prevent interleaving
            val buffer = ByteArray(6)
            buffer[0] = (0x80 + (channel and 0x0F)).toByte()
            buffer[1] = (note and 0x7F).toByte()
            buffer[2] = 0
            buffer[3] = (0x90 + (channel and 0x0F)).toByte()
            buffer[4] = (note and 0x7F).toByte()
            buffer[5] = (velocity.coerceIn(1, 127) and 0x7F).toByte()
            enqueue(buffer, PRIORITY_NOTE)
        } else {
            sendNoteOn(channel, note, velocity)
        }
        return gen
    }

    /**
     * Batch-trigger a chord: all Note-Offs first, then all Note-Ons with the same
     * timestamp so the sender thread fires them with minimal spread.
     *
     * Returns the generation counter for this trigger, which must be passed to
     * sendGenericNoteOff to prevent stale gate-offs.
     *
     * @param owner see [NoteOwner]. The leading Note-Offs re-articulate this owner's own
     *   held notes; notes held by another owner are left alone.
     */
    fun triggerGenericChord(notes: List<Triple<Int, Int, Int>>, owner: Int): Long {
        val gen = genericNoteGeneration.incrementAndGet()
        // Atomically claim ownership and detect which notes need off.
        // put() returns old value — if non-null, note was active and needs off.
        // This eliminates the race window between containsKey and set.
        val needsOff = mutableListOf<Triple<Int, Int, Int>>()
        for ((ch, note, _) in notes) {
            val prev = activeGenericNotes.put(Triple(ch, note, owner), gen)
            if (prev != null) needsOff.add(Triple(ch, note, 0))
        }
        val bufferSize = needsOff.size * 3 + notes.size * 3
        val buffer = ByteArray(bufferSize)
        var offset = 0
        // Note-offs first
        for ((ch, note, _) in needsOff) {
            buffer[offset++] = (0x80 + (ch and 0x0F)).toByte()
            buffer[offset++] = (note and 0x7F).toByte()
            buffer[offset++] = 0
        }
        // Note-ons
        for ((ch, note, vel) in notes) {
            buffer[offset++] = (0x90 + (ch and 0x0F)).toByte()
            buffer[offset++] = (note and 0x7F).toByte()
            buffer[offset++] = (vel.coerceIn(1, 127) and 0x7F).toByte()
        }
        // Single atomic enqueue — no interleaving possible
        enqueue(buffer, PRIORITY_NOTE)
        return gen
    }

    /**
     * Release [owner]'s claim on a note and send Note Off if that was the last claim
     * another part of the arrangement did not make.
     *
     * A Note Off is a message about the channel and note, not about the owner: the synth
     * stops every voice sounding that note, whoever asked for it. So a gate-off may only
     * reach the wire once no *other* track holds the same channel and note — otherwise a
     * track layered on top of another cuts its neighbour's note short, which is what used
     * to happen whenever two tracks shared a route.
     *
     * Within one track, overlap is the track's own business: its playheads re-articulate
     * and cut each other by design unless HEADS overlap protection is on. That is what
     * [protectWithinTrack] selects.
     *
     * The generation check is unchanged: a gate-off only fires against the trigger that
     * scheduled it, so a stale one cannot silence a newer note.
     */
    fun sendGenericNoteOff(
        channel: Int,
        note: Int,
        owner: Int,
        generation: Long = -1L,
        protectWithinTrack: Boolean = false
    ) {
        val key = Triple(channel, note, owner)
        val removed = if (generation >= 0) {
            // Generation-aware: only remove if this gate-off belongs to the current trigger
            activeGenericNotes.remove(key, generation)
        } else {
            // Unconditional path (live keyboard release, transport sweep)
            activeGenericNotes.remove(key) != null
        }
        if (!removed) return

        val group = NoteOwner.group(owner)
        val heldByAnother = activeGenericNotes.keys.any { (ch, n, other) ->
            ch == channel && n == note && (protectWithinTrack || NoteOwner.group(other) != group)
        }
        if (!heldByAnother) {
            sendNoteOff(channel, note, 0)
        }
    }

    /**
     * Overlap-safe Note Off: leaves the note sounding if any other owner holds it,
     * including another playhead of the same track.
     */
    fun sendGenericNoteOffSafe(channel: Int, note: Int, owner: Int, generation: Long = -1L) =
        sendGenericNoteOff(channel, note, owner, generation, protectWithinTrack = true)

    fun releaseAllGenericNotes() {
        // One Note Off per sounding note, not per claim on it — two tracks sharing a
        // route are one note to the device.
        val sounding = LinkedHashSet<Pair<Int, Int>>()
        for ((ch, note, _) in activeGenericNotes.keys.toList()) {
            sounding.add(ch to note)
        }
        activeGenericNotes.clear()
        for ((ch, note) in sounding) {
            sendNoteOff(ch, note, 0)
        }
    }

    /**
     * Full panic: silence everything reachable.
     *
     * Order matters. The pending queue is flushed first so a backlog of already-queued
     * Note Ons cannot fire *after* the panic; every note-off below is enqueued behind
     * that flush.
     *
     * Real Note Offs are sent for every note this controller knows is sounding —
     * CC 123 alone is not enough, since the Volca Drum ignores it outright (see the
     * MIDI Implementation Chart notes at the top of this file) and plenty of other
     * gear honours it inconsistently. CC 120/123 are still sent afterwards to cover
     * notes started by something other than this app.
     */
    fun panicAllNotesOff() {
        midiQueue.clear()

        // Explicit Note Offs for every tracked note, and drop the tracking state —
        // stale entries would otherwise make later generation-checked gate-offs
        // no-op against notes that are no longer sounding.
        releaseAllGenericNotes()

        for (ch in 0..15) {
            sendCC(ch, 120, 0)  // All Sound Off
            sendCC(ch, 123, 0)  // All Notes Off
        }
        resetCCFilter()
    }

    /**
     * Push every slider value for a track.
     *
     * Skipped when the track has [GenericTrackConfig.ccBypass] set, which is
     * what keeps randomize, preset load and profile apply from rewriting a sound
     * on the connected hardware.
     *
     * @param force send even when bypassed. Used only to restore base values
     *   after a P-LOCK, where the app is undoing a change it just made and
     *   leaving it applied would strand the parameter at the locked value.
     */
    fun sendGenericCCs(config: GenericTrackConfig, force: Boolean = false) {
        if (config.ccBypass && !force) return
        for (slider in config.ccSliders) {
            val ch = slider.channel ?: config.midiChannel
            sendCC(ch, slider.ccNumber, slider.value)
        }
    }

    /** Single slider, always sent — this is only ever a direct user action. */
    fun sendGenericCC(config: GenericTrackConfig, slider: GenericCCSlider) {
        val ch = slider.channel ?: config.midiChannel
        sendCC(ch, slider.ccNumber, slider.value)
    }

    fun isVelocityTarget(target: ModTarget): Boolean = target == ModTarget.Param.TRIGGER_VELOCITY

    /**
     * The CC number and channel a generic slider target resolves to, or null.
     *
     * Null here means the slider named by the target is not on this track — the project
     * points at something the device config no longer has.
     */
    fun getGenericCCForParam(target: ModTarget, config: GenericTrackConfig): Pair<Int, Int>? {
        val sliderId = (target as? ModTarget.GenericCC)?.sliderId ?: return null
        val slider = config.ccSliders.find { it.id == sliderId } ?: return null
        return slider.ccNumber to (slider.channel ?: config.midiChannel)
    }
}
