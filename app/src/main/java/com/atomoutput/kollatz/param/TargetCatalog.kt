package com.atomoutput.kollatz.param

import com.atomoutput.kollatz.data.EngineParam
import com.atomoutput.kollatz.data.DrumMachine
import com.atomoutput.kollatz.data.GlitchPatch
import com.atomoutput.kollatz.data.ModTarget
import com.atomoutput.kollatz.data.Track
import com.atomoutput.kollatz.data.VoiceTargets

/**
 * Everything a lane or an LFO on a track can move, by family: what the target map shows, so one
 * is pointed at a setting with one touch instead of stepping through one long list.
 *
 * The families are the pages the settings live on, in the frame's order: midi (the track's CC
 * sliders), note (velocity, for lanes only: an LFO does not move it), then the voice's machine,
 * source, contour, body, char, mod and mix, each only where the rig sends the track to the voice
 * and the setting would be heard ([Rig.voiceChoices]). Within a family, the order the pages show.
 */
object TargetCatalog {

    /** One setting: what it is, its name in its family, and its value now on 0..127, if it has one to show. */
    data class Item(val target: ModTarget, val name: String, val value: Int?)

    /** A family of settings, named as the page they live on. */
    data class Family(val word: String, val items: List<Item>)

    const val MIDI = "midi"
    const val NOTE = "note"

    /** The voice's families, in the frame's order, and the settings each holds. */
    private val VOICE: List<Pair<String, Set<Int>>> = listOf(
        "machine" to (0 until DrumMachine.CONTROLS).map { EngineParam.MACHINE_0 + it }.toSet(),
        "source" to setOf(EngineParam.RATE, EngineParam.VALUE_DRIFT, EngineParam.DURATION_DRIFT, EngineParam.GRAVITY),
        "contour" to setOf(EngineParam.AMP_RATE, EngineParam.AMP_VALUE_DRIFT),
        "body" to setOf(EngineParam.BODY_TUNE, EngineParam.BODY_DECAY, EngineParam.BODY_DAMP, EngineParam.BODY_MIX),
        "char" to setOf(EngineParam.FOLD, EngineParam.DECIMATE, EngineParam.WAVESET_AMOUNT, EngineParam.WAVESET_MIX),
        "mod" to setOf(EngineParam.MOD_RATE, EngineParam.MOD_DEPTH),
        "mix" to setOf(EngineParam.LEVEL, EngineParam.PAN, EngineParam.SEND, EngineParam.ECHO)
    )

    /** The voice's family words, in the frame's order. */
    val VOICE_FAMILIES: List<String> get() = VOICE.map { it.first }

    /** Which voice family [param] belongs to, or null for one no family holds. */
    fun familyOf(param: Int): String? = VOICE.firstOrNull { param in it.second }?.first

    /**
     * [name] as a tile under its family's word says it: "body tune" under body is "tune". A name
     * the family's word does not start is kept whole.
     */
    fun short(family: String, name: String): String =
        name.removePrefix("$family ").takeIf { it.isNotEmpty() } ?: name

    /** What a lane ([velocity] true) or an LFO on [track] can be pointed at, by family; families with nothing are left out. */
    fun families(patch: GlitchPatch, track: Track, velocity: Boolean): List<Family> {
        val out = mutableListOf<Family>()
        val sliders = track.genericConfig.ccSliders
        if (sliders.isNotEmpty()) out += Family(MIDI, sliders.map { Item(ModTarget.GenericCC(it.id), it.label.lowercase(), it.value) })
        if (velocity) out += Family(NOTE, listOf(Item(ModTarget.Param.TRIGGER_VELOCITY, ModTarget.Param.TRIGGER_VELOCITY.label.lowercase(), null)))
        val voice = Rig.voiceChoices(patch, track)
        if (voice.isNotEmpty()) {
            val part = patch.internalParts.forChannel(track.genericConfig.midiChannel and 0x0F)
            for ((word, members) in VOICE) {
                val items = voice.filter { it.first in members }.map { (param, name) ->
                    Item(ModTarget.Voice(param), short(word, name.lowercase()), VoiceTargets.control127(part, param))
                }
                if (items.isNotEmpty()) out += Family(word, items)
            }
        }
        return out
    }
}
