package com.atomoutput.kollatz.viewmodel

import com.atomoutput.kollatz.data.GlitchPatch
import com.atomoutput.kollatz.param.ParamAddress
import com.atomoutput.kollatz.param.Params

/**
 * What the readout says after undo or redo: the action, then what it took back or put back.
 *
 * Undo used to say "Undo" for three seconds and nothing about what moved, so after taking back a
 * drag the readout went on naming the control at its old value as if nothing had happened. An edit
 * through the parameter layer is recorded with its address, so it can be named exactly and read at
 * its value now (`undo · decay 60 %`). Every other edit is named by the first thing that differs
 * between the two projects, in the frame's own words (`undo · track 03 steps`).
 */
internal object UndoNames {

    fun message(action: String, tag: Any?, replaced: GlitchPatch, restored: GlitchPatch): String =
        listOfNotNull(action, what(tag, replaced, restored)).joinToString(" · ")

    /** What moved: the tagged parameter at its restored value, a word it was tagged with, or the first difference. */
    fun what(tag: Any?, replaced: GlitchPatch, restored: GlitchPatch): String? {
        if (tag is ParamAddress) Params[tag.id]?.let { spec -> return spec.describe(restored, tag) }
        if (tag is String) return tag
        return changed(replaced, restored)
    }

    /**
     * The first thing that differs between [a] and [b], or null if nothing a page shows does. Tracks
     * before the project's other parts, because most edits are a track's; within a track, its steps
     * before its settings.
     */
    fun changed(a: GlitchPatch, b: GlitchPatch): String? {
        if (a.tracks.size != b.tracks.size) return "tracks"
        if (a.bpm != b.bpm || a.masterSwing != b.masterSwing) return "tempo"
        val i = a.tracks.indices.firstOrNull { a.tracks[it] != b.tracks[it] }
        if (i != null) {
            val x = a.tracks[i]
            val y = b.tracks[i]
            val part = when {
                x.steps != y.steps || x.stepCount != y.stepCount -> "steps"
                x.modulationLanes != y.modulationLanes -> "lanes"
                x.triggerLanes != y.triggerLanes -> "trigs"
                x.headsConfig != y.headsConfig -> "heads"
                x.genericConfig != y.genericConfig || x.genericLfos != y.genericLfos -> "midi"
                x.compositionConfig != y.compositionConfig || x.euclidean != y.euclidean ||
                    x.logic != y.logic || x.acidPattern != y.acidPattern -> "notes"
                else -> "loop"
            }
            return String.format(java.util.Locale.ROOT, "track %02d %s", i + 1, part)
        }
        if (a.internalParts != b.internalParts) return "sound"
        if (a.clipScenes != b.clipScenes) return "scenes"
        if (a.conditionalRules != b.conditionalRules) return "rules"
        if (a.vectorPad != b.vectorPad) return "xy"
        return null
    }
}
