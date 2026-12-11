package com.atomoutput.kollatz.midi

/**
 * Accumulates the messages of one open [MidiController.transaction] into a single
 * ordered payload.
 *
 * The send queue is a priority queue, so separately enqueued messages are drained in
 * priority order rather than call order — a CC written to set up a note can arrive
 * after the note it was meant to shape. Merging a transaction into one payload takes
 * the ordering decision away from the queue entirely: the bytes become one item, and
 * one item is written to the port with one call.
 *
 * Extracted from [MidiController] because that class needs a live Android MidiManager
 * and cannot be constructed in a unit test, while this ordering contract is exactly
 * the part worth pinning down.
 */
class MidiTransaction {

    private val parts = mutableListOf<ByteArray>()

    /** Total bytes added so far. */
    var size: Int = 0
        private set

    /** Latest deadline requested by any member. Zero means send as soon as possible. */
    var timestampNs: Long = 0L
        private set

    private var minPriority: Int = Int.MAX_VALUE

    /**
     * Strongest (numerically lowest) priority among the members.
     *
     * A transaction inherits the urgency of its most urgent message, so wrapping CC
     * setup around a note does not demote the note behind unrelated CC traffic.
     * Meaningless while [isEmpty]; an empty transaction is never enqueued.
     */
    val priority: Int get() = minPriority

    val isEmpty: Boolean get() = size == 0

    fun add(bytes: ByteArray, priority: Int, timestampNs: Long = 0L) {
        parts.add(bytes)
        size += bytes.size
        if (priority < minPriority) minPriority = priority
        if (timestampNs > this.timestampNs) this.timestampNs = timestampNs
    }

    /** The members concatenated in the order they were added. */
    fun merge(): ByteArray {
        val merged = ByteArray(size)
        var offset = 0
        for (part in parts) {
            System.arraycopy(part, 0, merged, offset, part.size)
            offset += part.size
        }
        return merged
    }
}
