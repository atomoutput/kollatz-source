package com.atomoutput.kollatz.param

import com.atomoutput.kollatz.data.GlitchPatch
import com.atomoutput.kollatz.data.LinkSettings
import com.atomoutput.kollatz.data.MidiThrottleProfile
import com.atomoutput.kollatz.data.RandSettings

/**
 * Setup, reached from the ⋮ menu: the tracks, the clock, Ableton Link and what a roll may change.
 *
 * Commands, because the view model's setters do more than edit the project (switching device
 * count rebuilds tracks; turning the clock on starts sending it). They read the project.
 */
object SetupParams {

    private fun command(key: String, name: String, domain: Domain, unit: String = "", read: (GlitchPatch) -> Float) =
        ParamSpec(ParamId(key), name, ParamScope.PATCH, domain, unit, command = true,
            read = { p, _ -> read(p) }, write = { p, _, _ -> p })

    // ---- instrument ----------------------------------------------------------------------

    val TRACKS = command("patch.setup.tracks", "tracks", Domain.Whole(1, 16, 8)) { it.tracks.size.toFloat() }


    // ---- clock ---------------------------------------------------------------------------

    val SEND_CLOCK = command("patch.setup.sendClock", "send clock", onOff()) { if (it.sendMidiClock) 1f else 0f }
    val FOLLOW_CLOCK = command("patch.setup.followClock", "follow clock", onOff()) { if (it.useExternalClock) 1f else 0f }
    val THROTTLE = command("patch.setup.throttle", "pace", Domain.Choice(MidiThrottleProfile.entries.map { it.name.lowercase() }, 1)) {
        it.midiThrottleProfile.ordinal.toFloat()
    }

    // ---- Ableton Link --------------------------------------------------------------------

    /**
     * Ableton Link, on the setup › link page. The rig's settings (`LinkSettings`), not the
     * project's, so they are session parameters the view model reads and writes. Named as
     * Ableton's guidelines ask: "Ableton Link" in full, and enabled or disabled.
     */
    val LINK = sessionParam("session.link.enabled", "Ableton Link", Domain.Choice(listOf("disabled", "enabled")))

    /** Start and stop with the other apps in the session that ask to. */
    val LINK_START_STOP = sessionParam("session.link.startStop", "start stop", onOff())

    /** Play this much later than the beat, or earlier: see `LinkSettings.offsetMs`. */
    val LINK_OFFSET = sessionParam("session.link.offset", "offset",
        Domain.Whole(-LinkSettings.OFFSET_MS, LinkSettings.OFFSET_MS, 0, signed = true, digits = 3), "ms")

    val link: List<ParamSpec> = listOf(LINK, LINK_START_STOP, LINK_OFFSET)

    // ---- randomise -----------------------------------------------------------------------

    /**
     * What a roll may change, by the field name the view model's setter takes. The switches for the
     * Volca's layer and part parameters went with Volca support; their fields stay so old files read.
     */
    val RANDOM_FIELDS: List<Triple<String, String, (RandSettings) -> Boolean>> = listOf(
        Triple("randomizeTriggers", "triggers", { it.randomizeTriggers }),
        Triple("randomizeVelocity", "velocity", { it.randomizeVelocity }),
        Triple("randomizeRetrig", "retrig", { it.randomizeRetrig }),
        Triple("randomizeConditions", "conditions", { it.randomizeConditions }),
        Triple("randomizeMicroTiming", "timing", { it.randomizeMicroTiming }),
        Triple("randomizeMotionLocks", "locks", { it.randomizeMotionLocks }),
        Triple("randomizeNotes", "notes", { it.randomizeNotes }),
        Triple("randomizeCCs", "ccs", { it.randomizeCCs }),
    )

    private val DEFAULTS = RandSettings()

    val RANDOM: List<ParamSpec> = RANDOM_FIELDS.map { (field, name, get) ->
        command("patch.setup.random.$field", name, onOff(if (get(DEFAULTS)) 1 else 0)) { if (get(it.randSettings)) 1f else 0f }
    }

    val all: List<ParamSpec> = listOf(TRACKS, SEND_CLOCK, FOLLOW_CLOCK, THROTTLE) + link + RANDOM
}
