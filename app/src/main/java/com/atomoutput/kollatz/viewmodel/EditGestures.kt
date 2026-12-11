package com.atomoutput.kollatz.viewmodel

import com.atomoutput.kollatz.param.ParamAddress
import com.atomoutput.kollatz.param.ParamScope

/**
 * Which gesture a step or note edit belongs to, for [com.atomoutput.kollatz.data.ProjectStore.editCoalesced].
 *
 * A fader sends an edit for every frame it moves, and the design's rule is one gesture, one
 * undo entry. Consecutive edits with an equal key coalesce, so the key has to name exactly
 * what one gesture touches: the control's [field], the track, and every step or note it
 * edits at once. Leave out the field and dragging velocity then chance is one entry; key a
 * selection per step and a drag across it records an entry per step per frame.
 */
internal fun stepGesture(field: String, trackIdx: Int, stepIdxs: Collection<Int>): Any =
    listOf(field, trackIdx, stepIdxs.toSet())

/**
 * [stepGesture] for a write through the parameter layer: the parameter, and only the parts
 * of its address its [scope] reads, so two writes of a project-wide value from different
 * tracks' pages are still one gesture.
 */
internal fun paramGesture(scope: ParamScope, address: ParamAddress): Any = when (scope) {
    ParamScope.PATCH, ParamScope.SESSION -> listOf("param", address.id.key)
    ParamScope.TRACK -> listOf("param", address.id.key, address.track)
    ParamScope.STEP -> listOf("param", address.id.key, address.track, setOf(address.step))
    ParamScope.HEAD, ParamScope.LANE, ParamScope.TRIG, ParamScope.LFO, ParamScope.SLIDER -> listOf("param", address.id.key, address.track, address.index)
    ParamScope.CHANNEL, ParamScope.RULE, ParamScope.MAPPING -> listOf("param", address.id.key, address.index)
    ParamScope.NOTE -> listOf("param", address.id.key, address.track, address.step, address.index)
}
