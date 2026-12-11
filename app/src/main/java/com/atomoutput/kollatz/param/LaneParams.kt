package com.atomoutput.kollatz.param

import com.atomoutput.kollatz.data.ClockDivision
import com.atomoutput.kollatz.data.GlitchPatch
import com.atomoutput.kollatz.data.LaneStep
import com.atomoutput.kollatz.data.ModTarget
import com.atomoutput.kollatz.data.PlayDirection
import com.atomoutput.kollatz.data.Track

/**
 * A track's modulation lanes, up to four, each sequencing one parameter at its own length and
 * rate: the pattern › lanes page. A lane's values are drawn on the ring, which shows the lane
 * chosen on this page as its outer layer.
 */
object LaneParams {

    /**
     * What a lane on [track] can be pointed at, with the names the old lane rows used: the
     * track's own CC sliders and the note's velocity; then, where the rig sends the track to the
     * internal voice, the voice's settings that would be heard ([Rig.voiceChoices]).
     */
    fun targets(patch: GlitchPatch, track: Track): List<Pair<ModTarget, String>> =
        track.genericConfig.ccSliders.map { ModTarget.GenericCC(it.id) to it.label } +
            (ModTarget.Param.TRIGGER_VELOCITY to ModTarget.Param.TRIGGER_VELOCITY.label) +
            Rig.voiceChoices(patch, track).map { (param, name) -> ModTarget.Voice(param) to name }

    /** [targets], with the lane's current one kept even if it is no longer offered (a slider since removed). */
    private fun choices(patch: GlitchPatch, track: Track, current: ModTarget, name: String): List<Pair<ModTarget, String>> {
        val offered = targets(patch, track)
        return if (offered.any { it.first.wireName == current.wireName }) offered else offered + (current to name)
    }

    /** Where [target] is among lane [lane]'s choices on [track]: the value [TARGET] takes to point it there, or null if it is not offered. */
    fun indexOf(patch: GlitchPatch, track: Track, lane: Int, target: ModTarget): Int? {
        val l = track.modulationLanes.getOrNull(lane) ?: return null
        return choices(patch, track, l.targetParam, l.targetDisplayName).indexOfFirst { it.first.wireName == target.wireName }.takeIf { it >= 0 }
    }

    val TARGET = laneParam("lane.target", "target", Domain.Choice(listOf("—")),
        domainOf = { p, a ->
            val track = p.tracks.getOrNull(a.track) ?: return@laneParam null
            val lane = track.modulationLanes.getOrNull(a.index) ?: return@laneParam null
            Domain.Choice(choices(p, track, lane.targetParam, lane.targetDisplayName).map { it.second.lowercase() })
        },
        read = { p, t, lane ->
            choices(p, t, lane.targetParam, lane.targetDisplayName).indexOfFirst { it.first.wireName == lane.targetParam.wireName }.toFloat()
        },
        write = { p, t, lane, v ->
            val (target, name) = choices(p, t, lane.targetParam, lane.targetDisplayName)[v.toInt()]
            if (target.wireName == lane.targetParam.wireName) lane else lane.copy(targetParam = target, targetDisplayName = name)
        })

    /** Its own length; growing it adds neutral steps, as the lane rows did. */
    val LENGTH = laneParam("lane.length", "length", Domain.Whole(1, 64, 8),
        read = { _, _, l -> l.stepCount.toFloat() },
        write = { _, _, l, v ->
            val n = v.toInt()
            l.copy(stepCount = n, steps = if (l.steps.size >= n) l.steps else l.steps + List(n - l.steps.size) { LaneStep() })
        })

    val RATE = laneParam("lane.division", "rate",
        Domain.Choice(ClockDivision.entries.map { it.label }, ClockDivision.SIXTEENTH.ordinal),
        read = { _, _, l -> l.clockDivision.ordinal.toFloat() },
        write = { _, _, l, v -> l.copy(clockDivision = ClockDivision.entries[v.toInt()]) })

    val DIRECTION = laneParam("lane.direction", "direction", Domain.Choice(PlayDirection.entries.map { it.name.lowercase() }),
        read = { _, _, l -> l.direction.ordinal.toFloat() },
        write = { _, _, l, v -> l.copy(direction = PlayDirection.entries[v.toInt()]) })

    val MUTE = laneParam("lane.mute", "mute", onOff(),
        read = { _, _, l -> if (l.isMuted) 1f else 0f }, write = { _, _, l, v -> l.copy(isMuted = v >= 1f) })

    val ON = laneParam("lane.on", "plays", onOff(1),
        read = { _, _, l -> if (l.isActive) 1f else 0f }, write = { _, _, l, v -> l.copy(isActive = v >= 1f) })

    val all: List<ParamSpec> = listOf(TARGET, LENGTH, RATE, DIRECTION, MUTE, ON)
}

/**
 * A track's trigger lanes, one of each kind: skip, accent, gate and slide; the pattern › trigs
 * page. Their steps are painted on the ring. A lane follows the track's playhead unless "follow"
 * is off, when it moves at its own rate and in its own direction; its length repeats it against
 * the track either way.
 */
object TrigParams {

    val FOLLOW = trigParam("trig.follow", "follow", onOff(1),
        read = { if (it.isCoupled) 1f else 0f }, write = { l, v -> l.copy(isCoupled = v >= 1f) })

    /** Its own length; growing it adds empty steps. */
    val LENGTH = trigParam("trig.length", "length", Domain.Whole(1, 64, 16),
        read = { it.stepCount.toFloat() },
        write = { l, v ->
            val n = v.toInt()
            l.copy(stepCount = n, steps = if (l.steps.size >= n) l.steps
                else l.steps + List(n - l.steps.size) { com.atomoutput.kollatz.data.TriggerLaneStep() })
        })

    /** Only a lane that does not follow the track has a rate and direction of its own. */
    val RATE = trigParam("trig.division", "rate",
        Domain.Choice(ClockDivision.entries.map { it.label }, ClockDivision.SIXTEENTH.ordinal),
        usedBy = { !it.isCoupled },
        read = { it.clockDivision.ordinal.toFloat() },
        write = { l, v -> l.copy(clockDivision = ClockDivision.entries[v.toInt()]) })

    val DIRECTION = trigParam("trig.direction", "direction", Domain.Choice(PlayDirection.entries.map { it.name.lowercase() }),
        usedBy = { !it.isCoupled },
        read = { it.direction.ordinal.toFloat() },
        write = { l, v -> l.copy(direction = PlayDirection.entries[v.toInt()]) })

    val all: List<ParamSpec> = listOf(FOLLOW, LENGTH, RATE, DIRECTION)
}
