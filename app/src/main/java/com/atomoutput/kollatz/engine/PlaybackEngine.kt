package com.atomoutput.kollatz.engine

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelChildren
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * The one way to stop the transport, whoever is asking.
 *
 * Registered with [PlaybackEngine.registerTransport] by whatever currently owns
 * playback state, and invoked through [PlaybackEngine.requestStop] by the UI, the
 * notification action, lifecycle teardown and device loss alike. Implementations must
 * be idempotent and safe to call from any thread, including while starting up.
 */
fun interface TransportCommand {
    fun stop()
}

/**
 * Singleton that owns the playback coroutine scope and playback-internal state.
 * Survives Activity/ViewModel destruction so MIDI playback continues
 * when the app is backgrounded or the Activity is killed by the OS.
 *
 * Uses a dedicated single-thread executor with elevated priority to avoid
 * coroutine scheduling jitter from the shared Dispatchers.Default pool.
 */
object PlaybackEngine {

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "Sequencer").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY - 1
        }
    }
    val dispatcher = executor.asCoroutineDispatcher()
    val scope = CoroutineScope(SupervisorJob() + dispatcher)

    /**
     * Retrig threads — separate from the sequencer so a burst never delays the clock.
     *
     * This is a small pool rather than a single thread because a retrig's final
     * approach to each hit blocks its thread (park + short spin, see
     * SequencerViewModel.precisionDelayNs). On one thread, simultaneous bursts on
     * different tracks serialised behind each other's blocking tails and the later
     * track's hits smeared late.
     *
     * Kept deliberately small: bursts spend the bulk of each interval suspended in
     * delay(), which frees the thread, so a handful of threads covers far more
     * concurrent tracks than its size suggests. Sizing to the whole CPU would only
     * add contention with the sequencer and audio threads.
     */
    private val retrigThreadCount =
        (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)

    private val retrigExecutor = Executors.newFixedThreadPool(retrigThreadCount) { r ->
        Thread(r, "Retrig").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY - 2
        }
    }
    val retrigDispatcher = retrigExecutor.asCoroutineDispatcher()
    val retrigScope = CoroutineScope(SupervisorJob() + retrigDispatcher)

    // Transport
    @Volatile var sequencerJob: Job? = null
    @Volatile var clockJob: Job? = null

    private val transport = AtomicReference<TransportCommand?>(null)

    /** Whether a full stop protocol is currently reachable. Test/diagnostic use. */
    val hasTransport: Boolean get() = transport.get() != null

    /**
     * Make [command] the stop protocol every entry point reaches.
     *
     * Registered here rather than handed to the foreground service because the service
     * is started, not bound: it has no reference to whoever owns playback, and a
     * binding would come and go with the Activity while this singleton does not.
     */
    fun registerTransport(command: TransportCommand) {
        transport.set(command)
    }

    /**
     * Withdraw [command], but only if it is still the registered one.
     *
     * A ViewModel is replaced before the outgoing one is cleared, so an unconditional
     * clear here would leave the *live* owner unreachable and send the next Stop down
     * the fallback path.
     */
    fun unregisterTransport(command: TransportCommand) {
        transport.compareAndSet(command, null)
    }

    /**
     * Stop playback through the registered protocol, or halt what is reachable.
     *
     * The fallback matters: cancelling the jobs is all the notification action used to
     * do, and by itself it leaves the transport half-stopped — the UI still shows
     * playback running, held notes stay down, no MIDI Stop goes out. It stays only for
     * the window where playback work exists with no owner registered, and it now also
     * cancels retrigs, which live in their own scope and would otherwise keep firing
     * Note Ons after the sequencer job is gone.
     *
     * @return true if the full protocol ran, false if only the fallback was available.
     */
    fun requestStop(): Boolean {
        val command = transport.get()
        if (command != null) {
            command.stop()
            return true
        }
        sequencerJob?.cancel()
        clockJob?.cancel()
        stopRetrigs()
        return false
    }

    /**
     * Cancel every in-flight retrig without tearing down [retrigScope].
     *
     * Retrigs live in their own SupervisorJob, so cancelling [sequencerJob] does
     * not touch them — without this, a step with a long retrig burst keeps firing
     * Note Ons after the transport has stopped. Cancelling the children (rather
     * than the scope's own Job) leaves the scope reusable for the next start.
     */
    fun stopRetrigs() {
        retrigScope.coroutineContext[Job]?.cancelChildren()
    }

    /**
     * Deadline for the next sequencer step, guarding against overrun.
     *
     * Normally the deadline is simply the scheduled one, which keeps steps locked to
     * an absolute grid instead of accumulating drift. But if a tick overran its step
     * — GC pause, pattern regeneration, note-pool rebuild — [scheduledNs] is already
     * in the past, and every subsequent wait would be skipped while the loop fired
     * steps back to back to catch up. That reads as a burst of notes, not as a
     * dropped step. Past a full step of lateness we give up on catching up and
     * resync to [nowNs], dropping the missed steps.
     *
     * @param scheduledNs when this step was supposed to start (previous + stepNs)
     * @param stepNs duration of one step
     * @param nowNs current monotonic time
     */
    fun nextDeadlineNs(scheduledNs: Long, stepNs: Long, nowNs: Long): Long =
        if (nowNs - scheduledNs > stepNs) nowNs + stepNs else scheduledNs
}
