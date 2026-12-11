package com.atomoutput.kollatz.data

import kotlinx.serialization.Serializable

/**
 * A hardware control learnt for a parameter: MIDI Learn's one mapping.
 *
 * Kept in [DeviceSettings], not the project, because it says which knob on the desk is which: a
 * statement about the rig. Loading somebody's preset must not rewire the user's controller, and
 * their controller must still work on the next project they open.
 *
 * Learnt for a parameter, not for a track: a knob learnt on the machine page's decay turns the
 * decay of whichever track is chosen, as a hardware instrument's encoders edit the track in front of
 * them. [index] is kept only where a parameter needs more than the track to say which (a lane, a
 * head, an LFO, a slider, a rule, an XY mapping); everywhere else it is 0.
 *
 * @param channel the MIDI channel the control sends on, 0 to 15.
 * @param controller its controller number, 0 to 127.
 * @param param the parameter's key, as [com.atomoutput.kollatz.param.ParamId] spells it.
 */
@Serializable
data class LearnedControl(
    val channel: Int,
    val controller: Int,
    val param: String,
    val index: Int = 0
) {
    companion object {
        /** More than any controller has knobs; past it the oldest is forgotten. */
        const val MAX = 128
    }
}

/**
 * [learned] fit to load: each with a channel, controller and parameter that can exist, one per
 * control (the later wins, as a fresh learn would), and at most [LearnedControl.MAX]. The file is
 * on a device the user can reach, so any of that can arrive wrong.
 */
fun boundedLearned(learned: List<LearnedControl>): List<LearnedControl> =
    learned.filter { it.channel in 0..15 && it.controller in 0..127 && it.param.isNotBlank() && it.index in 0..255 }
        .asReversed().distinctBy { it.channel to it.controller }.asReversed()
        .takeLast(LearnedControl.MAX)
