package com.atomoutput.kollatz.data

/**
 * Whether the project on screen differs from the one that has been stored under a name.
 *
 * Compared by identity, not by content. Every edit produces a fresh [GlitchPatch], and
 * structural equality would walk sixteen tracks of sixty-four steps on each one. Identity
 * also gets undo right for free: the undo stack holds the actual instances, so stepping
 * back to the version that was saved restores the same reference and the project reads as
 * clean again — which content comparison would only manage by doing far more work.
 *
 * The consequence to keep in mind is that storing a *copy* does not make the live project
 * clean. Saving has to store the instance the user is editing, or the project reads as
 * dirty the instant it is saved.
 */
class SaveState(stored: GlitchPatch) {

    @Volatile
    private var stored: GlitchPatch = stored

    /** Declare [patch] the version on disk. Pass the live instance, not a copy of it. */
    fun markStored(patch: GlitchPatch) {
        stored = patch
    }

    fun isDirty(current: GlitchPatch): Boolean = current !== stored

    /**
     * Take on a restored session.
     *
     * A draft written from an already-saved project comes back as the stored version. One
     * written with edits outstanding cannot — there is no instance on disk it corresponds
     * to — so it stays dirty and the user keeps the warning they had before the process
     * died.
     */
    fun adoptRestored(patch: GlitchPatch, unsaved: Boolean) {
        if (!unsaved) stored = patch
    }
}
