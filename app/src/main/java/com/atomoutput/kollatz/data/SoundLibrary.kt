package com.atomoutput.kollatz.data

/**
 * The line between a track and the sound it is playing.
 *
 * A [TrackSound] is the part of a [Track] that can be saved on its own and put on a
 * different track: its LFOs, and the internal voice on its channel. Everything else — the
 * steps, the clock division, the Euclidean settings, the device mapping — belongs to the
 * track and has to survive a sound being loaded over it. (A Volca part's two layers and shared
 * processing were sound too, until Volca support was removed.)
 *
 * Which fields are on which side of that line was written out five times: capturing a
 * sound, capturing a kit, exporting the current kit, applying a sound, applying a kit.
 * They agreed, but only because someone kept them agreeing — `genericLfos` had to be added
 * to all five at once, and a sixth field added to four of them is a sound that saves a
 * parameter it will not load back, or loads one it never saved. There is nowhere for that
 * to fail loudly: the sound is still a sound, just not the one that was stored.
 *
 * So the line is drawn once, here, and the round trip is asserted rather than maintained.
 */

/**
 * Capture what this track sounds like under [name], leaving its sequence behind.
 *
 * [internal] is the voice on the channel the track plays through, when there is one to keep. It is
 * passed in rather than looked up because which channel a track plays through is a fact about the
 * rig (see [internalChannelForTrack]), not about the track.
 */
fun Track.captureSound(name: String, internal: InternalPart? = null): TrackSound = TrackSound(
    name = name,
    genericLfos = genericLfos,
    internal = internal
)

/** This track playing [sound], keeping everything about it that is not sound. */
fun Track.withSound(sound: TrackSound): Track = copy(
    genericLfos = sound.genericLfos
)

/** Capture every track's sound, and every internal voice, as a kit named [name]. */
fun GlitchPatch.captureKit(name: String): DrumKit = DrumKit(
    name = name,
    tracks = tracks.map { it.captureSound("$name T${it.id + 1}") },
    internalParts = internalParts
)

/**
 * This project with [kit] applied to every track the two have in common.
 *
 * Applying stopped at six while capturing took every track there was, so a kit saved in
 * Generic mode with more than six tracks came back with the rest of them still playing
 * whatever they had been. Nothing reported it: the kit loaded, some of it arrived, and
 * which part was silently decided by a constant that only matched the Volca.
 *
 * Where the two disagree now, the overlap is what moves and the surplus is left alone —
 * a kit shorter than the project leaves the later tracks as they were, a longer one gives
 * up its extra sounds. [kitTracksApplied] is how many that was, because a kit that only
 * partly fits is worth saying out loud rather than deciding quietly.
 */
fun GlitchPatch.withKit(kit: DrumKit): GlitchPatch = copy(
    tracks = tracks.mapIndexed { idx, track ->
        kit.tracks.getOrNull(idx)?.let { track.withSound(it) } ?: track
    },
    // A kit from before voices were captured leaves them as they are.
    internalParts = kit.internalParts?.bounded() ?: internalParts
)

/**
 * This project with [sound]'s voice on [channel], if the sound carries one. Bounded, because a
 * sound is a file the user can reach and its values land in an audio callback.
 */
fun GlitchPatch.withSoundVoice(sound: TrackSound, channel: Int): GlitchPatch {
    val voice = sound.internal ?: return this
    return copy(internalParts = internalParts.with(channel, voice.bounded()))
}

/** How many tracks [withKit] would sound — the overlap between the kit and the project. */
fun GlitchPatch.kitTracksApplied(kit: DrumKit): Int = minOf(kit.tracks.size, tracks.size)
