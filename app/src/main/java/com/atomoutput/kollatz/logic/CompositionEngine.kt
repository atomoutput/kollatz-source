package com.atomoutput.kollatz.logic

import com.atomoutput.kollatz.data.*

/**
 * Composition Engine — orchestrates all generative engines and inter-track routing.
 *
 * Resolves the dependency graph (which tracks listen to which), performs
 * topological sort to ensure anchors generate before their listeners,
 * and dispatches generation to the appropriate engine per track.
 */
object CompositionEngine {

    /**
     * Resolve the playback/generation order via topological sort.
     * Anchors (no source) come first, then listeners in dependency order.
     * Returns null if a cycle is detected.
     *
     * @param tracks List of all tracks
     * @return Ordered list of track indices, or null if circular routing detected
     */
    fun resolveGenerationOrder(tracks: List<Track>): List<Int>? {
        val activeIndices = tracks.indices.filter {
            tracks[it].compositionConfig.engine != CompositionEngineType.NONE
        }
        if (activeIndices.isEmpty()) return emptyList()

        // Build adjacency: source -> listeners
        val inDegree = mutableMapOf<Int, Int>()
        val dependents = mutableMapOf<Int, MutableList<Int>>()

        for (idx in activeIndices) {
            inDegree[idx] = 0
            dependents[idx] = mutableListOf()
        }

        for (idx in activeIndices) {
            val source = tracks[idx].compositionConfig.sourceTrackIndex
            if (source >= 0 && source in activeIndices) {
                inDegree[idx] = (inDegree[idx] ?: 0) + 1
                dependents.getOrPut(source) { mutableListOf() }.add(idx)
            }
        }

        // Kahn's algorithm
        val queue = ArrayDeque<Int>()
        for (idx in activeIndices) {
            if ((inDegree[idx] ?: 0) == 0) queue.add(idx)
        }

        val sorted = mutableListOf<Int>()
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            sorted.add(current)
            for (dep in dependents[current] ?: emptyList()) {
                inDegree[dep] = (inDegree[dep] ?: 1) - 1
                if (inDegree[dep] == 0) queue.add(dep)
            }
        }

        // If not all nodes are sorted, there's a cycle
        return if (sorted.size == activeIndices.size) sorted else null
    }

    /**
     * Check if adding a route from listenerIdx to sourceIdx would create a cycle.
     */
    fun wouldCreateCycle(tracks: List<Track>, listenerIdx: Int, sourceIdx: Int): Boolean {
        if (listenerIdx == sourceIdx) return true

        // Walk upstream from sourceIdx to see if we reach listenerIdx
        val visited = mutableSetOf<Int>()
        val queue = ArrayDeque<Int>()
        queue.add(sourceIdx)

        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            if (current == listenerIdx) return true
            if (!visited.add(current)) continue

            val upstream = tracks[current].compositionConfig.sourceTrackIndex
            if (upstream >= 0 && upstream < tracks.size) {
                queue.add(upstream)
            }
        }
        return false
    }

    /**
     * Generate patterns for a single track based on its engine type.
     *
     * @param track The track to generate for
     * @param sourceSteps Steps from the source track (null if anchor/no source)
     * @param seed Generation seed
     * @param scaleConfig Global scale settings
     * @return Generated steps, or null if no engine configured
     */
    /**
     * @param generation how many patterns' worth of process this track has already
     *   played. Anchors carry their own state forward by it — a register keeps shifting,
     *   an orbit keeps integrating, a Walk keeps drifting — which is what stops a
     *   composition track from looping one frozen print forever. Listener engines take
     *   no generation of their own: they follow whatever their source has become.
     */
    fun generateForTrack(
        track: Track,
        sourceSteps: List<SequencerStep>?,
        seed: Long,
        scaleConfig: ScaleConfig,
        generation: Int = 0
    ): List<SequencerStep>? {
        val config = track.compositionConfig
        return when (config.engine) {
            CompositionEngineType.TURING -> {
                TuringEngine.generate(
                    seed = seed,
                    stepCount = track.stepCount,
                    params = config.turingParams,
                    scaleConfig = scaleConfig,
                    generation = generation
                )
            }
            CompositionEngineType.GHOST -> {
                val source = sourceSteps ?: return null
                GhostEngine.generate(
                    sourceSteps = source,
                    targetStepCount = track.stepCount,
                    params = config.ghostParams,
                    scaleConfig = scaleConfig
                )
            }
            CompositionEngineType.COUNTERPOINT -> {
                val source = sourceSteps ?: return null
                CounterpointEngine.generate(
                    sourceSteps = source,
                    targetStepCount = track.stepCount,
                    params = config.counterpointParams,
                    scaleConfig = scaleConfig,
                    seed = seed
                )
            }
            CompositionEngineType.ATTRACTOR -> {
                AttractorEngine.generate(
                    seed = seed,
                    stepCount = track.stepCount,
                    params = config.attractorParams,
                    scaleConfig = scaleConfig,
                    generation = generation
                )
            }
            CompositionEngineType.WALK -> {
                WalkEngine.generate(
                    seed = seed,
                    stepCount = track.stepCount,
                    params = config.walkParams,
                    scaleConfig = scaleConfig,
                    generation = generation
                )
            }
            else -> null
        }
    }

    /**
     * What one pass of the composition graph produced.
     *
     * The split is the point. [steps] is *pattern output* — what the engines printed this
     * generation — and belongs to playback rather than to the project: an anchor advances
     * every bar, and writing that into the patch marks the project unsaved every bar and
     * saves a bar that is meaningless the moment the process continues past it. [patch]
     * carries only explicit edits such as an ORGANISM seed move. [ccValues] is the other
     * half of playback state: a modulator's transient control frame, kept away from the
     * user's saved slider bases for the same reason the pattern stays away from steps.
     */
    data class CompositionResult(
        /** Generated steps by track index, full track length, user overlay already merged. */
        val steps: Map<Int, List<SequencerStep>>,
        /** The patch, changed only by an explicit edit such as ORGANISM iteration. */
        val patch: GlitchPatch,
        /** Runtime-only CC values produced by modulator tracks. Never written into [patch]. */
        val ccValues: List<ModulatedCc> = emptyList()
    )

    /**
     * One control value printed by the composition graph for the current generation.
     *
     * The slider id resolves the physical channel and CC number at the output boundary.
     * Keeping that device detail out of this engine preserves the same graph for external,
     * internal and BOTH routing, while keeping the value out of [GlitchPatch] prevents an
     * autonomous performance from dirtying or gradually saturating the saved project.
     */
    data class ModulatedCc(
        val trackIndex: Int,
        val sliderId: Int,
        val value: Int
    )

    /**
     * Run every composition-enabled track in dependency order.
     *
     * @param generations how far each track index has already travelled, by track index.
     *   Absent means zero, so every existing caller keeps printing the opening of the
     *   seed's universe and nothing moves under it. Playback supplies real values as
     *   tracks loop, which is what makes composition tracks evolve rather than repeat.
     */
    fun generate(
        patch: GlitchPatch,
        generations: Map<Int, Int> = emptyMap(),
        previous: Map<Int, List<SequencerStep>> = emptyMap()
    ): CompositionResult {
        val order = resolveGenerationOrder(patch.tracks)
            ?: return CompositionResult(emptyMap(), patch) // cycle detected

        if (order.isEmpty()) return CompositionResult(emptyMap(), patch)

        val trackSteps = mutableMapOf<Int, List<SequencerStep>>()

        // First pass: collect existing steps for tracks without engines
        for (i in patch.tracks.indices) {
            trackSteps[i] = patch.tracks[i].steps.take(patch.tracks[i].stepCount)
        }

        val output = mutableMapOf<Int, List<SequencerStep>>()

        // Generate in order
        for (idx in order) {
            val track = patch.tracks[idx]
            val config = track.compositionConfig
            val sourceIdx = config.sourceTrackIndex

            // FREEZE holds the bar itself, not the counter that produces it.
            //
            // Stopping the counter is enough for an anchor, which is a pure function of
            // its seed and generation — but Ghost and Counterpoint take no generation at
            // all. They derive from their source, so a frozen listener went on moving
            // every time its anchor did, and FREEZE was a control that did nothing on two
            // of the five engines. Carrying the printed bar forward is what makes the
            // word mean the same thing everywhere.
            //
            // A frozen track with nothing to carry still generates: it has to have a bar
            // before it can hold one.
            val held = if (config.freeze) previous[idx] else null
            if (held != null) {
                output[idx] = held
                // Downstream listeners derive from what this is actually playing, so a
                // held track must present its held bar rather than the one it would print.
                trackSteps[idx] = held.take(track.stepCount)
                continue
            }

            // Get source steps if this track listens to another
            val sourceSteps = if (sourceIdx in patch.tracks.indices) {
                trackSteps[sourceIdx]
            } else null

            // Use per-track seed derived from master seed + track index
            val trackSeed = patch.compositionSeed + idx * 7919L

            val generated = generateForTrack(
                track = track,
                sourceSteps = sourceSteps,
                seed = trackSeed,
                scaleConfig = patch.scaleConfig,
                generation = generations[idx] ?: 0
            ) ?: continue

            val pitched = generated

            // Apply dynamics post-processing
            val dynamicsApplied = applyDynamics(pitched, config.dynamics, trackSeed)

            // Merge over the user overlay. `track.steps` is no longer where generated
            // notes live, but it is still where the user's own per-step work lives —
            // p-locks, conditions, probability, retrig and micro-timing are theirs and
            // survive every generation.
            val currentSteps = track.steps.toMutableList()
            for (i in dynamicsApplied.indices) {
                if (i < currentSteps.size) {
                    currentSteps[i] = dynamicsApplied[i].copy(
                        motionLock = currentSteps[i].motionLock,
                        condition = currentSteps[i].condition,
                        probability = currentSteps[i].probability,
                        retrigCount = currentSteps[i].retrigCount,
                        retrigDecay = currentSteps[i].retrigDecay,
                        retrigPitch = currentSteps[i].retrigPitch,
                        slide = currentSteps[i].slide,
                        microTiming = currentSteps[i].microTiming
                    )
                }
            }

            output[idx] = currentSteps
            trackSteps[idx] = dynamicsApplied
        }

        // Second pass: apply modulator routing. Parameter modulation rewrites only this
        // generation's output; CC modulation leaves as a runtime control frame.
        val tracks = patch.tracks.toMutableList()
        val ccValues = applyModulators(
            tracks, output, patch.compositionSeed, patch.scaleConfig, generations
        )

        return CompositionResult(output, patch, ccValues)
    }

    /**
     * [generate], with the pattern output imprinted back into the tracks.
     *
     * For callers that genuinely want a patch holding the pattern — capturing a clip,
     * taking a snapshot, a test asserting on what an engine printed. Playback does not
     * use this: it reads [CompositionResult.steps] directly, so that an anchor advancing
     * every bar never touches the project.
     */
    fun generateAll(patch: GlitchPatch, generations: Map<Int, Int> = emptyMap()): GlitchPatch {
        val result = generate(patch, generations)
        if (result.steps.isEmpty()) return result.patch

        val tracks = result.patch.tracks.toMutableList()
        for ((idx, steps) in result.steps) {
            if (idx in tracks.indices) tracks[idx] = tracks[idx].copy(steps = steps)
        }
        return result.patch.copy(tracks = tracks)
    }

    /**
     * Apply modulator tracks' attractor output to modify target track parameters.
     * Modulators generate a modulation curve and apply the average value to
     * the target's composition param, then re-generate the target.
     */
    /**
     * @param output the pattern printed by the first pass, read for a target's source and
     *   rewritten in place for a modulated target. Generated steps no longer live on the
     *   tracks, so reaching for `tracks[i].steps` here would read the user's overlay and
     *   modulate a pattern nobody is playing.
     */
    private fun applyModulators(
        tracks: MutableList<Track>,
        output: MutableMap<Int, List<SequencerStep>>,
        seed: Long,
        scaleConfig: ScaleConfig,
        generations: Map<Int, Int>
    ): List<ModulatedCc> {
        // Last route wins when several modulators deliberately address the same control.
        // A map makes that rule explicit and gives the runtime one value per destination.
        val ccValues = linkedMapOf<Pair<Int, Int>, ModulatedCc>()
        val modulators = tracks.indices.filter {
            tracks[it].compositionConfig.role == TrackRole.MODULATOR &&
            tracks[it].compositionConfig.engine == CompositionEngineType.ATTRACTOR
        }

        for (modIdx in modulators) {
            val modTrack = tracks[modIdx]
            val routing = modTrack.compositionConfig.modulatorRouting
            val targetIdx = routing.targetTrackIndex
            if (targetIdx < 0 || targetIdx >= tracks.size) continue

            val targetTrack = tracks[targetIdx]
            if (targetTrack.compositionConfig.engine == CompositionEngineType.NONE) continue

            // Generate modulation values from attractor
            val modSeed = seed + modIdx * 7919L
            val modValues = AttractorEngine.generateModulationValues(
                seed = modSeed,
                stepCount = targetTrack.stepCount,
                params = modTrack.compositionConfig.attractorParams,
                generation = generations[modIdx] ?: 0
            )

            // Compute average modulation value (Y-axis)
            val avgMod = if (modValues.isNotEmpty()) {
                modValues.map { it.first }.average().toFloat()
            } else 0.5f

            // Scale by depth
            val modAmount = avgMod * routing.depth

            // Apply modulation to target track's params
            val targetConfig = targetTrack.compositionConfig
            val modifiedConfig = when (routing.targetParam) {
                ModulatorTarget.MUTATION -> targetConfig.copy(
                    turingParams = targetConfig.turingParams.copy(
                        mutateProbability = (targetConfig.turingParams.mutateProbability + modAmount * 0.5f).coerceIn(0f, 1f)
                    )
                )
                ModulatorTarget.DENSITY -> targetConfig.copy(
                    turingParams = targetConfig.turingParams.copy(
                        density = (targetConfig.turingParams.density + (modAmount - 0.5f) * 0.6f).coerceIn(0f, 1f)
                    )
                )
                ModulatorTarget.SPEED -> targetConfig.copy(
                    ghostParams = targetConfig.ghostParams.copy(
                        speedMultiplier = (targetConfig.ghostParams.speedMultiplier + (modAmount - 0.5f) * 1f).coerceIn(0.25f, 4f)
                    )
                )
                ModulatorTarget.HOCKETING -> targetConfig.copy(
                    counterpointParams = targetConfig.counterpointParams.copy(
                        hocketing = (targetConfig.counterpointParams.hocketing + modAmount * 0.5f).coerceIn(0f, 1f)
                    )
                )
                ModulatorTarget.REPULSION -> targetConfig.copy(
                    counterpointParams = targetConfig.counterpointParams.copy(
                        repulsion = (targetConfig.counterpointParams.repulsion + (modAmount * 6).toInt()).coerceIn(0, 12)
                    )
                )
                ModulatorTarget.GENERIC_CC -> {
                    // A control frame, not a project edit. Adding to the saved slider on
                    // every bar made an unattended set dirty itself and eventually pin the
                    // value to 0 or 127. The base remains where the user put it; depth moves
                    // symmetrically around that base for this generation only.
                    val sliderId = routing.targetCCSliderId
                    val slider = targetTrack.genericConfig.ccSliders.find { it.id == sliderId }
                    if (slider != null) {
                        val newValue = (
                            slider.value + ((avgMod - 0.5f) * routing.depth * 127).toInt()
                        ).coerceIn(0, 127)
                        ccValues[targetIdx to sliderId] = ModulatedCc(
                            trackIndex = targetIdx,
                            sliderId = sliderId,
                            value = newValue
                        )
                    }
                    continue // Skip re-generation for CC targeting
                }
            }

            // Re-generate the target track with modified params
            val modifiedTarget = targetTrack.copy(compositionConfig = modifiedConfig)
            val sourceIdx = modifiedConfig.sourceTrackIndex
            val sourceSteps = if (sourceIdx in tracks.indices) {
                (output[sourceIdx] ?: tracks[sourceIdx].steps).take(tracks[sourceIdx].stepCount)
            } else null

            val targetSeed = seed + targetIdx * 7919L
            val regenSteps = generateForTrack(
                modifiedTarget,
                sourceSteps,
                targetSeed,
                scaleConfig,
                generation = generations[targetIdx] ?: 0
            )

            if (regenSteps != null) {
                // Apply per-step modulation from attractor values
                val modulatedSteps = regenSteps.mapIndexed { i, step ->
                    if (!step.isActive || i >= modValues.size) step
                    else {
                        val (yVal, zVal) = modValues[i]
                        val perStepMod = yVal * routing.depth
                        // Modulate velocity per-step using Z-axis
                        val velMod = ((zVal - 0.5f) * routing.depth * 40).toInt()
                        val newVel = (step.velocity + velMod).coerceIn(1, 127)
                        // Modulate gate length per-step using Y-axis
                        val gateMod = (perStepMod - 0.5f) * 0.4f
                        val newGate = (step.gateLength + gateMod).coerceIn(0.1f, 1.0f)
                        step.withVelocity(newVel).withGate(newGate)
                    }
                }
                // Re-read what this target already carries — a previous modulator in this
                // same pass may have rewritten it — and keep the user's overlay on top.
                val currentSteps = (output[targetIdx] ?: tracks[targetIdx].steps).toMutableList()
                for (i in modulatedSteps.indices) {
                    if (i < currentSteps.size) {
                        currentSteps[i] = modulatedSteps[i].copy(
                            motionLock = currentSteps[i].motionLock,
                            condition = currentSteps[i].condition,
                            probability = currentSteps[i].probability,
                            retrigCount = currentSteps[i].retrigCount,
                            retrigDecay = currentSteps[i].retrigDecay,
                            retrigPitch = currentSteps[i].retrigPitch,
                            slide = currentSteps[i].slide,
                            microTiming = currentSteps[i].microTiming
                        )
                    }
                }
                output[targetIdx] = currentSteps
            }
        }

        return ccValues.values.toList()
    }

    /**
     * Iterate (mutate) all composition-enabled tracks slightly.
     * Each call drifts patterns further from their original state.
     */
    /**
     * Apply velocity/gate dynamics post-processing to generated steps.
     */
    private fun applyDynamics(
        steps: List<SequencerStep>,
        dynamics: DynamicsParams,
        seed: Long
    ): List<SequencerStep> {
        val rng = kotlin.random.Random(seed + 31337)
        var activeCount = 0
        return steps.map { step ->
            if (!step.isActive) return@map step

            activeCount++

            // Remap velocity to user range
            val baseVel = dynamics.velocityMin +
                ((step.velocity - 60).toFloat() / 67f * (dynamics.velocityMax - dynamics.velocityMin)).toInt()
            var vel = baseVel.coerceIn(dynamics.velocityMin, dynamics.velocityMax)

            // Apply humanization (random deviation)
            if (dynamics.velocityHumanize > 0f) {
                val maxDev = (dynamics.velocityHumanize * 30).toInt()
                vel += rng.nextInt(-maxDev, maxDev + 1)
                vel = vel.coerceIn(dynamics.velocityMin, dynamics.velocityMax)
            }

            // Apply accent pattern
            if (dynamics.accentEvery > 0 && activeCount % dynamics.accentEvery == 0) {
                vel = (vel + 20).coerceAtMost(127)
            }

            // Apply gate variation
            var gate = step.gateLength
            if (dynamics.gateVariation > 0f) {
                val maxGateDev = dynamics.gateVariation * 0.4f
                gate += (rng.nextFloat() - 0.5f) * maxGateDev * 2f
                gate = gate.coerceIn(0.1f, 1.0f)
            }

            step.withVelocity(vel).withGate(gate)
        }
    }

    /**
     * @param generations how far each track has already travelled, as in [generateAll].
     *   ORGANISM and continuation are different musical ideas — one jumps the seed to a
     *   neighbouring universe, the other carries the same process forward — and they
     *   compose. Dropping the map here, which is what this did, made switching ORGANISM
     *   on silently reset every anchor to the top of its seed and start it looping again.
     */
    fun iterate(
        patch: GlitchPatch,
        iterationCount: Int,
        drift: Float = 0.5f,
        generations: Map<Int, Int> = emptyMap(),
        previous: Map<Int, List<SequencerStep>> = emptyMap()
    ): CompositionResult {
        val order = resolveGenerationOrder(patch.tracks)
            ?: return CompositionResult(emptyMap(), patch)

        if (order.isEmpty()) return CompositionResult(emptyMap(), patch)

        // The project's drift is validated; a caller's is held to the same range here, since a
        // NaN would carry into every perturbed setting and from there into a gate that cannot round.
        val drift = if (drift.isFinite()) drift.coerceIn(0f, 1f) else 0.5f

        // Scale seed offset by drift: low drift = tiny change, high drift = large jump
        val seedOffset = (iterationCount * (1 + drift * 500).toLong()).coerceAtLeast(1)
        var iteratedPatch = patch.copy(
            compositionSeed = patch.compositionSeed + seedOffset
        )

        // At high drift (>0.5), also perturb per-track engine params slightly
        if (drift > 0.5f) {
            val perturbAmount = (drift - 0.5f) * 2f // 0.0-1.0 in the high range
            val rng = kotlin.random.Random(patch.compositionSeed + iterationCount)
            val perturbedTracks = iteratedPatch.tracks.toMutableList()
            for (idx in order) {
                val track = perturbedTracks[idx]
                val config = track.compositionConfig
                if (config.engine == CompositionEngineType.NONE) continue
                val perturbedConfig = config.copy(
                    turingParams = config.turingParams.copy(
                        density = (config.turingParams.density + (rng.nextFloat() - 0.5f) * perturbAmount * 0.3f).coerceIn(0f, 1f),
                        mutateProbability = (config.turingParams.mutateProbability + (rng.nextFloat() - 0.5f) * perturbAmount * 0.2f).coerceIn(0f, 1f)
                    ),
                    attractorParams = config.attractorParams.copy(
                        chaos = (config.attractorParams.chaos + (rng.nextFloat() - 0.5f) * perturbAmount * 0.2f).coerceIn(0f, 1f)
                    )
                )
                perturbedTracks[idx] = track.copy(compositionConfig = perturbedConfig)
            }
            iteratedPatch = iteratedPatch.copy(tracks = perturbedTracks)
        }

        // The seed jump and the perturbed parameters are genuine changes to the project
        // and stay in the returned patch. Only the pattern they produce is playback state.
        return generate(iteratedPatch, generations, previous)
    }

    /** [iterate], with the pattern imprinted back into the tracks. See [generateAll]. */
    fun iterateAll(
        patch: GlitchPatch,
        iterationCount: Int,
        drift: Float = 0.5f,
        generations: Map<Int, Int> = emptyMap()
    ): GlitchPatch {
        val result = iterate(patch, iterationCount, drift, generations)
        if (result.steps.isEmpty()) return result.patch

        val tracks = result.patch.tracks.toMutableList()
        for ((idx, steps) in result.steps) {
            if (idx in tracks.indices) tracks[idx] = tracks[idx].copy(steps = steps)
        }
        return result.patch.copy(tracks = tracks)
    }
}
