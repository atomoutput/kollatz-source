package com.atomoutput.kollatz.data

import kotlinx.serialization.Serializable

/** Streaming adaptations of CDP techniques. Ordinals mirror cpp/wavesets.h; append only. */
@Serializable
enum class WavesetMode(val label: String) {
    OFF("Off"),
    POWER("Power"),
    SQUARE("Square"),
    PULSE("Pulse"),
    INVERT("Invert"),
    DIVIDE("Divide"),
    OMIT("Omit"),
    HARMONIC("Harmonic")
}
