package com.atomoutput.kollatz.logic

import com.atomoutput.kollatz.data.CompositionConfig
import com.atomoutput.kollatz.data.CompositionEngineType

/**
 * What a track does when it reaches the end of its pattern.
 *
 * Extracted from the tick loop because the decision is the whole bug. An engine track
 * used to reach [OnLoop.CONTINUE_ENGINE] only through the per-track GEN toggle, which is
 * off by default, fires once every `generativeBars` loops, and is skipped entirely while
 * master generative is on. In every default configuration nothing advanced an anchor, so
 * it printed one bar and playback looped it forever — the engine's own parameters only
 * ever chose *which* frozen bar you got.
 *
 * The counters stay in the view model, which owns them. This answers only which of the
 * three things happens, which is the part worth pinning down in a test.
 */
object CompositionAdvance {

    enum class OnLoop {
        /** Carry the engine's process forward one pattern. */
        CONTINUE_ENGINE,

        /** Re-roll an ordinary track's steps, subject to its bar counter. */
        RANDOMIZE,

        /** Play the same pattern again. */
        NOTHING
    }

    /**
     * @param isGenerative the track's own GEN toggle
     * @param masterGenerative the app-wide generative switch
     *
     * Neither of those reaches an engine track any more, and that is the fix rather than
     * an oversight: an anchor continues because continuing is what it is. FREEZE is the
     * only thing that holds one still.
     */
    fun onLoop(
        config: CompositionConfig,
        isGenerative: Boolean,
        masterGenerative: Boolean
    ): OnLoop = when {
        config.engine != CompositionEngineType.NONE ->
            if (config.freeze) OnLoop.NOTHING else OnLoop.CONTINUE_ENGINE

        // Master generative re-rolls the whole patch on its own schedule, so a per-track
        // re-roll underneath it would fight it. Unchanged.
        isGenerative && !masterGenerative -> OnLoop.RANDOMIZE

        else -> OnLoop.NOTHING
    }
}
