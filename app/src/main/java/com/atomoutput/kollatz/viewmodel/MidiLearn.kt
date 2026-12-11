package com.atomoutput.kollatz.viewmodel

import com.atomoutput.kollatz.data.GlitchPatch
import com.atomoutput.kollatz.data.LearnedControl
import com.atomoutput.kollatz.data.internalChannelForTrack
import com.atomoutput.kollatz.param.Domain
import com.atomoutput.kollatz.param.MidiParams
import com.atomoutput.kollatz.param.ParamAddress
import com.atomoutput.kollatz.param.ParamId
import com.atomoutput.kollatz.param.ParamScope
import com.atomoutput.kollatz.param.ParamSpec

/**
 * What the panel is waiting to learn: hold a control, choose learn, move a knob.
 *
 * @param index the index the mapping keeps (see [MidiLearn.keptIndex]).
 * @param label what the readout calls it while it waits.
 * @param address where it was held, for a control whose number is captured rather than learnt.
 * @param capturesNumber true for a CC slider's controller number: moving a knob on the gear sets the
 *   number the slider sends, rather than mapping the knob to the number (see [MidiLearn.capturesNumber]).
 */
data class LearnTarget(
    val param: ParamId,
    val index: Int,
    val label: String,
    val address: ParamAddress,
    val capturesNumber: Boolean
)

/**
 * MIDI Learn, as plain functions: which parameters can be learnt, where a learnt control lands, and
 * what value a control's position gives. The view model holds the state and the input; this holds
 * the rules, so they are tested without either.
 *
 * A learnt control follows the panel, as a hardware instrument's encoders follow the track in
 * front of them: a knob learnt on the machine page's decay turns the chosen track's decay, and a
 * knob learnt on a step's chance turns the chosen step's. The index is kept only where the track
 * cannot say which: a lane, a head, a slider.
 */
internal object MidiLearn {

    /**
     * Whether [spec] can be learnt. Not the session's breeding settings, which are not the project's
     * and are set where they are used, and not a note, whose address is a pitch held in the roll.
     */
    fun learnable(spec: ParamSpec): Boolean = spec.scope != ParamScope.SESSION && spec.scope != ParamScope.NOTE

    /**
     * A CC slider's controller number is captured, not learnt: moving a control on the gear sets the
     * number the slider sends. That is what learning means for a number that names a control, and the
     * way to find which CC a synth's knob sends without its manual.
     */
    fun capturesNumber(spec: ParamSpec): Boolean = spec.id == MidiParams.SLIDER_CC.id

    /** The index a mapping keeps: what the track alone does not say. 0 for everything that follows the panel. */
    fun keptIndex(scope: ParamScope, address: ParamAddress): Int = when (scope) {
        ParamScope.HEAD, ParamScope.LANE, ParamScope.TRIG, ParamScope.LFO, ParamScope.SLIDER,
        ParamScope.RULE, ParamScope.MAPPING -> address.index
        else -> 0
    }

    /** What a mapping is for: the parameter's key and the index it keeps. One control per target. */
    fun target(spec: ParamSpec, address: ParamAddress): Pair<String, Int> = spec.id.key to keptIndex(spec.scope, address)

    /**
     * Where a learnt control for [spec] lands now: on the [focused] track and its chosen [step], on
     * that track's channel for the internal voice, at the kept [index] for the rest. Null where there
     * is nowhere to land (no step chosen) or the parameter cannot be learnt.
     */
    fun address(spec: ParamSpec, index: Int, patch: GlitchPatch, focused: Int, step: Int): ParamAddress? = when (spec.scope) {
        ParamScope.PATCH -> ParamAddress(spec.id)
        ParamScope.TRACK -> ParamAddress(spec.id, focused)
        ParamScope.STEP -> if (step < 0) null else ParamAddress(spec.id, focused, step)
        ParamScope.CHANNEL -> ParamAddress(spec.id, focused, 0, internalChannelForTrack(focused, patch.tracks))
        ParamScope.HEAD, ParamScope.LANE, ParamScope.TRIG, ParamScope.LFO, ParamScope.SLIDER -> ParamAddress(spec.id, focused, 0, index)
        ParamScope.RULE, ParamScope.MAPPING -> ParamAddress(spec.id, 0, 0, index)
        ParamScope.SESSION, ParamScope.NOTE -> null
    }

    /** The value a control at [value] (0 to 127) gives: its position across the whole range, in the range's own terms. */
    fun valueFor(domain: Domain, value: Int): Float = domain.denormalize(value.coerceIn(0, 127) / 127f)

    /**
     * [learned] with the control on [channel] and [controller] now meaning [target]. Whatever that
     * control meant before, and whichever control [target] had, are forgotten: one control per
     * parameter and one parameter per control, so a knob never moves two things by surprise.
     */
    fun bind(learned: List<LearnedControl>, channel: Int, controller: Int, target: Pair<String, Int>): List<LearnedControl> =
        (learned.filterNot { (it.channel == channel && it.controller == controller) || (it.param to it.index) == target } +
            LearnedControl(channel, controller, target.first, target.second)).takeLast(LearnedControl.MAX)

    /** [learned] without [target]'s control. */
    fun forget(learned: List<LearnedControl>, target: Pair<String, Int>): List<LearnedControl> =
        learned.filterNot { (it.param to it.index) == target }

    /** The mapping for the control on [channel] and [controller], if one was learnt. */
    fun find(learned: List<LearnedControl>, channel: Int, controller: Int): LearnedControl? =
        learned.lastOrNull { it.channel == channel && it.controller == controller }
}
