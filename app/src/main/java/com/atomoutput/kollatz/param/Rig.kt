package com.atomoutput.kollatz.param

import com.atomoutput.kollatz.data.ChannelDestinations
import com.atomoutput.kollatz.data.GlitchPatch
import com.atomoutput.kollatz.data.Track
import com.atomoutput.kollatz.data.VoiceTargets
import com.atomoutput.kollatz.data.sourceHeard

/**
 * Where the rig sends each channel, for the few choices that depend on it: what a lane or an LFO
 * can be pointed at (docs/voice-automation.md).
 *
 * Routing is the rig's, not the project's (it lives in `DeviceSettings`), so it is not in the patch a
 * parameter reads. Offering the voice's settings to a track the voice does not play would list
 * targets that do nothing, and hiding them from one it does would leave the voice unreachable, so the
 * catalogue reads the routing here. The view model keeps it current; a catalogue nobody told
 * (a test) sends every channel out, as a new rig does.
 *
 * Only what is offered depends on it. A target already chosen stays chosen when the routing
 * changes, and playback asks the routing again before sending anything to the voice.
 */
object Rig {

    @Volatile
    var destinations: ChannelDestinations = ChannelDestinations.ALL_EXTERNAL

    /** Whether the internal voice plays [track], by the channel its notes go out on. */
    fun playsVoice(track: Track): Boolean =
        destinations.forChannel(track.genericConfig.midiChannel and 0x0F).toInternal

    /**
     * The voice's settings a lane or an LFO on [track] can move, named: what [VoiceTargets.offered]
     * says would be heard on the part its channel plays. Empty where the voice does not play it.
     */
    fun voiceChoices(patch: GlitchPatch, track: Track): List<Pair<Int, String>> {
        if (!playsVoice(track)) return emptyList()
        // What internalChannelForTrack answers, from the track itself.
        val channel = track.genericConfig.midiChannel and 0x0F
        val part = patch.internalParts.forChannel(channel)
        return VoiceTargets.offered(part, patch.sourceHeard(channel)).mapNotNull { param ->
            VoiceTargets.label(part, param)?.let { param to it }
        }
    }
}
