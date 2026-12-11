package com.atomoutput.kollatz.midi

/**
 * Identifies which of the app's voices is holding a generic-mode note.
 *
 * Held notes are keyed by channel and note number, and that pair is not unique: two
 * tracks pointed at the same channel and note is a deliberate arrangement — layering a
 * kick, or driving one mono synth from two patterns. Without an owner in the key those
 * tracks share one entry, so the second trigger takes it over, the first track's gate-off
 * finds a generation it does not recognise and does nothing, and the second track's
 * gate-off silences a note the first still wanted held.
 *
 * An owner is a small integer rather than a class so it can sit inside the existing
 * concurrent map key without boxing on every trigger.
 */
object NoteOwner {

    /** Playhead 0 is the track's primary; 1..3 are its HEADS secondaries. */
    const val PLAYHEADS_PER_TRACK = 4

    const val MAX_TRACKS = 16

    private const val MANUAL_BASE = MAX_TRACKS * PLAYHEADS_PER_TRACK

    /** The sequencer's [playhead] on [trackIdx]. */
    fun track(trackIdx: Int, playhead: Int = 0): Int =
        trackIdx.coerceIn(0, MAX_TRACKS - 1) * PLAYHEADS_PER_TRACK +
            playhead.coerceIn(0, PLAYHEADS_PER_TRACK - 1)

    /**
     * Notes played by hand on [trackIdx] — the live keyboard and preview taps.
     *
     * Deliberately not the same group as the track's sequencer playheads: a held key
     * should outlive a step's gate-off on the same channel and note, not be cut by it.
     */
    fun manual(trackIdx: Int): Int = MANUAL_BASE + trackIdx.coerceIn(0, MAX_TRACKS - 1)

    /**
     * Owners that share a group are the same track's own voices, where overlap is the
     * track's business — see [GenericHeadsConfig.overlapProtection]. Owners in different
     * groups belong to different parts of the arrangement and must not cut each other.
     */
    fun group(owner: Int): Int =
        if (owner >= MANUAL_BASE) owner else owner / PLAYHEADS_PER_TRACK
}
