package com.atomoutput.kollatz.logic

import com.atomoutput.kollatz.data.*

/**
 * Evaluates conditional rules for macro-arrangement automation.
 *
 * Called once per bar (every 16 sixteenth-note steps). Checks each enabled
 * rule's trigger condition and returns a list of actions to execute.
 */
object ConditionalEvaluator {

    /**
     * Evaluate all enabled rules and return actions that should fire.
     *
     * @param rules The conditional rules to evaluate
     * @param globalBarCount Total bars elapsed since play started
     * @param trackLoopCounts Per-track loop counts (how many times each track has looped)
     * @param tracks Current track data (for density checks)
     * @param stepsFor what each track is actually playing. An engine track's pattern is
     *   not in `track.steps` any more — that holds only the user's overlay — so a density
     *   check that reached for it would measure an empty bar on precisely the tracks this
     *   rule set is about, and DENSITY_ABOVE would never fire again.
     * @param rng Random for probability gates
     * @return List of (rule, should-fire) — only rules that triggered
     */
    fun evaluate(
        rules: List<ConditionalRule>,
        globalBarCount: Int,
        trackLoopCounts: Map<Int, Int>,
        tracks: List<Track>,
        stepsFor: (Int) -> List<SequencerStep>,
        rng: kotlin.random.Random
    ): List<ConditionalRule> {
        return rules.filter { rule ->
            rule.enabled && checkTrigger(rule, globalBarCount, trackLoopCounts, tracks, stepsFor, rng)
        }
    }

    private fun checkTrigger(
        rule: ConditionalRule,
        globalBarCount: Int,
        trackLoopCounts: Map<Int, Int>,
        tracks: List<Track>,
        stepsFor: (Int) -> List<SequencerStep>,
        rng: kotlin.random.Random
    ): Boolean {
        return when (rule.triggerType) {
            ConditionTriggerType.CYCLE_COUNT -> {
                // Fire when target track has looped exactly N times (modulo)
                val loops = trackLoopCounts[rule.triggerTrackIndex] ?: 0
                loops > 0 && loops % rule.triggerValue.coerceAtLeast(1) == 0
            }
            ConditionTriggerType.BAR_COUNT -> {
                // Fire every N bars
                globalBarCount > 0 && globalBarCount % rule.triggerValue.coerceAtLeast(1) == 0
            }
            ConditionTriggerType.PROBABILITY -> {
                // X% chance every bar
                rng.nextInt(100) < rule.triggerValue.coerceIn(1, 100)
            }
            ConditionTriggerType.DENSITY_ABOVE -> {
                // Fire when average active step ratio > threshold
                val avgDensity = computeAverageDensity(tracks, stepsFor)
                avgDensity > rule.triggerThreshold
            }
            ConditionTriggerType.DENSITY_BELOW -> {
                val avgDensity = computeAverageDensity(tracks, stepsFor)
                avgDensity < rule.triggerThreshold
            }
        }
    }

    private fun computeAverageDensity(
        tracks: List<Track>,
        stepsFor: (Int) -> List<SequencerStep>
    ): Float {
        val activeIndices = tracks.indices.filter {
            tracks[it].compositionConfig.engine != CompositionEngineType.NONE
        }
        if (activeIndices.isEmpty()) return 0f

        return activeIndices.map { idx ->
            val steps = stepsFor(idx).take(tracks[idx].stepCount)
            if (steps.isEmpty()) 0f
            else steps.count { it.isActive }.toFloat() / steps.size
        }.average().toFloat()
    }

    /**
     * The project and the playing patterns, after a rule has acted on them.
     *
     * Two fields for the same reason [CompositionEngine.CompositionResult] has two: an
     * action can change the project (a seed, a scale, an engine parameter) or what is
     * being played (a mutation, a restored snapshot), and those live in different places
     * now. Returning only a patch, as this did, meant an action that changed the pattern
     * wrote it somewhere nothing reads.
     */
    data class ActionResult(
        val patch: GlitchPatch,
        val steps: Map<Int, List<SequencerStep>>
    )

    /**
     * How far each fired rule moves its target's engine, by track index.
     *
     * MUTATE_TRACK is the default action for every rule anyone creates, and it has never
     * done anything. It only ever acted on Turing tracks, it printed its mutation into the
     * pattern, and the same block regenerated that pattern moments later — so the mutation
     * was discarded before it could be heard, in every configuration, since the action was
     * written.
     *
     * What "drift a track's pattern" can honestly mean now is a jump forward in the
     * engine's own process: the amount scales with the rule's value, the track carries on
     * from where it lands rather than snapping back, and it works for every engine instead
     * of one. Nothing else expresses "further along" — a re-roll would be a different
     * pattern rather than a later one.
     *
     * Returned rather than applied because the counters live in playback state, owned by
     * the tick thread. The caller applies these before it regenerates.
     */
    fun generationJumps(rules: List<ConditionalRule>, trackCount: Int): Map<Int, Int> {
        if (trackCount <= 0) return emptyMap()
        val jumps = mutableMapOf<Int, Int>()
        for (rule in rules) {
            if (rule.actionType != ConditionActionType.MUTATE_TRACK) continue
            val idx = rule.actionTrackIndex.coerceIn(0, trackCount - 1)
            // One generation at the bottom of the range rather than none: a rule that
            // fires and moves nothing is the defect being fixed.
            val jump = 1 + (rule.actionValue.coerceIn(0f, 1f) * 15).toInt()
            jumps[idx] = (jumps[idx] ?: 0) + jump
        }
        return jumps
    }

    /**
     * Apply a fired rule's action.
     *
     * @param steps what the engines are currently playing, threaded through so several
     *   rules firing on the same bar compose rather than each starting from the pattern
     *   the one before it replaced.
     */
    fun applyAction(
        rule: ConditionalRule,
        patch: GlitchPatch,
        steps: Map<Int, List<SequencerStep>>,
        rng: kotlin.random.Random
    ): ActionResult {
        val tracks = patch.tracks.toMutableList()
        val targetIdx = rule.actionTrackIndex.coerceIn(0, tracks.lastIndex)

        return when (rule.actionType) {
            // Handled by [generationJumps], which the caller applies to the counters it
            // owns before regenerating. Nothing to do to the pattern here: printing a
            // mutation now would only be overwritten by that regeneration, which is
            // exactly what made this action do nothing for as long as it has existed.
            ConditionActionType.MUTATE_TRACK -> ActionResult(patch, steps)
            ConditionActionType.REGENERATE_TRACK -> {
                // Re-generate using a new seed offset
                val newSeed = patch.compositionSeed + rng.nextInt(1, 10_001)
                val updated = patch.copy(compositionSeed = newSeed, tracks = tracks)
                val result = CompositionEngine.generate(updated)
                ActionResult(result.patch, steps + result.steps)
            }
            ConditionActionType.SHIFT_SCALE -> {
                val presets = ScalePreset.entries
                val newPreset = presets.getOrElse(rule.actionScaleIndex) { patch.scaleConfig.scalePreset }
                ActionResult(patch.copy(scaleConfig = patch.scaleConfig.copy(scalePreset = newPreset)), steps)
            }
            ConditionActionType.SET_DENSITY -> {
                val track = tracks[targetIdx]
                tracks[targetIdx] = track.copy(
                    compositionConfig = track.compositionConfig.copy(
                        turingParams = track.compositionConfig.turingParams.copy(
                            density = rule.actionValue.coerceIn(0f, 1f)
                        )
                    )
                )
                ActionResult(patch.copy(tracks = tracks), steps)
            }
            ConditionActionType.SET_CHAOS -> {
                val track = tracks[targetIdx]
                tracks[targetIdx] = track.copy(
                    compositionConfig = track.compositionConfig.copy(
                        attractorParams = track.compositionConfig.attractorParams.copy(
                            chaos = rule.actionValue.coerceIn(0f, 1f)
                        )
                    )
                )
                ActionResult(patch.copy(tracks = tracks), steps)
            }
            ConditionActionType.LOAD_SNAPSHOT -> {
                val restored = CompositionArrangement.restoreSnapshot(
                    patch, rule.actionSnapshotKey, steps
                ) ?: return ActionResult(patch, steps)
                ActionResult(restored.patch, restored.steps)
            }
        }
    }
}
