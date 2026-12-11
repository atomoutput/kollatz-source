package com.atomoutput.kollatz.midi

import java.util.concurrent.atomic.AtomicLong

/**
 * Decides which asynchronous connection result is still the one being waited for.
 *
 * Opening a MIDI device is a request now and an answer later, delivered on a handler. Two
 * things go wrong without a token. Pick device A, change your mind and pick B: A's answer
 * can arrive after B is connected and install itself over the top, so the app is talking
 * to a device the user did not choose and the UI says otherwise. Pick A and then
 * disconnect: A's answer arrives into a session that is supposed to be closed and reopens
 * it. Neither is rare — it is the length of a USB enumeration against the speed of a tap.
 *
 * Each request takes a token from [begin], which invalidates every request before it. The
 * callback asks [isCurrent] before touching anything, and a stale answer closes whatever
 * it was handed rather than installing it — the device really did open, and dropping the
 * reference without closing leaks the handle until the process dies.
 *
 * The same shape as [com.atomoutput.kollatz.engine.TransportGate], for the same reason:
 * cancellation cannot reach work that has already been handed out, so the work has to
 * check whether it still matters.
 */
class ConnectionArbiter {

    private val current = AtomicLong(0L)

    /** Token of the request now being awaited. Test/diagnostic use. */
    val currentToken: Long get() = current.get()

    /**
     * Start a request, superseding any still in flight.
     *
     * @return the token this request must present to [isCurrent].
     */
    fun begin(): Long = current.incrementAndGet()

    /**
     * Abandon whatever is in flight without starting anything.
     *
     * For an explicit disconnect: a result still on its way must not reopen the session
     * the user just closed.
     */
    fun invalidate() {
        current.incrementAndGet()
    }

    /** Whether [token]'s result is still wanted. */
    fun isCurrent(token: Long): Boolean = current.get() == token
}
