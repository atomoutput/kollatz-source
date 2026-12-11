package com.atomoutput.kollatz.data

/**
 * Ready-made GENERIC-mode mappings for specific hardware.
 *
 * A profile fills in what the Settings screen would otherwise require by hand:
 * track count, per-track MIDI channel and note, and the CC sliders for that
 * device's most performable parameters.
 */
data class DeviceCcMapping(
    val cc: Int,
    val label: String,
    /** Starting value. Sent to the device — see [DeviceProfile.warnings]. */
    val default: Int = 64
)

data class DeviceTrackTemplate(
    val label: String,
    /** Zero-based, as stored in [GenericTrackConfig.midiChannel]. */
    val midiChannel: Int,
    val noteNumber: Int = 60,
    val ccSliders: List<DeviceCcMapping>
)

data class DeviceProfile(
    val id: String,
    val name: String,
    val description: String,
    val tracks: List<DeviceTrackTemplate>,
    /** Device-side settings the user must check for the mapping to work. */
    val prerequisites: List<String> = emptyList(),
    /** Consequences of applying, shown before the user confirms. */
    val warnings: List<String> = emptyList(),
    /**
     * Default for [GenericTrackConfig.ccBypass] on the mapped tracks.
     *
     * On for devices whose sounds are worth protecting: an Analog Four patch is
     * something you build and store, not a scratch state, so the app should not
     * rewrite it when generating a sequence.
     */
    val ccBypassDefault: Boolean = true
)

object DeviceProfiles {

    /**
     * Elektron Analog Four — from Appendix D of the official manual.
     *
     * Covers the four synth tracks only. The FX and CV tracks are deliberately
     * excluded: every one of their parameters is NRPN-only (the CC MSB column is
     * empty for all of them), and this app's CC sliders send CC, so they could
     * not be controlled here.
     *
     * Channels follow the factory default shown in the manual's CHANNELS menu
     * (track N on MIDI channel N), stored zero-based.
     *
     * Sixteen sliders is the per-track maximum, so this is a curated set:
     * the filter, both envelopes, oscillator levels, an LFO, slide time, and the
     * two send levels — the parameters worth sequencing or performing.
     */
    val ANALOG_FOUR = DeviceProfile(
        id = "elektron_analog_four",
        name = "ANALOG FOUR",
        description = "4 synth tracks, ch 1-4, 16 CCs each",
        prerequisites = listOf(
            "GLOBAL > MIDI CONFIG > PARAM OUTPUT must be CC, not NRPN",
            "GLOBAL > MIDI CONFIG > RECEIVE CC/NRPN must be enabled",
            "GLOBAL > MIDI CONFIG > CHANNELS: tracks 1-4 on channels 1-4"
        ),
        warnings = listOf(
            "Replaces the MIDI channel, note and CC sliders on tracks 1-4",
            "Tracks 5+ and all sequencer steps are left as they are"
        ),
        tracks = List(4) { i ->
            DeviceTrackTemplate(
                // Kept to four characters: this replaces "T1" in the 40dp track
                // column of the sequencer grid.
                label = "A4·${i + 1}",
                midiChannel = i,           // track 1 -> ch 1 (stored zero-based)
                noteNumber = 60,
                ccSliders = analogFourSynthCcs()
            )
        }
    )

    /**
     * Per-synth-track CC set, identical across the four tracks — on the Analog
     * Four the same CC numbers address whichever track the channel selects.
     */
    private fun analogFourSynthCcs(): List<DeviceCcMapping> = listOf(
        // Filter — the parameters most worth reaching for first
        DeviceCcMapping(18, "CUTOFF", 100),   // Filter1 Frequency
        DeviceCcMapping(89, "RESO", 20),      // Filter1 Resonance
        DeviceCcMapping(102, "F.ENV", 64),    // Filter1 Envelope Amount
        DeviceCcMapping(86, "DRIVE", 0),      // Filter Overdrive
        // Filter envelope
        DeviceCcMapping(108, "F.ATK", 0),     // EnvF Attack Time
        DeviceCcMapping(109, "F.DEC", 64),    // EnvF Decay Time
        // Amp envelope
        DeviceCcMapping(104, "A.ATK", 0),     // EnvA Attack Time
        DeviceCcMapping(105, "A.DEC", 64),    // EnvA Decay Time
        DeviceCcMapping(107, "A.REL", 32),    // EnvA Release Time
        // Oscillators
        DeviceCcMapping(69, "OSC1", 100),     // OSC1 Level
        DeviceCcMapping(78, "OSC2", 0),       // OSC2 Level
        // LFO 1
        DeviceCcMapping(116, "LFO.SPD", 64),  // LFO1 Speed
        DeviceCcMapping(24, "LFO.DEP", 0),    // LFO1 Depth A
        // Slide time — the 303-style glide the acid mode drives
        DeviceCcMapping(5, "SLIDE", 32),      // Slide Time (OSC COMMON)
        // Sends
        DeviceCcMapping(92, "DELAY", 0),      // Delay Send Level
        DeviceCcMapping(93, "REVERB", 0)      // Reverb Send Level
    )

    val ALL: List<DeviceProfile> = listOf(ANALOG_FOUR)
}
