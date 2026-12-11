package com.atomoutput.kollatz.logic

import com.atomoutput.kollatz.data.AcidPattern
import com.atomoutput.kollatz.data.ClockDivision
import com.atomoutput.kollatz.data.CompositionConfig
import com.atomoutput.kollatz.data.EuclideanSettings
import com.atomoutput.kollatz.data.HeadsConfig
import com.atomoutput.kollatz.data.LfoState
import com.atomoutput.kollatz.data.LogicSettings
import com.atomoutput.kollatz.data.ModulationLane
import com.atomoutput.kollatz.data.PlayDirection
import com.atomoutput.kollatz.data.SequencerStep
import com.atomoutput.kollatz.data.TrackClip
import com.atomoutput.kollatz.data.TriggerLane
import com.atomoutput.kollatz.data.Track

/**
 * The slice of a track that a launched clip stands in for.
 *
 * Everything else about the track — its sound, routing, mute, level — belongs to the
 * project and is not part of a clip, so launching one leaves it alone and stopping one
 * must not touch it either.
 */
data class ClipOverlay(
    val steps: List<SequencerStep>,
    val stepCount: Int,
    val clockDivision: ClockDivision,
    val direction: PlayDirection,
    val swing: Int,
    val modulationLanes: List<ModulationLane>,
    val triggerLanes: List<TriggerLane>,
    val compositionConfig: CompositionConfig,
    val acidPattern: AcidPattern?,
    val euclidean: EuclideanSettings,
    val logic: LogicSettings,
    val genericLfos: List<LfoState>,
    val headsConfig: HeadsConfig
)

/**
 * Launching and stopping clips as an overlay over the project's own tracks.
 *
 * Stop used to write a default track: sixteen empty steps, no lanes, no automation, no
 * composition or Heads state. Under a button marked with a stop symbol, that silently
 * destroyed whatever the track held — the project pattern the clip was covering, and any
 * edit made while it played — with no undo. Stop All did it to every track, including
 * ones that had never launched a clip.
 *
 * What a launch covers is captured here first, so stopping puts it back. A track with
 * nothing captured is left exactly as it is: an active marker with no recorded underlay
 * means the app cannot know what was there, and doing nothing is the only honest answer.
 */
object ClipLauncher {

    /** What the track holds now, so a launch over it can be undone. */
    fun capture(track: Track): ClipOverlay = ClipOverlay(
        steps = track.steps,
        stepCount = track.stepCount,
        clockDivision = track.clockDivision,
        direction = track.direction,
        swing = track.swing,
        modulationLanes = track.modulationLanes,
        triggerLanes = track.triggerLanes,
        compositionConfig = track.compositionConfig,
        acidPattern = track.acidPattern,
        euclidean = track.euclidean,
        logic = track.logic,
        genericLfos = track.genericLfos,
        headsConfig = track.headsConfig
    )

    /** Puts [overlay] over [track], leaving everything a clip does not own. */
    fun apply(track: Track, overlay: ClipOverlay): Track = track.copy(
        steps = overlay.steps,
        stepCount = overlay.stepCount,
        clockDivision = overlay.clockDivision,
        direction = overlay.direction,
        swing = overlay.swing,
        modulationLanes = overlay.modulationLanes,
        triggerLanes = overlay.triggerLanes,
        compositionConfig = overlay.compositionConfig,
        acidPattern = overlay.acidPattern,
        euclidean = overlay.euclidean,
        logic = overlay.logic,
        genericLfos = overlay.genericLfos,
        headsConfig = overlay.headsConfig
    )

    /**
     * A clip as an overlay, with its routing bounded to the tracks that exist.
     *
     * A clip saved against a sixteen-track generic project can be launched into a
     * six-track one, and both of these index the track list during playback.
     */
    fun overlayOf(clip: TrackClip, trackCount: Int): ClipOverlay {
        val maxIdx = trackCount - 1
        val logic = if (clip.logic.enabled && (clip.logic.sourceA > maxIdx || clip.logic.sourceB > maxIdx)) {
            clip.logic.copy(enabled = false)
        } else {
            clip.logic
        }
        val composition = if (clip.compositionConfig.sourceTrackIndex > maxIdx) {
            clip.compositionConfig.copy(sourceTrackIndex = -1)
        } else {
            clip.compositionConfig
        }
        return ClipOverlay(
            steps = clip.steps,
            stepCount = clip.stepCount,
            clockDivision = clip.clockDivision,
            direction = clip.direction,
            swing = clip.swing,
            modulationLanes = clip.modulationLanes,
            triggerLanes = clip.triggerLanes,
            compositionConfig = composition,
            acidPattern = clip.acidPattern,
            euclidean = clip.euclidean,
            logic = logic,
            genericLfos = clip.genericLfos,
            headsConfig = clip.headsConfig
        )
    }
}
