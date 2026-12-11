package com.atomoutput.kollatz.logic

import com.atomoutput.kollatz.data.CompositionEngineType
import com.atomoutput.kollatz.data.Track

/**
 * Where a track's notes come from.
 *
 * In the project these are four independent switches — Euclidean, Logic, Acid and a
 * composition engine — that the view model keeps mutually exclusive. The sequencer showed
 * them as four toggles, which invited the question of what two at once would do. They are one
 * choice, so they are shown as one.
 *
 * Heads is not here: it adds playheads over whatever the source wrote, and combines with any
 * of them except Logic.
 */
enum class PatternSource(val label: String) {
    MANUAL("Manual"),
    EUCLID("Euclid"),
    LOGIC("Logic"),
    ACID("Acid"),
    ENGINE("Engine");

    companion object {
        fun of(track: Track): PatternSource = when {
            track.compositionConfig.engine != CompositionEngineType.NONE -> ENGINE
            track.euclidean.enabled -> EUCLID
            track.logic.enabled -> LOGIC
            track.genericConfig.acidEnabled -> ACID
            else -> MANUAL
        }
    }
}
