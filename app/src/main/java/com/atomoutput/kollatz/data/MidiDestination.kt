package com.atomoutput.kollatz.data

import kotlinx.serialization.Serializable

/**
 * Where a channel's output goes.
 *
 * Until now there was exactly one answer — the MIDI port — and it was implicit in the
 * fact that [com.atomoutput.kollatz.midi.MidiController] held a single sink. An internal
 * audio engine is a second place bytes can land, and the two are not alternatives: a
 * track driving a hardware synth *and* a local voice at once is a normal thing to want,
 * so this is a three-valued choice rather than a boolean.
 */
@Serializable
enum class MidiDestination(val label: String) {
    /** The MIDI port. The default, and what every channel did before this existed. */
    EXTERNAL("EXT"),

    /** The internal engine only. Nothing leaves the device. */
    INTERNAL("INT"),

    /** Both, in that order. */
    BOTH("EXT+INT");

    val toExternal: Boolean get() = this != INTERNAL
    val toInternal: Boolean get() = this != EXTERNAL

    /**
     * The next choice round, so one control can offer all three.
     *
     * The order is the order of commitment — out, then in, then both — and it starts from
     * [EXTERNAL] so that tapping a channel once does the thing a user reaching for this is
     * most likely to want, and tapping it three times puts it back.
     */
    fun next(): MidiDestination = entries[(ordinal + 1) % entries.size]
}

/**
 * The destination of each of the sixteen MIDI channels.
 *
 * Keyed by channel rather than by track on purpose. Every send call site in the
 * controller already carries a channel and none of them carry a track, so keying by
 * track would mean threading an extra argument through ~70 call sites to express
 * something MIDI already encodes. A channel *is* the address of an instrument; two
 * tracks deliberately sharing one — which [com.atomoutput.kollatz.midi.NoteOwner]
 * exists to support — are addressing the same instrument and belong at the same
 * destination.
 *
 * Lives in [DeviceSettings] rather than in a patch: it describes the rig on the other
 * end of the cable, and loading somebody else's preset should not repatch your studio.
 */
@Serializable
data class ChannelDestinations(
    val perChannel: List<MidiDestination> = List(CHANNELS) { MidiDestination.EXTERNAL }
) {

    /**
     * Where [channel] goes. Out-of-range channels answer [MidiDestination.EXTERNAL].
     *
     * Total by construction: this is read on the sender's path for every message, and a
     * throw there would take out a thread mid-send. A stored list too short to cover the
     * channel is the same case — see [bounded], which repairs it on load, and this,
     * which stays safe if something slips past.
     */
    fun forChannel(channel: Int): MidiDestination =
        perChannel.getOrElse(channel and 0x0F) { MidiDestination.EXTERNAL }

    fun with(channel: Int, destination: MidiDestination): ChannelDestinations {
        val ch = channel and 0x0F
        if (forChannel(ch) == destination) return this
        val next = bounded().perChannel.toMutableList()
        next[ch] = destination
        return ChannelDestinations(next)
    }

    /** True when at least one channel wants the port. Lets teardown skip work. */
    val anyExternal: Boolean get() = perChannel.any { it.toExternal }

    /** True when at least one channel wants the engine. */
    val anyInternal: Boolean get() = perChannel.any { it.toInternal }

    /**
     * This, resized to exactly sixteen entries.
     *
     * The file is on a device the user can reach and the list length is not otherwise
     * constrained by the format, so a hand-edited or newer-build settings file can
     * arrive with the wrong number of channels. Padding with [MidiDestination.EXTERNAL]
     * keeps the pre-existing behaviour for anything unspecified.
     */
    fun bounded(): ChannelDestinations {
        if (perChannel.size == CHANNELS) return this
        return ChannelDestinations(
            List(CHANNELS) { perChannel.getOrElse(it) { MidiDestination.EXTERNAL } }
        )
    }

    companion object {
        const val CHANNELS = 16

        /** Every channel to the port — what the app did before destinations existed. */
        val ALL_EXTERNAL = ChannelDestinations()

        fun allTo(destination: MidiDestination) =
            ChannelDestinations(List(CHANNELS) { destination })
    }
}
