package com.atomoutput.kollatz.data

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * What a modulation lane is pointed at.
 *
 * This used to be a bare string parsed at each point of use, and the catalogue of legal
 * values existed twice — once as a `when` in the controller and once as a list in the UI
 * — with nothing tying them together. Worse, an unrecognised target and a deliberately
 * inert one were the same answer: `getCCForParam` returned -1 both for `trigger.velocity`,
 * which is handled elsewhere and correctly sends no CC, and for a typo. A lane pointed at nothing looked exactly like a lane working as intended.
 *
 * The three cases are now distinct types, and the catalogue lives here alone.
 *
 * Serialized as the same plain string as before, so existing presets, kits and clip scenes
 * load unchanged. [Unknown] is what makes that safe in both directions: a target this build
 * does not recognise survives a load-and-save with its original spelling instead of being
 * silently rewritten or dropped.
 */
@Serializable(with = ModTargetSerializer::class)
sealed interface ModTarget {

    /** Exactly what is written to, and read from, a project file. */
    val wireName: String

    /**
     * A parameter built into the app. The Volca Drum's layer and shared parameters were here
     * until its support was removed; a lane saved pointing at one now reads as [Unknown],
     * spelling kept.
     */
    enum class Param(override val wireName: String, val label: String) : ModTarget {
        /**
         * Not a CC at all — it shapes the velocity of the note the lane's track plays,
         * and is applied at trigger time. Sending nothing here is correct, which is
         * precisely why it must not share an answer with an unrecognised target.
         */
        TRIGGER_VELOCITY("trigger.velocity", "Velocity")
    }

    /**
     * A CC slider on a generic device, named by the slider's id rather than by a
     * parameter this app knows about.
     *
     * Extensible by definition — the user defines these — so it is a validated id rather
     * than a member of the catalogue above.
     */
    data class GenericCC(val sliderId: Int) : ModTarget {
        override val wireName: String get() = "$GENERIC_PREFIX$sliderId"
    }

    /**
     * One of the internal voice's settings, by its engine parameter number (`EngineParam`, which
     * is never renumbered), moved the way a voice lock moves it. Only a setting in
     * [VoiceTargets.MOVABLE] parses as one; anything else under the prefix stays [Unknown].
     *
     * Whether it is heard is the rig's: a lane pointed here moves the voice only while its track's
     * channel reaches the voice, and sends nothing otherwise (docs/voice-automation.md).
     */
    data class Voice(val param: Int) : ModTarget {
        override val wireName: String get() = "$VOICE_PREFIX$param"
    }

    /**
     * A target this build does not recognise, kept verbatim.
     *
     * A file written by a newer version, or hand-edited, or simply mistyped. Preserving
     * the spelling means opening and saving a project does not quietly destroy something
     * another build understands; [com.atomoutput.kollatz.data.PatchValidation] decides
     * whether a lane pointed at one is worth keeping.
     */
    data class Unknown(val raw: String) : ModTarget {
        override val wireName: String get() = raw
    }

    companion object {
        const val GENERIC_PREFIX = "generic.cc."
        const val VOICE_PREFIX = "voice."

        private val byWireName = Param.entries.associateBy { it.wireName }

        /**
         * Reads a stored target. Never fails and never guesses — anything unrecognised
         * comes back as [Unknown] carrying its original text.
         */
        fun parse(wireName: String): ModTarget {
            byWireName[wireName]?.let { return it }
            if (wireName.startsWith(GENERIC_PREFIX)) {
                val id = wireName.removePrefix(GENERIC_PREFIX).toIntOrNull()
                if (id != null) return GenericCC(id)
            }
            if (wireName.startsWith(VOICE_PREFIX)) {
                val param = wireName.removePrefix(VOICE_PREFIX).toIntOrNull()
                if (param != null && VoiceTargets.isMovable(param)) return Voice(param)
            }
            return Unknown(wireName)
        }
    }
}

/**
 * Encodes a [ModTarget] as the plain string the format has always used.
 *
 * A structured encoding would have been tidier and would have broken every project file
 * in existence, so the type is richer than the format and the format has not moved.
 */
object ModTargetSerializer : KSerializer<ModTarget> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("com.atomoutput.kollatz.data.ModTarget", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: ModTarget) = encoder.encodeString(value.wireName)

    override fun deserialize(decoder: Decoder): ModTarget = ModTarget.parse(decoder.decodeString())
}
