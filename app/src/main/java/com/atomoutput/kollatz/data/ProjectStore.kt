package com.atomoutput.kollatz.data

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The one owner of the project, and of everything true *about* the project rather than
 * *in* it: whether a name holds it, what can be taken back, and what a sudden death would
 * leave behind.
 *
 * These four facts were kept as four fields on a seven-thousand-line view model, and
 * keeping them consistent was a convention rather than a rule. The project could be
 * assigned directly, in which case the undo stack never heard about the edit; the save
 * marker was maintained by a collector, so it described the previous version for one
 * dispatch after every change; and the draft loop read both. Nothing failed, but nothing
 * stopped it failing either — and the symptom of getting it wrong is an edit the user
 * cannot take back, or a project that reads as saved when it is not.
 *
 * So the state is private here and the ways to change it are named: [edit] for a change
 * that is not worth an undo slot, [editWithUndo] for one that is, [adopt] for replacing
 * the project wholesale, and [markStored] for declaring that a name now holds it. Each
 * one leaves the dirty marker and the history flags correct before it returns, so there
 * is no window in which they describe a project that no longer exists, and no way to
 * write the project without going past them.
 *
 * Threading: edits are compare-and-swapped, so a project rewritten by playback and one
 * edited from the UI cannot lose each other. The history stacks are not thread-safe and
 * do not need to be — only [editWithUndo] and [checkpoint] touch them, and both are for
 * user-initiated commands, which arrive on one thread. Recording a bar-by-bar generative
 * rewrite would bury the user's own last edit within seconds anyway.
 */
class ProjectStore(
    private val draftStore: DraftStore,
    initial: GlitchPatch = GlitchPatch(),
    undoDepth: Int = UndoJournal.DEFAULT_DEPTH
) {

    private val _state = MutableStateFlow(initial)

    /** The project, for anything that observes it. */
    val state: StateFlow<GlitchPatch> = _state.asStateFlow()

    /** The project right now, for anything that reads it once and acts on it. */
    val current: GlitchPatch get() = _state.value

    /**
     * The project as constructed, before anyone touched it.
     *
     * Held so [adoptDraft] can tell an untouched session from one the user has started
     * editing. Identity is the whole test, so this must stay the instance, not a copy.
     */
    private val pristine: GlitchPatch = initial

    private val saveState = SaveState(initial)
    private val journal = UndoJournal<GlitchPatch>(undoDepth)

    private val _isDirty = MutableStateFlow(false)

    /** Whether there are edits that no preset holds. Drives the NEW confirmation. */
    val isDirty: StateFlow<Boolean> = _isDirty.asStateFlow()

    private val _canUndo = MutableStateFlow(false)
    val canUndo: StateFlow<Boolean> = _canUndo.asStateFlow()

    private val _canRedo = MutableStateFlow(false)
    val canRedo: StateFlow<Boolean> = _canRedo.asStateFlow()

    private val _sessionRestored = MutableStateFlow(false)

    /** Set once if this session came back from a draft rather than starting empty. */
    val sessionRestored: StateFlow<Boolean> = _sessionRestored.asStateFlow()

    // ==================== EDITING ====================

    /**
     * Apply [transform] to the project. Not recorded in history.
     *
     * For changes that either are not worth an undo slot or must not take one: anything
     * playback drives, and continuous gestures such as a knob drag.
     */
    fun edit(transform: (GlitchPatch) -> GlitchPatch) {
        _state.update(transform)
        refreshDirty()
    }

    /**
     * Apply [transform] to the project and make it recoverable.
     *
     * The state handed to history is the one [transform] actually ran on, taken from the
     * same atomic swap that applied it. Reading it separately beforehand — which is what
     * this replaced — leaves room for another writer to land in between, and then the
     * recorded "before" is a project that this edit was never applied to. Undo from there
     * does not step back one edit; it discards whatever landed in the gap. Narrow, because
     * it needs a generative rewrite to coincide with a tap, and silent, because the
     * result is a plausible project either way.
     */
    fun editWithUndo(tag: Any? = null, transform: (GlitchPatch) -> GlitchPatch) {
        val before = _state.getAndUpdate(transform)
        if (journal.record(before, current, tag)) publishHistory()
        refreshDirty()
    }

    /**
     * [editWithUndo] for a continuous gesture: one drag, one undo entry.
     *
     * A slider sends an edit per frame it moves. Recording each would bury everything else in
     * history within one gesture; recording none — what the internal voice's sliders did — means
     * a sound change cannot be taken back at all. So a run of edits carrying the same [key], each
     * arriving within [COALESCE_NS] of the last, and with nothing else recorded in between, is one
     * entry: the state before the first of them.
     *
     * The run ends on any other recorded edit, an undo or a redo, a different key, or a pause —
     * so two separate drags of the same control a moment apart are two entries, as they should be.
     */
    fun editCoalesced(key: Any, nowNs: Long = System.nanoTime(), tag: Any? = null, transform: (GlitchPatch) -> GlitchPatch) {
        val continuing = key == coalesceKey &&
            historyVersion == coalesceVersion &&
            nowNs - coalesceAtNs < COALESCE_NS
        if (continuing) {
            _state.update(transform)
            coalesceAtNs = nowNs
            refreshDirty()
            return
        }
        val before = _state.getAndUpdate(transform)
        if (journal.record(before, current, tag)) {
            publishHistory()
            coalesceKey = key
            coalesceVersion = historyVersion
            coalesceAtNs = nowNs
        }
        refreshDirty()
    }

    private var coalesceKey: Any? = null
    private var coalesceVersion = -1L
    private var coalesceAtNs = 0L

    /** Bumped by everything that changes the history, so a coalescing run knows it was interrupted. */
    private var historyVersion = 0L

    /**
     * Record the project as recoverable before an operation that will rewrite it in
     * several steps and cannot name a single result.
     *
     * Must not be called from anything the playback loop drives. Conditional rules,
     * snapshot morph and auto-regeneration all rewrite the project bar by bar, and
     * recording those would bury the user's own last edit under a few seconds of
     * playback.
     */
    fun checkpoint(tag: Any? = null) {
        journal.recordCheckpoint(current, tag)
        publishHistory()
    }

    /**
     * Replace the project wholesale, without recording anything.
     *
     * For commands that have already taken their own checkpoint — loading a preset over
     * the current work, starting a new project — and for applying a state that came off
     * the history stacks, which must not be pushed back onto them.
     */
    fun adopt(patch: GlitchPatch) {
        _state.value = patch
        refreshDirty()
    }

    /**
     * Replace the project with [update], but only if it is still [expect].
     *
     * For a result computed from the project by work slow enough that the project can
     * move underneath it — a generation staged now and applied at the next bar. Refusing
     * rather than overwriting is what stops an edit made in that window being discarded
     * by a result generated before the edit existed.
     *
     * @return whether the project was replaced.
     */
    fun replaceIf(expect: GlitchPatch, update: GlitchPatch): Boolean {
        val replaced = _state.compareAndSet(expect, update)
        if (replaced) refreshDirty()
        return replaced
    }

    /**
     * What the edit the last [undo] or [redo] stepped across was, as its recorder tagged it: a
     * [com.atomoutput.kollatz.param.ParamAddress] for a write through the parameter layer, or null.
     */
    val lastHistoryTag: Any? get() = journal.lastTag

    /**
     * Step back one recorded edit.
     *
     * [keep] may change the project brought back before it is in force, given it and the edit's
     * tag: what something outside the project has set since (a Link session's tempo) stays as it
     * is, and the project is never seen without it.
     *
     * @return the project now in force, or null if there was nothing to undo — in which
     * case nothing changed and the caller should do nothing either.
     */
    fun undo(keep: (restored: GlitchPatch, tag: Any?) -> GlitchPatch = { p, _ -> p }): GlitchPatch? {
        val previous = journal.undo(current) ?: return null
        val restored = keep(previous, journal.lastTag)
        adopt(restored)
        publishHistory()
        return restored
    }

    /** Re-apply the edit undone most recently, with [keep] as for [undo]. Null, and no change, if there is none. */
    fun redo(keep: (restored: GlitchPatch, tag: Any?) -> GlitchPatch = { p, _ -> p }): GlitchPatch? {
        val next = journal.redo(current) ?: return null
        val restored = keep(next, journal.lastTag)
        adopt(restored)
        publishHistory()
        return restored
    }

    // ==================== STORED STATE ====================

    /**
     * Declare [patch] the version a name now holds.
     *
     * Called by every command that gives the project a durable identity — saving it under
     * a name, loading one, or starting a new one. Pass whatever actually reached storage,
     * which for a load is what is now in force rather than what came off the disk: a
     * preset equal to the project already open does not replace it, because the project
     * is conflated on equality.
     *
     * The marker is then derived rather than asserted, so it stays right when the two
     * differ. Saving is not instant, and an edit landing between the snapshot and this
     * call is work no file holds — the project has to keep saying so.
     */
    fun markStored(patch: GlitchPatch) {
        saveState.markStored(patch)
        refreshDirty()
    }

    // ==================== SESSION RECOVERY ====================

    /** The stored session, or null if there is none. Blocking; the caller owns the thread. */
    fun loadDraft(): SessionDraft? = draftStore.load()

    /**
     * Take on [draft] as this session's project.
     *
     * Refused if the user has already started editing, which is possible because loading
     * the draft is slow enough to want off the main thread, and that opens a window where
     * the empty project on screen is a project someone can type into. Adopting it then
     * would silently throw away what they had just done, so the restore only lands while
     * the project is still the untouched instance this store was constructed with.
     *
     * @return whether the draft was adopted.
     */
    fun adoptDraft(draft: SessionDraft): Boolean {
        if (current !== pristine) return false
        // Before the patch lands: a draft written from an already-saved project has to
        // come back clean, and that is only true if the save state has already been told
        // which instance is the stored one.
        saveState.adoptRestored(draft.patch, draft.unsaved)
        adopt(draft.patch)
        _sessionRestored.value = true
        return true
    }

    /**
     * Keep the draft within [intervalMs] of the live project, for as long as [scope] runs.
     *
     * A poll rather than a debounce on the project flow: a knob drag emits continuously,
     * and what this has to bound is how much work a sudden death can cost and how often
     * the disk is touched — neither of which follows from when edits stop.
     */
    fun startAutosave(scope: CoroutineScope, intervalMs: Long, dispatcher: CoroutineDispatcher = Dispatchers.IO) {
        scope.launch(dispatcher) {
            while (isActive) {
                delay(intervalMs)
                autosaveTick()
            }
        }
    }

    private var lastWritten: GlitchPatch? = null

    /**
     * One pass of the autosave loop, exposed so the policy can be tested without a clock.
     *
     * Identity comparison, so an idle session writes nothing at all — the alternative is
     * a device that touches storage every few seconds for as long as the app is open.
     *
     * @return whether it wrote.
     */
    internal fun autosaveTick(): Boolean {
        val patch = current
        if (patch === lastWritten) return false
        draftStore.save(patch, unsaved = _isDirty.value)
        lastWritten = patch
        return true
    }

    /**
     * Write the draft now, without waiting for the autosave loop.
     *
     * Blocking, and deliberately so: this runs from teardown, where work launched into a
     * scope that is being cancelled would not survive to finish the write. Losing the last
     * few seconds is exactly what the draft exists to prevent, so teardown pays for it
     * directly.
     */
    fun flushDraft() {
        draftStore.save(current, unsaved = _isDirty.value)
        lastWritten = current
    }

    // ==================== INTERNAL ====================

    private fun refreshDirty() {
        _isDirty.value = saveState.isDirty(current)
    }

    private fun publishHistory() {
        historyVersion++
        _canUndo.value = journal.canUndo
        _canRedo.value = journal.canRedo
    }
}

/** How long a pause ends a gesture for [ProjectStore.editCoalesced]. */
internal const val COALESCE_NS = 1_000_000_000L
