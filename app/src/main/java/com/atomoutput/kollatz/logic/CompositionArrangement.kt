package com.atomoutput.kollatz.logic

import com.atomoutput.kollatz.data.CompositionConfig
import com.atomoutput.kollatz.data.CompositionEngineType
import com.atomoutput.kollatz.data.CompositionSnapshot
import com.atomoutput.kollatz.data.ConditionalRule
import com.atomoutput.kollatz.data.GlitchPatch
import com.atomoutput.kollatz.data.SequencerStep

/**
 * Pure edits for composition rules, snapshots, and snapshot morph state.
 *
 * A composition engine's printed pattern is playback state, while its configuration is
 * project state. Keeping both in one [GlitchPatch] rewrite used to overwrite a user's
 * step overlay whenever a snapshot loaded or a morph advanced. Results here carry those
 * two products separately so the ViewModel only has to publish them to their owners.
 */
object CompositionArrangement {

    data class SnapshotRestore(
        val patch: GlitchPatch,
        /** Restored runtime patterns for composition-enabled tracks only. */
        val steps: Map<Int, List<SequencerStep>>
    )

    data class MorphStart(
        val patch: GlitchPatch,
        val source: MorphSource
    )

    data class MorphSource(val trackConfigs: List<CompositionConfig>)

    data class MorphFrame(
        val patch: GlitchPatch,
        /** Non-null only when the target snapshot should replace playback output. */
        val restoredSteps: Map<Int, List<SequencerStep>>? = null,
        val complete: Boolean
    )

    fun addRule(patch: GlitchPatch): GlitchPatch {
        val nextId = (patch.conditionalRules.maxOfOrNull { it.id } ?: 0) + 1
        return patch.copy(
            conditionalRules = patch.conditionalRules + ConditionalRule(id = nextId)
        )
    }

    fun removeRule(patch: GlitchPatch, ruleId: Int): GlitchPatch {
        if (patch.conditionalRules.none { it.id == ruleId }) return patch
        return patch.copy(
            conditionalRules = patch.conditionalRules.filter { it.id != ruleId }
        )
    }

    fun updateRule(
        patch: GlitchPatch,
        ruleId: Int,
        transform: (ConditionalRule) -> ConditionalRule
    ): GlitchPatch {
        if (patch.conditionalRules.none { it.id == ruleId }) return patch
        return patch.copy(
            conditionalRules = patch.conditionalRules.map {
                if (it.id == ruleId) transform(it) else it
            }
        )
    }

    /** Capture what each track is actually playing, not an engine track's saved overlay. */
    fun saveSnapshot(
        patch: GlitchPatch,
        key: String,
        playingSteps: Map<Int, List<SequencerStep>>
    ): GlitchPatch {
        val snapshot = CompositionSnapshot(
            label = key,
            trackConfigs = patch.tracks.map { it.compositionConfig },
            trackSteps = patch.tracks.mapIndexed { index, track ->
                (playingSteps[index] ?: track.steps).toList()
            },
            scaleConfig = patch.scaleConfig,
            compositionSeed = patch.compositionSeed,
            conditionalRules = patch.conditionalRules
        )
        return patch.copy(
            compositionSnapshots = patch.compositionSnapshots + (key to snapshot),
            activeSnapshotKey = key
        )
    }

    /**
     * Restore project configuration and return composition patterns for playback.
     *
     * A non-composition track owns its steps and therefore restores them into the patch.
     * A composition track owns only an overlay there, so its saved print is returned in
     * [SnapshotRestore.steps] and the overlay remains untouched.
     */
    fun restoreSnapshot(
        patch: GlitchPatch,
        key: String,
        playingSteps: Map<Int, List<SequencerStep>> = emptyMap()
    ): SnapshotRestore? {
        val snapshot = patch.compositionSnapshots[key] ?: return null
        val tracks = patch.tracks.mapIndexed { index, track ->
            val config = snapshot.trackConfigs.getOrElse(index) { track.compositionConfig }
            val storedSteps = snapshot.trackSteps.getOrNull(index)
            if (config.engine == CompositionEngineType.NONE) {
                track.copy(
                    compositionConfig = config,
                    steps = storedSteps?.toList() ?: track.steps
                )
            } else {
                track.copy(compositionConfig = config)
            }
        }
        val output = tracks.indices.mapNotNull { index ->
            val track = tracks[index]
            if (track.compositionConfig.engine == CompositionEngineType.NONE) return@mapNotNull null
            val steps = snapshot.trackSteps.getOrNull(index)
                ?: playingSteps[index]
                ?: track.steps
            index to steps.toList()
        }.toMap()
        return SnapshotRestore(
            patch = patch.copy(
                tracks = tracks,
                scaleConfig = snapshot.scaleConfig,
                compositionSeed = snapshot.compositionSeed,
                conditionalRules = snapshot.conditionalRules,
                activeSnapshotKey = key,
                morphTargetKey = "",
                morphProgress = 0f
            ),
            steps = output
        )
    }

    fun deleteSnapshot(patch: GlitchPatch, key: String): GlitchPatch {
        if (key !in patch.compositionSnapshots) return patch
        return patch.copy(
            compositionSnapshots = patch.compositionSnapshots - key,
            activeSnapshotKey = if (patch.activeSnapshotKey == key) "" else patch.activeSnapshotKey,
            morphTargetKey = if (patch.morphTargetKey == key) "" else patch.morphTargetKey,
            morphProgress = if (patch.morphTargetKey == key) 0f else patch.morphProgress
        )
    }

    fun startMorph(patch: GlitchPatch, targetKey: String, bars: Int): MorphStart =
        MorphStart(
            patch = patch.copy(
                morphTargetKey = targetKey,
                morphBars = bars.coerceIn(1, 32),
                morphProgress = 0f
            ),
            source = MorphSource(patch.tracks.map { it.compositionConfig })
        )

    fun cancelMorph(patch: GlitchPatch): GlitchPatch = patch.copy(
        morphTargetKey = "",
        morphProgress = 0f
    )

    /** Build one bar of a morph without writing its generated pattern into the patch. */
    fun advanceMorph(
        patch: GlitchPatch,
        source: MorphSource?,
        progress: Float,
        playingSteps: Map<Int, List<SequencerStep>> = emptyMap()
    ): MorphFrame {
        val key = patch.morphTargetKey
        val target = patch.compositionSnapshots[key]
            ?: return MorphFrame(cancelMorph(patch), complete = true)
        val amount = progress.coerceIn(0f, 1f)
        if (amount >= 1f) {
            val restored = restoreSnapshot(patch, key, playingSteps)
                ?: return MorphFrame(cancelMorph(patch), complete = true)
            return MorphFrame(
                patch = restored.patch,
                restoredSteps = restored.steps,
                complete = true
            )
        }

        val tracks = patch.tracks.mapIndexed { index, track ->
            val from = source?.trackConfigs?.getOrElse(index) { track.compositionConfig }
                ?: track.compositionConfig
            val to = target.trackConfigs.getOrElse(index) { track.compositionConfig }
            track.copy(compositionConfig = blend(from, to, amount))
        }
        return MorphFrame(
            patch = patch.copy(tracks = tracks, morphProgress = amount),
            complete = false
        )
    }

    private fun blend(
        from: CompositionConfig,
        to: CompositionConfig,
        amount: Float
    ): CompositionConfig = from.copy(
        turingParams = from.turingParams.copy(
            density = lerp(from.turingParams.density, to.turingParams.density, amount),
            mutateProbability = lerp(
                from.turingParams.mutateProbability,
                to.turingParams.mutateProbability,
                amount
            )
        ),
        attractorParams = from.attractorParams.copy(
            chaos = lerp(from.attractorParams.chaos, to.attractorParams.chaos, amount),
            orbitSpeed = lerp(
                from.attractorParams.orbitSpeed,
                to.attractorParams.orbitSpeed,
                amount
            )
        ),
        dynamics = from.dynamics.copy(
            velocityHumanize = lerp(
                from.dynamics.velocityHumanize,
                to.dynamics.velocityHumanize,
                amount
            ),
            gateVariation = lerp(
                from.dynamics.gateVariation,
                to.dynamics.gateVariation,
                amount
            )
        )
    )

    private fun lerp(from: Float, to: Float, amount: Float): Float =
        from + (to - from) * amount
}
