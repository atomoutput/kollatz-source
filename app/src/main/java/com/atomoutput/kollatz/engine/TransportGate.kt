package com.atomoutput.kollatz.engine

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Cancellation barrier for MIDI events scheduled ahead of the playhead.
 *
 * Swing and microtiming push a step's trigger into the future, which means Stop and
 * Panic can land while a Note On is still sitting in a scheduler queue. Cancelling
 * the future is not enough on its own: [ScheduledFuture.cancel] with `false` will not
 * interrupt a task that has already begun running, so a trigger that started a
 * microsecond before Stop still reaches the wire after the silence sweep.
 *
 * So this pairs cancellation with a generation counter. Every scheduled action
 * captures the generation it was created under and re-checks it immediately before
 * running; [invalidate] bumps the counter and cancels whatever has not started. The
 * counter closes the race that cancellation leaves open, and the cancellation stops
 * the scheduler thread waking up for work that would no-op anyway.
 */
class TransportGate {

    private val generation = AtomicLong(0L)
    private val sequence = AtomicLong(0L)
    private val pending = ConcurrentHashMap<Long, ScheduledFuture<*>>()

    /** Generation actions are currently being admitted under. Test/diagnostic use. */
    val currentGeneration: Long get() = generation.get()

    /** Scheduled actions that have neither run nor been cancelled. Test/diagnostic use. */
    val pendingCount: Int get() = pending.size

    /**
     * Run [action] on [scheduler] after [delayNs], unless the gate is invalidated first.
     *
     * Nanoseconds because that is what the timing model produces. Taking milliseconds
     * meant every caller rounded on the way in, and a swing or microtiming offset is
     * exactly the kind of sub-millisecond quantity where that is audible as a feel.
     */
    fun schedule(scheduler: ScheduledExecutorService, delayNs: Long, action: Runnable) {
        val id = sequence.getAndIncrement()
        val scheduledGen = generation.get()
        val future = scheduler.schedule({
            pending.remove(id)
            if (generation.get() == scheduledGen) action.run()
        }, delayNs, TimeUnit.NANOSECONDS)
        pending[id] = future
        // A short delay lets the task win the race to remove(), which would strand this
        // entry until the next invalidate().
        if (future.isDone) pending.remove(id)
    }

    /**
     * Bar every action scheduled so far from running, and cancel those not yet started.
     *
     * Idempotent. Actions scheduled after this call are admitted normally, so a Stop
     * immediately followed by a Start does not need any reset step.
     */
    fun invalidate() {
        generation.incrementAndGet()
        pending.values.forEach { it.cancel(false) }
        pending.clear()
    }
}
