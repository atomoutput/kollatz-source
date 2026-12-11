package com.atomoutput.kollatz.data

import android.util.Log
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/** One track's pattern as a lineage node holds it: what breeding changes, and nothing else. */
@Serializable
data class LineagePattern(
    val steps: List<SequencerStep>,
    val euclidean: EuclideanSettings,
    val stepCount: Int
) {
    companion object {
        /** Only the steps within the track's length: the rest are not heard, and cost the most. */
        fun of(track: Track) =
            LineagePattern(track.steps.take(track.stepCount.coerceIn(1, 64)), track.euclidean, track.stepCount)
    }

    /**
     * [track] with this pattern in place of its own. Steps past the stored length keep what
     * [track] has there, so going back to an ancestor does not clear hidden steps.
     */
    fun applyTo(track: Track): Track =
        track.copy(steps = (steps + track.steps.drop(steps.size)).take(maxOf(64, track.steps.size)), euclidean = euclidean, stepCount = stepCount)
}

@Serializable
data class StoredLineageNode(
    val id: Int,
    val parentId: Int?,
    val label: String,
    val patterns: List<LineagePattern>
)

@Serializable
data class StoredLineage(
    val version: Int = LineageStore.VERSION,
    val head: Int = -1,
    val nodes: List<StoredLineageNode> = emptyList()
)

/**
 * The breeding lineage, kept beside the session draft rather than inside it.
 *
 * The lineage belongs to the working session, not to the project: NEW and LOAD start it
 * again, and a preset saved under a name does not carry it. It is also up to sixty whole
 * patterns, which the draft — rewritten on every autosave — has no reason to carry each time.
 * So it has its own file, written only when the lineage changes, and it is only read back
 * alongside a restored draft: without that draft there is nothing for it to be the history of.
 *
 * The same rules as every other file the app reads: bounded, atomic, validated, and discarded
 * rather than half-used when it cannot be read.
 */
class LineageStore(private val file: File) {

    companion object {
        const val VERSION = 1

        /**
         * Larger than [ImportLimits.MAX_JSON_BYTES], which is sized for files a user imports.
         * This one only this app writes, and at its cap — sixty nodes of sixteen 64-step tracks,
         * every step busy — it is about 5 MB.
         */
        const val MAX_BYTES = 8 * 1024 * 1024
    }

    /**
     * Defaults are left out. Nearly every step of every stored pattern is a default step, and
     * writing them out made each node about 116 KB — a full lineage would pass
     * [ImportLimits.MAX_JSON_BYTES] around the eighteenth node and then be discarded whole.
     */
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    fun save(lineage: StoredLineage) {
        try {
            if (lineage.nodes.isEmpty()) {
                clear()
                return
            }
            ImportLimits.writeTextAtomic(file, json.encodeToString(lineage))
        } catch (e: Exception) {
            Log.w("LineageStore", "Could not write the lineage", e)
        }
    }

    /**
     * The stored lineage for a session of [tracks], or null.
     *
     * Every node's patterns are laid over [tracks] and put through [PatchValidation], exactly
     * as a restored draft is, because what comes out of here can be restored into the playback
     * loop. A lineage recorded for a different number of tracks is not this session's.
     */
    fun load(tracks: List<Track>): StoredLineage? {
        if (!file.exists()) return null
        return try {
            val text = file.inputStream().use { ImportLimits.readTextOrNull(it, MAX_BYTES) } ?: run {
                Log.w("LineageStore", "Lineage exceeds the size limit; discarding")
                clear()
                return null
            }
            val stored = json.decodeFromString<StoredLineage>(text)
            if (stored.version > VERSION) return null
            if (stored.nodes.any { it.patterns.size != tracks.size }) {
                clear()
                return null
            }
            val nodes = stored.nodes.map { node ->
                val merged = tracks.mapIndexed { i, t -> node.patterns[i].applyTo(t) }
                val validated = PatchValidation.validate(GlitchPatch(tracks = merged)).value.tracks
                node.copy(patterns = validated.map(LineagePattern::of))
            }
            val ids = nodes.map { it.id }.toSet()
            stored.copy(
                nodes = nodes.map { if (it.parentId != null && it.parentId !in ids) it.copy(parentId = null) else it },
                head = stored.head.takeIf { it in ids } ?: -1
            )
        } catch (e: Exception) {
            Log.w("LineageStore", "Could not read the lineage; discarding", e)
            clear()
            null
        }
    }

    fun clear() {
        try {
            file.delete()
        } catch (e: Exception) {
            Log.w("LineageStore", "Could not delete the lineage", e)
        }
    }
}
