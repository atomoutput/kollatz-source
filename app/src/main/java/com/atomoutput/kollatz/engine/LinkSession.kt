package com.atomoutput.kollatz.engine

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Ableton Link: tempo, beat and phase shared with other apps on the same network, and, if both
 * ask for it, starting and stopping together.
 *
 * One per process, as [PlaybackEngine] is, because playing outlives the activity. The native
 * library (`libkollatz_link.so`, see `link_session.cpp`) is loaded the first time Link is
 * switched on and stays loaded; switching off leaves the session and closes its sockets, and on
 * again joins afresh.
 *
 * Android drops multicast packets arriving over Wi-Fi unless an app holds a multicast lock, and
 * Link finds other apps by multicast, so the lock is held while Link is on and no longer.
 */
object LinkSession : LinkTimeline {

    /** What the session is doing, published for the screen and the view model. */
    data class Status(
        val enabled: Boolean = false,
        /** Other apps in the session; 0 alone. */
        val peers: Int = 0,
        /** The session's tempo. */
        val tempo: Double = 120.0,
        /** Whether the session is playing: what start/stop sync follows. */
        val playing: Boolean = false,
        /** False once the library has failed to load: Link cannot run on this device. */
        val available: Boolean = true
    )

    private const val TAG = "LinkSession"

    /** Longest wait between looks at the session when Link has nothing to say. */
    private const val WATCH_MS = 500

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    @Volatile private var handle = 0L

    /** Whether Link is on: what the sequencer reads when it starts. */
    @Volatile var enabled = false
        private set

    @Volatile var startStopSync = false
        private set

    private val lock = Any()
    private var multicast: WifiManager.MulticastLock? = null
    private var watcher: Thread? = null

    /** The four values `nativeRead` writes, one array per thread that asks. */
    private val reading = ThreadLocal.withInitial { DoubleArray(4) }

    /**
     * Switch Link on or off, answering whether it is on. On the first time, the library is loaded
     * and the session starts at [bpm]: alone, it stays there; joining others, theirs wins. Off if
     * the library cannot be loaded.
     */
    fun setEnabled(context: Context, on: Boolean, bpm: Double): Boolean = synchronized(lock) {
        if (on == enabled) return on
        if (on) {
            if (!load(bpm)) return false
            nativeSetTempo(handle, bpm.coerceIn(LinkGrid.MIN_TEMPO, LinkGrid.MAX_TEMPO), System.nanoTime())
            nativeSyncStartStop(handle, startStopSync)
            holdMulticast(context)
            nativeEnable(handle, true)
            enabled = true
            watch()
        } else {
            nativeEnable(handle, false)
            enabled = false
            releaseMulticast()
        }
        publish()
        on
    }

    /** Whether to start and stop with the other apps in the session that also ask to. */
    fun setStartStopSync(on: Boolean) = synchronized(lock) {
        startStopSync = on
        if (handle != 0L) nativeSyncStartStop(handle, on)
        publish()
    }

    // ---- the session's beats ---------------------------------------------------------------

    private fun read(atNs: Long): DoubleArray {
        val values = reading.get()!!
        if (handle == 0L) values.fill(0.0) else nativeRead(handle, atNs, LinkGrid.QUANTUM, values)
        return values
    }

    override fun timeAtBeat(beat: Double): Long =
        if (handle == 0L) System.nanoTime() else nativeTimeAtBeat(handle, beat, LinkGrid.QUANTUM)

    override fun beatAt(ns: Long): Double = read(ns)[1]

    override val tempo: Double get() = if (handle == 0L) _status.value.tempo else read(System.nanoTime())[0]

    /** Where the session is in its bar at [ns], 0 until [LinkGrid.QUANTUM]. */
    fun phaseAt(ns: Long): Double = read(ns)[2]

    /** When the session last started or stopped. */
    fun playingSince(): Long = if (handle == 0L) 0L else nativePlayingSince(handle)

    // ---- changing the session --------------------------------------------------------------

    /** Make [bpm] the session's tempo, for every app in it. */
    fun shareTempo(bpm: Double) {
        if (enabled) nativeSetTempo(handle, bpm.coerceIn(LinkGrid.MIN_TEMPO, LinkGrid.MAX_TEMPO), System.nanoTime())
    }

    /**
     * Put [beat] at [atNs], when this app starts playing. Alone, it falls then; with others, at the
     * next time in the same place in their bar. With start/stop sync on, the session starts too.
     */
    fun startAt(beat: Double, atNs: Long) {
        if (!enabled) return
        if (startStopSync) nativeStart(handle, beat, atNs, LinkGrid.QUANTUM)
        else nativeRequestBeat(handle, beat, atNs, LinkGrid.QUANTUM)
    }

    /** Another app started the session: put [beat] where it started, in phase. */
    fun joinStart(beat: Double) {
        if (enabled) nativeJoinStart(handle, beat, LinkGrid.QUANTUM)
    }

    /** This app stopped: with start/stop sync on, the session stops too. */
    fun stopAt(atNs: Long) {
        if (enabled && startStopSync) nativeStop(handle, atNs)
    }

    // ---- plumbing --------------------------------------------------------------------------

    private fun load(bpm: Double): Boolean {
        if (handle != 0L) return true
        if (!_status.value.available) return false
        try {
            System.loadLibrary("kollatz_link")
            handle = nativeCreate(bpm.coerceIn(LinkGrid.MIN_TEMPO, LinkGrid.MAX_TEMPO))
        } catch (e: UnsatisfiedLinkError) {
            Log.w(TAG, "Ableton Link library not available", e)
        }
        if (handle == 0L) _status.value = _status.value.copy(available = false)
        return handle != 0L
    }

    /**
     * Wake whenever Link reports peers, tempo or start/stop changing, and at least every
     * [WATCH_MS] while it is on, to publish the session as it is. Ends when Link is switched off.
     */
    private fun watch() {
        if (watcher?.isAlive == true) return
        watcher = Thread({
            while (enabled) {
                nativeAwait(handle, WATCH_MS)
                publish()
            }
        }, "Link").apply { isDaemon = true; start() }
    }

    private fun publish() {
        if (handle == 0L) {
            _status.value = _status.value.copy(enabled = false, peers = 0, playing = false)
            return
        }
        val values = read(System.nanoTime())
        _status.value = Status(
            enabled = enabled,
            peers = if (enabled) nativePeers(handle) else 0,
            tempo = values[0],
            playing = enabled && values[3] >= 1.0,
            available = true
        )
    }

    private fun holdMulticast(context: Context) {
        try {
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            multicast = wifi.createMulticastLock("kollatz:link").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: RuntimeException) {
            // Without it Link still works over a wired or hotspot network, and Wi-Fi drivers that
            // pass multicast anyway; worth a line in the log, not refusing to start.
            Log.w(TAG, "No multicast lock: other apps on Wi-Fi may not be found", e)
        }
    }

    private fun releaseMulticast() {
        try {
            multicast?.takeIf { it.isHeld }?.release()
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not release the multicast lock", e)
        }
        multicast = null
    }

    private external fun nativeCreate(bpm: Double): Long
    private external fun nativeEnable(handle: Long, on: Boolean)
    private external fun nativeSyncStartStop(handle: Long, on: Boolean)
    private external fun nativePeers(handle: Long): Int
    private external fun nativeAwait(handle: Long, ms: Int): Int
    private external fun nativeRead(handle: Long, atNs: Long, quantum: Double, out: DoubleArray)
    private external fun nativeTimeAtBeat(handle: Long, beat: Double, quantum: Double): Long
    private external fun nativePlayingSince(handle: Long): Long
    private external fun nativeSetTempo(handle: Long, bpm: Double, atNs: Long)
    private external fun nativeRequestBeat(handle: Long, beat: Double, atNs: Long, quantum: Double)
    private external fun nativeStart(handle: Long, beat: Double, atNs: Long, quantum: Double)
    private external fun nativeJoinStart(handle: Long, beat: Double, quantum: Double)
    private external fun nativeStop(handle: Long, atNs: Long)
}
