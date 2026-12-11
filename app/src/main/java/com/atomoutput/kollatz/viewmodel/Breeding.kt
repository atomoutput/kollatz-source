package com.atomoutput.kollatz.viewmodel

import com.atomoutput.kollatz.data.Track
import com.atomoutput.kollatz.logic.MutationTarget
import com.atomoutput.kollatz.logic.Offspring

/** What the next round of breeding will do. Session state, like the rest of the Sequence UI. */
data class BreedSettings(
    /** Breed every unprotected track rather than the focused one. */
    val allTracks: Boolean = false,
    val targets: Set<MutationTarget> = setOf(MutationTarget.TRIGGERS, MutationTarget.VELOCITY),
    /** 1–100. The four offspring are bred at a spread around it, gentlest first. */
    val strength: Int = 30
)

/**
 * One round of breeding in progress.
 *
 * While offspring exist, the project is playing either the parent or the one being auditioned.
 * Auditioning does not record history: only [SequencerViewModel.keepOffspring] does, as one
 * undoable change from the parent, so trying four candidates costs one undo step and not four.
 */
data class BreedState(
    val generation: Int = 0,
    val parent: List<Track>? = null,
    val scope: Set<Int> = emptySet(),
    val offspring: List<Offspring> = emptyList(),
    /** The offspring being heard, or -1 for the parent. */
    val auditioning: Int = -1,
    /** An offspring (or -1, the parent) waiting for the next bar line to swap in. */
    val pending: Int? = null,
    /** Up to two offspring marked for crossing. */
    val marked: List<Int> = emptyList()
) {
    val active: Boolean get() = offspring.isNotEmpty()
}

/**
 * A pattern the user chose, and the one it was bred from.
 *
 * A tree rather than a stack: restoring an ancestor and breeding again starts a new branch
 * without discarding the old one, which linear undo cannot do. Held for the session only — the
 * project format does not carry it.
 */
data class LineageNode(
    val id: Int,
    val parentId: Int?,
    val label: String,
    val tracks: List<Track>
)
