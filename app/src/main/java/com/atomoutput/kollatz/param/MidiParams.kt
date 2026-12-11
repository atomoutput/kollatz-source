package com.atomoutput.kollatz.param

import com.atomoutput.kollatz.data.GenericCCSlider
import com.atomoutput.kollatz.data.GlitchPatch
import com.atomoutput.kollatz.data.LfoState
import com.atomoutput.kollatz.data.LfoWaveform
import com.atomoutput.kollatz.data.Track

/**
 * A track played by external MIDI gear: its CC sliders, its LFOs and its routing. The CC sliders
 * are commands, because setting one sends the CC at once; the LFOs and routing are plain edits.
 */
object MidiParams {

    /** As many as a generic track can have. */
    const val SLIDERS = 16

    private fun slider(n: Int) = ParamSpec(
        ParamId("midi.cc.$n"), "cc ${n + 1}", ParamScope.TRACK, Domain.Whole(0, 127, 64, digits = 3), command = true,
        labelOf = { p, a -> p.tracks.getOrNull(a.track)?.genericConfig?.ccSliders?.getOrNull(n)?.label?.lowercase() },
        read = { p, a -> p.tracks.getOrNull(a.track)?.genericConfig?.ccSliders?.getOrNull(n)?.value?.toFloat() },
        write = { p, _, _ -> p }
    )

    /** Slider *n* of the track's own list, named after it. */
    val CC: List<ParamSpec> = List(SLIDERS, ::slider)

    // ---- LFOs ----------------------------------------------------------------------------

    /**
     * A track's list of LFOs: the address's index is which. Writes are plain edits, as the view
     * model's `updateLfo` makes them. (The fixed `lfo1`/`lfo2` were a Volca part's and are not
     * shown.)
     */
    private fun lfo(
        key: String, name: String, domain: Domain,
        domainOf: ((GlitchPatch, ParamAddress) -> Domain?)? = null,
        read: (Track, LfoState) -> Float,
        write: (Track, LfoState, Float) -> LfoState
    ) = ParamSpec(ParamId(key), name, ParamScope.LFO, domain, domainOf = domainOf,
        read = { p, a -> p.tracks.getOrNull(a.track)?.let { t -> t.genericLfos.getOrNull(a.index)?.let { read(t, it) } } },
        write = { p, a, v ->
            p.withTrack(a.track) { t ->
                val l = t.genericLfos.getOrNull(a.index) ?: return@withTrack t
                val next = write(t, l, v)
                if (next == l) t else t.copy(genericLfos = t.genericLfos.toMutableList().also { it[a.index] = next })
            }
        })

    private val LFO = LfoState()

    val LFO_ON = lfo("lfo.on", "plays", onOff(), read = { _, l -> if (l.enabled) 1f else 0f }, write = { _, l, v -> l.copy(enabled = v >= 1f) })
    val LFO_SHAPE = lfo("lfo.shape", "shape", Domain.Choice(LfoWaveform.entries.map { it.label.lowercase() }),
        read = { _, l -> l.waveform.ordinal.toFloat() }, write = { _, l, v -> l.copy(waveform = LfoWaveform.entries[v.toInt()]) })

    /**
     * What an LFO can move, after "—": the track's own sliders, then, where the rig sends the track
     * to the internal voice, the voice's settings that would be heard ([Rig.voiceChoices]). A voice
     * setting already chosen and no longer offered stays listed, last, so it is not lost.
     */
    private sealed interface LfoAim {
        data class Slider(val id: Int, val name: String) : LfoAim
        data class Voice(val param: Int, val name: String) : LfoAim
    }

    private fun aims(p: GlitchPatch, t: Track, l: LfoState?): List<LfoAim> {
        val offered = t.genericConfig.ccSliders.map { LfoAim.Slider(it.id, it.label) } +
            Rig.voiceChoices(p, t).map { (param, name) -> LfoAim.Voice(param, name) }
        val kept = l?.voiceParam?.takeIf { param -> l.genericCCSliderId == null && offered.none { it is LfoAim.Voice && it.param == param } }
        if (kept == null) return offered
        val part = p.internalParts.forChannel(t.genericConfig.midiChannel and 0x0F)
        return offered + LfoAim.Voice(kept, com.atomoutput.kollatz.data.VoiceTargets.label(part, kept) ?: "voice")
    }

    private fun aimOf(l: LfoState, aims: List<LfoAim>): Int = aims.indexOfFirst {
        when (it) {
            is LfoAim.Slider -> it.id == l.genericCCSliderId
            is LfoAim.Voice -> l.genericCCSliderId == null && it.param == l.voiceParam
        }
    } + 1

    /**
     * Where [target] is among LFO [lfo]'s choices on [track]: the value [LFO_TARGET] takes to point
     * it there (0 is nothing), or null if it is not offered.
     */
    fun lfoIndexOf(patch: GlitchPatch, track: Track, lfo: Int, target: com.atomoutput.kollatz.data.ModTarget): Int? {
        val i = aims(patch, track, track.genericLfos.getOrNull(lfo)).indexOfFirst {
            when (it) {
                is LfoAim.Slider -> target is com.atomoutput.kollatz.data.ModTarget.GenericCC && target.sliderId == it.id
                is LfoAim.Voice -> target is com.atomoutput.kollatz.data.ModTarget.Voice && target.param == it.param
            }
        }
        return if (i < 0) null else i + 1
    }

    /** What LFO [l] is pointed at, as a lane would name it; null when it is pointed at nothing. */
    fun lfoTarget(l: LfoState): com.atomoutput.kollatz.data.ModTarget? = when {
        l.genericCCSliderId != null -> com.atomoutput.kollatz.data.ModTarget.GenericCC(l.genericCCSliderId)
        l.voiceParam != null -> com.atomoutput.kollatz.data.ModTarget.Voice(l.voiceParam)
        else -> null
    }

    val LFO_TARGET = ParamSpec(ParamId("lfo.target"), "target", ParamScope.LFO, Domain.Choice(listOf("—")),
        domainOf = { p, a ->
            val t = p.tracks.getOrNull(a.track) ?: return@ParamSpec null
            val l = t.genericLfos.getOrNull(a.index)
            Domain.Choice(listOf("—") + aims(p, t, l).map {
                when (it) { is LfoAim.Slider -> it.name.lowercase(); is LfoAim.Voice -> it.name.lowercase() }
            })
        },
        read = { p, a ->
            p.tracks.getOrNull(a.track)?.let { t -> t.genericLfos.getOrNull(a.index)?.let { l -> aimOf(l, aims(p, t, l)).toFloat() } }
        },
        write = { p, a, v ->
            p.withTrack(a.track) { t ->
                val l = t.genericLfos.getOrNull(a.index) ?: return@withTrack t
                val next = when (val aim = aims(p, t, l).getOrNull(v.toInt() - 1)) {
                    null -> l.copy(genericCCSliderId = null, voiceParam = null)
                    is LfoAim.Slider -> l.copy(genericCCSliderId = aim.id, voiceParam = null)
                    is LfoAim.Voice -> l.copy(genericCCSliderId = null, voiceParam = aim.param)
                }
                if (next == l) t else t.copy(genericLfos = t.genericLfos.toMutableList().also { it[a.index] = next })
            }
        })
    val LFO_RATE = lfo("lfo.rate", "rate", Domain.Whole(0, 127, LFO.rate, digits = 3),
        read = { _, l -> l.rate.toFloat() }, write = { _, l, v -> l.copy(rate = v.toInt()) })
    val LFO_DEPTH = lfo("lfo.depth", "depth", Domain.Whole(0, 127, LFO.depth, digits = 3),
        read = { _, l -> l.depth.toFloat() }, write = { _, l, v -> l.copy(depth = v.toInt()) })
    val LFO_PHASE = lfo("lfo.phase", "phase", Domain.Whole(0, 127, LFO.phase, digits = 3),
        read = { _, l -> l.phase.toFloat() }, write = { _, l, v -> l.copy(phase = v.toInt()) })
    val LFO_SYNC = lfo("lfo.sync", "sync", onOff(), read = { _, l -> if (l.sync) 1f else 0f }, write = { _, l, v -> l.copy(sync = v >= 1f) })

    // ---- the sliders themselves ----------------------------------------------------------

    /** Slider *n* of the track's list, the address's index: what it sends rather than its value. */
    private fun sliderSetting(
        key: String, name: String, domain: Domain,
        read: (GenericCCSlider) -> Float,
        write: (GenericCCSlider, Float) -> GenericCCSlider
    ) = ParamSpec(ParamId(key), name, ParamScope.SLIDER, domain,
        read = { p, a -> p.tracks.getOrNull(a.track)?.genericConfig?.ccSliders?.getOrNull(a.index)?.let(read) },
        write = { p, a, v ->
            p.withTrack(a.track) { t ->
                val sliders = t.genericConfig.ccSliders
                val old = sliders.getOrNull(a.index) ?: return@withTrack t
                val new = write(old, v)
                if (new == old) t
                else t.copy(genericConfig = t.genericConfig.copy(ccSliders = sliders.toMutableList().also { it[a.index] = new }))
            }
        })

    /**
     * The controller number it sends. A slider still named after its number, as a new one is,
     * is renamed with it; one given a name of its own keeps it.
     */
    val SLIDER_CC = sliderSetting("slider.cc", "cc", Domain.Whole(0, 127, 1, digits = 3),
        read = { it.ccNumber.toFloat() },
        write = { s, v ->
            val n = v.toInt()
            s.copy(ccNumber = n, label = if (s.label == "CC ${s.ccNumber}") "CC $n" else s.label)
        })

    /** Its own channel, or the track's. */
    val SLIDER_CHANNEL = sliderSetting("slider.channel", "cc channel", Domain.Choice(listOf("track") + List(16) { "%02d".format(it + 1) }),
        read = { ((it.channel ?: -1) + 1).toFloat() },
        write = { s, v -> s.copy(channel = (v.toInt() - 1).takeIf { it >= 0 }) })

    // ---- routing -------------------------------------------------------------------------

    val CHANNEL = trackParam("midi.channel", "channel", Domain.Choice(List(16) { "%02d".format(it + 1) }),
        read = { it.genericConfig.midiChannel.toFloat() },
        write = { t, v -> t.copy(genericConfig = t.genericConfig.copy(midiChannel = v.toInt())) })
    val NOTE = trackParam("midi.note", "note", Domain.Whole(0, 127, 36, digits = 3),
        read = { it.genericConfig.noteNumber.toFloat() },
        write = { t, v -> t.copy(genericConfig = t.genericConfig.copy(noteNumber = v.toInt())) })

    val all: List<ParamSpec> = CC + listOf(LFO_ON, LFO_SHAPE, LFO_TARGET, LFO_RATE, LFO_DEPTH, LFO_PHASE, LFO_SYNC, SLIDER_CC, SLIDER_CHANNEL, CHANNEL, NOTE)
}
