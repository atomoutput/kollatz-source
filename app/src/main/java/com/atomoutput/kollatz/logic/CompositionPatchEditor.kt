package com.atomoutput.kollatz.logic

import com.atomoutput.kollatz.data.CompositionConfig
import com.atomoutput.kollatz.data.CompositionEngineType
import com.atomoutput.kollatz.data.GlitchPatch
import com.atomoutput.kollatz.data.TrackRole
import com.atomoutput.kollatz.data.Track

/**
 * Pure edits for the composition graph's per-track configuration.
 *
 * The ViewModel owns when an edit regenerates output and how it enters undo history. This object
 * owns only the immutable patch rewrite and the invariants between composition and the older
 * per-track generators, which makes those rules testable without constructing an Android owner.
 */
object CompositionPatchEditor {

    fun updateConfig(
        patch: GlitchPatch,
        trackIndex: Int,
        transform: (CompositionConfig) -> CompositionConfig
    ): GlitchPatch {
        if (trackIndex !in patch.tracks.indices) return patch
        val tracks = patch.tracks.toMutableList()
        val track = tracks[trackIndex]
        tracks[trackIndex] = track.copy(compositionConfig = transform(track.compositionConfig))
        return patch.copy(tracks = tracks)
    }

    fun setRole(patch: GlitchPatch, trackIndex: Int, role: TrackRole): GlitchPatch {
        if (trackIndex !in patch.tracks.indices) return patch
        val tracks = patch.tracks.toMutableList()
        val track = tracks[trackIndex]
        val current = track.compositionConfig
        val engine = when (role) {
            TrackRole.ANCHOR -> if (
                current.engine in listOf(
                    CompositionEngineType.GHOST,
                    CompositionEngineType.COUNTERPOINT,
                    CompositionEngineType.NONE
                )
            ) CompositionEngineType.TURING else current.engine
            TrackRole.GHOST -> CompositionEngineType.GHOST
            TrackRole.COUNTERPOINT -> CompositionEngineType.COUNTERPOINT
            TrackRole.MODULATOR -> if (current.engine == CompositionEngineType.NONE) {
                CompositionEngineType.ATTRACTOR
            } else {
                current.engine
            }
            TrackRole.NONE -> CompositionEngineType.NONE
        }
        val source = when (role) {
            TrackRole.ANCHOR, TrackRole.NONE -> -1
            else -> current.sourceTrackIndex
        }
        tracks[trackIndex] = withCompositionConfig(
            track,
            current.copy(role = role, engine = engine, sourceTrackIndex = source)
        )
        return patch.copy(tracks = tracks)
    }

    fun setEngine(
        patch: GlitchPatch,
        trackIndex: Int,
        engine: CompositionEngineType
    ): GlitchPatch {
        if (trackIndex !in patch.tracks.indices) return patch
        val tracks = patch.tracks.toMutableList()
        val track = tracks[trackIndex]
        tracks[trackIndex] = withCompositionConfig(
            track,
            track.compositionConfig.copy(engine = engine)
        )
        return patch.copy(tracks = tracks)
    }

    /**
     * Make what an engine printed on [trackIndex] the track's own notes and take the track out
     * of the graph: its steps become [printed] — which already carries the user's overlay of
     * chance, timing, retrig, condition and locks — and it leaves its role, so nothing reprints
     * them. A track without an engine is left as it is.
     */
    fun capture(patch: GlitchPatch, trackIndex: Int, printed: List<com.atomoutput.kollatz.data.SequencerStep>): GlitchPatch {
        val track = patch.tracks.getOrNull(trackIndex) ?: return patch
        if (track.compositionConfig.engine == CompositionEngineType.NONE) return patch
        val tracks = patch.tracks.toMutableList()
        tracks[trackIndex] = track.copy(steps = printed.take(track.steps.size) + track.steps.drop(printed.size))
        return setRole(patch.copy(tracks = tracks), trackIndex, TrackRole.NONE)
    }

    fun setSource(patch: GlitchPatch, trackIndex: Int, sourceIndex: Int): GlitchPatch {
        if (trackIndex !in patch.tracks.indices) return patch
        if (
            sourceIndex >= 0 &&
            CompositionEngine.wouldCreateCycle(patch.tracks, trackIndex, sourceIndex)
        ) return patch
        return updateConfig(patch, trackIndex) {
            it.copy(sourceTrackIndex = sourceIndex)
        }
    }

    /** Enabling composition excludes every older generator that owns the same track. */
    private fun withCompositionConfig(
        track: Track,
        config: CompositionConfig
    ): Track {
        val active = config.engine != CompositionEngineType.NONE
        return track.copy(
            compositionConfig = config,
            euclidean = if (active) track.euclidean.copy(enabled = false) else track.euclidean,
            logic = if (active) track.logic.copy(enabled = false) else track.logic,
            genericConfig = if (active) {
                track.genericConfig.copy(acidEnabled = false)
            } else {
                track.genericConfig
            },
            acidPattern = if (active) null else track.acidPattern
        )
    }
}
