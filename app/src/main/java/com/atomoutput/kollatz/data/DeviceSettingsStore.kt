package com.atomoutput.kollatz.data

import android.util.Log
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Settings that describe the rig rather than the music.
 *
 * The distinction is what this type exists to make. A [GlitchPatch] is a piece of work: it
 * is saved under a name, loaded, shared, and swapped mid-session. These are a statement
 * about the hardware on the other end of the cable, and they have to outlive every project
 * loaded over them, because the cable does not change when the music does.
 *
 * Keeping them apart is not tidiness: if these lived in the patch, loading somebody else's
 * preset would repatch the user's instrument — the surprise ENG-014 and ENG-028 were both
 * about. (The Volca Drum's split or single channel mode lived here too, until its support
 * was removed; a file that still has it loads, and the field is ignored.)
 */
@Serializable
data class DeviceSettings(
    val version: Int = DeviceSettingsStore.VERSION,
    /**
     * Which channels reach the port, the internal engine, or both.
     *
     * Belongs here and not in the patch on exactly the grounds above: it says what is
     * plugged in, and a preset that repatched the rig is the surprise this type exists
     * to prevent. Defaults to every channel external, so a settings file written before
     * this field existed loads as the behaviour it was written under.
     */
    val destinations: ChannelDestinations = ChannelDestinations.ALL_EXTERNAL,
    /**
     * Hardware controls learnt for parameters (MIDI Learn): which knob is which is a fact about the
     * desk, not the music. Empty in a file written before learning existed.
     */
    val learned: List<LearnedControl> = emptyList(),
    /**
     * The device notes, CCs and clock are sent to, or none. Unset in a file written before
     * this existed, which keeps that build's behaviour: the first device found is opened.
     */
    val output: PortChoice = PortChoice.UNSET,
    /** The device clock, notes and learnt knobs arrive from, or none. Unset opens nothing. */
    val input: PortChoice = PortChoice.UNSET,
    /**
     * Ableton Link: whether it is on, and how. The network this device is on, not the music, so
     * a project loaded later does not switch it. Off in a file written before Link existed.
     */
    val link: LinkSettings = LinkSettings()
) {

    /**
     * This, with anything out of range brought back into it: the file is on a device the
     * user can reach, so a destination list can arrive the wrong length (see
     * [ChannelDestinations.bounded]).
     */
    fun bounded(): DeviceSettings = copy(
        destinations = destinations.bounded(),
        learned = boundedLearned(learned),
        output = output.bounded(),
        input = input.bounded(),
        link = link.bounded()
    )
}

/**
 * How this device takes part in an Ableton Link session.
 *
 * [enabled] joins the session; [startStop] also starts and stops with the other apps in it that
 * ask to; [offsetMs] plays this many milliseconds later than the beat, or earlier when negative,
 * for output the app cannot measure: MIDI gear, or a voice heard through something slower.
 */
@Serializable
data class LinkSettings(
    val enabled: Boolean = false,
    val startStop: Boolean = false,
    val offsetMs: Int = 0
) {
    fun bounded(): LinkSettings = copy(offsetMs = offsetMs.coerceIn(-OFFSET_MS, OFFSET_MS))

    companion object {
        /** The furthest either way [offsetMs] goes. */
        const val OFFSET_MS = 200
    }
}

/**
 * Where [DeviceSettings] live between launches.
 *
 * Small enough to read on the main thread at startup, and deliberately read there: where
 * each channel goes has to be right before anything can be sent, and a wrong one is notes
 * arriving at the wrong instrument. The session draft is the opposite case — unbounded in size, and
 * only affecting what is shown — which is why that one is loaded off the main thread and
 * can arrive late.
 *
 * Plain blocking I/O, atomic writes, bounded reads, on the same grounds as every other
 * file this app reads.
 */
class DeviceSettingsStore(private val file: File) {

    companion object {
        /** Bumped when settings written by an older build can no longer be read. */
        const val VERSION = 1
    }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    /**
     * The stored settings, or null if there are none this build can use.
     *
     * Null means "keep the defaults", never "the user chose the defaults" — the caller
     * cannot tell those apart and does not need to, because a first run and an unreadable
     * file both correctly start from the factory settings.
     *
     * A file this build cannot parse is deleted, on the same grounds as the session draft:
     * it is unusable either way, and leaving it means every future launch pays the same
     * failed parse. A file from a *newer* build is refused and kept. Its fields may mean
     * something else now, so this build must not act on them — but it must not destroy
     * them either, or moving back and forth between builds would cost the user their
     * settings each way.
     */
    fun load(): DeviceSettings? {
        if (!file.exists()) return null
        return try {
            val text = file.inputStream().use { ImportLimits.readTextOrNull(it) }
            if (text == null) {
                Log.w("DeviceSettingsStore", "Device settings exceed the size limit; discarding")
                file.delete()
                return null
            }
            val settings = json.decodeFromString<DeviceSettings>(text)
            if (settings.version > VERSION) {
                Log.w(
                    "DeviceSettingsStore",
                    "Device settings are version ${settings.version}; this build reads $VERSION"
                )
                return null
            }
            settings.bounded()
        } catch (e: Exception) {
            Log.w("DeviceSettingsStore", "Could not read device settings; discarding", e)
            try {
                file.delete()
            } catch (e2: Exception) {
                Log.w("DeviceSettingsStore", "Could not delete unreadable device settings", e2)
            }
            null
        }
    }

    /**
     * Record [settings] as how this rig is set up.
     *
     * Synchronized because the channel control is a knob: a drag asks for a write per
     * value it passes through, and [ImportLimits.writeTextAtomic] stages every one of them
     * through the same temporary file. Two of those overlapping would have one writer
     * renaming the other's half-written staging file into place — atomic per write, and
     * meaningless across two.
     *
     * Failures are logged and swallowed. Settings that cannot be written are settings the
     * user will have to set again next launch, which is bad — but throwing here would take
     * out whatever asked, and the setting is already in force for this session.
     */
    @Synchronized
    fun save(settings: DeviceSettings) {
        try {
            ImportLimits.writeTextAtomic(file, json.encodeToString(settings.bounded()))
        } catch (e: Exception) {
            Log.w("DeviceSettingsStore", "Could not write device settings", e)
        }
    }
}
