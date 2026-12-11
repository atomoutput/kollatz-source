package com.atomoutput.kollatz.param

import com.atomoutput.kollatz.data.DrumMachine
import com.atomoutput.kollatz.data.EngineParam
import com.atomoutput.kollatz.data.GlitchPatch
import com.atomoutput.kollatz.data.InternalPart
import com.atomoutput.kollatz.data.ModDestination
import com.atomoutput.kollatz.data.VoiceBody
import com.atomoutput.kollatz.data.VoiceTargets
import com.atomoutput.kollatz.data.WavesetMode
import com.atomoutput.kollatz.data.bodyHeard
import com.atomoutput.kollatz.data.sourceHeard

/**
 * Everything a part's modulator can be pointed at, by family: what the map behind the mod page's
 * destination shows, so a destination is one touch away instead of a drag through the whole list.
 *
 * The families are the target map's, in its order, so a setting sits under the same word in both:
 * the modulator's own off first, then machine, source, contour, body, char and mix. A destination is
 * offered only where the part would answer it, as the target map offers only what would be heard:
 * the body's four with a body, the process's two with a process, the machine's with a machine (each
 * control it has), the contour's where the source is heard, and the source's drifts where the source
 * is heard or a bank body reads them. The destination already chosen is always offered, so the map
 * never hides where the modulator points.
 *
 * Pan and send are not destinations: the engine applies them to the part's mix rather than inside
 * each voice, where the modulator runs.
 *
 * Every [ModDestination] the engine has is here; `ModDestinationMapTest` holds the map to that.
 */
object ModDestinationMap {

    /** One destination: its name in its family, and the value of the setting it moves, on 0..127. */
    data class Item(val destination: ModDestination, val name: String, val value: Int?)

    /** A family of destinations, named as the page their settings live on. */
    data class Family(val word: String, val items: List<Item>)

    /** The word over the modulator's own "off". */
    const val OFF = "mod"

    /**
     * The engine setting [destination] moves on a part playing [machine], which its tile is named
     * after and whose value it shows. Null for [ModDestination.NONE]. The rate moves the source's
     * rate, or on a machine its pitch (see [isPitch]).
     */
    fun param(destination: ModDestination, machine: DrumMachine): Int? = when (destination) {
        ModDestination.NONE -> null
        ModDestination.RATE -> EngineParam.RATE
        ModDestination.VALUE_DRIFT -> EngineParam.VALUE_DRIFT
        ModDestination.DURATION_DRIFT -> EngineParam.DURATION_DRIFT
        ModDestination.GRAVITY -> EngineParam.GRAVITY
        ModDestination.FOLD -> EngineParam.FOLD
        ModDestination.DECIMATE -> EngineParam.DECIMATE
        ModDestination.LEVEL -> EngineParam.LEVEL
        ModDestination.BODY_TUNE -> EngineParam.BODY_TUNE
        ModDestination.BODY_DECAY -> EngineParam.BODY_DECAY
        ModDestination.WAVESET_AMOUNT -> EngineParam.WAVESET_AMOUNT
        ModDestination.WAVESET_MIX -> EngineParam.WAVESET_MIX
        ModDestination.MACHINE_DECAY -> EngineParam.MACHINE_0 + DrumMachine.DECAY_SLOT
        ModDestination.MACHINE_TONE -> EngineParam.MACHINE_0 + machine.toneSlot
        ModDestination.CONTOUR_LENGTH -> EngineParam.AMP_RATE
        ModDestination.CONTOUR_DRIFT -> EngineParam.AMP_VALUE_DRIFT
        ModDestination.BODY_DAMP -> EngineParam.BODY_DAMP
        ModDestination.BODY_MIX -> EngineParam.BODY_MIX
        ModDestination.MACHINE_OTHER_1, ModDestination.MACHINE_OTHER_2, ModDestination.MACHINE_OTHER_3,
        ModDestination.MACHINE_OTHER_4, ModDestination.MACHINE_OTHER_5 ->
            EngineParam.MACHINE_0 + machine.otherSlots[destination.machineOther!!]
    }

    /** Every name a setting outside the machine goes by in full, which a machine control must not take. */
    private val voiceNames: Set<String> by lazy { VoiceTargets.MOVABLE.mapNotNull { VoiceTargets.plainName(it) }.toSet() }

    /** Whether the rate is heard as the machine's pitch: a machine plays in place of the source. */
    private fun isPitch(part: InternalPart, sourceHeard: Boolean): Boolean =
        part.machine != DrumMachine.NONE && !sourceHeard

    /**
     * What [destination] is called on [part]: as its tile says it under its family's word when
     * [short] ("tune" under body), or in full, as the destination cell and the readout say it
     * ("body tune"). A machine's controls go by the machine's own names, and the rate by its pitch's
     * where the machine plays instead of the source. In full, a machine control whose name another
     * setting already has says whose it is: a shaker's "length" is "machine length", the contour's is
     * "length".
     */
    fun name(part: InternalPart, destination: ModDestination, sourceHeard: Boolean, short: Boolean = false): String {
        val param = param(destination, part.machine) ?: return "off"
        if (destination == ModDestination.RATE && isPitch(part, sourceHeard)) return part.machine.controls[0] ?: "pitch"
        val slot = param - EngineParam.MACHINE_0
        if (slot in 0 until DrumMachine.CONTROLS) {
            part.machine.controls[slot]?.let { return if (short || it !in voiceNames) it else "machine $it" }
            val what = when (destination) {
                ModDestination.MACHINE_DECAY -> "decay"
                ModDestination.MACHINE_TONE -> "tone"
                else -> "control ${(destination.machineOther ?: 0) + 1}"
            }
            return if (short) what else "machine $what"
        }
        val plain = VoiceTargets.plainName(param) ?: destination.label.lowercase()
        val word = TargetCatalog.familyOf(param)
        return if (short && word != null) TargetCatalog.short(word, plain) else plain
    }

    /** The destination cell's choices: every destination, in the engine's order, named for [part]. */
    fun labels(part: InternalPart, sourceHeard: Boolean): List<String> =
        ModDestination.entries.map { name(part, it, sourceHeard) }

    /** Whether [part] would answer [destination]: see the class. */
    fun answers(part: InternalPart, destination: ModDestination, sourceHeard: Boolean, bodyHeard: Boolean): Boolean =
        when (destination) {
            ModDestination.VALUE_DRIFT, ModDestination.DURATION_DRIFT, ModDestination.GRAVITY ->
                sourceHeard || part.body == VoiceBody.BANK
            // The contour is the source's: a machine replaces both.
            ModDestination.CONTOUR_LENGTH, ModDestination.CONTOUR_DRIFT -> sourceHeard
            ModDestination.BODY_TUNE, ModDestination.BODY_DECAY, ModDestination.BODY_DAMP, ModDestination.BODY_MIX -> bodyHeard
            ModDestination.WAVESET_AMOUNT, ModDestination.WAVESET_MIX -> part.wavesetMode != WavesetMode.OFF
            ModDestination.MACHINE_DECAY, ModDestination.MACHINE_TONE -> part.machine != DrumMachine.NONE
            // Only a control the machine has: a rim, with four, is offered one of the five.
            ModDestination.MACHINE_OTHER_1, ModDestination.MACHINE_OTHER_2, ModDestination.MACHINE_OTHER_3,
            ModDestination.MACHINE_OTHER_4, ModDestination.MACHINE_OTHER_5 ->
                part.machine != DrumMachine.NONE &&
                    part.machine.controls[part.machine.otherSlots[destination.machineOther!!]] != null
            ModDestination.NONE, ModDestination.RATE, ModDestination.FOLD, ModDestination.DECIMATE,
            ModDestination.LEVEL -> true
        }

    /** What [channel]'s modulator can be pointed at in [patch], by family; families with nothing are left out. */
    fun families(patch: GlitchPatch, channel: Int): List<Family> {
        val ch = channel and 0x0F
        return families(patch.internalParts.forChannel(ch), patch.sourceHeard(ch), patch.bodyHeard(ch))
    }

    fun families(part: InternalPart, sourceHeard: Boolean, bodyHeard: Boolean): List<Family> {
        val pitch = isPitch(part, sourceHeard)
        val offered = ModDestination.entries.filter { it == part.modDestination || answers(part, it, sourceHeard, bodyHeard) }
        val byWord = linkedMapOf<String, MutableList<Pair<Int, Item>>>()
        for (d in offered) {
            val param = param(d, part.machine)
            if (param == null) {
                byWord.getOrPut(OFF) { mutableListOf() } += -1 to Item(d, name(part, d, sourceHeard), null)
                continue
            }
            val asPitch = d == ModDestination.RATE && pitch
            val word = if (asPitch) "machine" else TargetCatalog.familyOf(param) ?: continue
            val name = name(part, d, sourceHeard, short = true)
            val value = VoiceTargets.control127(part, if (asPitch) EngineParam.MACHINE_0 else param)
            // Within a family, the order the pages and the target map show; a machine's pitch first.
            val order = if (asPitch) -1 else VoiceTargets.MOVABLE.indexOf(param)
            byWord.getOrPut(word) { mutableListOf() } += order to Item(d, name, value)
        }
        // The target map has a "mod" family of its own, for the modulator's rate and depth; no
        // destination is in it, so here the word heads only the off.
        return (listOf(OFF) + TargetCatalog.VOICE_FAMILIES).distinct().mapNotNull { word ->
            byWord[word]?.sortedBy { it.first }?.map { it.second }?.let { Family(word, it) }
        }
    }
}
