package com.atomoutput.kollatz.data

import android.util.Log
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * The working session as it sits on disk between launches.
 *
 * [unsaved] is carried alongside the patch because it cannot be recovered from the patch
 * itself: a restored draft looks exactly like a loaded preset, and the difference — "you
 * have edits nobody has stored under a name yet" — is the whole point of showing it.
 */
@Serializable
data class SessionDraft(
    val version: Int = DraftStore.VERSION,
    val patch: GlitchPatch,
    val unsaved: Boolean = false
)

/**
 * Keeps the current project recoverable across the ways a session can end without being
 * asked to.
 *
 * Until this existed the app opened on `GlitchPatch()` every time and the only route to
 * durable storage was choosing Save and typing a name. Everything else — the OS reclaiming
 * a backgrounded process, a crash, QUIT, a mis-tapped NEW — discarded the session outright.
 *
 * Writes are atomic and reads are bounded and validated, on the same grounds as every
 * other file this app reads: the draft is a file on a device the user can edit, a restore
 * can overwrite it, and what comes out of it goes straight into the playback loop.
 *
 * Plain blocking I/O. Callers own the threading, because the two that matter want
 * different things — the autosave loop is already on an I/O dispatcher, and teardown has
 * to finish its write before the process goes away.
 */
class DraftStore(private val file: File) {

    companion object {
        /** Bumped when a draft written by an older build can no longer be read. */
        const val VERSION = 1
    }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /** Whether a session is waiting to be restored. Cheap enough to call at startup. */
    fun exists(): Boolean = file.exists()

    /**
     * Record [patch] as the current session.
     *
     * Failures are logged and swallowed. A draft that cannot be written is a session
     * that will not come back, which is bad — but throwing here would take out the
     * autosave loop and lose every *later* session too.
     */
    fun save(patch: GlitchPatch, unsaved: Boolean) {
        try {
            val draft = SessionDraft(patch = patch, unsaved = unsaved)
            ImportLimits.writeTextAtomic(file, json.encodeToString(draft))
        } catch (e: Exception) {
            Log.w("DraftStore", "Could not write session draft", e)
        }
    }

    /**
     * The stored session, or null if there is none this build can use.
     *
     * A draft that cannot be read is deleted rather than left in place. It is unusable
     * either way, and leaving it means every future launch pays the same failed parse
     * and the next crash has nowhere to write a draft that would have worked.
     */
    fun load(): SessionDraft? {
        if (!file.exists()) return null
        return try {
            val text = file.inputStream().use { ImportLimits.readTextOrNull(it) }
            if (text == null) {
                Log.w("DraftStore", "Session draft exceeds the size limit; discarding")
                clear()
                return null
            }
            val draft = json.decodeFromString<SessionDraft>(text)
            if (draft.version > VERSION) {
                // Written by a newer build. Its fields may mean something else now, so
                // refuse it rather than validate it into something plausible.
                Log.w("DraftStore", "Session draft is version ${draft.version}; this build reads $VERSION")
                return null
            }
            val validated = PatchValidation.validate(draft.patch)
            if (!validated.isClean) {
                Log.w("DraftStore", "Repaired ${validated.repairCount} values restoring the session: ${validated.repairs}")
            }
            draft.copy(patch = validated.value)
        } catch (e: Exception) {
            Log.w("DraftStore", "Could not read session draft; discarding", e)
            clear()
            null
        }
    }

    fun clear() {
        try {
            file.delete()
        } catch (e: Exception) {
            Log.w("DraftStore", "Could not delete session draft", e)
        }
    }
}
