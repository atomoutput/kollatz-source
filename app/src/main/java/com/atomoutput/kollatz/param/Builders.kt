package com.atomoutput.kollatz.param

import com.atomoutput.kollatz.data.CompositionEngineType
import com.atomoutput.kollatz.data.GlitchPatch
import com.atomoutput.kollatz.data.SequencerStep
import com.atomoutput.kollatz.data.Track

/** How every catalogue builds its parameters, so each one reads and writes the same way. */

internal fun onOff(initial: Int = 0) = Domain.Choice(listOf("off", "on"), initial)

internal fun patchParam(
    key: String, name: String, domain: Domain, unit: String = "",
    read: (GlitchPatch) -> Float,
    write: (GlitchPatch, Float) -> GlitchPatch
) = ParamSpec(ParamId(key), name, ParamScope.PATCH, domain, unit,
    read = { p, _ -> read(p) },
    write = { p, _, v -> write(p, v).sameIfEqual(p) })

internal fun trackParam(
    key: String, name: String, domain: Domain, unit: String = "",
    read: (Track) -> Float?,
    write: (Track, Float) -> Track
) = ParamSpec(ParamId(key), name, ParamScope.TRACK, domain, unit,
    read = { p, a -> p.tracks.getOrNull(a.track)?.let(read) },
    write = { p, a, v -> p.withTrack(a.track) { write(it, v) } })

/**
 * A track parameter whose write needs the whole project: another track, or an editor that
 * works on the patch (the composition editor checks for cycles between tracks).
 */
internal fun projectTrackParam(
    key: String, name: String, domain: Domain, unit: String = "",
    read: (Track) -> Float,
    write: (GlitchPatch, Int, Float) -> GlitchPatch
) = ParamSpec(ParamId(key), name, ParamScope.TRACK, domain, unit,
    read = { p, a -> p.tracks.getOrNull(a.track)?.let(read) },
    write = { p, a, v -> if (a.track !in p.tracks.indices) p else write(p, a.track, v).sameIfEqual(p) })

/** A track parameter the view model changes itself: see [ParamSpec.command]. */
internal fun commandParam(key: String, name: String, domain: Domain, read: (Track) -> Float) =
    ParamSpec(ParamId(key), name, ParamScope.TRACK, domain, command = true,
        read = { p, a -> p.tracks.getOrNull(a.track)?.let(read) },
        write = { p, _, _ -> p })

/**
 * @param engineLocked refuse the write on a track a composition engine is writing, as the
 *   view model's note edits do; the step's chance, timing, retrig and condition sit on top
 *   of what the engine writes, and stay editable.
 */
internal fun stepParam(
    key: String, name: String, domain: Domain, unit: String = "",
    engineLocked: Boolean = false,
    read: (SequencerStep) -> Float,
    write: (SequencerStep, Float) -> SequencerStep
) = ParamSpec(ParamId(key), name, ParamScope.STEP, domain, unit,
    read = { p, a -> p.tracks.getOrNull(a.track)?.steps?.getOrNull(a.step)?.let(read) },
    write = { p, a, v ->
        val s = a.step
        p.withTrack(a.track) { track ->
            val step = track.steps.getOrNull(s)
            if (step == null || (engineLocked && track.compositionConfig.engine != CompositionEngineType.NONE)) {
                track
            } else {
                track.copy(steps = track.steps.toMutableList().also { it[s] = write(step, v) })
            }
        }
    })

/** [this] with the track at [index] transformed; the same instance if nothing changed. */
internal fun GlitchPatch.withTrack(index: Int, transform: (Track) -> Track): GlitchPatch {
    val old = tracks.getOrNull(index) ?: return this
    val new = transform(old)
    return if (new == old) this else copy(tracks = tracks.toMutableList().also { it[index] = new })
}

internal fun GlitchPatch.sameIfEqual(before: GlitchPatch): GlitchPatch = if (this == before) before else this

/**
 * One playhead's setting. Head 1 is the track's own playhead, which plays from the track rather
 * than from a [com.atomoutput.kollatz.data.PlayheadConfig]: where [mainRead] is given, head 1
 * reads and writes the track through it (its rate is the track's rate); where it is not, the
 * setting is absent for head 1, which has no octave or delay of its own. Entry 0 of the playhead
 * list used to stand in, so head 1's knobs moved and changed nothing.
 */
internal fun headParam(
    key: String, name: String, domain: Domain, unit: String = "",
    mainRead: ((Track) -> Float?)? = null,
    mainWrite: ((Track, Float) -> Track)? = null,
    read: (com.atomoutput.kollatz.data.PlayheadConfig) -> Float,
    write: (com.atomoutput.kollatz.data.PlayheadConfig, Float) -> com.atomoutput.kollatz.data.PlayheadConfig
) = ParamSpec(ParamId(key), name, ParamScope.HEAD, domain, unit,
    // Absent while heads mode is off, since no head but the track's own plays: the page reads as
    // what it does, as trigs' rate does while a lane follows its track.
    read = { p, a ->
        val track = p.tracks.getOrNull(a.track)
        val heads = track?.headsConfig?.takeIf { it.enabled }
        when {
            heads == null -> null
            a.index == 0 -> mainRead?.invoke(track)
            else -> heads.playheads.getOrNull(a.index)?.let(read)
        }
    },
    write = { p, a, v ->
        if (a.index == 0) {
            if (mainWrite == null) p else p.withTrack(a.track) { mainWrite(it, v) }
        } else p.withTrack(a.track) { track ->
            val heads = track.headsConfig.playheads
            val head = heads.getOrNull(a.index) ?: return@withTrack track
            track.copy(headsConfig = track.headsConfig.copy(playheads = heads.toMutableList().also { it[a.index] = write(head, v) }))
        }
    })

/** One modulation lane's setting; the address's index is the lane's place in the track's list. */
internal fun laneParam(
    key: String, name: String, domain: Domain, unit: String = "",
    domainOf: ((GlitchPatch, ParamAddress) -> Domain?)? = null,
    read: (GlitchPatch, Track, com.atomoutput.kollatz.data.ModulationLane) -> Float,
    write: (GlitchPatch, Track, com.atomoutput.kollatz.data.ModulationLane, Float) -> com.atomoutput.kollatz.data.ModulationLane
) = ParamSpec(ParamId(key), name, ParamScope.LANE, domain, unit, domainOf = domainOf,
    read = { p, a ->
        val track = p.tracks.getOrNull(a.track)
        track?.modulationLanes?.getOrNull(a.index)?.let { read(p, track, it) }
    },
    write = { p, a, v ->
        p.withTrack(a.track) { track ->
            val lane = track.modulationLanes.getOrNull(a.index) ?: return@withTrack track
            track.copy(modulationLanes = track.modulationLanes.toMutableList().also { it[a.index] = write(p, track, lane, v) })
        }
    })

/**
 * One trigger lane's setting; the address's index is the lane's kind. Absent where the track has
 * no lane of that kind, and where [usedBy] says the lane does not use the setting.
 */
internal fun trigParam(
    key: String, name: String, domain: Domain,
    usedBy: (com.atomoutput.kollatz.data.TriggerLane) -> Boolean = { true },
    read: (com.atomoutput.kollatz.data.TriggerLane) -> Float,
    write: (com.atomoutput.kollatz.data.TriggerLane, Float) -> com.atomoutput.kollatz.data.TriggerLane
) = ParamSpec(ParamId(key), name, ParamScope.TRIG, domain,
    read = { p, a ->
        val type = com.atomoutput.kollatz.data.TriggerLaneType.entries.getOrNull(a.index)
        type?.let { t -> p.tracks.getOrNull(a.track)?.triggerLanes?.firstOrNull { it.type == t } }?.takeIf(usedBy)?.let(read)
    },
    write = { p, a, v ->
        val type = com.atomoutput.kollatz.data.TriggerLaneType.entries.getOrNull(a.index)
        if (type == null) p else p.withTrack(a.track) { track ->
            track.copy(triggerLanes = track.triggerLanes.map { if (it.type == type && usedBy(it)) write(it, v) else it })
        }
    })

/**
 * A setting that is not part of the project but of the session, such as what breeding mutates.
 * The catalogue names it so the frame can draw it like any other; the view model holds the value
 * and carries out the change, so its own read and write are empty.
 */
internal fun sessionParam(key: String, name: String, domain: Domain, unit: String = "") =
    ParamSpec(ParamId(key), name, ParamScope.SESSION, domain, unit, command = true,
        read = { _, _ -> null }, write = { p, _, _ -> p })

/** Track numbers as the frame writes them, for a choice of track. */
internal fun trackChoices(count: Int = 16): List<String> = List(count) { "%02d".format(it + 1) }
