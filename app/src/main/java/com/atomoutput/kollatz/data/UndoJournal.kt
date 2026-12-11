package com.atomoutput.kollatz.data

/**
 * Bounded undo/redo history over whole project snapshots.
 *
 * The stack arithmetic used to be written out at each of the four places that touched it
 * — two ways of recording an edit, undo, and redo — each repeating the depth bound and
 * its own idea of what `canUndo` and `canRedo` should now say. They did not agree: one
 * recording path skipped edits that changed nothing, the other did not, so a destructive
 * operation that turned out to be a no-op still consumed an undo slot and the first press
 * of UNDO appeared to do nothing at all.
 *
 * Snapshots rather than diffs because that is what the project already had, and because a
 * diff of a project this shape is not obviously smaller. The depth bound is what keeps it
 * affordable: [DEFAULT_DEPTH] entries, oldest discarded first.
 *
 * Not thread-safe. Edits arrive from the UI thread; anything that mutates the project off
 * it — the generative and morph paths driven by playback — must not be recorded here
 * anyway, since a bar-by-bar rewrite would bury the user's own last edit within seconds.
 */
class UndoJournal<T : Any>(private val depth: Int = DEFAULT_DEPTH) {

    companion object {
        const val DEFAULT_DEPTH = 50
    }

    /** A recoverable state, and what the edit it stands before was, for saying what undo took back. */
    private class Entry<T>(val state: T, val tag: Any?)

    private val undoStack = ArrayDeque<Entry<T>>(depth)
    private val redoStack = ArrayDeque<Entry<T>>(depth)

    /**
     * The tag of the edit the last [undo] or [redo] stepped across, as it was given to [record] or
     * [recordCheckpoint]: what the interface names when it says what was taken back or put back.
     * Null when that edit was recorded without one. It travels with the edit, so redoing an undone
     * edit names the same thing.
     */
    var lastTag: Any? = null
        private set

    val canUndo: Boolean get() = undoStack.isNotEmpty()
    val canRedo: Boolean get() = redoStack.isNotEmpty()

    /** Entries currently recoverable. Test/diagnostic use. */
    val undoDepth: Int get() = undoStack.size

    /** Entries currently re-appliable. Test/diagnostic use. */
    val redoDepth: Int get() = redoStack.size

    /**
     * Record [before] as recoverable, given the edit produced [after].
     *
     * Identity-compared: an edit that returned the same instance changed nothing, and
     * recording it would spend an undo slot on a press that appears to do nothing.
     *
     * Recording invalidates the redo stack. Once history has branched, the states on it
     * are no longer reachable from where the project now is, and offering to "redo" into
     * them would apply an edit to a project that never had it applied.
     *
     * @param tag what the edit was (a parameter's address, a word), handed back as [lastTag].
     * @return whether anything was recorded.
     */
    fun record(before: T, after: T, tag: Any? = null): Boolean {
        if (before === after) return false
        push(undoStack, Entry(before, tag))
        redoStack.clear()
        return true
    }

    /**
     * Record [before] unconditionally, for an edit whose result is not yet known.
     *
     * Used by operations that mutate in several steps and cannot hand over a single
     * "after". They are also the destructive ones, so an extra entry is the safe error.
     */
    fun recordCheckpoint(before: T, tag: Any? = null) {
        push(undoStack, Entry(before, tag))
        redoStack.clear()
    }

    /**
     * The state before the last recorded edit, or null if there is nothing to undo.
     *
     * [current] goes onto the redo stack, so undo and redo are exact inverses.
     */
    fun undo(current: T): T? {
        val previous = undoStack.removeLastOrNull() ?: return null
        push(redoStack, Entry(current, previous.tag))
        lastTag = previous.tag
        return previous.state
    }

    /** The state undone most recently, or null if there is nothing to redo. */
    fun redo(current: T): T? {
        val next = redoStack.removeLastOrNull() ?: return null
        push(undoStack, Entry(current, next.tag))
        lastTag = next.tag
        return next.state
    }

    /** Forget everything. For a new project, or one loaded over the top of this one. */
    fun clear() {
        undoStack.clear()
        redoStack.clear()
        lastTag = null
    }

    private fun push(stack: ArrayDeque<Entry<T>>, value: Entry<T>) {
        stack.addLast(value)
        while (stack.size > depth) stack.removeFirst()
    }
}
