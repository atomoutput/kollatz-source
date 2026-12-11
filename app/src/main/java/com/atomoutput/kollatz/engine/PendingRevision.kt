package com.atomoutput.kollatz.engine

import java.util.concurrent.atomic.AtomicReference

/**
 * A value computed from a snapshot of state, to be applied later only if that state has
 * not moved on in the meantime.
 *
 * Composition regeneration takes a copy of the whole project, generates a whole new one
 * from it, and waits for a bar boundary to swap it in — up to a bar of real time during
 * which the person who set it running is still working. The swap used to be
 * unconditional, so every edit made inside that window was overwritten by a project that
 * had been generated before the edit existed: steps drawn, mutes, sound changes, all of
 * it, with the regeneration arriving as the explanation for none of it.
 *
 * Staging the baseline alongside the result makes that detectable. If the project is
 * still the one the result was generated from, the swap is safe; if it is not, the result
 * is stale and is dropped rather than applied. A dropped generation costs one cycle —
 * live evolution produces another at the next interval, and an edit that schedules
 * regeneration schedules a fresh one — which is the cheaper of the two failures by a wide
 * margin.
 */
class PendingRevision<T : Any> {

    private data class Staged<T>(val baseline: T, val result: T)

    private val slot = AtomicReference<Staged<T>?>(null)

    val isPending: Boolean get() = slot.get() != null

    /** Stages [result], which was computed from [baseline]. Replaces anything staged. */
    fun stage(baseline: T, result: T) {
        slot.set(Staged(baseline, result))
    }

    fun clear() {
        slot.set(null)
    }

    /**
     * Applies the staged result through [swap] if the baseline still holds.
     *
     * [swap] is the caller's compare-and-set: it must apply the update only when the
     * current value still equals the expected one, and report whether it did. The slot is
     * cleared either way — a stale result does not become less stale by waiting, and
     * leaving it staged would retry the same overwrite at every following boundary.
     *
     * @return true when the result was applied.
     */
    fun commit(swap: (expect: T, update: T) -> Boolean): Boolean {
        val staged = slot.get() ?: return false
        val applied = swap(staged.baseline, staged.result)
        slot.compareAndSet(staged, null)
        return applied
    }
}
